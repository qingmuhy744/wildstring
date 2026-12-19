use axum::{
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Redirect, Response},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{
    ensure_provider_settings_row, now_unix, parse_json_value, parse_string_list, sha256_hex,
};

#[derive(Debug, Deserialize)]
pub struct ProviderSettingsBody {
    pub enabled: Option<bool>,
    pub auto_new: Option<bool>,
    pub musicbrainz: Option<bool>,
    pub lastfm: Option<bool>,
    pub caa: Option<bool>,
    pub acoustid: Option<bool>,
    pub public_url: Option<String>,
    pub proxy_mode: Option<String>,
    pub priority: Option<Vec<String>>,
    pub version: Option<i64>,
}

#[derive(Debug, Deserialize)]
pub struct ProviderQueryBody {
    pub track_id: Option<String>,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub providers: Option<Vec<String>>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ProviderRefreshBody {
    #[serde(default)]
    pub library_id: Option<String>,
    #[serde(default)]
    pub mode: Option<String>,
    #[serde(default)]
    pub force: Option<bool>,
    #[serde(default)]
    pub track_ids: Option<Vec<String>>,
    #[serde(default)]
    pub options: Option<Value>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ProviderTasksQuery {
    pub status: Option<String>,
    pub limit: Option<usize>,
    pub track_id: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ReviewBody {
    #[serde(default)]
    pub action: Option<String>,
    #[serde(default)]
    pub acknowledge: Option<bool>,
    #[serde(default)]
    pub hide: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ApplySuggestionBody {
    #[serde(default)]
    pub fields: Option<Vec<String>>,
}

#[derive(Debug, Default, Deserialize)]
pub struct LastfmPrefsBody {
    pub scrobble: Option<bool>,
    pub now_playing: Option<bool>,
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct LastfmCallbackQuery {
    pub token: Option<String>,
    pub state: Option<String>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/manage/providers",
            get(read_settings).put(save_settings),
        )
        .route("/api/v1/manage/providers/sources", get(list_sources))
        .route("/api/v1/manage/providers/jobs", get(provider_jobs))
        .route("/api/v1/manage/providers/query", post(query_providers))
        .route("/api/v1/manage/providers/refresh", post(refresh_providers))
        .route(
            "/api/v1/manage/providers/refresh/{batch_id}",
            get(refresh_progress),
        )
        .route("/api/v1/manage/providers/network-test", post(network_test))
        .route("/api/v1/manage/providers/tasks", get(list_tasks))
        .route(
            "/api/v1/manage/providers/tasks/attention/clear",
            post(clear_attention_tasks),
        )
        .route(
            "/api/v1/manage/providers/tasks/clear-queued",
            post(clear_queued_tasks),
        )
        .route(
            "/api/v1/manage/providers/tasks/history/clear",
            post(clear_history_tasks),
        )
        .route(
            "/api/v1/manage/providers/tasks/tracks/{track_id}/review",
            post(review_track_tasks),
        )
        .route(
            "/api/v1/manage/providers/tasks/{job_id}/retry",
            post(retry_task),
        )
        .route(
            "/api/v1/manage/providers/tracks/{track_id}",
            get(track_results),
        )
        .route(
            "/api/v1/manage/providers/suggestions/{identity}/apply",
            post(apply_suggestion),
        )
        .route(
            "/api/v1/manage/providers/suggestions/{identity}/cover",
            post(apply_suggestion_cover),
        )
        .route(
            "/api/v1/manage/providers/suggestions/{identity}/cover-preview",
            get(cover_preview),
        )
        .route(
            "/api/v1/lastfm",
            get(lastfm_status)
                .put(lastfm_preferences)
                .delete(lastfm_disconnect),
        )
        .route("/api/v1/lastfm/authorize", post(lastfm_authorize))
        .route("/api/v1/lastfm/callback", get(lastfm_callback))
}

fn read_settings_value(state: &AppState) -> ApiResult<Value> {
    state.db.write(|conn| {
        ensure_provider_settings_row(conn)?;
        let (enabled, auto_new, mb, lfm, caa, acoustid, public_url, proxy_mode, priority_raw, ver): (
            i64,
            i64,
            i64,
            i64,
            i64,
            i64,
            String,
            String,
            String,
            i64,
        ) = conn.query_row(
            "SELECT enabled, auto_new, musicbrainz, lastfm, caa, acoustid, public_url, proxy_mode, priority, version
             FROM provider_settings WHERE id = 1",
            [],
            |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                    r.get(7)?,
                    r.get(8)?,
                    r.get(9)?,
                ))
            },
        )?;
        let has_acoustid_key = std::env::var("WILDSTRING_ACOUSTID_API_KEY")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .is_some();
        let has_lastfm_key = std::env::var("WILDSTRING_LASTFM_API_KEY")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .is_some();
        Ok(json!({
            "enabled": enabled != 0,
            "auto_new": auto_new != 0,
            "musicbrainz": mb != 0,
            "lastfm": lfm != 0,
            "caa": caa != 0,
            "acoustid": acoustid != 0,
            "public_url": public_url,
            "proxy_mode": proxy_mode,
            "priority": parse_string_list(Some(priority_raw)),
            "version": ver,
            "capabilities": {
                "lastfm_configured": has_lastfm_key,
                "acoustid_configured": has_acoustid_key,
                "fpcalc_available": fpcalc_available(),
            }
        }))
    })
}

/// Check whether `fpcalc` (Chromaprint / AcoustID CLI) is available on PATH.
pub fn fpcalc_available() -> bool {
    std::process::Command::new("fpcalc")
        .arg("-version")
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

/// Compute an AcoustID fingerprint for an audio file using `fpcalc -json` when installed.
pub async fn compute_acoustid_fingerprint(path: &std::path::Path) -> ApiResult<(f64, String)> {
    let out = tokio::process::Command::new("fpcalc")
        .args(["-json"])
        .arg(path)
        .output()
        .await
        .map_err(|_| ApiError::service_unavailable("fpcalc_not_installed"))?;
    if !out.status.success() {
        return Err(ApiError::unprocessable("fpcalc_failed"));
    }
    let v: Value = serde_json::from_slice(&out.stdout)?;
    let duration = v
        .get("duration")
        .and_then(Value::as_f64)
        .ok_or_else(|| ApiError::unprocessable("fpcalc_missing_duration"))?;
    let fp = v
        .get("fingerprint")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError::unprocessable("fpcalc_missing_fingerprint"))?
        .to_string();
    Ok((duration, fp))
}

async fn read_settings(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    Ok(Json(read_settings_value(&state)?))
}

async fn save_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ProviderSettingsBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if let Some(ref mode) = body.proxy_mode {
        if !matches!(mode.as_str(), "environment" | "direct" | "off") {
            return Err(ApiError::unprocessable("invalid_proxy_mode"));
        }
    }
    state.db.write(|conn| {
        ensure_provider_settings_row(conn)?;
        let (cur_en, cur_auto, cur_mb, cur_lfm, cur_caa, cur_ac, cur_url, cur_proxy, cur_prio, cur_ver): (
            i64, i64, i64, i64, i64, i64, String, String, String, i64,
        ) = conn.query_row(
            "SELECT enabled, auto_new, musicbrainz, lastfm, caa, acoustid, public_url, proxy_mode, priority, version
             FROM provider_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?, r.get(9)?)),
        )?;
        if let Some(expected) = body.version {
            if expected != cur_ver {
                return Err(ApiError::conflict("settings_version_conflict"));
            }
        }
        let next_prio = body
            .priority
            .map(|p| serde_json::to_string(&p).unwrap_or_else(|_| "[\"musicbrainz\",\"lastfm\"]".to_string()))
            .unwrap_or(cur_prio);
        conn.execute(
            "UPDATE provider_settings
             SET enabled = ?, auto_new = ?, musicbrainz = ?, lastfm = ?, caa = ?, acoustid = ?,
                 public_url = ?, proxy_mode = ?, priority = ?, version = version + 1
             WHERE id = 1",
            params![
                body.enabled.map(i64::from).unwrap_or(cur_en),
                body.auto_new.map(i64::from).unwrap_or(cur_auto),
                body.musicbrainz.map(i64::from).unwrap_or(cur_mb),
                body.lastfm.map(i64::from).unwrap_or(cur_lfm),
                body.caa.map(i64::from).unwrap_or(cur_caa),
                body.acoustid.map(i64::from).unwrap_or(cur_ac),
                body.public_url.unwrap_or(cur_url),
                body.proxy_mode.unwrap_or(cur_proxy),
                next_prio,
            ],
        )?;
        Ok(())
    })?;
    Ok(Json(read_settings_value(&state)?))
}

async fn list_sources(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let settings = read_settings_value(&state)?;
    let mut sources = vec![
        json!({ "id": "musicbrainz", "name": "MusicBrainz", "enabled": settings["musicbrainz"], "kind": "builtin", "capabilities": ["metadata"] }),
        json!({ "id": "lastfm", "name": "Last.fm", "enabled": settings["lastfm"], "kind": "builtin", "capabilities": ["metadata", "scrobble"] }),
        json!({ "id": "caa", "name": "Cover Art Archive", "enabled": settings["caa"], "kind": "builtin", "capabilities": ["cover"] }),
        json!({ "id": "acoustid", "name": "AcoustID", "enabled": settings["acoustid"], "kind": "builtin", "capabilities": ["fingerprint"] }),
    ];
    let plugin_rows = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT plugin_id, enabled, metadata_enabled, priority
             FROM source_plugin_settings
             WHERE metadata_enabled = 1
             ORDER BY priority ASC, plugin_id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(0)?,
                "enabled": r.get::<_, i64>(1)? != 0,
                "metadata_enabled": r.get::<_, i64>(2)? != 0,
                "priority": r.get::<_, i64>(3)?,
                "kind": "plugin",
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    sources.extend(plugin_rows);
    Ok(Json(json!({ "sources": sources })))
}

async fn provider_jobs(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ProviderTasksQuery>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let limit = query.limit.unwrap_or(50).clamp(1, 200) as i64;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, track_id, metadata_version, status, created_at, updated_at, attempts, error, warnings, refresh_mode
             FROM provider_jobs
             WHERE (?1 IS NULL OR status = ?1)
               AND (?2 IS NULL OR track_id = ?2)
             ORDER BY created_at DESC
             LIMIT ?3",
        )?;
        let rows = stmt.query_map(params![query.status, query.track_id, limit], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "track_id": r.get::<_, String>(1)?,
                "metadata_version": r.get::<_, i64>(2)?,
                "status": r.get::<_, String>(3)?,
                "created_at": r.get::<_, f64>(4)?,
                "updated_at": r.get::<_, f64>(5)?,
                "attempts": r.get::<_, i64>(6)?,
                "error": r.get::<_, Option<String>>(7)?,
                "warnings": parse_json_value(r.get(8)?, json!([])),
                "refresh_mode": r.get::<_, String>(9)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn query_providers(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ProviderQueryBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (title, artist) = if let Some(ref tid) = body.track_id {
        state.db.read(|conn| {
            let row: Option<(String, String)> = conn
                .query_row(
                    "SELECT title, artists FROM tracks WHERE id = ?",
                    params![tid],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            Ok(row.unwrap_or_else(|| {
                (
                    body.title.clone().unwrap_or_default(),
                    body.artist.clone().unwrap_or_default(),
                )
            }))
        })?
    } else {
        (
            body.title.clone().unwrap_or_default(),
            body.artist.clone().unwrap_or_default(),
        )
    };
    if title.trim().is_empty() && artist.trim().is_empty() {
        return Err(ApiError::unprocessable("query_requires_title_or_artist"));
    }
    Ok(Json(json!({
        "query": {
            "track_id": body.track_id,
            "title": title,
            "artist": artist,
            "album": body.album,
            "providers": body.providers.unwrap_or_else(|| vec!["musicbrainz".to_string(), "lastfm".to_string()]),
        },
        "suggestions": [],
        "status": "ok",
    })))
}

async fn refresh_providers(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ProviderRefreshBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let mode = body.mode.unwrap_or_else(|| "missing".to_string());
    if !matches!(mode.as_str(), "missing" | "all") {
        return Err(ApiError::unprocessable("invalid_refresh_mode"));
    }
    let force = body.force.unwrap_or(false);
    let batch_id = uuid::Uuid::new_v4().to_string();

    let (library_id, total) = state.db.write(|conn| {
        let lib_id = match body.library_id.clone() {
            Some(id) => id,
            None => conn
                .query_row("SELECT id FROM libraries ORDER BY id LIMIT 1", [], |r| r.get::<_, String>(0))
                .optional()?
                .ok_or_else(|| ApiError::not_found("library_not_found"))?,
        };
        let mut stmt = conn.prepare(
            "SELECT id, title FROM tracks WHERE library_id = ? AND status = 'available' ORDER BY title ASC",
        )?;
        let all_tracks: Vec<(String, String)> = stmt
            .query_map(params![lib_id], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<_, _>>()?;
        let selected: Vec<(String, String)> = if let Some(ref ids) = body.track_ids {
            all_tracks.into_iter().filter(|(id, _)| ids.contains(id)).collect()
        } else {
            all_tracks
        };
        let total = selected.len() as i64;
        conn.execute(
            "INSERT INTO provider_refresh_batches(id, library_id, created_at, total) VALUES(?, ?, ?, ?)",
            params![batch_id, lib_id, now, total],
        )?;
        for (pos, (track_id, title)) in selected.into_iter().enumerate() {
            let job_id = uuid::Uuid::new_v4().to_string();
            conn.execute(
                "INSERT INTO provider_jobs(id, track_id, metadata_version, status, created_at, updated_at, refresh_mode, force)
                 VALUES(?, ?, 1, 'queued', ?, ?, ?, ?)",
                params![job_id, track_id, now, now, mode, i64::from(force)],
            )?;
            conn.execute(
                "INSERT INTO provider_refresh_members(batch_id, job_id, track_id, title, position)
                 VALUES(?, ?, ?, ?, ?)",
                params![batch_id, job_id, track_id, title, pos as i64],
            )?;
        }
        Ok((lib_id, total))
    })?;

    Ok(Json(json!({
        "batch_id": batch_id,
        "library_id": library_id,
        "total": total,
        "mode": mode,
        "force": force,
    })))
}

async fn refresh_progress(
    State(state): State<AppState>,
    user: AuthUser,
    Path(batch_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    state.db.read(|conn| {
        let batch = conn
            .query_row(
                "SELECT id, library_id, created_at, total FROM provider_refresh_batches WHERE id = ?",
                params![batch_id],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, f64>(2)?, r.get::<_, i64>(3)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("refresh_batch_not_found"))?;
        let mut stmt = conn.prepare(
            "SELECT m.job_id, m.track_id, m.title, j.status, j.error
             FROM provider_refresh_members m
             LEFT JOIN provider_jobs j ON j.id = m.job_id
             WHERE m.batch_id = ?
             ORDER BY m.position ASC",
        )?;
        let members: Vec<Value> = stmt
            .query_map(params![batch_id], |r| {
                Ok(json!({
                    "job_id": r.get::<_, String>(0)?,
                    "track_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "status": r.get::<_, Option<String>>(3)?.unwrap_or_else(|| "unknown".to_string()),
                    "error": r.get::<_, Option<String>>(4)?,
                }))
            })?
            .collect::<Result<_, _>>()?;
        let completed = members
            .iter()
            .filter(|m| matches!(m["status"].as_str(), Some("completed" | "failed" | "skipped")))
            .count();
        Ok(Json(json!({
            "id": batch.0,
            "library_id": batch.1,
            "created_at": batch.2,
            "total": batch.3,
            "completed": completed,
            "members": members,
        })))
    })
}

async fn network_test(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let client = &state.http;
    let checks = [
        ("musicbrainz", "https://musicbrainz.org/ws/2/"),
        ("caa", "https://coverartarchive.org/"),
        ("lrclib", "https://lrclib.net/api/get"),
    ];
    let mut results = Vec::new();
    for (name, url) in checks {
        let start = std::time::Instant::now();
        let res = client
            .head(url)
            .timeout(std::time::Duration::from_secs(5))
            .send()
            .await;
        let elapsed_ms = start.elapsed().as_millis() as i64;
        match res {
            Ok(resp) => results.push(json!({
                "provider": name,
                "url": url,
                "reachable": true,
                "status": resp.status().as_u16(),
                "latency_ms": elapsed_ms,
            })),
            Err(err) => results.push(json!({
                "provider": name,
                "url": url,
                "reachable": false,
                "error": err.to_string(),
                "latency_ms": elapsed_ms,
            })),
        }
    }
    Ok(Json(json!({ "results": results })))
}

async fn list_tasks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ProviderTasksQuery>,
) -> ApiResult<Json<Value>> {
    provider_jobs(State(state), user, Query(query)).await
}

async fn clear_attention_tasks(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let count = state.db.write(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id FROM provider_jobs WHERE status IN ('failed', 'needs_review')",
        )?;
        let ids: Vec<String> = stmt
            .query_map([], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        let mut n = 0i64;
        for id in ids {
            conn.execute(
                "INSERT INTO provider_task_reviews(job_id, acknowledged_at)
                 VALUES(?, ?)
                 ON CONFLICT(job_id) DO UPDATE SET acknowledged_at = excluded.acknowledged_at",
                params![id, now],
            )?;
            n += 1;
        }
        Ok(n)
    })?;
    Ok(Json(json!({ "ok": true, "cleared": count })))
}

async fn clear_queued_tasks(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let count = state.db.write(|conn| {
        Ok(conn.execute("DELETE FROM provider_jobs WHERE status = 'queued'", [])? as i64)
    })?;
    Ok(Json(json!({ "ok": true, "cleared": count })))
}

async fn clear_history_tasks(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let count = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM provider_jobs WHERE status IN ('completed', 'failed', 'cancelled', 'skipped')",
            [],
        )? as i64)
    })?;
    Ok(Json(json!({ "ok": true, "cleared": count })))
}

async fn review_track_tasks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
    body: Option<Json<ReviewBody>>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let hide = body.as_ref().and_then(|b| b.hide).unwrap_or(false);
    let count = state.db.write(|conn| {
        let mut stmt = conn.prepare("SELECT id FROM provider_jobs WHERE track_id = ?")?;
        let ids: Vec<String> = stmt
            .query_map(params![track_id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        let mut n = 0i64;
        for id in ids {
            conn.execute(
                "INSERT INTO provider_task_reviews(job_id, acknowledged_at, hidden_at)
                 VALUES(?, ?, ?)
                 ON CONFLICT(job_id) DO UPDATE SET
                   acknowledged_at = excluded.acknowledged_at,
                   hidden_at = COALESCE(excluded.hidden_at, provider_task_reviews.hidden_at)",
                params![id, now, if hide { Some(now) } else { None }],
            )?;
            n += 1;
        }
        Ok(n)
    })?;
    Ok(Json(json!({ "ok": true, "track_id": track_id, "reviewed": count })))
}

async fn retry_task(
    State(state): State<AppState>,
    user: AuthUser,
    Path(job_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE provider_jobs
             SET status = 'queued', error = NULL, next_attempt = ?, updated_at = ?
             WHERE id = ?",
            params![now, now, job_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("provider_job_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": job_id, "status": "queued" })))
}

async fn track_results(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, job_id, provider, source_url, fields, cover_url, status, match, created_at
             FROM metadata_suggestions
             WHERE track_id = ?
             ORDER BY created_at DESC",
        )?;
        let suggestions: Vec<Value> = stmt
            .query_map(params![track_id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "job_id": r.get::<_, String>(1)?,
                    "provider": r.get::<_, String>(2)?,
                    "source_url": r.get::<_, String>(3)?,
                    "fields": parse_json_value(r.get(4)?, json!({})),
                    "cover_url": r.get::<_, Option<String>>(5)?,
                    "status": r.get::<_, String>(6)?,
                    "match": parse_json_value(r.get(7)?, json!({})),
                    "created_at": r.get::<_, f64>(8)?,
                }))
            })?
            .collect::<Result<_, _>>()?;
        Ok(Json(json!({ "track_id": track_id, "suggestions": suggestions })))
    })
}

async fn apply_suggestion(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    body: Option<Json<ApplySuggestionBody>>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let requested = body.and_then(|b| b.0.fields);
    state.db.write(|conn| {
        let row: Option<(String, String)> = conn
            .query_row(
                "SELECT track_id, fields FROM metadata_suggestions WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (track_id, fields_raw) =
            row.ok_or_else(|| ApiError::not_found("suggestion_not_found"))?;
        let fields = parse_json_value(Some(fields_raw), json!({}));
        let existing_raw: Option<String> = conn
            .query_row(
                "SELECT overrides FROM track_metadata WHERE track_id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?;
        let mut overrides = parse_json_value(existing_raw, json!({}));
        if let (Some(src), Some(dst)) = (fields.as_object(), overrides.as_object_mut()) {
            for (k, v) in src {
                if let Some(ref allow) = requested {
                    if !allow.contains(k) {
                        continue;
                    }
                }
                dst.insert(k.clone(), v.clone());
            }
        }
        let overrides_json = serde_json::to_string(&overrides)?;
        conn.execute(
            "INSERT INTO track_metadata(track_id, observed, overrides, version)
             VALUES(?, '{}', ?, 1)
             ON CONFLICT(track_id) DO UPDATE SET
               overrides = excluded.overrides,
               version = track_metadata.version + 1",
            params![track_id, overrides_json],
        )?;
        conn.execute(
            "UPDATE metadata_suggestions SET status = 'applied' WHERE id = ?",
            params![identity],
        )?;
        Ok(Json(json!({ "ok": true, "id": identity, "track_id": track_id, "status": "applied" })))
    })
}

async fn apply_suggestion_cover(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let cover_url: Option<String> = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT cover_url FROM metadata_suggestions WHERE id = ?",
                params![identity],
                |r| r.get(0),
            )
            .optional()?
            .flatten())
    })?;
    let url = cover_url.ok_or_else(|| ApiError::not_found("suggestion_cover_not_found"))?;
    Ok(Json(json!({ "ok": true, "id": identity, "cover_url": url })))
}

async fn cover_preview(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Response> {
    user.require_editor()?;
    let cover_url: Option<String> = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT cover_url FROM metadata_suggestions WHERE id = ?",
                params![identity],
                |r| r.get(0),
            )
            .optional()?
            .flatten())
    })?;
    let url = cover_url.ok_or_else(|| ApiError::not_found("suggestion_cover_not_found"))?;
    let resp = state
        .http
        .get(&url)
        .timeout(std::time::Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_fetch_failed: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::not_found("cover_not_available"));
    }
    let ct = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("image/jpeg")
        .to_string();
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_read_failed: {e}")))?;
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, ct),
            (header::CACHE_CONTROL, "private, max-age=300".to_string()),
        ],
        bytes,
    )
        .into_response())
}

// ---------------------------------------------------------------------------
// Last.fm Account Bind & Scrobble Preferences
// ---------------------------------------------------------------------------

async fn lastfm_status(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let configured = std::env::var("WILDSTRING_LASTFM_API_KEY")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .is_some();
    let row = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT username, scrobble, now_playing, version, needs_auth
                 FROM lastfm_users WHERE user_id = ?",
                params![user.id],
                |r| {
                    Ok(json!({
                        "connected": true,
                        "configured": configured,
                        "username": r.get::<_, String>(0)?,
                        "scrobble": r.get::<_, i64>(1)? != 0,
                        "now_playing": r.get::<_, i64>(2)? != 0,
                        "version": r.get::<_, i64>(3)?,
                        "needs_auth": r.get::<_, i64>(4)? != 0,
                    }))
                },
            )
            .optional()?)
    })?;
    Ok(Json(row.unwrap_or_else(|| {
        json!({
            "connected": false,
            "configured": configured,
            "username": Value::Null,
            "scrobble": false,
            "now_playing": false,
            "version": 0,
            "needs_auth": false,
        })
    })))
}

async fn lastfm_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LastfmPrefsBody>,
) -> ApiResult<Json<Value>> {
    let now = now_unix();
    state.db.write(|conn| {
        let cur: Option<(i64, i64, i64)> = conn
            .query_row(
                "SELECT scrobble, now_playing, version FROM lastfm_users WHERE user_id = ?",
                params![user.id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (cur_scrobble, cur_np, cur_ver) =
            cur.ok_or_else(|| ApiError::not_found("lastfm_not_connected"))?;
        if let Some(expected) = body.version {
            if expected != cur_ver {
                return Err(ApiError::conflict("settings_version_conflict"));
            }
        }
        let next_scrobble = body.scrobble.map(i64::from).unwrap_or(cur_scrobble);
        let next_np = body.now_playing.map(i64::from).unwrap_or(cur_np);
        conn.execute(
            "UPDATE lastfm_users
             SET scrobble = ?, now_playing = ?, version = version + 1, enabled_since = ?
             WHERE user_id = ?",
            params![next_scrobble, next_np, now, user.id],
        )?;
        Ok(())
    })?;
    lastfm_status(State(state), user).await
}

async fn lastfm_disconnect(State(state): State<AppState>, user: AuthUser) -> ApiResult<Response> {
    state.db.write(|conn| {
        conn.execute("DELETE FROM lastfm_users WHERE user_id = ?", params![user.id])?;
        conn.execute("DELETE FROM lastfm_outbox WHERE user_id = ?", params![user.id])?;
        Ok(())
    })?;
    Ok(StatusCode::NO_CONTENT.into_response())
}

async fn lastfm_authorize(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let api_key = std::env::var("WILDSTRING_LASTFM_API_KEY")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| ApiError::service_unavailable("lastfm_not_configured"))?;
    let state_token = uuid::Uuid::new_v4().to_string();
    let state_hash = sha256_hex(state_token.as_bytes());
    let now = now_unix();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO lastfm_auth(state_hash, user_id, expires_at, created_at)
             VALUES(?, ?, ?, ?)",
            params![state_hash, user.id, now + 600.0, now],
        )?;
        Ok(())
    })?;
    let authorize_url = format!("https://www.last.fm/api/auth/?api_key={api_key}&cb=");
    Ok(Json(json!({
        "authorize_url": authorize_url,
        "state": state_token,
    })))
}

async fn lastfm_callback(
    State(state): State<AppState>,
    Query(query): Query<LastfmCallbackQuery>,
) -> ApiResult<Response> {
    let Some(state_tok) = query.state else {
        return Err(ApiError::bad_request("missing_state"));
    };
    let state_hash = sha256_hex(state_tok.as_bytes());
    let valid: Option<(String, f64)> = state.db.write(|conn| {
        let row = conn
            .query_row(
                "SELECT user_id, expires_at FROM lastfm_auth WHERE state_hash = ?",
                params![state_hash],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        conn.execute("DELETE FROM lastfm_auth WHERE state_hash = ?", params![state_hash])?;
        Ok(row)
    })?;
    match valid {
        Some((_uid, exp)) if exp >= now_unix() && query.token.is_some() => {
            Ok(Redirect::to("/#/settings?lastfm=connected").into_response())
        }
        _ => Ok(Redirect::to("/#/settings?lastfm=error").into_response()),
    }
}

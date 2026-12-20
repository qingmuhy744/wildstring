use std::path::PathBuf;
use std::time::Duration;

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
use crate::provider_client::{
    fetch_lastfm_track_info, lastfm_get_session, lastfm_submit_track, lookup_acoustid,
    search_musicbrainz, ProviderEndpoints, ProviderSuggestionCandidate, TrackLookupInput,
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
    pub duration_ms: Option<i64>,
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

fn lastfm_keys_dir(state: &AppState) -> PathBuf {
    state.config.data_dir.join("providers").join("lastfm")
}

fn save_lastfm_session_key(
    state: &AppState,
    user_id: &str,
    session_key: &str,
) -> ApiResult<String> {
    let cred_ref = format!("{}.key", sha256_hex(user_id.as_bytes()));
    let dir = lastfm_keys_dir(state);
    std::fs::create_dir_all(&dir)?;
    let path = dir.join(&cred_ref);
    std::fs::write(&path, session_key.as_bytes())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    Ok(cred_ref)
}

fn load_lastfm_session_key(state: &AppState, cred_ref: &str) -> Option<String> {
    if cred_ref.contains('/') || cred_ref.contains('\\') || cred_ref.contains("..") {
        return None;
    }
    std::fs::read_to_string(lastfm_keys_dir(state).join(cred_ref))
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn lastfm_env_creds() -> Option<(String, String)> {
    let key = std::env::var("WILDSTRING_LASTFM_API_KEY")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())?;
    let secret = std::env::var("WILDSTRING_LASTFM_API_SECRET")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())?;
    Some((key, secret))
}

fn acoustid_env_key() -> Option<String> {
    std::env::var("WILDSTRING_ACOUSTID_API_KEY")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

pub fn read_settings_value(state: &AppState) -> ApiResult<Value> {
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
        let has_acoustid_key = acoustid_env_key().is_some();
        let has_lastfm_key = std::env::var("WILDSTRING_LASTFM_API_KEY")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .is_some();
        let env_proxy_configured = ["HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"]
            .iter()
            .any(|k| std::env::var(k).ok().is_some_and(|v| !v.trim().is_empty()));
        let custom_proxy_configured = std::env::var("WILDSTRING_OUTBOUND_PROXY_URL")
            .ok()
            .is_some_and(|v| !v.trim().is_empty());
        let fp_avail = fpcalc_available();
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
            "acoustid_configured": has_acoustid_key,
            "lastfm_configured": has_lastfm_key,
            "fingerprint_available": fp_avail,
            "environment_proxy_configured": env_proxy_configured,
            "proxy_configured": custom_proxy_configured,
            "capabilities": {
                "lastfm_configured": has_lastfm_key,
                "acoustid_configured": has_acoustid_key,
                "fpcalc_available": fp_avail,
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
        if !matches!(mode.as_str(), "environment" | "direct" | "custom" | "off") {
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
            .map(|p| {
                serde_json::to_string(&p)
                    .unwrap_or_else(|_| "[\"musicbrainz\",\"lastfm\"]".to_string())
            })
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
    Ok(Json(json!({ "items": sources, "sources": sources })))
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

fn load_track_lookup_input(
    state: &AppState,
    track_id: &str,
) -> ApiResult<Option<TrackLookupInput>> {
    state.db.read(|conn| {
        let row: Option<(String, String, Option<String>, i64, String, String)> = conn
            .query_row(
                "SELECT t.title, t.artists, t.album, t.duration_ms, l.root, t.path
                 FROM tracks t
                 JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?",
                params![track_id],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                    ))
                },
            )
            .optional()?;
        Ok(
            row.map(|(title, artists_raw, album, duration_ms, root, rel)| {
                let artists = parse_string_list(Some(artists_raw));
                let file_path = PathBuf::from(root).join(rel).to_string_lossy().to_string();
                TrackLookupInput {
                    title,
                    artists,
                    album,
                    duration_ms: Some(duration_ms),
                    file_path: Some(file_path),
                }
            }),
        )
    })
}

async fn run_provider_lookups(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    input: &TrackLookupInput,
    selected: &[String],
    include_caa: bool,
) -> (Vec<ProviderSuggestionCandidate>, Vec<String>) {
    let mut suggestions = Vec::new();
    let mut warnings = Vec::new();

    for provider in selected {
        match provider.as_str() {
            "musicbrainz" => match search_musicbrainz(state, endpoints, input, include_caa).await {
                Ok(items) => suggestions.extend(items),
                Err(e) => warnings.push(format!("musicbrainz:{}", e.detail())),
            },
            "acoustid" => {
                if let (Some(api_key), Some(ref path)) = (acoustid_env_key(), &input.file_path) {
                    let p = std::path::Path::new(path);
                    if p.is_file() {
                        match compute_acoustid_fingerprint(p).await {
                            Ok((dur, fp)) => {
                                match lookup_acoustid(state, endpoints, &api_key, dur, &fp, input)
                                    .await
                                {
                                    Ok(items) => suggestions.extend(items),
                                    Err(e) => warnings.push(format!("acoustid:{}", e.detail())),
                                }
                            }
                            Err(e) => warnings.push(format!("acoustid:{}", e.detail())),
                        }
                    }
                }
            }
            "lastfm" => {
                if let Some((api_key, _)) = lastfm_env_creds() {
                    match fetch_lastfm_track_info(state, endpoints, &api_key, input).await {
                        Ok(items) => suggestions.extend(items),
                        Err(e) => warnings.push(format!("lastfm:{}", e.detail())),
                    }
                }
            }
            plugin_id => {
                let query = format!("{} {}", input.title, input.artists.join(" "))
                    .trim()
                    .to_string();
                match crate::plugins::invoke_plugin(state, plugin_id, "search", json!(query)).await
                {
                    Ok(Value::Array(cands)) if !cands.is_empty() => {
                        match crate::plugins::invoke_plugin(
                            state,
                            plugin_id,
                            "metadata",
                            json!({ "candidates": cands, "include_release": true }),
                        )
                        .await
                        {
                            Ok(Value::Array(items)) => {
                                for item in items.into_iter().take(5) {
                                    let fields =
                                        item.get("fields").cloned().unwrap_or_else(|| json!({}));
                                    let title = item
                                        .get("title")
                                        .and_then(Value::as_str)
                                        .unwrap_or(&input.title);
                                    let artists = item
                                        .get("artists")
                                        .and_then(Value::as_array)
                                        .map(|a| {
                                            a.iter()
                                                .filter_map(Value::as_str)
                                                .map(str::to_string)
                                                .collect::<Vec<_>>()
                                        })
                                        .unwrap_or_default();
                                    let dur = item.get("duration_ms").and_then(Value::as_i64);
                                    let source_url = item
                                        .get("source_url")
                                        .and_then(Value::as_str)
                                        .unwrap_or("")
                                        .to_string();
                                    let cover_url = item
                                        .get("cover_url")
                                        .and_then(Value::as_str)
                                        .map(str::to_string);
                                    suggestions.push(ProviderSuggestionCandidate {
                                        provider: plugin_id.to_string(),
                                        source_url,
                                        fields,
                                        cover_url,
                                        match_info: crate::provider_client::score_candidate(
                                            input, title, &artists, dur,
                                        ),
                                    });
                                }
                            }
                            Ok(_) => {}
                            Err(e) => warnings.push(format!("{plugin_id}:{}", e.detail())),
                        }
                    }
                    Ok(_) => {}
                    Err(e) => warnings.push(format!("{plugin_id}:{}", e.detail())),
                }
            }
        }
    }

    (suggestions, warnings)
}

async fn query_providers(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ProviderQueryBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let mut input = if let Some(ref tid) = body.track_id {
        load_track_lookup_input(&state, tid)?.unwrap_or(TrackLookupInput {
            title: body.title.clone().unwrap_or_default(),
            artists: body.artist.clone().map(|a| vec![a]).unwrap_or_default(),
            album: body.album.clone(),
            duration_ms: body.duration_ms,
            file_path: None,
        })
    } else {
        TrackLookupInput {
            title: body.title.clone().unwrap_or_default(),
            artists: body.artist.clone().map(|a| vec![a]).unwrap_or_default(),
            album: body.album.clone(),
            duration_ms: body.duration_ms,
            file_path: None,
        }
    };
    if let Some(t) = body.title.filter(|s| !s.trim().is_empty()) {
        input.title = t;
    }
    if let Some(a) = body.artist.filter(|s| !s.trim().is_empty()) {
        input.artists = vec![a];
    }
    if let Some(al) = body.album.filter(|s| !s.trim().is_empty()) {
        input.album = Some(al);
    }
    if input.title.trim().is_empty() && input.artists.is_empty() {
        return Err(ApiError::unprocessable("query_requires_title_or_artist"));
    }

    let settings = read_settings_value(&state)?;
    let selected = body.providers.unwrap_or_else(|| {
        let mut p = Vec::new();
        if settings["musicbrainz"].as_bool() == Some(true) {
            p.push("musicbrainz".to_string());
        }
        if settings["lastfm"].as_bool() == Some(true) {
            p.push("lastfm".to_string());
        }
        if settings["acoustid"].as_bool() == Some(true) {
            p.push("acoustid".to_string());
        }
        p
    });
    let include_caa = settings["caa"].as_bool() == Some(true);
    let endpoints = ProviderEndpoints::from_env();
    let (cands, warnings) =
        run_provider_lookups(&state, &endpoints, &input, &selected, include_caa).await;

    let suggestions: Vec<Value> = cands
        .into_iter()
        .map(|c| {
            json!({
                "provider": c.provider,
                "source_url": c.source_url,
                "fields": c.fields,
                "cover_url": c.cover_url,
                "match": c.match_info,
            })
        })
        .collect();

    Ok(Json(json!({
        "query": {
            "track_id": body.track_id,
            "title": input.title,
            "artist": input.artists.join(", "),
            "album": input.album,
            "providers": selected,
        },
        "suggestions": suggestions,
        "warnings": warnings,
        "status": "ok",
    })))
}

/// Process at most one queued job from `provider_jobs`. Returns `true` if a job was processed.
pub async fn process_next_provider_job(state: &AppState) -> bool {
    let now = now_unix();
    let claimed: Option<(String, String, i64, i64)> = state
        .db
        .write(|conn| {
            let row: Option<(String, String, i64, i64)> = conn
                .query_row(
                    "SELECT id, track_id, metadata_version, attempts
                     FROM provider_jobs
                     WHERE status = 'queued' AND next_attempt <= ?
                     ORDER BY interactive DESC, created_at ASC
                     LIMIT 1",
                    params![now],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional()?;
            if let Some((ref job_id, _, _, _)) = row {
                conn.execute(
                    "UPDATE provider_jobs SET status = 'running', attempts = attempts + 1, updated_at = ?
                     WHERE id = ?",
                    params![now, job_id],
                )?;
            }
            Ok(row)
        })
        .ok()
        .flatten();

    let Some((job_id, track_id, metadata_version, attempts)) = claimed else {
        return false;
    };

    let Ok(settings) = read_settings_value(state) else {
        return true;
    };
    let input = match load_track_lookup_input(state, &track_id) {
        Ok(Some(i)) => i,
        _ => {
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE provider_jobs SET status = 'skipped', error = 'track_not_found', updated_at = ?
                     WHERE id = ?",
                    params![now_unix(), job_id],
                )?;
                Ok(())
            });
            return true;
        }
    };

    let mut selected = Vec::new();
    if settings["acoustid"].as_bool() == Some(true) {
        selected.push("acoustid".to_string());
    }
    if settings["musicbrainz"].as_bool() == Some(true) {
        selected.push("musicbrainz".to_string());
    }
    if settings["lastfm"].as_bool() == Some(true) {
        selected.push("lastfm".to_string());
    }
    for (pid, _) in crate::plugins::list_enabled_metadata_plugins(state) {
        selected.push(pid);
    }

    let include_caa = settings["caa"].as_bool() == Some(true);
    let endpoints = ProviderEndpoints::from_env();
    let (cands, warnings) =
        run_provider_lookups(state, &endpoints, &input, &selected, include_caa).await;

    let done_at = now_unix();
    let warnings_json = serde_json::to_string(&warnings).unwrap_or_else(|_| "[]".to_string());
    let final_status = if cands.is_empty() && !warnings.is_empty() {
        if attempts + 1 < 3 {
            "queued"
        } else {
            "failed"
        }
    } else {
        "completed"
    };
    let err_msg = if final_status == "failed" {
        warnings.first().cloned()
    } else {
        None
    };
    let next_attempt = if final_status == "queued" {
        done_at + 30.0
    } else {
        0.0
    };

    let _ = state.db.write(|conn| {
        for cand in cands {
            let sid = uuid::Uuid::new_v4().to_string();
            conn.execute(
                "INSERT INTO metadata_suggestions(id, job_id, track_id, metadata_version, provider, source_url, fields, cover_url, status, created_at, match)
                 VALUES(?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)",
                params![
                    sid,
                    job_id,
                    track_id,
                    metadata_version,
                    cand.provider,
                    cand.source_url,
                    serde_json::to_string(&cand.fields).unwrap_or_else(|_| "{}".to_string()),
                    cand.cover_url,
                    done_at,
                    serde_json::to_string(&cand.match_info).unwrap_or_else(|_| "{}".to_string()),
                ],
            )?;
        }
        conn.execute(
            "UPDATE provider_jobs
             SET status = ?, error = ?, warnings = ?, next_attempt = ?, updated_at = ?
             WHERE id = ?",
            params![final_status, err_msg, warnings_json, next_attempt, done_at, job_id],
        )?;
        Ok(())
    });

    true
}

/// Process at most one queued item from `lastfm_outbox`. Returns `true` if one was processed.
pub async fn process_next_lastfm_outbox(state: &AppState) -> bool {
    let Some((api_key, api_secret)) = lastfm_env_creds() else {
        return false;
    };
    let now = now_unix();
    let row: Option<(String, String, String, String, String, i64)> = state
        .db
        .write(|conn| {
            let r = conn
                .query_row(
                    "SELECT id, user_id, credential_ref, kind, payload, attempts
                     FROM lastfm_outbox
                     WHERE status = 'queued' AND next_attempt <= ?
                     ORDER BY created_at ASC
                     LIMIT 1",
                    params![now],
                    |r| {
                        Ok((
                            r.get(0)?,
                            r.get(1)?,
                            r.get(2)?,
                            r.get(3)?,
                            r.get(4)?,
                            r.get(5)?,
                        ))
                    },
                )
                .optional()?;
            if let Some((ref id, _, _, _, _, _)) = r {
                conn.execute(
                    "UPDATE lastfm_outbox SET status = 'sending', attempts = attempts + 1, updated_at = ?
                     WHERE id = ?",
                    params![now, id],
                )?;
            }
            Ok(r)
        })
        .ok()
        .flatten();

    let Some((id, user_id, cred_ref, kind, payload_raw, attempts)) = row else {
        return false;
    };
    let Some(sk) = load_lastfm_session_key(state, &cred_ref) else {
        let _ = state.db.write(|conn| {
            conn.execute(
                "UPDATE lastfm_outbox SET status = 'failed', error = 'lastfm_reauthorize', updated_at = ? WHERE id = ?",
                params![now_unix(), id],
            )?;
            conn.execute(
                "UPDATE lastfm_users SET needs_auth = 1 WHERE user_id = ?",
                params![user_id],
            )?;
            Ok(())
        });
        return true;
    };

    let payload = parse_json_value(Some(payload_raw), json!({}));
    let endpoints = ProviderEndpoints::from_env();
    match lastfm_submit_track(
        state,
        &endpoints,
        &api_key,
        &api_secret,
        &sk,
        &kind,
        &payload,
    )
    .await
    {
        Ok(()) => {
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE lastfm_outbox SET status = 'sent', error = NULL, updated_at = ? WHERE id = ?",
                    params![now_unix(), id],
                )?;
                Ok(())
            });
        }
        Err(err) => {
            let code = err.detail().to_string();
            let done_at = now_unix();
            let _ = state.db.write(|conn| {
                if code == "lastfm_reauthorize" {
                    conn.execute(
                        "UPDATE lastfm_outbox SET status = 'failed', error = ?, updated_at = ? WHERE id = ?",
                        params![code, done_at, id],
                    )?;
                    conn.execute(
                        "UPDATE lastfm_users SET needs_auth = 1 WHERE user_id = ?",
                        params![user_id],
                    )?;
                } else if attempts + 1 < 5 {
                    let backoff = (15.0_f64 * (attempts + 1) as f64).min(600.0);
                    conn.execute(
                        "UPDATE lastfm_outbox SET status = 'queued', error = ?, next_attempt = ?, updated_at = ? WHERE id = ?",
                        params![code, done_at + backoff, done_at, id],
                    )?;
                } else {
                    conn.execute(
                        "UPDATE lastfm_outbox SET status = 'failed', error = ?, updated_at = ? WHERE id = ?",
                        params![code, done_at, id],
                    )?;
                }
                Ok(())
            });
        }
    }
    true
}

/// Queue a Last.fm `now_playing` or `scrobble` event for a user if connected and opted in.
pub fn enqueue_lastfm_event(
    state: &AppState,
    user_id: &str,
    session_id: &str,
    kind: &str,
    payload: &Value,
) {
    let now = now_unix();
    let _ = state.db.write(|conn| {
        let user_row: Option<(String, i64, i64, i64)> = conn
            .query_row(
                "SELECT credential_ref, scrobble, now_playing, needs_auth
                 FROM lastfm_users WHERE user_id = ?",
                params![user_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let Some((cred_ref, scrobble, now_playing, needs_auth)) = user_row else {
            return Ok(());
        };
        if needs_auth != 0 {
            return Ok(());
        }
        let allowed = match kind {
            "now_playing" => now_playing != 0,
            "scrobble" => scrobble != 0,
            _ => false,
        };
        if !allowed {
            return Ok(());
        }
        let id = uuid::Uuid::new_v4().to_string();
        let raw = serde_json::to_string(payload).unwrap_or_else(|_| "{}".to_string());
        conn.execute(
            "INSERT OR IGNORE INTO lastfm_outbox(id, user_id, credential_ref, session_id, kind, payload, status, attempts, next_attempt, created_at, updated_at)
             VALUES(?, ?, ?, ?, ?, ?, 'queued', 0, ?, ?, ?)",
            params![id, user_id, cred_ref, session_id, kind, raw, now, now, now],
        )?;
        Ok(())
    });
}

pub fn spawn_provider_worker(state: AppState) {
    let mut rx = state.shutdown.subscribe();
    tokio::spawn(async move {
        loop {
            if *rx.borrow() {
                break;
            }
            let enabled = read_settings_value(&state)
                .ok()
                .and_then(|v| v["enabled"].as_bool())
                .unwrap_or(false);
            let did_work = if enabled {
                process_next_provider_job(&state).await
            } else {
                false
            };
            let did_lfm = process_next_lastfm_outbox(&state).await;
            if did_work || did_lfm {
                continue;
            }
            tokio::select! {
                _ = rx.changed() => {
                    if *rx.borrow() { break; }
                }
                _ = tokio::time::sleep(Duration::from_millis(500)) => {}
            }
        }
    });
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
                .query_row("SELECT id FROM libraries ORDER BY id LIMIT 1", [], |r| {
                    r.get::<_, String>(0)
                })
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
            all_tracks
                .into_iter()
                .filter(|(id, _)| ids.contains(id))
                .collect()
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
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, f64>(2)?,
                        r.get::<_, i64>(3)?,
                    ))
                },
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
    let endpoints = ProviderEndpoints::from_env();
    let checks = [
        ("musicbrainz", format!("{}/", endpoints.musicbrainz)),
        ("caa", format!("{}/", endpoints.caa)),
        ("lrclib", format!("{}/get", endpoints.lrclib)),
    ];
    let mut results = Vec::new();
    for (name, url) in checks {
        let start = std::time::Instant::now();
        let res = state
            .http
            .head(&url)
            .timeout(Duration::from_secs(5))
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
        let mut stmt = conn
            .prepare("SELECT id FROM provider_jobs WHERE status IN ('failed', 'needs_review')")?;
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
    Ok(Json(
        json!({ "ok": true, "track_id": track_id, "reviewed": count }),
    ))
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
    Ok(Json(
        json!({ "ok": true, "id": job_id, "status": "queued" }),
    ))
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
        Ok(Json(
            json!({ "track_id": track_id, "suggestions": suggestions }),
        ))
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
    let result = state.db.write(|conn| {
        let row: Option<(String, String, String)> = conn
            .query_row(
                "SELECT track_id, provider, fields FROM metadata_suggestions WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (track_id, provider, fields_raw) =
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
        let mut applied_fields = Vec::new();
        if let (Some(src), Some(dst)) = (fields.as_object(), overrides.as_object_mut()) {
            for (k, v) in src {
                if let Some(ref allow) = requested {
                    if !allow.contains(k) {
                        continue;
                    }
                }
                dst.insert(k.clone(), v.clone());
                applied_fields.push(k.clone());
                conn.execute(
                    "INSERT INTO metadata_origins(track_id, field, source)
                     VALUES(?, ?, ?)
                     ON CONFLICT(track_id, field) DO UPDATE SET source = excluded.source",
                    params![track_id, k, provider],
                )?;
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
        // Reflect core applied fields directly onto tracks table.
        if let Some(title) = fields.get("title").and_then(Value::as_str) {
            if requested
                .as_ref()
                .is_none_or(|a| a.iter().any(|f| f == "title"))
            {
                conn.execute(
                    "UPDATE tracks SET title = ?, title_source = 'override' WHERE id = ?",
                    params![title, track_id],
                )?;
            }
        }
        if let Some(artists) = fields.get("artists").and_then(Value::as_array) {
            if requested
                .as_ref()
                .is_none_or(|a| a.iter().any(|f| f == "artists"))
            {
                let raw = serde_json::to_string(artists).unwrap_or_else(|_| "[]".to_string());
                conn.execute(
                    "UPDATE tracks SET artists = ? WHERE id = ?",
                    params![raw, track_id],
                )?;
            }
        }
        if let Some(album) = fields.get("album").and_then(Value::as_str) {
            if requested
                .as_ref()
                .is_none_or(|a| a.iter().any(|f| f == "album"))
            {
                conn.execute(
                    "UPDATE tracks SET album = ? WHERE id = ?",
                    params![album, track_id],
                )?;
            }
        }
        conn.execute(
            "UPDATE metadata_suggestions SET status = 'applied' WHERE id = ?",
            params![identity],
        )?;
        Ok(json!({
            "ok": true,
            "id": identity,
            "track_id": track_id,
            "applied_fields": applied_fields,
            "status": "applied",
        }))
    })?;
    state.invalidate_browse_cache();
    Ok(Json(result))
}

async fn apply_suggestion_cover(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let row: Option<(String, Option<String>)> = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT track_id, cover_url FROM metadata_suggestions WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?)
    })?;
    let (track_id, cover_url) = row.ok_or_else(|| ApiError::not_found("suggestion_not_found"))?;
    let url = cover_url.ok_or_else(|| ApiError::not_found("suggestion_cover_not_found"))?;

    let resp = state
        .http
        .get(&url)
        .timeout(Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_fetch_failed: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::not_found("cover_not_available"));
    }
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_read_failed: {e}")))?;
    if bytes.is_empty() || bytes.len() > 8 * 1024 * 1024 {
        return Err(ApiError::unprocessable("invalid_cover_size"));
    }

    let cover_dir = state.config.data_dir.join("overrides").join("covers");
    std::fs::create_dir_all(&cover_dir)?;
    let cover_path = cover_dir.join(format!("{track_id}.jpg"));
    let resized = ws_media::encode_resized_cover(&bytes, 1000)
        .map(|c| c.bytes)
        .unwrap_or_else(|_| bytes.to_vec());
    std::fs::write(&cover_path, &resized)?;

    state.db.write(|conn| {
        conn.execute(
            "UPDATE tracks SET has_cover = 1 WHERE id = ?",
            params![track_id],
        )?;
        conn.execute(
            "UPDATE metadata_suggestions SET status = 'applied' WHERE id = ?",
            params![identity],
        )?;
        Ok(())
    })?;
    state.cover_cache.invalidate_all();

    Ok(Json(json!({
        "ok": true,
        "id": identity,
        "track_id": track_id,
        "cover_url": url,
        "size_bytes": resized.len(),
    })))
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
        .timeout(Duration::from_secs(10))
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
    let configured = lastfm_env_creds().is_some();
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
    let cred_ref: Option<String> = state.db.write(|conn| {
        let cref: Option<String> = conn
            .query_row(
                "SELECT credential_ref FROM lastfm_users WHERE user_id = ?",
                params![user.id],
                |r| r.get(0),
            )
            .optional()?;
        conn.execute(
            "DELETE FROM lastfm_users WHERE user_id = ?",
            params![user.id],
        )?;
        conn.execute(
            "DELETE FROM lastfm_outbox WHERE user_id = ?",
            params![user.id],
        )?;
        Ok(cref)
    })?;
    if let Some(cref) = cred_ref {
        if !cref.contains('/') && !cref.contains("..") {
            let _ = std::fs::remove_file(lastfm_keys_dir(&state).join(cref));
        }
    }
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
    let endpoints = ProviderEndpoints::from_env();
    let authorize_url = format!("{}/?api_key={api_key}&cb=", endpoints.lastfm_auth);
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
        conn.execute(
            "DELETE FROM lastfm_auth WHERE state_hash = ?",
            params![state_hash],
        )?;
        Ok(row)
    })?;
    let (Some((user_id, exp)), Some(token)) = (valid, query.token) else {
        return Ok(Redirect::to("/#/settings?lastfm=error").into_response());
    };
    if exp < now_unix() || token.trim().is_empty() {
        return Ok(Redirect::to("/#/settings?lastfm=error").into_response());
    }
    let Some((api_key, api_secret)) = lastfm_env_creds() else {
        return Ok(Redirect::to("/#/settings?lastfm=error").into_response());
    };
    let endpoints = ProviderEndpoints::from_env();
    match lastfm_get_session(&state, &endpoints, &api_key, &api_secret, &token).await {
        Ok((username, session_key)) => {
            let cred_ref = save_lastfm_session_key(&state, &user_id, &session_key)?;
            let now = now_unix();
            state.db.write(|conn| {
                conn.execute(
                    "INSERT INTO lastfm_users(user_id, username, credential_ref, scrobble, now_playing, version, needs_auth, enabled_since)
                     VALUES(?, ?, ?, 1, 1, 1, 0, ?)
                     ON CONFLICT(user_id) DO UPDATE SET
                       username = excluded.username,
                       credential_ref = excluded.credential_ref,
                       needs_auth = 0,
                       version = lastfm_users.version + 1,
                       enabled_since = excluded.enabled_since",
                    params![user_id, username, cred_ref, now],
                )?;
                Ok(())
            })?;
            Ok(Redirect::to("/#/settings?lastfm=connected").into_response())
        }
        Err(_) => Ok(Redirect::to("/#/settings?lastfm=error").into_response()),
    }
}

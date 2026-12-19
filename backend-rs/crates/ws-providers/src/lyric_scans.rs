use axum::{
    extract::{Path, Query, State},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{ensure_lyric_scan_settings_row, now_unix, parse_json_value};

#[derive(Debug, Deserialize)]
pub struct LyricScanSettingsBody {
    pub default_profile: Option<String>,
    pub low_seconds: Option<i64>,
    pub medium_seconds: Option<i64>,
    pub high_seconds: Option<i64>,
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct LyricScanCreateBody {
    #[serde(default)]
    pub library_id: Option<String>,
    #[serde(default)]
    pub scope: Option<String>,
    #[serde(default)]
    pub profile: Option<String>,
    #[serde(default)]
    pub track_ids: Option<Vec<String>>,
    #[serde(default)]
    pub overwrite: Option<bool>,
    #[serde(default)]
    pub providers: Option<Vec<String>>,
}

#[derive(Debug, Deserialize)]
pub struct LyricScanControlBody {
    pub action: String,
}

#[derive(Debug, Default, Deserialize)]
pub struct LyricScanApplyBody {
    #[serde(default)]
    pub item_ids: Option<Vec<String>>,
}

#[derive(Debug, Deserialize)]
pub struct LyricLockBody {
    pub locked: bool,
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ListQuery {
    pub library_id: Option<String>,
    pub limit: Option<usize>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/manage/lyric-scan-settings",
            get(read_settings).put(save_settings),
        )
        .route("/api/v1/manage/lyric-scans", get(list_batches).post(create_batch))
        .route("/api/v1/manage/lyric-scans/preview", post(preview_batch))
        .route("/api/v1/manage/lyric-scans/sources", get(list_sources))
        .route("/api/v1/manage/lyric-scans/{identity}", get(read_batch))
        .route("/api/v1/manage/lyric-scans/{identity}/apply", post(apply_batch))
        .route("/api/v1/manage/lyric-scans/{identity}/control", post(control_batch))
        .route(
            "/api/v1/manage/lyric-scan-items/{identity}/restore",
            post(restore_item),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyric-lock",
            get(read_lock).put(save_lock),
        )
}

fn read_settings_value(state: &AppState) -> ApiResult<Value> {
    state.db.write(|conn| {
        ensure_lyric_scan_settings_row(conn)?;
        let (profile, low, medium, high, version): (String, i64, i64, i64, i64) = conn.query_row(
            "SELECT default_profile, low_seconds, medium_seconds, high_seconds, version
             FROM lyric_scan_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )?;
        Ok(json!({
            "default_profile": profile,
            "low_seconds": low,
            "medium_seconds": medium,
            "high_seconds": high,
            "version": version,
        }))
    })
}

async fn read_settings(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    Ok(Json(read_settings_value(&state)?))
}

async fn save_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanSettingsBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if let Some(ref p) = body.default_profile {
        if !matches!(p.as_str(), "low" | "medium" | "high") {
            return Err(ApiError::unprocessable("invalid_profile"));
        }
    }
    state.db.write(|conn| {
        ensure_lyric_scan_settings_row(conn)?;
        let (cur_profile, cur_low, cur_med, cur_high, cur_ver): (String, i64, i64, i64, i64) = conn
            .query_row(
                "SELECT default_profile, low_seconds, medium_seconds, high_seconds, version
                 FROM lyric_scan_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
        if let Some(expected) = body.version {
            if expected != cur_ver {
                return Err(ApiError::conflict("settings_version_conflict"));
            }
        }
        let next_profile = body.default_profile.unwrap_or(cur_profile);
        let next_low = body.low_seconds.unwrap_or(cur_low).clamp(1, 300);
        let next_med = body.medium_seconds.unwrap_or(cur_med).clamp(1, 300);
        let next_high = body.high_seconds.unwrap_or(cur_high).clamp(1, 300);
        conn.execute(
            "UPDATE lyric_scan_settings
             SET default_profile = ?, low_seconds = ?, medium_seconds = ?, high_seconds = ?, version = version + 1
             WHERE id = 1",
            params![next_profile, next_low, next_med, next_high],
        )?;
        Ok(())
    })?;
    Ok(Json(read_settings_value(&state)?))
}

async fn list_sources(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let mut sources = vec![
        json!({ "id": "lrclib", "name": "LRCLIB", "enabled": true, "kind": "builtin", "supports_synced": true }),
    ];
    let plugin_rows = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT plugin_id, enabled, lyrics_enabled, priority
             FROM source_plugin_settings
             WHERE lyrics_enabled = 1
             ORDER BY priority ASC, plugin_id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(0)?,
                "enabled": r.get::<_, i64>(1)? != 0,
                "lyrics_enabled": r.get::<_, i64>(2)? != 0,
                "priority": r.get::<_, i64>(3)?,
                "kind": "plugin",
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    sources.extend(plugin_rows);
    Ok(Json(json!({ "sources": sources })))
}

async fn list_batches(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let limit = query.limit.unwrap_or(50).clamp(1, 200) as i64;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, library_id, options, status, total, created_at, updated_at
             FROM lyric_scan_batches
             WHERE (?1 IS NULL OR library_id = ?1)
             ORDER BY created_at DESC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![query.library_id, limit], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": r.get::<_, String>(1)?,
                "options": parse_json_value(r.get(2)?, json!({})),
                "status": r.get::<_, String>(3)?,
                "total": r.get::<_, i64>(4)?,
                "created_at": r.get::<_, f64>(5)?,
                "updated_at": r.get::<_, f64>(6)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(json!({ "items": items })))
}

fn select_target_tracks(
    state: &AppState,
    body: &LyricScanCreateBody,
) -> ApiResult<(String, Vec<(String, String)>)> {
    state.db.read(|conn| {
        let library_id = match body.library_id.clone() {
            Some(id) => id,
            None => conn
                .query_row("SELECT id FROM libraries ORDER BY id LIMIT 1", [], |r| {
                    r.get::<_, String>(0)
                })
                .optional()?
                .ok_or_else(|| ApiError::not_found("library_not_found"))?,
        };
        let overwrite = body.overwrite.unwrap_or(false);
        let mut stmt = conn.prepare(
            "SELECT t.id, t.title
             FROM tracks t
             LEFT JOIN lyric_locks ll ON ll.track_id = t.id
             LEFT JOIN track_lyrics tl ON tl.track_id = t.id
             WHERE t.library_id = ?1
               AND t.status = 'available'
               AND COALESCE(ll.locked, 0) = 0
               AND (?2 = 1 OR tl.text IS NULL OR TRIM(tl.text) = '')
             ORDER BY t.title ASC",
        )?;
        let all_rows: Vec<(String, String)> = stmt
            .query_map(params![library_id, i64::from(overwrite)], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?
            .collect::<Result<_, _>>()?;
        let filtered = if let Some(ref ids) = body.track_ids {
            all_rows
                .into_iter()
                .filter(|(id, _)| ids.contains(id))
                .collect()
        } else {
            all_rows
        };
        Ok((library_id, filtered))
    })
}

async fn preview_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanCreateBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (library_id, tracks) = select_target_tracks(&state, &body)?;
    Ok(Json(json!({
        "library_id": library_id,
        "total": tracks.len(),
        "sample": tracks.iter().take(20).map(|(id, title)| json!({ "track_id": id, "title": title })).collect::<Vec<_>>(),
    })))
}

async fn create_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanCreateBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (library_id, tracks) = select_target_tracks(&state, &body)?;
    let batch_id = uuid::Uuid::new_v4().to_string();
    let now = now_unix();
    let options = json!({
        "scope": body.scope.unwrap_or_else(|| "missing".to_string()),
        "profile": body.profile.unwrap_or_else(|| "low".to_string()),
        "overwrite": body.overwrite.unwrap_or(false),
        "providers": body.providers.unwrap_or_default(),
    });
    let total = tracks.len() as i64;
    let status = if total == 0 { "completed" } else { "queued" };

    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO lyric_scan_batches(id, library_id, options, status, total, created_at, updated_at)
             VALUES(?, ?, ?, ?, ?, ?, ?)",
            params![
                batch_id,
                library_id,
                serde_json::to_string(&options).unwrap_or_else(|_| "{}".to_string()),
                status,
                total,
                now,
                now
            ],
        )?;
        for (track_id, title) in &tracks {
            let item_id = uuid::Uuid::new_v4().to_string();
            conn.execute(
                "INSERT INTO lyric_scan_items(id, batch_id, track_id, title, status, updated_at)
                 VALUES(?, ?, ?, ?, 'queued', ?)",
                params![item_id, batch_id, track_id, title, now],
            )?;
        }
        Ok(())
    })?;

    Ok(Json(json!({
        "id": batch_id,
        "library_id": library_id,
        "options": options,
        "status": status,
        "total": total,
        "created_at": now,
        "updated_at": now,
    })))
}

async fn read_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    state.db.read(|conn| {
        let batch = conn
            .query_row(
                "SELECT id, library_id, options, status, total, created_at, updated_at
                 FROM lyric_scan_batches WHERE id = ?",
                params![identity],
                |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, String>(1)?,
                        "options": parse_json_value(r.get(2)?, json!({})),
                        "status": r.get::<_, String>(3)?,
                        "total": r.get::<_, i64>(4)?,
                        "created_at": r.get::<_, f64>(5)?,
                        "updated_at": r.get::<_, f64>(6)?,
                    }))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("lyric_scan_not_found"))?;
        let mut stmt = conn.prepare(
            "SELECT id, track_id, title, status, candidate_id, quality, error, applied_version, updated_at
             FROM lyric_scan_items
             WHERE batch_id = ?
             ORDER BY title ASC",
        )?;
        let items: Vec<Value> = stmt
            .query_map(params![identity], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "track_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "status": r.get::<_, String>(3)?,
                    "candidate_id": r.get::<_, Option<String>>(4)?,
                    "quality": r.get::<_, Option<String>>(5)?,
                    "error": r.get::<_, Option<String>>(6)?,
                    "applied_version": r.get::<_, Option<i64>>(7)?,
                    "updated_at": r.get::<_, f64>(8)?,
                }))
            })?
            .collect::<Result<_, _>>()?;
        let mut out = batch;
        out["items"] = Value::Array(items);
        Ok(Json(out))
    })
}

async fn apply_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    body: Option<Json<LyricScanApplyBody>>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let filter_ids = body.and_then(|b| b.0.item_ids);
    let applied = state.db.write(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, track_id, candidate_id
             FROM lyric_scan_items
             WHERE batch_id = ? AND candidate_id IS NOT NULL AND status IN ('matched','ready')",
        )?;
        let rows: Vec<(String, String, String)> = stmt
            .query_map(params![identity], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .collect::<Result<_, _>>()?;
        let mut count = 0i64;
        for (item_id, track_id, cand_id) in rows {
            if let Some(ref ids) = filter_ids {
                if !ids.contains(&item_id) {
                    continue;
                }
            }
            let cand_text: Option<String> = conn
                .query_row(
                    "SELECT normalized FROM lyric_candidates WHERE id = ?",
                    params![cand_id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(text) = cand_text {
                let prev: Option<String> = conn
                    .query_row(
                        "SELECT text FROM track_lyrics WHERE track_id = ?",
                        params![track_id],
                        |r| r.get(0),
                    )
                    .optional()?
                    .flatten();
                conn.execute(
                    "INSERT INTO track_lyrics(track_id, text, version, selected_candidate)
                     VALUES(?, ?, 1, ?)
                     ON CONFLICT(track_id) DO UPDATE SET
                       text = excluded.text,
                       selected_candidate = excluded.selected_candidate,
                       version = track_lyrics.version + 1",
                    params![track_id, text, cand_id],
                )?;
                let ver: i64 = conn.query_row(
                    "SELECT version FROM track_lyrics WHERE track_id = ?",
                    params![track_id],
                    |r| r.get(0),
                )?;
                conn.execute(
                    "UPDATE lyric_scan_items SET status = 'applied', previous = ?, applied_version = ?, updated_at = ? WHERE id = ?",
                    params![prev, ver, now, item_id],
                )?;
                count += 1;
            }
        }
        Ok(count)
    })?;
    Ok(Json(json!({ "ok": true, "applied": applied })))
}

async fn control_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<LyricScanControlBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let next_status = match body.action.as_str() {
        "pause" => "paused",
        "resume" => "queued",
        "cancel" => "cancelled",
        _ => return Err(ApiError::unprocessable("invalid_action")),
    };
    let now = now_unix();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE lyric_scan_batches SET status = ?, updated_at = ? WHERE id = ?",
            params![next_status, now, identity],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("lyric_scan_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "id": identity, "status": next_status })))
}

async fn restore_item(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    state.db.write(|conn| {
        let row: Option<(String, Option<String>)> = conn
            .query_row(
                "SELECT track_id, previous FROM lyric_scan_items WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (track_id, previous) = row.ok_or_else(|| ApiError::not_found("lyric_scan_item_not_found"))?;
        conn.execute(
            "INSERT INTO track_lyrics(track_id, text, version)
             VALUES(?, ?, 1)
             ON CONFLICT(track_id) DO UPDATE SET
               text = excluded.text,
               version = track_lyrics.version + 1",
            params![track_id, previous],
        )?;
        conn.execute(
            "UPDATE lyric_scan_items SET status = 'restored', updated_at = ? WHERE id = ?",
            params![now, identity],
        )?;
        Ok(Json(json!({ "id": identity, "track_id": track_id, "status": "restored" })))
    })
}

async fn read_lock(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.read(|conn| {
        let row: Option<(i64, i64)> = conn
            .query_row(
                "SELECT locked, version FROM lyric_locks WHERE track_id = ?",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (locked, version) = row.unwrap_or((0, 1));
        Ok(Json(json!({
            "track_id": track_id,
            "locked": locked != 0,
            "version": version,
        })))
    })
}

async fn save_lock(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
    Json(body): Json<LyricLockBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row("SELECT id FROM tracks WHERE id = ?", params![track_id], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        let current: Option<i64> = conn
            .query_row(
                "SELECT version FROM lyric_locks WHERE track_id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?;
        if let (Some(expected), Some(cur)) = (body.version, current) {
            if expected != cur {
                return Err(ApiError::conflict("lyric_lock_version_conflict"));
            }
        }
        conn.execute(
            "INSERT INTO lyric_locks(track_id, locked, version)
             VALUES(?, ?, 1)
             ON CONFLICT(track_id) DO UPDATE SET
               locked = excluded.locked,
               version = lyric_locks.version + 1",
            params![track_id, i64::from(body.locked)],
        )?;
        let (locked, version): (i64, i64) = conn.query_row(
            "SELECT locked, version FROM lyric_locks WHERE track_id = ?",
            params![track_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        Ok(Json(json!({
            "track_id": track_id,
            "locked": locked != 0,
            "version": version,
        })))
    })
}

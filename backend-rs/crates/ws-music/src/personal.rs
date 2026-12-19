use std::path::Path;

use axum::{
    extract::{Path as AxumPath, Query, State},
    routing::{delete, get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};
use ws_media::ffmpeg::measure_loudness_lufs;

use crate::helpers::{
    ensure_music_tables, now_iso, now_ts, resolve_library_id, row_to_track_json,
};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/tracks/{track_id}/favorite", put(set_favorite))
        .route("/api/v1/favorites/ids", get(favorite_ids))
        .route("/api/v1/listening", post(record_listening))
        .route("/api/v1/listening/summary", get(listening_summary))
        .route(
            "/api/v1/playback/state",
            get(get_playback_state).put(put_playback_state),
        )
        .route(
            "/api/v1/playback/gain-settings",
            get(get_gain_settings).put(put_gain_settings),
        )
        .route(
            "/api/v1/tracks/{track_id}/playback-gain",
            get(get_track_playback_gain).put(put_track_playback_gain),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/analyze-loudness",
            post(analyze_loudness),
        )
        .route(
            "/api/v1/manage/transcoding",
            get(get_transcoding).put(put_transcoding),
        )
        .route(
            "/api/v1/manage/transcoding/cache",
            delete(clear_transcoding_cache),
        )
        .route(
            "/api/v1/playlists",
            get(list_playlists).post(create_playlist),
        )
        .route(
            "/api/v1/playlists/{playlist_id}",
            get(get_playlist).put(update_playlist).delete(delete_playlist),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/move",
            post(move_playlist_track),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/order",
            put(reorder_playlist),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/tracks",
            get(get_playlist_tracks).post(add_playlist_tracks),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/tracks/{track_id}",
            delete(remove_playlist_track),
        )
        .route("/api/v1/recommendations/daily", get(daily_recommendations))
        .route(
            "/api/v1/recommendations/daily/cached",
            get(daily_recommendations_cached),
        )
        .route(
            "/api/v1/recommendations/daily/refresh",
            post(daily_recommendations_refresh),
        )
        .route(
            "/api/v1/recommendations/external",
            get(external_recommendations),
        )
        .route(
            "/api/v1/recommendations/external/feedback",
            post(external_feedback),
        )
        .route(
            "/api/v1/recommendations/external/refresh",
            post(external_refresh),
        )
        .route("/api/v1/recommendations/feedback", post(rec_feedback))
        .route(
            "/api/v1/recommendations/preferences",
            get(get_rec_prefs).put(put_rec_prefs),
        )
        .route("/api/v1/recommendations/rankings", get(rec_rankings))
}

#[derive(Debug, Deserialize)]
struct FavoriteBody {
    loved: bool,
}

async fn set_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Json(body): Json<FavoriteBody>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let loved_int = if body.loved { 1i64 } else { 0i64 };
    let loved_at = if body.loved { Some(now_iso()) } else { None };
    state.db.write_scoped(&scope, |conn| {
        let exists: Option<String> = conn
            .prepare_cached(
                "SELECT id FROM tracks WHERE id = ?1 AND library_visible(library_id)",
            )?
            .query_row(params![track_id], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        conn.execute(
            "INSERT INTO user_track_state(user_id, track_id, loved, loved_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(user_id, track_id) DO UPDATE SET
                loved = excluded.loved,
                loved_at = excluded.loved_at",
            params![user.id, track_id, loved_int, loved_at],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "track_id": track_id,
        "loved": body.loved,
        "loved_at": loved_at,
    })))
}

async fn favorite_ids(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let ids = state.db.read_scoped(&scope, |conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT s.track_id FROM user_track_state s
             JOIN tracks t ON t.id = s.track_id
             WHERE s.user_id = ?1 AND s.loved = 1 AND t.status = 'available' AND library_visible(t.library_id)
             ORDER BY COALESCE(s.loved_at, '') DESC",
        )?;
        let rows: Vec<String> = stmt
            .query_map(params![user.id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "ids": ids, "items": ids, "total": ids.len() })))
}

#[derive(Debug, Deserialize)]
struct ListeningBody {
    session_id: String,
    track_id: String,
    listened_ms: i64,
    state: Option<String>,
    client_started_at: Option<f64>,
}

async fn record_listening(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ListeningBody>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let playback_state = body.state.as_deref().unwrap_or("playing");
    let reported_ms = body.listened_ms.max(0);
    let now = now_ts();
    let now_s = now_iso();

    let res = state.db.write_scoped(&scope, |conn| {
        let duration_ms: i64 = conn
            .prepare_cached(
                "SELECT duration_ms FROM tracks WHERE id = ?1 AND library_visible(library_id)",
            )?
            .query_row(params![body.track_id], |r| r.get(0))
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;

        let prev: Option<(i64, i64)> = conn
            .query_row(
                "SELECT reported_ms, counted FROM listening_sessions WHERE id = ?1 AND user_id = ?2",
                params![body.session_id, user.id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (prev_ms, prev_counted) = prev.unwrap_or((0, 0));
        let delta_ms = (reported_ms - prev_ms).max(0);
        let threshold = (duration_ms / 2).clamp(1000, 30_000);
        let newly_counted = if prev_counted == 0 && reported_ms >= threshold {
            1i64
        } else {
            0i64
        };
        let next_counted = if prev_counted == 1 || newly_counted == 1 { 1i64 } else { 0i64 };

        conn.execute(
            "INSERT INTO listening_sessions(id, track_id, started_at, reported_ms, counted, user_id, client_started_at, playback_state)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(id) DO UPDATE SET
                reported_ms = MAX(listening_sessions.reported_ms, excluded.reported_ms),
                counted = MAX(listening_sessions.counted, excluded.counted),
                playback_state = excluded.playback_state",
            params![
                body.session_id,
                body.track_id,
                now,
                reported_ms,
                next_counted,
                user.id,
                body.client_started_at,
                playback_state,
            ],
        )?;

        if delta_ms > 0 || newly_counted == 1 {
            conn.execute(
                "INSERT INTO user_track_state(user_id, track_id, play_count, listened_ms, last_played_at)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(user_id, track_id) DO UPDATE SET
                    play_count = user_track_state.play_count + excluded.play_count,
                    listened_ms = user_track_state.listened_ms + excluded.listened_ms,
                    last_played_at = excluded.last_played_at",
                params![user.id, body.track_id, newly_counted, delta_ms, now_s],
            )?;
        }

        Ok(json!({
            "session_id": body.session_id,
            "track_id": body.track_id,
            "counted": next_counted != 0,
            "reported_ms": reported_ms,
            "state": playback_state,
        }))
    })?;
    Ok(Json(res))
}

async fn listening_summary(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let out = state.db.read_scoped(&scope, |conn| {
        let (plays, ms, loved): (i64, i64, i64) = conn.query_row(
            "SELECT COALESCE(SUM(s.play_count), 0), COALESCE(SUM(s.listened_ms), 0), COALESCE(SUM(s.loved), 0)
             FROM user_track_state s
             JOIN tracks t ON t.id = s.track_id
             WHERE s.user_id = ?1 AND library_visible(t.library_id)",
            params![user.id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        Ok(json!({
            "total_plays": plays,
            "total_listened_ms": ms,
            "loved_count": loved,
        }))
    })?;
    Ok(Json(out))
}

async fn get_playback_state(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let row = conn
            .query_row(
                "SELECT track_id, position_ms, is_playing, queue, repeat_mode, shuffle, version, updated_at
                 FROM playback_state WHERE user_id = ?1",
                params![user.id],
                |r| {
                    Ok(json!({
                        "track_id": r.get::<_, Option<String>>(0)?,
                        "position_ms": r.get::<_, i64>(1)?,
                        "is_playing": r.get::<_, i64>(2)? != 0,
                        "queue": serde_json::from_str::<Value>(&r.get::<_, String>(3)?).unwrap_or(json!([])),
                        "repeat_mode": r.get::<_, String>(4)?,
                        "shuffle": r.get::<_, i64>(5)? != 0,
                        "version": r.get::<_, i64>(6)?,
                        "updated_at": r.get::<_, String>(7)?,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "track_id": Value::Null,
                "position_ms": 0,
                "is_playing": false,
                "queue": [],
                "repeat_mode": "off",
                "shuffle": false,
                "version": 0,
            })
        }))
    })?;
    Ok(Json(out))
}

async fn put_playback_state(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let now = now_iso();
    let out = state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let track_id = body.get("track_id").and_then(Value::as_str).map(ToString::to_string);
        let position_ms = body.get("position_ms").and_then(Value::as_i64).unwrap_or(0).max(0);
        let is_playing = if body.get("is_playing").and_then(Value::as_bool).unwrap_or(false) { 1i64 } else { 0i64 };
        let queue = serde_json::to_string(body.get("queue").unwrap_or(&json!([])))?;
        let repeat_mode = body.get("repeat_mode").and_then(Value::as_str).unwrap_or("off").to_string();
        let shuffle = if body.get("shuffle").and_then(Value::as_bool).unwrap_or(false) { 1i64 } else { 0i64 };
        conn.execute(
            "INSERT INTO playback_state(user_id, track_id, position_ms, is_playing, queue, repeat_mode, shuffle, version, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 1, ?8)
             ON CONFLICT(user_id) DO UPDATE SET
                track_id = excluded.track_id,
                position_ms = excluded.position_ms,
                is_playing = excluded.is_playing,
                queue = excluded.queue,
                repeat_mode = excluded.repeat_mode,
                shuffle = excluded.shuffle,
                version = playback_state.version + 1,
                updated_at = excluded.updated_at",
            params![user.id, track_id, position_ms, is_playing, queue, repeat_mode, shuffle, now],
        )?;
        let ver: i64 = conn.query_row(
            "SELECT version FROM playback_state WHERE user_id = ?1",
            params![user.id],
            |r| r.get(0),
        )?;
        Ok(json!({
            "track_id": track_id,
            "position_ms": position_ms,
            "is_playing": is_playing != 0,
            "repeat_mode": repeat_mode,
            "shuffle": shuffle != 0,
            "version": ver,
            "updated_at": now,
        }))
    })?;
    Ok(Json(out))
}

async fn get_gain_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT enabled, target_lufs, prevent_clipping, version FROM playback_gain_settings WHERE user_id = ?1",
                params![user.id],
                |r| {
                    Ok(json!({
                        "enabled": r.get::<_, i64>(0)? != 0,
                        "target_lufs": r.get::<_, f64>(1)?,
                        "prevent_clipping": r.get::<_, i64>(2)? != 0,
                        "version": r.get::<_, i64>(3)?,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "enabled": false,
                "target_lufs": -14.0,
                "prevent_clipping": true,
                "version": 1,
            })
        }))
    })?;
    Ok(Json(out))
}

async fn put_gain_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let enabled = if body.get("enabled").and_then(Value::as_bool).unwrap_or(false) { 1i64 } else { 0i64 };
    let target = body.get("target_lufs").and_then(Value::as_f64).unwrap_or(-14.0).clamp(-30.0, -5.0);
    let prevent = if body.get("prevent_clipping").and_then(Value::as_bool).unwrap_or(true) { 1i64 } else { 0i64 };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO playback_gain_settings(user_id, enabled, target_lufs, prevent_clipping, version)
             VALUES (?1, ?2, ?3, ?4, 1)
             ON CONFLICT(user_id) DO UPDATE SET
                enabled = excluded.enabled,
                target_lufs = excluded.target_lufs,
                prevent_clipping = excluded.prevent_clipping,
                version = playback_gain_settings.version + 1",
            params![user.id, enabled, target, prevent],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "enabled": enabled != 0, "target_lufs": target, "prevent_clipping": prevent != 0 })))
}

async fn get_track_playback_gain(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let out = state.db.read_scoped(&scope, |conn| {
        let lufs: Option<f64> = conn
            .query_row(
                "SELECT integrated_lufs FROM loudness_analysis WHERE track_id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        let manual: Option<f64> = conn
            .query_row(
                "SELECT manual_gain_db FROM playback_gain_adjustments WHERE user_id = ?1 AND track_id = ?2",
                params![user.id, track_id],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        Ok(json!({
            "track_id": track_id,
            "integrated_lufs": lufs,
            "manual_gain_db": manual.unwrap_or(0.0),
        }))
    })?;
    Ok(Json(out))
}

async fn put_track_playback_gain(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let gain_db = body.get("manual_gain_db").and_then(Value::as_f64).unwrap_or(0.0).clamp(-12.0, 12.0);
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO playback_gain_adjustments(user_id, track_id, manual_gain_db, updated_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(user_id, track_id) DO UPDATE SET manual_gain_db = excluded.manual_gain_db, updated_at = excluded.updated_at",
            params![user.id, track_id, gain_db, now_iso()],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "track_id": track_id, "manual_gain_db": gain_db })))
}

async fn analyze_loudness(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let (root, rel): (String, String) = state.db.read(|conn| {
        conn.query_row(
            "SELECT l.root, t.path FROM tracks t JOIN libraries l ON l.id = t.library_id WHERE t.id = ?1",
            params![track_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    let path = Path::new(&root).join(rel);
    let lufs = measure_loudness_lufs(&path).await.ok().flatten();
    if let Some(val) = lufs {
        let now = now_iso();
        let _ = state.db.write(|conn| {
            conn.execute(
                "INSERT OR REPLACE INTO loudness_analysis(track_id, status, integrated_lufs, analyzed_at)
                 VALUES (?1, 'ready', ?2, ?3)",
                params![track_id, val, now],
            )?;
            Ok(())
        });
    }
    Ok(Json(json!({ "track_id": track_id, "integrated_lufs": lufs, "status": if lufs.is_some() { "ready" } else { "unavailable" } })))
}

async fn get_transcoding(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT enabled, default_bitrate_kbps, max_cache_mb, version FROM transcoding_settings LIMIT 1",
                [],
                |r| {
                    Ok(json!({
                        "enabled": r.get::<_, i64>(0)? != 0,
                        "default_bitrate_kbps": r.get::<_, i64>(1)?,
                        "max_cache_mb": r.get::<_, i64>(2)?,
                        "version": r.get::<_, i64>(3)?,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "enabled": true,
                "default_bitrate_kbps": 192,
                "max_cache_mb": 2048,
                "version": 1,
            })
        }))
    })?;
    Ok(Json(out))
}

async fn put_transcoding(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let enabled = if body.get("enabled").and_then(Value::as_bool).unwrap_or(true) { 1i64 } else { 0i64 };
    let bitrate = body.get("default_bitrate_kbps").and_then(Value::as_i64).unwrap_or(192).clamp(64, 320);
    let max_mb = body.get("max_cache_mb").and_then(Value::as_i64).unwrap_or(2048).clamp(64, 65536);
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO transcoding_settings(id, enabled, default_bitrate_kbps, max_cache_mb, version)
             VALUES (1, ?1, ?2, ?3, 1)
             ON CONFLICT(id) DO UPDATE SET
                enabled = excluded.enabled,
                default_bitrate_kbps = excluded.default_bitrate_kbps,
                max_cache_mb = excluded.max_cache_mb,
                version = transcoding_settings.version + 1",
            params![enabled, bitrate, max_mb],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "enabled": enabled != 0, "default_bitrate_kbps": bitrate, "max_cache_mb": max_mb })))
}

async fn clear_transcoding_cache(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let dir = state.config.data_dir.join("cache").join("transcodes");
    if dir.exists() {
        let _ = std::fs::remove_dir_all(&dir);
    }
    let _ = state.db.write(|conn| {
        let _ = conn.execute("DELETE FROM transcoding_cache", []);
        Ok(())
    });
    Ok(Json(json!({ "ok": true })))
}

// --- Playlists ---

#[derive(Debug, Deserialize)]
struct PlaylistBody {
    name: String,
    description: Option<String>,
}

#[derive(Debug, Deserialize)]
struct PlaylistTracksBody {
    track_ids: Vec<String>,
}

#[derive(Debug, Deserialize)]
struct MoveBody {
    track_id: String,
    position: i64,
}

async fn list_playlists(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT p.id, p.name, p.kind, p.definition, p.version, p.created_at, p.updated_at,
                    (SELECT COUNT(*) FROM playlist_tracks pt WHERE pt.playlist_id = p.id)
             FROM playlists p WHERE p.user_id = ?1 ORDER BY p.updated_at DESC",
        )?;
        let rows = stmt
            .query_map(params![user.id], |r| {
                let def_raw: Option<String> = r.get(3)?;
                let def_val: Value = def_raw
                    .as_deref()
                    .and_then(|s| serde_json::from_str(s).ok())
                    .unwrap_or(Value::Null);
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "kind": r.get::<_, String>(2)?,
                    "definition": def_val,
                    "version": r.get::<_, i64>(4)?,
                    "created_at": r.get::<_, String>(5)?,
                    "updated_at": r.get::<_, String>(6)?,
                    "track_count": r.get::<_, i64>(7)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn create_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<PlaylistBody>,
) -> ApiResult<Json<Value>> {
    let name = body.name.trim();
    if name.is_empty() {
        return Err(ApiError::bad_request("playlist_name_required"));
    }
    let id = format!("pl-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let desc = body.description.unwrap_or_default();
    let now = now_iso();
    let def_json = if desc.is_empty() {
        None
    } else {
        Some(serde_json::to_string(&json!({ "description": desc }))?)
    };
    state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user).ok();
        conn.execute(
            "INSERT INTO playlists(id, library_id, name, kind, definition, version, created_at, updated_at, user_id)
             VALUES (?1, ?2, ?3, 'manual', ?4, 1, ?5, ?5, ?6)",
            params![id, lib_id, name, def_json, now, user.id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "id": id,
        "name": name,
        "kind": "manual",
        "description": desc,
        "version": 1,
        "track_count": 0,
        "created_at": now,
        "updated_at": now,
    })))
}

async fn get_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let item = state.db.read(|conn| {
        conn.query_row(
            "SELECT p.id, p.name, p.kind, p.definition, p.version, p.created_at, p.updated_at,
                    (SELECT COUNT(*) FROM playlist_tracks pt WHERE pt.playlist_id = p.id)
             FROM playlists p WHERE p.id = ?1 AND p.user_id = ?2",
            params![playlist_id, user.id],
            |r| {
                let def_raw: Option<String> = r.get(3)?;
                let def_val: Value = def_raw
                    .as_deref()
                    .and_then(|s| serde_json::from_str(s).ok())
                    .unwrap_or(Value::Null);
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "kind": r.get::<_, String>(2)?,
                    "definition": def_val,
                    "version": r.get::<_, i64>(4)?,
                    "created_at": r.get::<_, String>(5)?,
                    "updated_at": r.get::<_, String>(6)?,
                    "track_count": r.get::<_, i64>(7)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("playlist_not_found"))
    })?;
    Ok(Json(item))
}

async fn update_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    Json(body): Json<PlaylistBody>,
) -> ApiResult<Json<Value>> {
    let name = body.name.trim();
    if name.is_empty() {
        return Err(ApiError::bad_request("playlist_name_required"));
    }
    let now = now_iso();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE playlists SET name = ?1, version = version + 1, updated_at = ?2
             WHERE id = ?3 AND user_id = ?4",
            params![name, now, playlist_id, user.id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("playlist_not_found"));
        }
        Ok(())
    })?;
    get_playlist(State(state), user, AxumPath(playlist_id)).await
}

async fn delete_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let changed = conn.execute(
            "DELETE FROM playlists WHERE id = ?1 AND user_id = ?2",
            params![playlist_id, user.id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("playlist_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": playlist_id })))
}

async fn get_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let items = state.db.write_scoped(&scope, |conn| {
        ensure_music_tables(conn)?;
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![playlist_id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("playlist_not_found"));
        }
        let mut stmt = conn.prepare_cached(
            "SELECT t.id, t.library_id, t.title, t.title_source, t.artists, t.album, t.album_artists,
                    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
                    t.has_cover, t.size_bytes, t.status, t.album_id,
                    COALESCE(s.loved, 0), s.loved_at, COALESCE(s.play_count, 0),
                    COALESCE(s.listened_ms, 0), s.last_played_at, t.added_at, t.title_group, t.extra
             FROM playlist_tracks pt
             JOIN tracks t ON t.id = pt.track_id
             LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()
             WHERE pt.playlist_id = ?1 AND t.status = 'available' AND library_visible(t.library_id)
             ORDER BY pt.position ASC",
        )?;
        let rows = stmt
            .query_map(params![playlist_id], row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let total = items.len();
    Ok(Json(json!({ "items": items, "total": total })))
}

async fn add_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    Json(body): Json<PlaylistTracksBody>,
) -> ApiResult<Json<Value>> {
    let added = state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![playlist_id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("playlist_not_found"));
        }
        let mut next_pos: i64 = conn
            .query_row(
                "SELECT COALESCE(MAX(position) + 1, 0) FROM playlist_tracks WHERE playlist_id = ?1",
                params![playlist_id],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let mut added = 0usize;
        for tid in &body.track_ids {
            let n = conn.execute(
                "INSERT OR IGNORE INTO playlist_tracks(playlist_id, track_id, position) VALUES (?1, ?2, ?3)",
                params![playlist_id, tid, next_pos],
            )?;
            if n > 0 {
                next_pos += 1;
                added += 1;
            }
        }
        conn.execute(
            "UPDATE playlists SET version = version + 1, updated_at = ?1 WHERE id = ?2",
            params![now_iso(), playlist_id],
        )?;
        Ok(added)
    })?;
    Ok(Json(json!({ "ok": true, "added": added })))
}

async fn remove_playlist_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((playlist_id, track_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        ensure_music_tables(conn)?;
        conn.execute(
            "DELETE FROM playlist_tracks WHERE playlist_id = ?1 AND track_id = ?2",
            params![playlist_id, track_id],
        )?;
        conn.execute(
            "UPDATE playlists SET version = version + 1, updated_at = ?1 WHERE id = ?2 AND user_id = ?3",
            params![now_iso(), playlist_id, user.id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true })))
}

async fn reorder_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    Json(body): Json<PlaylistTracksBody>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let tx = conn.transaction()?;
        tx.execute(
            "DELETE FROM playlist_tracks WHERE playlist_id = ?1",
            params![playlist_id],
        )?;
        for (idx, tid) in body.track_ids.iter().enumerate() {
            tx.execute(
                "INSERT OR IGNORE INTO playlist_tracks(playlist_id, track_id, position) VALUES (?1, ?2, ?3)",
                params![playlist_id, tid, idx as i64],
            )?;
        }
        tx.execute(
            "UPDATE playlists SET version = version + 1, updated_at = ?1 WHERE id = ?2 AND user_id = ?3",
            params![now_iso(), playlist_id, user.id],
        )?;
        tx.commit()?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true })))
}

async fn move_playlist_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    Json(body): Json<MoveBody>,
) -> ApiResult<Json<Value>> {
    let ids = state.db.write(|conn| {
        ensure_music_tables(conn)?;
        let mut stmt = conn.prepare_cached(
            "SELECT track_id FROM playlist_tracks WHERE playlist_id = ?1 ORDER BY position ASC",
        )?;
        let mut list: Vec<String> = stmt
            .query_map(params![playlist_id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        if let Some(pos) = list.iter().position(|id| id == &body.track_id) {
            let item = list.remove(pos);
            let dst = (body.position.max(0) as usize).min(list.len());
            list.insert(dst, item);
        }
        Ok(list)
    })?;
    reorder_playlist(
        State(state),
        user,
        AxumPath(playlist_id),
        Json(PlaylistTracksBody { track_ids: ids }),
    )
    .await
}

// --- Recommendations ---

#[derive(Debug, Deserialize)]
struct RankQuery {
    limit: Option<i64>,
}

async fn daily_recommendations(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let items = state.db.read_scoped(&scope, |conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT t.id, t.library_id, t.title, t.title_source, t.artists, t.album, t.album_artists,
                    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
                    t.has_cover, t.size_bytes, t.status, t.album_id,
                    COALESCE(s.loved, 0), s.loved_at, COALESCE(s.play_count, 0),
                    COALESCE(s.listened_ms, 0), s.last_played_at, t.added_at, t.title_group, t.extra
             FROM tracks t
             LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()
             WHERE t.status = 'available' AND library_visible(t.library_id)
             ORDER BY COALESCE(s.loved, 0) DESC, COALESCE(s.play_count, 0) DESC, t.title_sort ASC
             LIMIT 20",
        )?;
        let rows = stmt
            .query_map([], row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({
        "items": items,
        "engine": "local",
        "day": chrono::Utc::now().format("%Y-%m-%d").to_string(),
    })))
}

async fn daily_recommendations_cached(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    daily_recommendations(State(state), user).await
}

async fn daily_recommendations_refresh(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    daily_recommendations(State(state), user).await
}

async fn external_recommendations() -> ApiResult<Json<Value>> {
    Ok(Json(json!({ "items": [], "status": "unavailable" })))
}

async fn external_feedback() -> ApiResult<Json<Value>> {
    Ok(Json(json!({ "ok": true })))
}

async fn external_refresh() -> ApiResult<Json<Value>> {
    Ok(Json(json!({ "items": [], "status": "unavailable" })))
}

#[derive(Debug, Deserialize)]
struct RecFeedbackBody {
    event_id: Option<String>,
    track_id: String,
    action: String,
}

async fn rec_feedback(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<RecFeedbackBody>,
) -> ApiResult<Json<Value>> {
    let event_id = body
        .event_id
        .unwrap_or_else(|| Uuid::new_v4().to_string());
    state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        conn.execute(
            "INSERT OR IGNORE INTO recommendation_feedback(user_id, event_id, library_id, track_id, action, artists, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, '[]', ?6)",
            params![user.id, event_id, lib_id, body.track_id, body.action, now_iso()],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "event_id": event_id })))
}

async fn get_rec_prefs(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user).unwrap_or_default();
        let row = conn
            .query_row(
                "SELECT mode, version FROM recommendation_preferences WHERE user_id = ?1 AND library_id = ?2",
                params![user.id, lib_id],
                |r| Ok(json!({ "mode": r.get::<_, String>(0)?, "version": r.get::<_, i64>(1)? })),
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| json!({ "mode": "balanced", "version": 1 })))
    })?;
    Ok(Json(out))
}

async fn put_rec_prefs(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let mode = body.get("mode").and_then(Value::as_str).unwrap_or("balanced").to_string();
    state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        conn.execute(
            "INSERT INTO recommendation_preferences(user_id, library_id, mode, version)
             VALUES (?1, ?2, ?3, 1)
             ON CONFLICT(user_id, library_id) DO UPDATE SET mode = excluded.mode, version = recommendation_preferences.version + 1",
            params![user.id, lib_id, mode],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "mode": mode })))
}

async fn rec_rankings(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<RankQuery>,
) -> ApiResult<Json<Value>> {
    let limit = q.limit.unwrap_or(20).clamp(1, 100);
    let scope = user.sql_scope();
    let items = state.db.read_scoped(&scope, |conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT t.id, t.library_id, t.title, t.title_source, t.artists, t.album, t.album_artists,
                    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
                    t.has_cover, t.size_bytes, t.status, t.album_id,
                    COALESCE(s.loved, 0), s.loved_at, COALESCE(s.play_count, 0),
                    COALESCE(s.listened_ms, 0), s.last_played_at, t.added_at, t.title_group, t.extra
             FROM tracks t
             LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()
             WHERE t.status = 'available' AND library_visible(t.library_id)
             ORDER BY COALESCE(s.play_count, 0) DESC, COALESCE(s.listened_ms, 0) DESC, t.title_sort ASC
             LIMIT ?1",
        )?;
        let rows = stmt
            .query_map(params![limit], row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

use std::collections::HashMap;
use std::path::Path;

use axum::{
    body::Bytes,
    extract::{Path as AxumPath, State},
    http::HeaderMap,
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};
use ws_media::ffmpeg::measure_loudness_lufs;

use crate::catalog::{TRACK_FROM, TRACK_SELECT};
use crate::helpers::params::{RouteError, RouteResult};
use crate::helpers::{now_iso, now_ts, resolve_library_id, row_to_track_json};

mod playlists;
mod recs;

/// Python `auth.require_client`: mutating personal routes need a known client header.
fn require_client(headers: &HeaderMap) -> ApiResult<()> {
    let value = headers
        .get("x-wildstring-client")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if matches!(value, "web" | "android" | "ios" | "macos") {
        Ok(())
    } else {
        Err(ApiError::forbidden("client_header_required"))
    }
}

/// Load tracks (Python `Track` shape, per-user state of the active SQL scope) by id.
/// Only `available` tracks in visible libraries are returned; callers must run inside a
/// scoped connection (`read_scoped` / `write_scoped`).
fn fetch_tracks(conn: &Connection, ids: &[String]) -> ApiResult<HashMap<String, Value>> {
    fetch_tracks_filtered(conn, ids, false)
}

/// Like [`fetch_tracks`], optionally including `missing` and `unreadable` tracks
/// (Python `include_unavailable=True` for manual and favorites playlists).
fn fetch_tracks_filtered(
    conn: &Connection,
    ids: &[String],
    include_unavailable: bool,
) -> ApiResult<HashMap<String, Value>> {
    if ids.is_empty() {
        return Ok(HashMap::new());
    }
    let sql = if include_unavailable {
        format!(
            "{TRACK_FROM} WHERE library_visible(t.library_id) \
             AND t.status IN ('available', 'missing', 'unreadable') \
             AND t.id IN (SELECT value FROM json_each(?1))"
        )
    } else {
        format!("{TRACK_SELECT} AND t.id IN (SELECT value FROM json_each(?1))")
    };
    let mut stmt = conn.prepare_cached(&sql)?;
    let payload = serde_json::to_string(ids)?;
    let rows = stmt
        .query_map(params![payload], row_to_track_json)?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(rows
        .into_iter()
        .filter_map(|row| Some((row.get("id")?.as_str()?.to_string(), row)))
        .collect())
}

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(playlists::router())
        .merge(recs::router())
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
}

fn listening_verr(
    kind: &str,
    field: Option<&str>,
    msg: &str,
    input: Value,
    ctx: Option<Value>,
) -> Value {
    let loc = match field {
        Some(f) => json!(["body", f]),
        None => json!(["body"]),
    };
    let mut entry = json!({ "type": kind, "loc": loc, "msg": msg, "input": input });
    if let Some(ctx) = ctx {
        entry["ctx"] = ctx;
    }
    entry
}

fn parse_body_object(raw: &Bytes) -> RouteResult<Map<String, Value>> {
    if raw.is_empty() {
        return Err(RouteError::Validation(vec![listening_verr(
            "missing",
            None,
            "Field required",
            Value::Null,
            None,
        )]));
    }
    let value: Value = serde_json::from_slice(raw).map_err(|err| {
        RouteError::Validation(vec![json!({
            "type": "json_invalid",
            "loc": ["body", err.column().saturating_sub(1)],
            "msg": "JSON decode error",
            "input": {},
            "ctx": { "error": err.to_string() },
        })])
    })?;
    match value {
        Value::Object(map) => Ok(map),
        other => Err(RouteError::Validation(vec![listening_verr(
            "model_attributes_type",
            None,
            "Input should be a valid dictionary or object to extract fields from",
            other,
            None,
        )])),
    }
}

fn parse_favorite_body(raw: &Bytes) -> RouteResult<bool> {
    let map = parse_body_object(raw)?;
    let mut errors = Vec::new();
    let loved = match map.get("loved") {
        None => {
            errors.push(listening_verr(
                "missing",
                Some("loved"),
                "Field required",
                Value::Object(map.clone()),
                None,
            ));
            false
        }
        Some(Value::Bool(flag)) => *flag,
        Some(other) => {
            errors.push(listening_verr(
                "bool_type",
                Some("loved"),
                "Input should be a valid boolean",
                other.clone(),
                None,
            ));
            false
        }
    };
    for (key, val) in &map {
        if key != "loved" {
            errors.push(listening_verr(
                "extra_forbidden",
                Some(key),
                "Extra inputs are not permitted",
                val.clone(),
                None,
            ));
        }
    }
    if !errors.is_empty() {
        return Err(RouteError::Validation(errors));
    }
    Ok(loved)
}

async fn set_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(track_id): AxumPath<String>,
    body: Bytes,
) -> RouteResult<Json<Value>> {
    require_client(&headers)?;
    let loved = parse_favorite_body(&body)?;
    let scope = user.sql_scope();
    let loved_int = i64::from(loved);
    let loved_at = if loved { Some(now_iso()) } else { None };
    state.db.write_scoped(&scope, |conn| {
        let lib_id = resolve_library_id(conn, &user).ok();
        let Some(lib_id) = lib_id else {
            return Err(ApiError::not_found("track_not_found"));
        };
        let exists: Option<i64> = conn
            .prepare_cached("SELECT 1 FROM tracks WHERE id = ?1 AND library_id = ?2")?
            .query_row(params![track_id, lib_id], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        conn.execute(
            "INSERT INTO user_track_state(user_id, track_id, loved, loved_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(user_id, track_id) DO UPDATE SET
                loved = excluded.loved,
                loved_at = CASE WHEN excluded.loved THEN COALESCE(user_track_state.loved_at, excluded.loved_at) ELSE NULL END",
            params![user.id, track_id, loved_int, loved_at],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "track_id": track_id,
        "loved": loved,
    })))
}

async fn favorite_ids(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let ids = state.db.read_scoped(&scope, |conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id FROM personal_tracks WHERE library_visible(library_id) AND loved = 1",
        )?;
        let rows: Vec<String> = stmt
            .query_map([], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "ids": ids })))
}

struct ListeningInput {
    session_id: String,
    track_id: String,
    listened_ms: i64,
    started_at: Option<f64>,
    state: String,
}

fn parse_listening_body(raw: &Bytes) -> RouteResult<ListeningInput> {
    let map = parse_body_object(raw)?;
    let mut errors = Vec::new();
    let session_id = match map.get("session_id") {
        None => {
            errors.push(listening_verr(
                "missing",
                Some("session_id"),
                "Field required",
                Value::Object(map.clone()),
                None,
            ));
            String::new()
        }
        Some(Value::String(s)) => match Uuid::parse_str(s) {
            Ok(u) => u.to_string(),
            Err(_) => {
                errors.push(listening_verr(
                    "uuid_parsing",
                    Some("session_id"),
                    "Input should be a valid UUID",
                    Value::String(s.clone()),
                    None,
                ));
                String::new()
            }
        },
        Some(other) => {
            errors.push(listening_verr(
                "uuid_type",
                Some("session_id"),
                "UUID input should be a string, bytes or UUID object",
                other.clone(),
                None,
            ));
            String::new()
        }
    };
    let track_id = match map.get("track_id") {
        None => {
            errors.push(listening_verr(
                "missing",
                Some("track_id"),
                "Field required",
                Value::Object(map.clone()),
                None,
            ));
            String::new()
        }
        Some(Value::String(s)) => {
            let len = s.chars().count();
            if len < 1 {
                errors.push(listening_verr(
                    "string_too_short",
                    Some("track_id"),
                    "String should have at least 1 character",
                    Value::String(s.clone()),
                    Some(json!({ "min_length": 1 })),
                ));
                String::new()
            } else if len > 128 {
                errors.push(listening_verr(
                    "string_too_long",
                    Some("track_id"),
                    "String should have at most 128 characters",
                    Value::String(s.clone()),
                    Some(json!({ "max_length": 128 })),
                ));
                String::new()
            } else {
                s.clone()
            }
        }
        Some(other) => {
            errors.push(listening_verr(
                "string_type",
                Some("track_id"),
                "Input should be a valid string",
                other.clone(),
                None,
            ));
            String::new()
        }
    };
    let listened_ms = match map.get("listened_ms") {
        None => {
            errors.push(listening_verr(
                "missing",
                Some("listened_ms"),
                "Field required",
                Value::Object(map.clone()),
                None,
            ));
            0
        }
        Some(val) => match val.as_i64().filter(|_| !val.is_boolean()) {
            Some(n) if n < 0 => {
                errors.push(listening_verr(
                    "greater_than_equal",
                    Some("listened_ms"),
                    "Input should be greater than or equal to 0",
                    val.clone(),
                    Some(json!({ "ge": 0 })),
                ));
                0
            }
            Some(n) if n > 86_400_000 => {
                errors.push(listening_verr(
                    "less_than_equal",
                    Some("listened_ms"),
                    "Input should be less than or equal to 86400000",
                    val.clone(),
                    Some(json!({ "le": 86_400_000 })),
                ));
                0
            }
            Some(n) => n,
            None => {
                errors.push(listening_verr(
                    "int_type",
                    Some("listened_ms"),
                    "Input should be a valid integer",
                    val.clone(),
                    None,
                ));
                0
            }
        },
    };
    let started_at = match map.get("started_at") {
        None | Some(Value::Null) => None,
        Some(val) => match val.as_f64().filter(|f| f.is_finite() && !val.is_boolean()) {
            Some(f) if f >= 0.0 => Some(f),
            Some(_) => {
                errors.push(listening_verr(
                    "greater_than_equal",
                    Some("started_at"),
                    "Input should be greater than or equal to 0",
                    val.clone(),
                    Some(json!({ "ge": 0 })),
                ));
                None
            }
            None => {
                errors.push(listening_verr(
                    "float_parsing",
                    Some("started_at"),
                    "Input should be a valid number",
                    val.clone(),
                    None,
                ));
                None
            }
        },
    };
    let state = match map.get("state") {
        None => "paused".to_string(),
        Some(Value::String(s)) if matches!(s.as_str(), "playing" | "paused" | "ended") => s.clone(),
        Some(other) => {
            errors.push(listening_verr(
                "literal_error",
                Some("state"),
                "Input should be 'playing', 'paused' or 'ended'",
                other.clone(),
                Some(json!({ "expected": "'playing', 'paused' or 'ended'" })),
            ));
            "paused".to_string()
        }
    };
    for (key, val) in &map {
        if !matches!(
            key.as_str(),
            "session_id" | "track_id" | "listened_ms" | "started_at" | "state"
        ) {
            errors.push(listening_verr(
                "extra_forbidden",
                Some(key),
                "Extra inputs are not permitted",
                val.clone(),
                None,
            ));
        }
    }
    if !errors.is_empty() {
        return Err(RouteError::Validation(errors));
    }
    Ok(ListeningInput {
        session_id,
        track_id,
        listened_ms,
        started_at,
        state,
    })
}

async fn record_listening(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    body: Bytes,
) -> RouteResult<Json<Value>> {
    require_client(&headers)?;
    let body = parse_listening_body(&body)?;
    let scope = user.sql_scope();
    let clock = now_ts();
    let now_s = now_iso();

    let res = state.db.write_scoped(&scope, |conn| {
        let lib_id = resolve_library_id(conn, &user).ok();
        let Some(lib_id) = lib_id else {
            return Err(ApiError::not_found("track_not_found"));
        };
        let (duration_ms, track_play_count, track_listened_ms): (i64, i64, i64) = conn
            .prepare_cached(
                "SELECT duration_ms, play_count, listened_ms FROM personal_tracks \
                 WHERE id = ?1 AND library_id = ?2",
            )?
            .query_row(params![body.track_id, lib_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;

        let existing: Option<(String, String, f64, i64, i64, Option<f64>)> = conn
            .query_row(
                "SELECT track_id, user_id, started_at, reported_ms, counted, client_started_at \
                 FROM listening_sessions WHERE id = ?1",
                params![body.session_id],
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

        let (sess_track_id, sess_user_id, sess_started_at, sess_reported_ms, sess_counted, sess_client_started_at) =
            if let Some(row) = existing {
                row
            } else {
                let started_at = clock - (body.listened_ms.min(10_000) as f64) / 1000.0;
                conn.execute(
                    "INSERT INTO listening_sessions(id, track_id, started_at, user_id) \
                     VALUES (?1, ?2, ?3, ?4)",
                    params![body.session_id, body.track_id, started_at, user.id],
                )?;
                (body.track_id.clone(), user.id.clone(), started_at, 0, 0, None)
            };

        if sess_track_id != body.track_id || sess_user_id != user.id {
            return Err(ApiError::conflict("listening_session_conflict"));
        }
        if let Some(client_started_at) = body.started_at {
            if sess_client_started_at.is_none() && (client_started_at - sess_started_at).abs() <= 60.0 {
                conn.execute(
                    "UPDATE listening_sessions SET client_started_at = ?1 WHERE id = ?2",
                    params![client_started_at, body.session_id],
                )?;
            }
        }
        conn.execute(
            "UPDATE listening_sessions SET playback_state = ?1 WHERE id = ?2",
            params![body.state, body.session_id],
        )?;
        let elapsed = ((clock - sess_started_at) * 1000.0).max(0.0) as i64 + 1000;
        let accepted = sess_reported_ms.max(body.listened_ms.min(elapsed).min(21_600_000));
        let delta = accepted - sess_reported_ms;
        let threshold = (duration_ms as f64 / 2.0).min(240_000.0);
        let counted = sess_counted != 0 || (accepted as f64) >= threshold;
        let increment = i64::from(counted && sess_counted == 0);
        conn.execute(
            "UPDATE listening_sessions SET reported_ms = ?1, counted = ?2 WHERE id = ?3",
            params![accepted, i64::from(counted), body.session_id],
        )?;
        if delta != 0 {
            conn.execute(
                "INSERT INTO user_track_state(user_id, track_id, listened_ms, play_count, last_played_at)
                 VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(user_id, track_id) DO UPDATE SET
                    listened_ms = user_track_state.listened_ms + excluded.listened_ms,
                    play_count = user_track_state.play_count + excluded.play_count,
                    last_played_at = excluded.last_played_at",
                params![user.id, body.track_id, delta, increment, now_s],
            )?;
        }

        Ok(json!({
            "play_count": track_play_count + increment,
            "listened_ms": track_listened_ms + delta,
            "accepted_ms": accepted,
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
        let lib_id = resolve_library_id(conn, &user).ok();
        let (play_count, listened_ms, tracks_played, favorites, last_played_at): (
            i64,
            i64,
            Option<i64>,
            Option<i64>,
            Option<String>,
        ) = conn.query_row(
            "SELECT COALESCE(sum(play_count), 0) AS play_count,
                    COALESCE(sum(listened_ms), 0) AS listened_ms,
                    sum(CASE WHEN last_played_at IS NOT NULL THEN 1 ELSE 0 END) AS tracks_played,
                    sum(CASE WHEN loved AND status = 'available' THEN 1 ELSE 0 END) AS favorites,
                    max(last_played_at) AS last_played_at
             FROM personal_tracks
             WHERE library_selected(library_id, ?1)",
            params![lib_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )?;
        Ok(json!({
            "play_count": play_count,
            "listened_ms": listened_ms,
            "tracks_played": tracks_played.unwrap_or(0),
            "favorites": favorites.unwrap_or(0),
            "last_played_at": last_played_at,
        }))
    })?;
    Ok(Json(out))
}

async fn get_playback_state(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT version, device_id, track_ids, position_index, position_ms, mode, updated_at, playback_state, paused_at
                 FROM playback_states WHERE user_id = ?1",
                params![user.id],
                |r| {
                    let track_ids_raw: String = r.get(2)?;
                    let track_ids: Value =
                        serde_json::from_str(&track_ids_raw).unwrap_or_else(|_| json!([]));
                    Ok(json!({
                        "version": r.get::<_, i64>(0)?,
                        "device_id": r.get::<_, String>(1)?,
                        "track_ids": track_ids,
                        "index": r.get::<_, i64>(3)?,
                        "position_ms": r.get::<_, i64>(4)?,
                        "mode": r.get::<_, String>(5)?,
                        "updated_at": r.get::<_, Option<String>>(6)?,
                        "playback_state": r.get::<_, String>(7)?,
                        "paused_at": r.get::<_, Option<String>>(8)?,
                        "handoff_eligible": false,
                        "handoff_supported": true,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "version": 0,
                "device_id": "",
                "track_ids": [],
                "index": 0,
                "position_ms": 0,
                "mode": "list",
                "updated_at": Value::Null,
                "playback_state": "stopped",
                "paused_at": Value::Null,
                "handoff_eligible": false,
                "handoff_supported": true,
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
        let device_id = body
            .get("device_id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let track_ids_val = body
            .get("track_ids")
            .or_else(|| body.get("queue"))
            .cloned()
            .unwrap_or_else(|| json!([]));
        let track_ids = serde_json::to_string(&track_ids_val)?;
        let index = body.get("index").and_then(Value::as_i64).unwrap_or(0).max(0);
        let position_ms = body
            .get("position_ms")
            .and_then(Value::as_i64)
            .unwrap_or(0)
            .max(0);
        let mode = body
            .get("mode")
            .or_else(|| body.get("repeat_mode"))
            .and_then(Value::as_str)
            .unwrap_or("list")
            .to_string();
        let playback_state = body
            .get("playback_state")
            .and_then(Value::as_str)
            .unwrap_or("stopped")
            .to_string();
        let paused_at = body
            .get("paused_at")
            .and_then(Value::as_str)
            .map(ToString::to_string);
        conn.execute(
            "INSERT INTO playback_states(user_id, version, device_id, track_ids, position_index, position_ms, mode, updated_at, playback_state, paused_at)
             VALUES (?1, 1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(user_id) DO UPDATE SET
                version = playback_states.version + 1,
                device_id = excluded.device_id,
                track_ids = excluded.track_ids,
                position_index = excluded.position_index,
                position_ms = excluded.position_ms,
                mode = excluded.mode,
                updated_at = excluded.updated_at,
                playback_state = excluded.playback_state,
                paused_at = excluded.paused_at",
            params![
                user.id,
                device_id,
                track_ids,
                index,
                position_ms,
                mode,
                now,
                playback_state,
                paused_at
            ],
        )?;
        let ver: i64 = conn.query_row(
            "SELECT version FROM playback_states WHERE user_id = ?1",
            params![user.id],
            |r| r.get(0),
        )?;
        Ok(json!({
            "version": ver,
            "device_id": device_id,
            "track_ids": track_ids_val,
            "index": index,
            "position_ms": position_ms,
            "mode": mode,
            "updated_at": now,
            "playback_state": playback_state,
            "paused_at": paused_at,
            "handoff_eligible": false,
            "handoff_supported": true,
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
                "SELECT mode, preamp_db, prevent_clipping, version FROM playback_gain_settings WHERE user_id = ?1",
                params![user.id],
                |r| {
                    Ok(json!({
                        "mode": r.get::<_, String>(0)?,
                        "preamp_db": r.get::<_, f64>(1)?,
                        "prevent_clipping": r.get::<_, i64>(2)? != 0,
                        "version": r.get::<_, i64>(3)?,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "mode": "off",
                "preamp_db": 0.0f64,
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
    let mode = body
        .get("mode")
        .and_then(Value::as_str)
        .unwrap_or("off")
        .to_string();
    let preamp_db = body
        .get("preamp_db")
        .and_then(Value::as_f64)
        .unwrap_or(0.0)
        .clamp(-12.0, 12.0);
    let prevent = if body
        .get("prevent_clipping")
        .and_then(Value::as_bool)
        .unwrap_or(true)
    {
        1i64
    } else {
        0i64
    };
    let ver = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO playback_gain_settings(user_id, mode, preamp_db, prevent_clipping, version)
             VALUES (?1, ?2, ?3, ?4, 1)
             ON CONFLICT(user_id) DO UPDATE SET
                mode = excluded.mode,
                preamp_db = excluded.preamp_db,
                prevent_clipping = excluded.prevent_clipping,
                version = playback_gain_settings.version + 1",
            params![user.id, mode, preamp_db, prevent],
        )?;
        let v: i64 = conn.query_row(
            "SELECT version FROM playback_gain_settings WHERE user_id = ?1",
            params![user.id],
            |r| r.get(0),
        )?;
        Ok(v)
    })?;
    Ok(Json(json!({
        "mode": mode,
        "preamp_db": preamp_db,
        "prevent_clipping": prevent != 0,
        "version": ver,
    })))
}

async fn get_track_playback_gain(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let out = state.db.read_scoped(&scope, |conn| {
        let album_id: String = conn
            .query_row(
                "SELECT COALESCE(album_id, '') FROM tracks WHERE id = ?1 AND library_visible(library_id)",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let (mode, preamp_db, prevent_clipping, settings_ver): (String, f64, bool, i64) = conn
            .query_row(
                "SELECT mode, preamp_db, prevent_clipping, version FROM playback_gain_settings WHERE user_id = ?1",
                params![user.id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get::<_, i64>(2)? != 0, r.get(3)?)),
            )
            .optional()?
            .unwrap_or_else(|| ("off".to_string(), 0.0, true, 1));
        let (track_gain_db, track_ver): (f64, i64) = conn
            .query_row(
                "SELECT gain_db, version FROM playback_gain_adjustments WHERE user_id = ?1 AND scope = 'track' AND target_id = ?2",
                params![user.id, track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .unwrap_or((0.0, 1));
        let (album_gain_db, album_ver): (f64, i64) = if album_id.is_empty() {
            (0.0, 1)
        } else {
            conn.query_row(
                "SELECT gain_db, version FROM playback_gain_adjustments WHERE user_id = ?1 AND scope = 'album' AND target_id = ?2",
                params![user.id, album_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .unwrap_or((0.0, 1))
        };
        #[allow(clippy::type_complexity)]
        let analysis_row: Option<(Option<f64>, Option<f64>, String, Option<String>)> = conn
            .query_row(
                "SELECT track_gain, track_peak, status, error FROM loudness_analysis WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let (tag_track_gain, tag_track_peak, analysis_status, analysis_error) = match analysis_row {
            Some((g, p, st, err)) => (g, p, st, err),
            None => (None, None, "idle".to_string(), None),
        };
        let base_db = match mode.as_str() {
            "track" => tag_track_gain.unwrap_or(0.0) + preamp_db + track_gain_db,
            "album" => tag_track_gain.unwrap_or(0.0) + preamp_db + album_gain_db + track_gain_db,
            _ => track_gain_db + album_gain_db,
        };
        let requested_db = if base_db == 0.0 {
            json!(0)
        } else {
            json!(base_db)
        };
        let applied_db = base_db;
        let factor = 10.0_f64.powf(applied_db / 20.0);
        let track_gain_val = if track_gain_db == 0.0 {
            json!(0)
        } else {
            json!(track_gain_db)
        };
        let album_gain_val = if album_gain_db == 0.0 {
            json!(0)
        } else {
            json!(album_gain_db)
        };
        Ok(json!({
            "track_id": track_id,
            "album_id": album_id,
            "settings": {
                "mode": mode,
                "preamp_db": preamp_db,
                "prevent_clipping": prevent_clipping,
                "version": settings_ver,
            },
            "track": {
                "gain_db": track_gain_val,
                "version": track_ver,
            },
            "album": {
                "gain_db": album_gain_val,
                "version": album_ver,
            },
            "tags": {
                "track_gain": tag_track_gain,
                "track_peak": tag_track_peak,
                "album_gain": Value::Null,
                "album_peak": Value::Null,
            },
            "analysis": {
                "status": analysis_status,
                "error": analysis_error,
            },
            "selected_mode": mode,
            "requested_db": requested_db,
            "applied_db": applied_db,
            "factor": factor,
            "limited": false,
            "peak_known": tag_track_peak.is_some(),
            "can_analyze": user.role.can_edit(),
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
    let gain_db = body
        .get("gain_db")
        .or_else(|| body.get("manual_gain_db"))
        .and_then(Value::as_f64)
        .unwrap_or(0.0)
        .clamp(-12.0, 12.0);
    let ver = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO playback_gain_adjustments(user_id, scope, target_id, gain_db, version)
             VALUES (?1, 'track', ?2, ?3, 1)
             ON CONFLICT(user_id, scope, target_id) DO UPDATE SET gain_db = excluded.gain_db, version = playback_gain_adjustments.version + 1",
            params![user.id, track_id, gain_db],
        )?;
        let v: i64 = conn.query_row(
            "SELECT version FROM playback_gain_adjustments WHERE user_id = ?1 AND scope = 'track' AND target_id = ?2",
            params![user.id, track_id],
            |r| r.get(0),
        )?;
        Ok(v)
    })?;
    Ok(Json(json!({
        "track_id": track_id,
        "gain_db": gain_db,
        "version": ver,
    })))
}

async fn analyze_loudness(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let (root, rel, size_bytes, mtime_ns): (String, String, i64, i64) = state.db.read(|conn| {
        conn.query_row(
            "SELECT l.root, t.path, t.size_bytes, t.mtime_ns FROM tracks t JOIN libraries l ON l.id = t.library_id WHERE t.id = ?1",
            params![track_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    let path = Path::new(&root).join(rel);
    let lufs = measure_loudness_lufs(&path).await.ok().flatten();
    if let Some(val) = lufs {
        let now_ts = chrono::Utc::now().timestamp() as f64;
        let file_version = format!("{size_bytes}:{mtime_ns}");
        let track_gain = -18.0 - val;
        let _ = state.db.write(|conn| {
            conn.execute(
                "INSERT OR REPLACE INTO loudness_analysis(track_id, file_version, track_gain, track_peak, status, error, updated_at)
                 VALUES (?1, ?2, ?3, NULL, 'ready', NULL, ?4)",
                params![track_id, file_version, track_gain, now_ts],
            )?;
            Ok(())
        });
    }
    Ok(Json(
        json!({ "track_id": track_id, "integrated_lufs": lufs, "status": if lufs.is_some() { "ready" } else { "unavailable" } }),
    ))
}

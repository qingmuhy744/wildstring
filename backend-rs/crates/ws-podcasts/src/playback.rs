use std::collections::HashSet;

use axum::{
    extract::{Path, Query, State},
    http::StatusCode,
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{
    episode_row_to_json, is_catalog_manager, now_iso, require_episode, require_podcast,
};

const QUEUE_CAP: usize = 5000;
const TAIL_FLOOR_SECONDS: i64 = 30;
const TAIL_CAP_SECONDS: i64 = 120;

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/podcasts/playback-settings",
            get(get_playback_settings).put(update_playback_settings),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/playback",
            get(get_podcast_playback),
        )
        .route(
            "/api/v1/podcasts/resume-mode",
            get(get_resume_mode).put(update_resume_mode),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/progress",
            get(get_episode_progress).put(update_episode_progress),
        )
        .route("/api/v1/podcasts/favorites", get(list_favorites))
        .route("/api/v1/podcasts/favorites/ids", get(list_favorite_ids))
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/favorite",
            put(set_episode_favorite),
        )
        .route("/api/v1/podcasts/queue", get(get_queue).put(update_queue))
        .route(
            "/api/v1/podcasts/queue/preferences",
            get(get_queue_preferences).put(update_queue_preferences),
        )
        .route("/api/v1/podcasts/queue/resolve", post(resolve_queue))
}

fn completion_tail_seconds(duration: i64) -> i64 {
    if duration <= 0 {
        return 0;
    }
    ((duration * 5) / 100).clamp(TAIL_FLOOR_SECONDS, TAIL_CAP_SECONDS)
}

fn stopped_in_completion_tail(position: i64, duration: i64) -> bool {
    let tail = completion_tail_seconds(duration);
    tail > 0 && duration > tail && duration - position <= tail
}

fn read_playback_settings(conn: &rusqlite::Connection, user_id: &str) -> ApiResult<Value> {
    let row: Option<(i64, i64, String, i64)> = conn
        .query_row(
            "SELECT auto_cache_current, prefetch_next, network_policy, version
             FROM podcast_playback_settings WHERE user_id = ?1",
            params![user_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    match row {
        Some((auto_cache, prefetch, policy, version)) => Ok(json!({
            "user_id": user_id,
            "auto_cache_current": auto_cache != 0,
            "prefetch_next": prefetch != 0,
            "network_policy": policy,
            "version": version,
        })),
        None => Ok(json!({
            "user_id": user_id,
            "auto_cache_current": true,
            "prefetch_next": false,
            "network_policy": "wifi",
            "version": 1,
        })),
    }
}

async fn get_playback_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state
        .db
        .read(|conn| read_playback_settings(conn, &user.id))?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct PlaybackSettingsUpdate {
    auto_cache_current: Option<bool>,
    prefetch_next: Option<bool>,
    network_policy: Option<String>,
    version: Option<i64>,
}

async fn update_playback_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<PlaybackSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    if let Some(ref p) = body.network_policy {
        if !matches!(p.as_str(), "off" | "wifi" | "any") {
            return Err(ApiError::unprocessable("invalid_network_policy"));
        }
    }
    let out = state.db.write(|conn| {
        let cur = read_playback_settings(conn, &user.id)?;
        let cur_version = cur["version"].as_i64().unwrap_or(1);
        if let Some(expected) = body.version {
            let exists: Option<i64> = conn
                .query_row(
                    "SELECT version FROM podcast_playback_settings WHERE user_id = ?1",
                    params![user.id],
                    |r| r.get(0),
                )
                .optional()?;
            let actual = exists.unwrap_or(1);
            if actual != expected {
                return Err(ApiError::conflict("podcast_playback_settings_conflict"));
            }
        }
        let auto_cache = body
            .auto_cache_current
            .unwrap_or_else(|| cur["auto_cache_current"].as_bool().unwrap_or(true));
        let prefetch = body
            .prefetch_next
            .unwrap_or_else(|| cur["prefetch_next"].as_bool().unwrap_or(false));
        let policy = body
            .network_policy
            .unwrap_or_else(|| cur["network_policy"].as_str().unwrap_or("wifi").to_string());
        conn.execute(
            "INSERT INTO podcast_playback_settings (user_id, auto_cache_current, prefetch_next, network_policy, version)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(user_id) DO UPDATE SET
               auto_cache_current = excluded.auto_cache_current,
               prefetch_next = excluded.prefetch_next,
               network_policy = excluded.network_policy,
               version = podcast_playback_settings.version + 1",
            params![user.id, auto_cache as i64, prefetch as i64, policy, cur_version],
        )?;
        read_playback_settings(conn, &user.id)
    })?;
    Ok(Json(out))
}

async fn get_podcast_playback(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT e.id, pr.position_seconds, pr.duration_seconds, pr.completed,
                    pr.version, pr.last_listened_at
             FROM podcast_episodes e
             JOIN podcast_progress pr ON pr.episode_id = e.id AND pr.user_id = ?2
             WHERE e.podcast_id = ?1
             ORDER BY pr.last_listened_at DESC",
        )?;
        let rows = stmt
            .query_map(params![podcast_id, user.id], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "position_seconds": r.get::<_, i64>(1)?,
                    "duration_seconds": r.get::<_, i64>(2)?,
                    "completed": r.get::<_, i64>(3)? != 0,
                    "version": r.get::<_, i64>(4)?,
                    "updated_at": r.get::<_, String>(5)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let latest = rows.first().cloned();
        Ok(json!({
            "podcast_id": podcast_id,
            "latest": latest,
            "items": rows,
        }))
    })?;
    Ok(Json(out))
}

async fn get_resume_mode(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let mode = state.db.read(|conn| {
        let row: Option<String> = conn
            .query_row(
                "SELECT resume_mode FROM podcast_resume_prefs WHERE user_id = ?1",
                params![user.id],
                |r| r.get(0),
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| "auto".to_string()))
    })?;
    Ok(Json(json!({ "resume_mode": mode })))
}

#[derive(Deserialize)]
struct ResumeModeUpdate {
    resume_mode: String,
}

async fn update_resume_mode(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ResumeModeUpdate>,
) -> ApiResult<Json<Value>> {
    if !matches!(body.resume_mode.as_str(), "auto" | "ask" | "restart") {
        return Err(ApiError::unprocessable("invalid_resume_mode"));
    }
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO podcast_resume_prefs (user_id, resume_mode, updated_at)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(user_id) DO UPDATE SET
               resume_mode = excluded.resume_mode,
               updated_at = excluded.updated_at",
            params![user.id, body.resume_mode, now],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "resume_mode": body.resume_mode })))
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct ProgressState {
    episode_id: String,
    version: i64,
    session_id: String,
    device_id: String,
    sequence: i64,
    position_seconds: i64,
    duration_seconds: i64,
    completed: bool,
    updated_at: Option<String>,
}

fn read_progress_state(
    conn: &rusqlite::Connection,
    user_id: &str,
    episode_id: &str,
) -> ApiResult<ProgressState> {
    let row = conn
        .query_row(
            "SELECT position_seconds, duration_seconds, completed, last_listened_at,
                    version, session_id, device_id, sequence
             FROM podcast_progress
             WHERE user_id = ?1 AND episode_id = ?2",
            params![user_id, episode_id],
            |r| {
                Ok(ProgressState {
                    episode_id: episode_id.to_string(),
                    position_seconds: r.get(0)?,
                    duration_seconds: r.get(1)?,
                    completed: r.get::<_, i64>(2)? != 0,
                    updated_at: Some(r.get(3)?),
                    version: r.get(4)?,
                    session_id: r.get(5)?,
                    device_id: r.get(6)?,
                    sequence: r.get(7)?,
                })
            },
        )
        .optional()?;
    Ok(row.unwrap_or(ProgressState {
        episode_id: episode_id.to_string(),
        version: 0,
        session_id: String::new(),
        device_id: String::new(),
        sequence: 0,
        position_seconds: 0,
        duration_seconds: 0,
        completed: false,
        updated_at: None,
    }))
}

async fn get_episode_progress(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
) -> ApiResult<Json<ProgressState>> {
    let out = state.db.read(|conn| {
        require_episode(conn, &user, &episode_id)?;
        read_progress_state(conn, &user.id, &episode_id)
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct ProgressWrite {
    session_id: String,
    device_id: String,
    base_version: i64,
    sequence: i64,
    position_seconds: i64,
    duration_seconds: i64,
    event: String,
    intent: Option<String>,
}

async fn update_episode_progress(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
    Json(body): Json<ProgressWrite>,
) -> Result<Json<ProgressState>, (StatusCode, Json<Value>)> {
    if body.session_id.trim().len() < 8
        || body.device_id.trim().is_empty()
        || body.sequence < 1
        || body.base_version < 0
        || body.position_seconds < 0
        || body.duration_seconds < 0
    {
        return Err((
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(json!({ "detail": "invalid_progress_payload" })),
        ));
    }
    if !matches!(
        body.event.as_str(),
        "play" | "progress" | "pause" | "seek" | "stop" | "ended"
    ) {
        return Err((
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(json!({ "detail": "invalid_progress_event" })),
        ));
    }

    let res = state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        let current = read_progress_state(conn, &user.id, &episode_id)?;
        let same_session =
            current.session_id == body.session_id && current.device_id == body.device_id;
        if !same_session && body.base_version != current.version {
            return Ok(Err(current));
        }
        if same_session && body.sequence <= current.sequence {
            return Ok(Ok(current));
        }
        let duration = if body.duration_seconds > 0 {
            body.duration_seconds
        } else {
            current.duration_seconds
        };
        let position = if duration > 0 {
            body.position_seconds.min(duration)
        } else {
            body.position_seconds
        };
        let finished_at_end = body.event == "ended" && (duration == 0 || position >= duration - 2);
        let finished_in_tail = matches!(body.event.as_str(), "pause" | "stop" | "ended")
            && stopped_in_completion_tail(position, duration);
        let mut completed = finished_at_end || finished_in_tail;
        if same_session
            && current.completed
            && matches!(body.event.as_str(), "pause" | "stop" | "progress")
        {
            completed = completed || position == current.position_seconds;
        }
        if body.intent.as_deref() == Some("resume") && current.completed {
            completed = true;
        }
        let now = now_iso();
        conn.execute(
            "INSERT INTO podcast_progress
             (user_id, episode_id, position_seconds, duration_seconds, completed, last_listened_at,
              version, session_id, device_id, sequence)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
             ON CONFLICT(user_id, episode_id) DO UPDATE SET
               position_seconds = excluded.position_seconds,
               duration_seconds = excluded.duration_seconds,
               completed = excluded.completed,
               last_listened_at = excluded.last_listened_at,
               version = excluded.version,
               session_id = excluded.session_id,
               device_id = excluded.device_id,
               sequence = excluded.sequence",
            params![
                user.id,
                episode_id,
                position,
                duration,
                completed as i64,
                now,
                current.version + 1,
                body.session_id,
                body.device_id,
                body.sequence,
            ],
        )?;
        Ok(Ok(read_progress_state(conn, &user.id, &episode_id)?))
    });

    match res {
        Ok(Ok(state)) => Ok(Json(state)),
        Ok(Err(current)) => Err((
            StatusCode::CONFLICT,
            Json(json!({
                "detail": {
                    "code": "podcast_progress_conflict",
                    "current": current,
                }
            })),
        )),
        Err(e) => Err((e.status(), Json(json!({ "detail": e.detail() })))),
    }
}

#[derive(Deserialize)]
struct FavQuery {
    limit: Option<usize>,
    offset: Option<usize>,
}

async fn list_favorites(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<FavQuery>,
) -> ApiResult<Json<Value>> {
    let limit = query.limit.unwrap_or(50).clamp(1, 200) as i64;
    let offset = query.offset.unwrap_or(0) as i64;
    let out = state.db.read(|conn| {
        let is_mgr = is_catalog_manager(&user);
        let total: i64 = conn.query_row(
            "SELECT COUNT(*) FROM podcast_episode_favorites f
             JOIN podcast_episodes e ON e.id = f.episode_id
             WHERE f.user_id = ?1 AND (?2 OR EXISTS (
                 SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?1 AND c.podcast_id = e.podcast_id
             ))",
            params![user.id, is_mgr],
            |r| r.get(0),
        )?;
        let mut stmt = conn.prepare(
            "SELECT f.episode_id FROM podcast_episode_favorites f
             JOIN podcast_episodes e ON e.id = f.episode_id
             WHERE f.user_id = ?1 AND (?2 OR EXISTS (
                 SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?1 AND c.podcast_id = e.podcast_id
             ))
             ORDER BY f.created_at DESC
             LIMIT ?3 OFFSET ?4",
        )?;
        let ids: Vec<String> = stmt
            .query_map(params![user.id, is_mgr, limit, offset], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        let mut items = Vec::with_capacity(ids.len());
        for id in ids {
            items.push(episode_row_to_json(conn, &user.id, &id)?);
        }
        let _ = total;
        Ok(Value::Array(items))
    })?;
    Ok(Json(out))
}

async fn list_favorite_ids(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let ids = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT episode_id FROM podcast_episode_favorites WHERE user_id = ?1 ORDER BY created_at DESC",
        )?;
        let ids: Vec<String> = stmt
            .query_map(params![user.id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(ids)
    })?;
    Ok(Json(json!({ "ids": ids })))
}

#[derive(Deserialize)]
struct FavoriteBody {
    favorite: Option<bool>,
    loved: Option<bool>,
}

impl FavoriteBody {
    fn target_state(&self) -> bool {
        self.favorite.or(self.loved).unwrap_or(true)
    }
}

async fn set_episode_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
    Json(body): Json<FavoriteBody>,
) -> ApiResult<Json<Value>> {
    let target = body.target_state();
    let now = now_iso();
    let stamp = chrono::Utc::now().timestamp_millis() as f64 / 1000.0;
    state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        if target {
            conn.execute(
                "INSERT OR IGNORE INTO podcast_episode_favorites (user_id, episode_id, created_at)
                 VALUES (?1, ?2, ?3)",
                params![user.id, episode_id, now],
            )?;
            conn.execute(
                "INSERT INTO podcast_resource_state (episode_id, protected, zero_since, version)
                 VALUES (?1, 0, NULL, 1)
                 ON CONFLICT(episode_id) DO UPDATE SET zero_since = NULL",
                params![episode_id],
            )?;
        } else {
            conn.execute(
                "DELETE FROM podcast_episode_favorites WHERE user_id = ?1 AND episode_id = ?2",
                params![user.id, episode_id],
            )?;
            conn.execute(
                "UPDATE podcast_resource_state
                 SET zero_since = COALESCE(zero_since, ?1)
                 WHERE episode_id = ?2
                   AND NOT EXISTS (SELECT 1 FROM podcast_resource_refs WHERE episode_id = ?2)
                   AND NOT EXISTS (SELECT 1 FROM podcast_episode_favorites WHERE episode_id = ?2)",
                params![stamp, episode_id],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(json!({
        "episode_id": episode_id,
        "favorite": target,
        "loved": target,
    })))
}

type QueueRow = (Vec<Value>, i64, String, Option<String>, String);

fn read_queue_row(conn: &rusqlite::Connection, user_id: &str) -> ApiResult<QueueRow> {
    let row: Option<(String, i64, String, String, String)> = conn
        .query_row(
            "SELECT items_json, version, device_id, updated_at, notice
             FROM podcast_queue_state WHERE user_id = ?1",
            params![user_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()?;
    match row {
        Some((items_json, version, device_id, updated_at, notice)) => {
            let items: Vec<Value> = serde_json::from_str(&items_json).unwrap_or_default();
            Ok((items, version, device_id, Some(updated_at), notice))
        }
        None => Ok((Vec::new(), 0, String::new(), None, String::new())),
    }
}

async fn get_queue(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let (items, version, device_id, updated_at, notice) = read_queue_row(conn, &user.id)?;
        Ok(json!({
            "version": version,
            "device_id": device_id,
            "items": items,
            "updated_at": updated_at,
            "notice": notice,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct QueueWriteBody {
    base_version: Option<i64>,
    version: Option<i64>,
    device_id: Option<String>,
    items: Vec<Value>,
}

async fn update_queue(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<QueueWriteBody>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    if body.items.len() > QUEUE_CAP {
        return Err((
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(json!({ "detail": "queue_full" })),
        ));
    }
    let res = state.db.write(|conn| {
        let (cur_items, cur_version, cur_device, cur_updated, cur_notice) =
            read_queue_row(conn, &user.id)?;
        let expected = body.base_version.or(body.version);
        if let Some(exp) = expected {
            if exp != cur_version {
                return Ok(Err(json!({
                    "code": "podcast_queue_conflict",
                    "current": {
                        "version": cur_version,
                        "device_id": cur_device,
                        "items": cur_items,
                        "updated_at": cur_updated,
                        "notice": cur_notice,
                    }
                })));
            }
        }
        let mut seen = HashSet::new();
        let mut cleaned = Vec::new();
        for item in &body.items {
            let Some(eid) = item.get("episode_id").and_then(Value::as_str) else {
                continue;
            };
            if seen.insert(eid.to_string()) && require_episode(conn, &user, eid).is_ok() {
                cleaned.push(item.clone());
            }
        }
        let next_version = cur_version + 1;
        let device_id = body.device_id.unwrap_or_default();
        let now = now_iso();
        let items_json = serde_json::to_string(&cleaned)?;
        conn.execute(
            "INSERT INTO podcast_queue_state (user_id, items_json, version, device_id, updated_at, notice)
             VALUES (?1, ?2, ?3, ?4, ?5, '')
             ON CONFLICT(user_id) DO UPDATE SET
               items_json = excluded.items_json,
               version = excluded.version,
               device_id = excluded.device_id,
               updated_at = excluded.updated_at,
               notice = ''",
            params![user.id, items_json, next_version, device_id, now],
        )?;
        Ok(Ok(json!({
            "version": next_version,
            "device_id": device_id,
            "items": cleaned,
            "updated_at": now,
            "notice": "",
        })))
    });
    match res {
        Ok(Ok(val)) => Ok(Json(val)),
        Ok(Err(conflict)) => Err((StatusCode::CONFLICT, Json(json!({ "detail": conflict })))),
        Err(e) => Err((e.status(), Json(json!({ "detail": e.detail() })))),
    }
}

async fn get_queue_preferences(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let global_row: Option<(String, i64, i64)> = conn
            .query_row(
                "SELECT action, auto_limit, auto_continue
                 FROM podcast_queue_prefs WHERE user_id = ?1 AND podcast_id = ''",
                params![user.id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (default_action, auto_limit, auto_continue) =
            global_row.unwrap_or_else(|| ("queue_last".to_string(), 3, 1));
        let mut stmt = conn.prepare(
            "SELECT podcast_id, action, auto_limit, episode_order, skip_completed, auto_continue
             FROM podcast_queue_prefs WHERE user_id = ?1 AND podcast_id <> ''",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, i64>(4)? != 0,
                r.get::<_, i64>(5)? != 0,
            ))
        })?;
        let mut shows = serde_json::Map::new();
        for row in rows {
            let (pid, action, lim, order, skip, cont) = row?;
            shows.insert(
                pid,
                json!({
                    "action": action,
                    "auto_limit": lim,
                    "order": order,
                    "skip_completed": skip,
                    "auto_continue": cont,
                }),
            );
        }
        Ok(json!({
            "default_action": default_action,
            "auto_limit": auto_limit,
            "auto_continue": auto_continue != 0,
            "shows": shows,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct QueuePrefsUpdate {
    podcast_id: Option<String>,
    action: Option<String>,
    auto_limit: Option<i64>,
    episode_order: Option<String>,
    skip_completed: Option<bool>,
    auto_continue: Option<bool>,
}

async fn update_queue_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<QueuePrefsUpdate>,
) -> ApiResult<Json<Value>> {
    let pid = body.podcast_id.unwrap_or_default();
    let action = body.action.unwrap_or_else(|| "inbox".to_string());
    let order = body.episode_order.unwrap_or_else(|| "follow".to_string());
    let auto_limit = body.auto_limit.unwrap_or(3).clamp(0, 100);
    let skip_completed = body.skip_completed.unwrap_or(true);
    let auto_continue = body.auto_continue.unwrap_or(true);
    state.db.write(|conn| {
        if !pid.is_empty() {
            require_podcast(conn, &user, &pid)?;
        }
        conn.execute(
            "INSERT INTO podcast_queue_prefs (user_id, podcast_id, action, auto_limit, episode_order, skip_completed, auto_continue)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(user_id, podcast_id) DO UPDATE SET
               action = excluded.action,
               auto_limit = excluded.auto_limit,
               episode_order = excluded.episode_order,
               skip_completed = excluded.skip_completed,
               auto_continue = excluded.auto_continue",
            params![user.id, pid, action, auto_limit, order, skip_completed as i64, auto_continue as i64],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "podcast_id": pid,
        "action": action,
        "auto_limit": auto_limit,
        "episode_order": order,
        "skip_completed": skip_completed,
        "auto_continue": auto_continue,
    })))
}

#[derive(Deserialize)]
struct QueueResolveBody {
    episode_ids: Option<Vec<String>>,
}

async fn resolve_queue(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<QueueResolveBody>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let ids: Vec<String> = match body.episode_ids {
            Some(ids) => ids,
            None => {
                let (items, _, _, _, _) = read_queue_row(conn, &user.id)?;
                items
                    .iter()
                    .filter_map(|v| {
                        v.get("episode_id")
                            .and_then(Value::as_str)
                            .map(String::from)
                    })
                    .collect()
            }
        };
        let mut resolved = Vec::new();
        let mut missing = Vec::new();
        for id in ids {
            if require_episode(conn, &user, &id).is_ok() {
                if let Ok(ep) = episode_row_to_json(conn, &user.id, &id) {
                    resolved.push(ep);
                    continue;
                }
            }
            missing.push(id);
        }
        Ok(json!({
            "items": resolved,
            "episodes": resolved,
            "missing": missing,
        }))
    })?;
    Ok(Json(out))
}

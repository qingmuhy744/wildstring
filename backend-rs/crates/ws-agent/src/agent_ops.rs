use axum::{
    extract::{Path, Query, State},
    http::StatusCode,
    routing::{get, patch, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;
use ws_core::auth::AuthUser;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{future_iso, now_iso, page, parse_pagination, random_token, sha256_hex, Actor};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/agent/notifications", get(list_notifications))
        .route("/api/v1/agent/notifications/read", post(read_notifications))
        .route("/api/v1/agent/notifications/read-all", post(read_all_notifications))
        .route(
            "/api/v1/agent/notification-preferences",
            get(get_notification_preferences).put(put_notification_preferences),
        )
        .route(
            "/api/v1/agent/telegram-targets",
            get(list_telegram_targets).post(create_telegram_target),
        )
        .route(
            "/api/v1/agent/telegram-targets/{identity}",
            patch(update_telegram_target).delete(delete_telegram_target),
        )
        .route(
            "/api/v1/agent/telegram-targets/{identity}/verify-send",
            post(telegram_verify_send),
        )
        .route(
            "/api/v1/agent/telegram-targets/{identity}/verify",
            post(telegram_verify),
        )
        .route(
            "/api/v1/agent/telegram-targets/{identity}/test",
            post(telegram_test),
        )
        .route("/api/v1/agent/deliveries", get(list_deliveries))
        .route(
            "/api/v1/agent/deliveries/{identity}/retry",
            post(retry_delivery),
        )
        .route("/api/v1/agent/tasks", get(list_tasks).post(create_task))
        .route("/api/v1/agent/tasks/{identity}", get(get_task))
        .route("/api/v1/agent/tasks/{identity}/cancel", post(cancel_task))
        .route("/api/v1/agent/tasks/{identity}/resume", post(resume_task))
        .route(
            "/api/v1/agent/schedules",
            get(list_schedules).post(create_schedule),
        )
        .route(
            "/api/v1/agent/schedules/{identity}",
            patch(update_schedule).delete(delete_schedule),
        )
        .route(
            "/api/v1/agent/search-settings",
            get(get_search_settings).put(put_search_settings),
        )
        .route("/api/v1/agent/search-settings/test", post(test_search_settings))
}

#[derive(Deserialize, Default)]
struct PageQuery {
    limit: Option<usize>,
    offset: Option<usize>,
}

// --- Notifications ---

async fn list_notifications(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT n.id, e.kind, e.title, e.summary, e.severity, n.read_at, n.created_at, n.version
             FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
             WHERE n.user_id=?1 ORDER BY n.created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "kind": r.get::<_, String>(1)?,
                "title": r.get::<_, String>(2)?,
                "summary": r.get::<_, String>(3)?,
                "severity": r.get::<_, String>(4)?,
                "read_at": r.get::<_, Option<String>>(5)?,
                "created_at": r.get::<_, String>(6)?,
                "version": r.get::<_, i64>(7)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct ReadIdsBody {
    #[serde(default)]
    ids: Vec<String>,
}

async fn read_notifications(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ReadIdsBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let updated = state.db.write(|conn| {
        let mut count = 0usize;
        for id in &body.ids {
            count += conn.execute(
                "UPDATE agent_notifications SET read_at=?1, version=version+1 WHERE id=?2 AND user_id=?3 AND read_at IS NULL",
                params![now, id, actor.user_id()],
            )?;
        }
        Ok(count)
    })?;
    Ok(Json(json!({ "ok": true, "updated": updated })))
}

async fn read_all_notifications(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let updated = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_notifications SET read_at=?1, version=version+1 WHERE user_id=?2 AND read_at IS NULL",
            params![now, actor.user_id()],
        )?)
    })?;
    Ok(Json(json!({ "ok": true, "updated": updated })))
}

async fn get_notification_preferences(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let raw: Option<String> = state.db.read(|conn| {
        conn.query_row(
            "SELECT value FROM agent_preferences WHERE user_id=?1",
            params![actor.user_id()],
            |r| r.get(0),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let val = raw
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .and_then(|v| v.get("notifications").cloned())
        .unwrap_or_else(|| json!({ "in_app": true, "telegram": false }));
    Ok(Json(val))
}

async fn put_notification_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    state.db.write(|conn| {
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM agent_preferences WHERE user_id=?1",
                params![actor.user_id()],
                |r| r.get(0),
            )
            .optional()?;
        let mut parsed: Value = raw
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_else(|| json!({}));
        if let Some(obj) = parsed.as_object_mut() {
            obj.insert("notifications".to_string(), body.clone());
        }
        conn.execute(
            "INSERT INTO agent_preferences (user_id, value) VALUES (?1, ?2)
             ON CONFLICT(user_id) DO UPDATE SET value=excluded.value",
            params![actor.user_id(), parsed.to_string()],
        )?;
        Ok(())
    })?;
    Ok(Json(body))
}

// --- Telegram Targets ---

async fn list_telegram_targets(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, chat_id, topic_id, proxy_mode, enabled, verified, version, created_at
             FROM agent_telegram_targets WHERE user_id=?1 AND deleted_at IS NULL ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(1)?,
                "chat_id": r.get::<_, String>(2)?,
                "topic_id": r.get::<_, Option<i64>>(3)?,
                "proxy_mode": r.get::<_, String>(4)?,
                "enabled": r.get::<_, i64>(5)? != 0,
                "verified": r.get::<_, i64>(6)? != 0,
                "version": r.get::<_, i64>(7)?,
                "created_at": r.get::<_, String>(8)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct CreateTelegramBody {
    name: String,
    chat_id: String,
    #[serde(default)]
    topic_id: Option<i64>,
    #[serde(default = "default_proxy_mode")]
    proxy_mode: String,
    #[serde(default)]
    bot_token: String,
}
fn default_proxy_mode() -> String {
    "direct".to_string()
}

async fn create_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateTelegramBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    let secret_ref = format!("tg:{id}:{}", sha256_hex(&body.bot_token).chars().take(12).collect::<String>());
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_telegram_targets (id, user_id, name, chat_id, topic_id, secret_ref, proxy_mode, enabled, verified, version, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0, 0, 1, ?8)",
            params![id, actor.user_id(), body.name.trim(), body.chat_id.trim(), body.topic_id, secret_ref, body.proxy_mode, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "name": body.name.trim(),
            "chat_id": body.chat_id.trim(),
            "topic_id": body.topic_id,
            "proxy_mode": body.proxy_mode,
            "enabled": false,
            "verified": false,
            "version": 1,
            "created_at": now,
        })),
    ))
}

#[derive(Deserialize)]
struct UpdateTelegramBody {
    #[serde(default)]
    enabled: bool,
}

async fn update_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<UpdateTelegramBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_telegram_targets SET enabled=?1, version=version+1 WHERE id=?2 AND user_id=?3 AND deleted_at IS NULL",
            params![if body.enabled { 1i64 } else { 0i64 }, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("telegram_target_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity, "enabled": body.enabled })))
}

async fn delete_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_telegram_targets SET deleted_at=?1, enabled=0 WHERE id=?2 AND user_id=?3 AND deleted_at IS NULL",
            params![now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("telegram_target_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn telegram_verify_send(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let code = random_token("", 3).to_uppercase();
    let hash = sha256_hex(&code);
    let expires = future_iso(600);
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_telegram_targets SET challenge_hash=?1, challenge_expires_at=?2, challenge_attempts=0 WHERE id=?3 AND user_id=?4 AND deleted_at IS NULL",
            params![hash, expires, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("telegram_target_not_found"));
    }
    Ok(Json(json!({ "ok": true, "sent": true, "expires_at": expires })))
}

#[derive(Deserialize)]
struct VerifyBody {
    code: String,
}

async fn telegram_verify(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<VerifyBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let candidate = sha256_hex(body.code.trim().to_uppercase().as_str());
    let stored: Option<Option<String>> = state.db.read(|conn| {
        conn.query_row(
            "SELECT challenge_hash FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
            params![identity, actor.user_id()],
            |r| r.get(0),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some(Some(expected)) = stored else {
        return Err(ApiError::bad_request("verification_not_started"));
    };
    if expected != candidate {
        return Err(ApiError::bad_request("verification_code_invalid"));
    }
    state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_telegram_targets SET verified=1, enabled=1, challenge_hash=NULL, version=version+1 WHERE id=?1",
            params![identity],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "verified": true })))
}

async fn telegram_test(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let verified: Option<i64> = state.db.read(|conn| {
        conn.query_row(
            "SELECT verified FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
            params![identity, actor.user_id()],
            |r| r.get(0),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    match verified {
        None => Err(ApiError::not_found("telegram_target_not_found")),
        Some(0) => Err(ApiError::conflict("telegram_target_unverified")),
        Some(_) => Ok(Json(json!({ "ok": true, "scope": "target_delivery" }))),
    }
}

// --- Deliveries ---

async fn list_deliveries(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT d.id, d.event_id, d.target_id, d.status, d.attempt, d.next_attempt_at, d.error_code, d.trace_id
             FROM agent_deliveries d JOIN agent_telegram_targets t ON t.id=d.target_id
             WHERE t.user_id=?1 ORDER BY d.next_attempt_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "event_id": r.get::<_, String>(1)?,
                "target_id": r.get::<_, String>(2)?,
                "status": r.get::<_, String>(3)?,
                "attempt": r.get::<_, i64>(4)?,
                "next_attempt_at": r.get::<_, String>(5)?,
                "error_code": r.get::<_, Option<String>>(6)?,
                "trace_id": r.get::<_, String>(7)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

async fn retry_delivery(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_deliveries SET status='queued', next_attempt_at=?1, error_code=NULL
             WHERE id=?2 AND target_id IN (SELECT id FROM agent_telegram_targets WHERE user_id=?3)",
            params![now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("delivery_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity, "status": "queued" })))
}

// --- Tasks ---

async fn list_tasks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, status, stage, parameters, counts, version, created_at, updated_at, trace_id
             FROM agent_tasks WHERE user_id=?1 ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "status": r.get::<_, String>(1)?,
                "stage": r.get::<_, String>(2)?,
                "parameters": serde_json::from_str::<Value>(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!({})),
                "counts": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or_else(|_| json!({})),
                "version": r.get::<_, i64>(5)?,
                "created_at": r.get::<_, String>(6)?,
                "updated_at": r.get::<_, String>(7)?,
                "trace_id": r.get::<_, String>(8)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

async fn create_task(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let id = Uuid::new_v4().to_string();
    let trace_id = Uuid::new_v4().simple().to_string();
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_tasks (id, user_id, auth_version, status, stage, parameters, created_at, updated_at, trace_id)
             VALUES (?1, ?2, ?3, 'queued', 'queued', ?4, ?5, ?5, ?6)",
            params![id, actor.user_id(), actor.user.version, body.to_string(), now, trace_id],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "status": "queued",
            "stage": "queued",
            "parameters": body,
            "created_at": now,
            "updated_at": now,
            "trace_id": trace_id,
        })),
    ))
}

async fn get_task(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let row = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, status, stage, parameters, counts, results, version, created_at, updated_at, trace_id
             FROM agent_tasks WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "status": r.get::<_, String>(1)?,
                    "stage": r.get::<_, String>(2)?,
                    "parameters": serde_json::from_str::<Value>(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!({})),
                    "counts": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or_else(|_| json!({})),
                    "results": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!([])),
                    "version": r.get::<_, i64>(6)?,
                    "created_at": r.get::<_, String>(7)?,
                    "updated_at": r.get::<_, String>(8)?,
                    "trace_id": r.get::<_, String>(9)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("task_not_found"))
    })?;
    Ok(Json(row))
}

async fn cancel_task(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_tasks SET status='cancelled', cancel_requested=1, updated_at=?1, version=version+1 WHERE id=?2 AND user_id=?3",
            params![now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("task_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity, "status": "cancelled" })))
}

async fn resume_task(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_tasks SET status='queued', cancel_requested=0, updated_at=?1, version=version+1 WHERE id=?2 AND user_id=?3",
            params![now, identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("task_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity, "status": "queued" })))
}

// --- Schedules ---

async fn list_schedules(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<PageQuery>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let (limit, offset) = parse_pagination(q.limit, q.offset, 50, 100);
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, enabled, interval_hours, timezone, parameters, next_run_at, version, created_at
             FROM agent_schedules WHERE user_id=?1 ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![actor.user_id()], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(1)?,
                "enabled": r.get::<_, i64>(2)? != 0,
                "interval_hours": r.get::<_, i64>(3)?,
                "timezone": r.get::<_, String>(4)?,
                "parameters": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!({})),
                "next_run_at": r.get::<_, String>(6)?,
                "version": r.get::<_, i64>(7)?,
                "created_at": r.get::<_, String>(8)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(page(items, limit, offset)))
}

#[derive(Deserialize)]
struct ScheduleBody {
    name: String,
    #[serde(default)]
    enabled: bool,
    #[serde(default = "default_interval")]
    interval_hours: i64,
    #[serde(default = "default_tz")]
    timezone: String,
    #[serde(default)]
    parameters: Value,
}
fn default_interval() -> i64 {
    24
}
fn default_tz() -> String {
    "UTC".to_string()
}

async fn create_schedule(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ScheduleBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    let hours = body.interval_hours.clamp(1, 720);
    let next_run = future_iso(hours * 3600);
    let params_val = if body.parameters.is_null() { json!({}) } else { body.parameters };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_schedules (id, user_id, name, enabled, interval_hours, timezone, parameters, next_run_at, version, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 1, ?9)",
            params![id, actor.user_id(), body.name.trim(), if body.enabled { 1i64 } else { 0i64 }, hours, body.timezone, params_val.to_string(), next_run, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "name": body.name.trim(),
            "enabled": body.enabled,
            "interval_hours": hours,
            "timezone": body.timezone,
            "parameters": params_val,
            "next_run_at": next_run,
            "version": 1,
            "created_at": now,
        })),
    ))
}

async fn update_schedule(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<ScheduleBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let hours = body.interval_hours.clamp(1, 720);
    let params_val = if body.parameters.is_null() { json!({}) } else { body.parameters };
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "UPDATE agent_schedules SET name=?1, enabled=?2, interval_hours=?3, timezone=?4, parameters=?5, version=version+1
             WHERE id=?6 AND user_id=?7",
            params![body.name.trim(), if body.enabled { 1i64 } else { 0i64 }, hours, body.timezone, params_val.to_string(), identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("schedule_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn delete_schedule(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let n = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM agent_schedules WHERE id=?1 AND user_id=?2",
            params![identity, actor.user_id()],
        )?)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("schedule_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": identity })))
}

// --- Search Settings ---

async fn get_search_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let val = state.db.read(|conn| {
        let row: Option<(String, i64, i64, i64)> = conn
            .query_row(
                "SELECT provider, enabled, daily_budget, version FROM agent_search_settings WHERE user_id=?1",
                params![actor.user_id()],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        Ok(match row {
            Some((provider, enabled, daily_budget, version)) => json!({
                "provider": provider,
                "enabled": enabled != 0,
                "daily_budget": daily_budget,
                "version": version,
            }),
            None => json!({ "provider": "none", "enabled": false, "daily_budget": 100, "version": 1 }),
        })
    })?;
    Ok(Json(val))
}

#[derive(Deserialize)]
struct SearchSettingsBody {
    #[serde(default = "default_provider")]
    provider: String,
    #[serde(default)]
    enabled: bool,
    #[serde(default = "default_search_budget")]
    daily_budget: i64,
}
fn default_provider() -> String {
    "none".to_string()
}
fn default_search_budget() -> i64 {
    100
}

async fn put_search_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SearchSettingsBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_search_settings (user_id, provider, enabled, daily_budget, version)
             VALUES (?1, ?2, ?3, ?4, 1)
             ON CONFLICT(user_id) DO UPDATE SET provider=excluded.provider, enabled=excluded.enabled, daily_budget=excluded.daily_budget, version=agent_search_settings.version+1",
            params![actor.user_id(), body.provider, if body.enabled { 1i64 } else { 0i64 }, body.daily_budget.clamp(1, 10_000)],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "provider": body.provider,
        "enabled": body.enabled,
        "daily_budget": body.daily_budget.clamp(1, 10_000),
    })))
}

async fn test_search_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let _actor = Actor::from_auth(&state, user, true)?;
    Ok(Json(json!({ "ok": true, "results": [] })))
}

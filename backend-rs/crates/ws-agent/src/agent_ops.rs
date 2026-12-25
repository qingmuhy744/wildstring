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

use crate::common::{future_iso, now_iso, page, parse_pagination, sha256_hex, Actor};
use crate::secrets::{delete_secret, put_secret};
use crate::worker::send_telegram_raw;
use rand::Rng;
use subtle::ConstantTimeEq;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/agent/notifications", get(list_notifications))
        .route("/api/v1/agent/notifications/read", post(read_notifications))
        .route(
            "/api/v1/agent/notifications/read-all",
            post(read_all_notifications),
        )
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
        .route(
            "/api/v1/agent/search-settings/test",
            post(test_search_settings),
        )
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
    let out = state.db.read(|conn| {
        let watermark: i64 = conn
            .query_row(
                "SELECT COALESCE(MAX(seq), 0) FROM agent_notification_changes WHERE user_id=?1",
                params![actor.user_id()],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let total: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM agent_notifications WHERE user_id=?1",
                params![actor.user_id()],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let unread: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM agent_notifications WHERE user_id=?1 AND read_at IS NULL",
                params![actor.user_id()],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let mut stmt = conn.prepare(
            "SELECT n.id, n.event_id, e.kind, e.title, e.summary, e.severity,
                    e.task_id, e.draft_id, e.trace_id, e.counts, e.actions,
                    n.read_at, n.version, n.created_at,
                    d.status, d.version, d.kind,
                    CASE WHEN d.status='applied' AND d.revert_values IS NOT NULL THEN 1 ELSE 0 END
             FROM agent_notifications n
             JOIN agent_events e ON e.id = n.event_id
             LEFT JOIN agent_drafts d ON d.id = e.draft_id
             WHERE n.user_id=?1
             ORDER BY n.created_at DESC, n.id DESC
             LIMIT ?2 OFFSET ?3",
        )?;
        let items: Vec<Value> = stmt
            .query_map(params![actor.user_id(), limit as i64, offset as i64], |r| {
                let task_id: Option<String> = r.get(6)?;
                let draft_id: Option<String> = r.get(7)?;
                let counts: Value = r
                    .get::<_, String>(9)
                    .ok()
                    .and_then(|s| serde_json::from_str(&s).ok())
                    .unwrap_or_else(|| json!({}));
                let actions: Value = r
                    .get::<_, String>(10)
                    .ok()
                    .and_then(|s| serde_json::from_str(&s).ok())
                    .unwrap_or_else(|| json!([]));
                let detail_route = if let Some(ref did) = draft_id {
                    format!("drafts/{did}")
                } else if let Some(ref tid) = task_id {
                    format!("tasks/{tid}")
                } else {
                    "notifications".to_string()
                };
                let draft_revertible = draft_id.is_some() && r.get::<_, i64>(17)? != 0;
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "event_id": r.get::<_, String>(1)?,
                    "event_type": r.get::<_, String>(2)?,
                    "title": r.get::<_, String>(3)?,
                    "summary": r.get::<_, String>(4)?,
                    "severity": r.get::<_, String>(5)?,
                    "task_id": task_id,
                    "draft_id": draft_id,
                    "trace_id": r.get::<_, String>(8)?,
                    "counts": counts,
                    "actions": actions,
                    "read_at": r.get::<_, Option<String>>(11)?,
                    "version": r.get::<_, i64>(12)?,
                    "created_at": r.get::<_, String>(13)?,
                    "draft_status": r.get::<_, Option<String>>(14)?,
                    "draft_version": r.get::<_, Option<i64>>(15)?,
                    "draft_kind": r.get::<_, Option<String>>(16)?,
                    "draft_revertible": draft_revertible,
                    "detail_route": detail_route,
                }))
            })?
            .filter_map(Result::ok)
            .collect();
        let prefix = &sha256_hex(actor.user_id())[..12];
        Ok(json!({
            "items": items,
            "total": total,
            "limit": limit,
            "offset": offset,
            "next_cursor": format!("{prefix}:{watermark}"),
            "unread_count": unread,
            "high_watermark": watermark,
        }))
    })?;
    Ok(Json(out))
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
    let parsed: Value = raw
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .unwrap_or_else(|| json!({}));
    Ok(Json(json!({
        "telegram_enabled": parsed.get("telegram_enabled").and_then(Value::as_bool).unwrap_or(false),
        "event_types": parsed.get("event_types").cloned().unwrap_or_else(|| json!([])),
        "min_severity": parsed.get("min_severity").and_then(Value::as_str).unwrap_or("info"),
        "quiet_start": parsed.get("quiet_start").cloned().unwrap_or(Value::Null),
        "quiet_end": parsed.get("quiet_end").cloned().unwrap_or(Value::Null),
        "timezone": parsed.get("timezone").and_then(Value::as_str).unwrap_or("Asia/Shanghai"),
    })))
}

async fn put_notification_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let saved = state.db.write(|conn| {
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
        let telegram_enabled = body
            .get("telegram_enabled")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let event_types = body
            .get("event_types")
            .cloned()
            .unwrap_or_else(|| json!([]));
        let min_severity = body
            .get("min_severity")
            .and_then(Value::as_str)
            .unwrap_or("info");
        let quiet_start = body.get("quiet_start").cloned().unwrap_or(Value::Null);
        let quiet_end = body.get("quiet_end").cloned().unwrap_or(Value::Null);
        let timezone = body
            .get("timezone")
            .and_then(Value::as_str)
            .unwrap_or("Asia/Shanghai");
        if let Some(obj) = parsed.as_object_mut() {
            obj.insert("telegram_enabled".to_string(), json!(telegram_enabled));
            obj.insert("event_types".to_string(), event_types.clone());
            obj.insert("min_severity".to_string(), json!(min_severity));
            obj.insert("quiet_start".to_string(), quiet_start.clone());
            obj.insert("quiet_end".to_string(), quiet_end.clone());
            obj.insert("timezone".to_string(), json!(timezone));
        }
        conn.execute(
            "INSERT INTO agent_preferences (user_id, value) VALUES (?1, ?2)
             ON CONFLICT(user_id) DO UPDATE SET value=excluded.value",
            params![actor.user_id(), parsed.to_string()],
        )?;
        if !telegram_enabled {
            conn.execute(
                "UPDATE agent_deliveries SET status='cancelled', error_code='subscription_disabled'
                 WHERE status IN ('queued', 'retry_wait')
                   AND target_id IN (SELECT id FROM agent_telegram_targets WHERE user_id=?1)",
                params![actor.user_id()],
            )?;
        }
        Ok(json!({
            "telegram_enabled": telegram_enabled,
            "event_types": event_types,
            "min_severity": min_severity,
            "quiet_start": quiet_start,
            "quiet_end": quiet_end,
            "timezone": timezone,
        }))
    })?;
    Ok(Json(saved))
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
    "inherit".to_string()
}

async fn create_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateTelegramBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let actor = Actor::from_auth(&state, user, true)?;
    let chat_id = body.chat_id.trim();
    if chat_id.starts_with('-') && !actor.user.role.is_owner() {
        return Err(ApiError::forbidden("admin_required"));
    }
    let id = Uuid::new_v4().to_string();
    let now = now_iso();
    let secret_ref = put_secret(&state.config.data_dir, &id, body.bot_token.trim())?;
    let db_res = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_telegram_targets (id, user_id, name, chat_id, topic_id, secret_ref, proxy_mode, enabled, verified, version, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0, 0, 1, ?8)",
            params![id, actor.user_id(), body.name.trim(), chat_id, body.topic_id, secret_ref, body.proxy_mode, now],
        )?;
        Ok(())
    });
    if let Err(err) = db_res {
        delete_secret(&state.config.data_dir, Some(&secret_ref));
        return Err(err);
    }
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "name": body.name.trim(),
            "chat_id": chat_id,
            "topic_id": body.topic_id,
            "proxy_mode": body.proxy_mode,
            "enabled": false,
            "verified": false,
            "has_token": !body.bot_token.trim().is_empty(),
            "version": 1,
            "created_at": now,
        })),
    ))
}

#[derive(Deserialize)]
struct UpdateTelegramBody {
    #[serde(default)]
    enabled: bool,
    #[serde(default)]
    version: Option<i64>,
}

async fn update_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<UpdateTelegramBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let row: Option<(i64, i64)> = state.db.read(|conn| {
        conn.query_row(
            "SELECT verified, version FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
            params![identity, actor.user_id()],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((verified, version)) = row else {
        return Err(ApiError::not_found("telegram_target_not_found"));
    };
    if let Some(req_ver) = body.version {
        if req_ver != version {
            return Err(ApiError::conflict("telegram_target_version_conflict"));
        }
    }
    if body.enabled && verified == 0 {
        return Err(ApiError::conflict("telegram_target_unverified"));
    }
    state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_telegram_targets SET enabled=?1, version=version+1 WHERE id=?2 AND user_id=?3 AND deleted_at IS NULL",
            params![if body.enabled { 1i64 } else { 0i64 }, identity, actor.user_id()],
        )?;
        conn.execute(
            "UPDATE agent_deliveries SET status='cancelled', error_code='target_changed'
             WHERE target_id=?1 AND status IN ('queued', 'retry_wait')",
            params![identity],
        )?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "id": identity, "enabled": body.enabled, "version": version + 1 }),
    ))
}

async fn delete_telegram_target(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let now = now_iso();
    let secret_ref: String = state.db.write(|conn| {
        let row: Option<String> = conn
            .query_row(
                "SELECT secret_ref FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
                params![identity, actor.user_id()],
                |r| r.get(0),
            )
            .optional()?;
        let Some(sr) = row else {
            return Err(ApiError::not_found("telegram_target_not_found"));
        };
        conn.execute(
            "UPDATE agent_telegram_targets SET deleted_at=?1, enabled=0, version=version+1 WHERE id=?2",
            params![now, identity],
        )?;
        conn.execute(
            "UPDATE agent_deliveries SET status='cancelled', error_code='target_deleted'
             WHERE target_id=?1 AND status IN ('queued', 'retry_wait')",
            params![identity],
        )?;
        Ok(sr)
    })?;
    delete_secret(&state.config.data_dir, Some(&secret_ref));
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn telegram_verify_send(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    type TelegramVerifyRow = (String, Option<i64>, String, i64, Option<String>);
    let target: Option<TelegramVerifyRow> = state.db.read(|conn| {
        conn.query_row(
            "SELECT chat_id, topic_id, secret_ref, version, challenge_expires_at
             FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
            params![identity, actor.user_id()],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((chat_id, topic_id, secret_ref, version, expires_prev)) = target else {
        return Err(ApiError::not_found("telegram_target_not_found"));
    };
    let rate_limit_floor = future_iso(540);
    if expires_prev
        .as_deref()
        .is_some_and(|e| e > rate_limit_floor.as_str())
    {
        return Err(ApiError::too_many_requests(
            "telegram_verification_rate_limited",
        ));
    }
    let code = format!("{:06}", rand::thread_rng().gen_range(0..1_000_000u32));
    let verify_text = format!("撒野目标验证：{code}\n10 分钟内在站内设置填写，勿转发验证码。");
    let message_id = send_telegram_raw(&state, &secret_ref, &chat_id, topic_id, &verify_text)
        .await
        .map_err(|fail| {
            crate::common::bad_gateway(
                fail.error_code
                    .unwrap_or_else(|| "telegram_verification_send_failed".to_string()),
            )
        })?;
    let hash = sha256_hex(&code);
    let expires = future_iso(600);
    state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_telegram_targets SET challenge_hash=?1, challenge_expires_at=?2, challenge_attempts=0
             WHERE id=?3 AND version=?4",
            params![hash, expires, identity, version],
        )?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "sent": true, "message_id": message_id, "expires_in": 600, "expires_at": expires }),
    ))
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
    let candidate = sha256_hex(body.code.trim());
    let now = now_iso();
    let valid = state.db.write(|conn| {
        let row: Option<(Option<String>, Option<String>, i64)> = conn
            .query_row(
                "SELECT challenge_hash, challenge_expires_at, challenge_attempts
                 FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
                params![identity, actor.user_id()],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let Some((challenge_hash, challenge_expires_at, attempts)) = row else {
            return Err(ApiError::not_found("telegram_target_not_found"));
        };
        let is_ok = challenge_hash
            .as_deref()
            .is_some_and(|h| bool::from(h.as_bytes().ct_eq(candidate.as_bytes())))
            && challenge_expires_at.as_deref().is_some_and(|e| e > now.as_str())
            && attempts < 5;
        if is_ok {
            conn.execute(
                "UPDATE agent_telegram_targets SET verified=1, enabled=1, challenge_hash=NULL, challenge_expires_at=NULL, version=version+1 WHERE id=?1",
                params![identity],
            )?;
        } else {
            conn.execute(
                "UPDATE agent_telegram_targets SET challenge_attempts=challenge_attempts+1 WHERE id=?1",
                params![identity],
            )?;
        }
        Ok(is_ok)
    })?;
    if !valid {
        return Err(ApiError::bad_request("telegram_verification_invalid"));
    }
    Ok(Json(json!({ "ok": true, "verified": true })))
}

async fn telegram_test(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let target: Option<(String, Option<i64>, String, i64)> = state.db.read(|conn| {
        conn.query_row(
            "SELECT chat_id, topic_id, secret_ref, verified
             FROM agent_telegram_targets WHERE id=?1 AND user_id=?2 AND deleted_at IS NULL",
            params![identity, actor.user_id()],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((chat_id, topic_id, secret_ref, verified)) = target else {
        return Err(ApiError::not_found("telegram_target_not_found"));
    };
    if verified == 0 {
        return Err(ApiError::conflict("telegram_target_unverified"));
    }
    let test_text = "撒野通知测试：目标已验证。此消息不代表任何任务已完成。";
    let message_id = send_telegram_raw(&state, &secret_ref, &chat_id, topic_id, test_text)
        .await
        .map_err(|fail| {
            crate::common::bad_gateway(
                fail.error_code
                    .unwrap_or_else(|| "telegram_test_failed".to_string()),
            )
        })?;
    Ok(Json(
        json!({ "ok": true, "message_id": message_id, "scope": "target_delivery" }),
    ))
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

#[derive(Deserialize, Default)]
struct RetryDeliveryBody {
    #[serde(default)]
    acknowledge_unknown: bool,
}

async fn retry_delivery(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    body: Option<Json<RetryDeliveryBody>>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let ack = body.map(|Json(b)| b.acknowledge_unknown).unwrap_or(false);
    let now = now_iso();
    state.db.write(|conn| {
        let status: Option<String> = conn
            .query_row(
                "SELECT d.status FROM agent_deliveries d JOIN agent_telegram_targets t ON t.id=d.target_id
                 WHERE d.id=?1 AND t.user_id=?2",
                params![identity, actor.user_id()],
                |r| r.get(0),
            )
            .optional()?;
        let Some(status) = status else {
            return Err(ApiError::not_found("delivery_not_found"));
        };
        if status == "unknown" && !ack {
            return Err(ApiError::conflict("delivery_outcome_unknown"));
        }
        if !matches!(status.as_str(), "failed" | "unknown" | "retry_wait") {
            return Err(ApiError::conflict("delivery_not_retryable"));
        }
        conn.execute(
            "UPDATE agent_deliveries SET status='queued', next_attempt_at=?1, error_code=NULL WHERE id=?2",
            params![now, identity],
        )?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "id": identity, "status": "queued" }),
    ))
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
    Ok(Json(
        json!({ "ok": true, "id": identity, "status": "cancelled" }),
    ))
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
    Ok(Json(
        json!({ "ok": true, "id": identity, "status": "queued" }),
    ))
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
    let params_val = if body.parameters.is_null() {
        json!({})
    } else {
        body.parameters
    };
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
    let params_val = if body.parameters.is_null() {
        json!({})
    } else {
        body.parameters
    };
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

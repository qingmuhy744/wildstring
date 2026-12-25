use std::time::Duration;

use chrono::{DateTime, NaiveTime, Utc};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use uuid::Uuid;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{future_iso, now_iso};
use crate::runs::recover_interrupted_runs;
use crate::secrets::read_secret;

const DEFAULT_TELEGRAM_API_BASE: &str = "https://api.telegram.org";

pub fn telegram_api_base() -> String {
    std::env::var("WILDSTRING_TELEGRAM_API_BASE")
        .ok()
        .map(|s| s.trim().trim_end_matches('/').to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| DEFAULT_TELEGRAM_API_BASE.to_string())
}

pub fn severity_rank(s: &str) -> i32 {
    match s {
        "error" => 2,
        "warning" => 1,
        _ => 0,
    }
}

pub fn in_quiet_hours(pref: &Value) -> bool {
    let Some(start_s) = pref.get("quiet_start").and_then(Value::as_str) else {
        return false;
    };
    let Some(end_s) = pref.get("quiet_end").and_then(Value::as_str) else {
        return false;
    };
    if start_s == end_s {
        return false;
    }
    let (Ok(start), Ok(end)) = (
        NaiveTime::parse_from_str(start_s, "%H:%M"),
        NaiveTime::parse_from_str(end_s, "%H:%M"),
    ) else {
        return false;
    };
    let now_t = Utc::now().time();
    if start < end {
        now_t >= start && now_t < end
    } else {
        now_t >= start || now_t < end
    }
}

#[derive(Debug)]
pub struct TelegramSendResult {
    pub status: &'static str,
    pub error_code: Option<String>,
    pub retry_after: Option<i64>,
}

pub async fn send_telegram_raw(
    state: &AppState,
    secret_ref: &str,
    chat_id: &str,
    topic_id: Option<i64>,
    text: &str,
) -> Result<String, TelegramSendResult> {
    let token =
        read_secret(&state.config.data_dir, Some(secret_ref)).map_err(|_| TelegramSendResult {
            status: "failed",
            error_code: Some("telegram_token_unavailable".to_string()),
            retry_after: None,
        })?;
    if token.is_empty() {
        return Err(TelegramSendResult {
            status: "failed",
            error_code: Some("telegram_token_unavailable".to_string()),
            retry_after: None,
        });
    }

    let url = format!("{}/bot{}/sendMessage", telegram_api_base(), token);
    let mut payload = json!({
        "chat_id": chat_id,
        "text": text.chars().take(4000).collect::<String>(),
        "disable_web_page_preview": true,
        "protect_content": true,
    });
    if let Some(tid) = topic_id {
        payload["message_thread_id"] = json!(tid);
    }

    let resp = state
        .http
        .post(&url)
        .json(&payload)
        .timeout(Duration::from_secs(20))
        .send()
        .await
        .map_err(|_| TelegramSendResult {
            // Network errors are ambiguous: the message may have reached Telegram.
            status: "unknown",
            error_code: Some("telegram_network_unknown".to_string()),
            retry_after: None,
        })?;

    let http_status = resp.status().as_u16();
    let body: Value = resp.json().await.map_err(|_| TelegramSendResult {
        status: if http_status == 429 || http_status >= 500 {
            "retry_wait"
        } else if matches!(http_status, 400 | 401 | 403 | 404) {
            "failed"
        } else {
            "unknown"
        },
        error_code: Some(format!("telegram_http_{http_status}")),
        retry_after: None,
    })?;

    if body.get("ok").and_then(Value::as_bool) != Some(true) {
        let code = body.get("error_code").and_then(Value::as_i64);
        let params = body.get("parameters");
        if params.and_then(|p| p.get("migrate_to_chat_id")).is_some() {
            return Err(TelegramSendResult {
                status: "failed",
                error_code: Some("telegram_chat_migrated".to_string()),
                retry_after: None,
            });
        }
        let permanent = matches!(code, Some(400 | 401 | 403 | 404));
        let retry_after = params
            .and_then(|p| p.get("retry_after"))
            .and_then(Value::as_i64);
        return Err(TelegramSendResult {
            status: if permanent { "failed" } else { "retry_wait" },
            error_code: Some(match code {
                Some(c) => format!("telegram_http_{c}"),
                None => "telegram_invalid_response".to_string(),
            }),
            retry_after,
        });
    }

    let message_id = body
        .get("result")
        .and_then(|r| r.get("message_id"))
        .and_then(Value::as_i64)
        .ok_or_else(|| TelegramSendResult {
            status: "unknown",
            error_code: Some("telegram_invalid_response".to_string()),
            retry_after: None,
        })?;
    Ok(message_id.to_string())
}

#[allow(clippy::too_many_arguments)]
pub fn emit_event(
    state: &AppState,
    user_id: &str,
    kind: &str,
    dedupe_key: &str,
    title: &str,
    summary: &str,
    severity: &str,
    task_id: Option<&str>,
    draft_id: Option<&str>,
    trace_id: Option<&str>,
    counts: Option<Value>,
) -> ApiResult<Option<String>> {
    let event_id = Uuid::new_v4().simple().to_string();
    let owned_trace = trace_id
        .map(String::from)
        .unwrap_or_else(|| Uuid::new_v4().simple().to_string());
    let now = now_iso();
    let counts_json = counts.unwrap_or_else(|| json!({})).to_string();
    let title_c: String = title.chars().take(200).collect();
    let summary_c: String = summary.chars().take(2000).collect();

    state.db.write(|conn| {
        let inserted = conn.execute(
            "INSERT OR IGNORE INTO agent_events
             (id, user_id, kind, dedupe_key, title, summary, severity, task_id, draft_id, trace_id, counts, actions, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, '[]', ?12)",
            params![event_id, user_id, kind, dedupe_key, title_c, summary_c, severity, task_id, draft_id, owned_trace, counts_json, now],
        )?;
        if inserted == 0 {
            return Ok(None);
        }
        let notif_id = Uuid::new_v4().simple().to_string();
        conn.execute(
            "INSERT INTO agent_notifications (id, event_id, user_id, read_at, created_at)
             VALUES (?1, ?2, ?3, NULL, ?4)",
            params![notif_id, event_id, user_id, now],
        )?;
        conn.execute(
            "INSERT INTO agent_notification_changes (notification_id, user_id) VALUES (?1, ?2)",
            params![notif_id, user_id],
        )?;
        let seq: i64 = conn.last_insert_rowid();
        conn.execute(
            "UPDATE agent_notifications SET changed_seq=?1 WHERE id=?2",
            params![seq, notif_id],
        )?;

        let pref_raw: Option<String> = conn
            .query_row(
                "SELECT value FROM agent_preferences WHERE user_id=?1",
                params![user_id],
                |r| r.get(0),
            )
            .optional()?;
        let pref: Value = pref_raw
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_else(|| json!({}));
        let tg_enabled = pref
            .get("telegram_enabled")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let min_sev = pref
            .get("min_severity")
            .and_then(Value::as_str)
            .unwrap_or("info");
        let type_ok = pref
            .get("event_types")
            .and_then(Value::as_array)
            .is_none_or(|arr| arr.is_empty() || arr.iter().any(|v| v.as_str() == Some(kind)));

        if tg_enabled && type_ok && severity_rank(severity) >= severity_rank(min_sev) {
            let mut stmt = conn.prepare(
                "SELECT id, version FROM agent_telegram_targets
                 WHERE user_id=?1 AND enabled=1 AND verified=1 AND deleted_at IS NULL",
            )?;
            let targets: Vec<(String, i64)> = stmt
                .query_map(params![user_id], |r| Ok((r.get(0)?, r.get(1)?)))?
                .filter_map(Result::ok)
                .collect();
            for (tid, tver) in targets {
                let did = Uuid::new_v4().simple().to_string();
                conn.execute(
                    "INSERT OR IGNORE INTO agent_deliveries
                     (id, event_id, target_id, target_version, next_attempt_at, trace_id)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                    params![did, event_id, tid, tver, now, owned_trace],
                )?;
            }
        }
        Ok(Some(event_id))
    })
}

pub async fn deliver_one(state: &AppState) -> bool {
    let now = now_iso();
    struct ClaimedDelivery {
        id: String,
        target_id: String,
        attempt: i64,
        secret_ref: String,
        chat_id: String,
        topic_id: Option<i64>,
        text: String,
    }

    let claimed: Option<ClaimedDelivery> = state
        .db
        .write(|conn| {
            // Expired sending leases may already have been delivered: mark unknown, never silently resend.
            conn.execute(
                "UPDATE agent_deliveries
                 SET status='unknown', error_code='send_interrupted', lease_until=NULL
                 WHERE status='sending' AND lease_until<?1",
                params![now],
            )?;
            let row: Option<(String, String, String, i64, i64, String, String)> = conn
                .query_row(
                    "SELECT d.id, d.event_id, d.target_id, d.target_version, d.attempt, d.trace_id, t.user_id
                     FROM agent_deliveries d
                     JOIN agent_telegram_targets t ON t.id = d.target_id
                     WHERE d.status IN ('queued', 'retry_wait') AND d.next_attempt_at <= ?1
                     ORDER BY d.next_attempt_at, d.rowid LIMIT 1",
                    params![now],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?)),
                )
                .optional()?;
            let Some((did, event_id, target_id, target_version, attempt, trace_id, user_id)) = row else {
                return Ok(None);
            };
            type DeliveryTargetRow = (String, Option<i64>, String, i64, i64, i64, Option<String>, i64, String, Option<String>);
            let target: Option<DeliveryTargetRow> = conn
                .query_row(
                    "SELECT t.chat_id, t.topic_id, t.secret_ref, t.enabled, t.verified, t.version, t.deleted_at,
                            u.enabled, u.profile, u.language
                     FROM agent_telegram_targets t
                     JOIN users u ON u.id = t.user_id
                     WHERE t.id=?1",
                    params![target_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?, r.get(9)?)),
                )
                .optional()?;
            let pref_raw: Option<String> = conn
                .query_row(
                    "SELECT value FROM agent_preferences WHERE user_id=?1",
                    params![user_id],
                    |r| r.get(0),
                )
                .optional()?;
            let pref: Value = pref_raw
                .and_then(|s| serde_json::from_str(&s).ok())
                .unwrap_or_else(|| json!({}));
            let tg_enabled = pref.get("telegram_enabled").and_then(Value::as_bool).unwrap_or(false);

            let Some((chat_id, topic_id, secret_ref, t_en, t_ver_ok, t_ver, deleted_at, u_en, u_prof, u_lang)) = target else {
                conn.execute(
                    "UPDATE agent_deliveries SET status='cancelled', error_code='delivery_authorization_changed' WHERE id=?1",
                    params![did],
                )?;
                return Ok(None);
            };
            if t_ver_ok == 0
                || t_en == 0
                || u_en == 0
                || deleted_at.is_some()
                || t_ver != target_version
                || !tg_enabled
                || (chat_id.starts_with('-') && u_prof != "owner")
            {
                conn.execute(
                    "UPDATE agent_deliveries SET status='cancelled', error_code='delivery_authorization_changed' WHERE id=?1",
                    params![did],
                )?;
                return Ok(None);
            }
            if in_quiet_hours(&pref) {
                conn.execute(
                    "UPDATE agent_deliveries SET next_attempt_at=?1 WHERE id=?2",
                    params![future_iso(300), did],
                )?;
                return Ok(None);
            }
            type DeliveryEventRow = (String, String, String, String, Option<String>, Option<String>);
            let event: Option<DeliveryEventRow> = conn
                .query_row(
                    "SELECT kind, title, summary, severity, task_id, draft_id FROM agent_events WHERE id=?1",
                    params![event_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
                )
                .optional()?;
            let Some((ev_kind, ev_title, ev_summary, ev_sev, task_id, draft_id)) = event else {
                conn.execute(
                    "UPDATE agent_deliveries SET status='cancelled', error_code='event_missing' WHERE id=?1",
                    params![did],
                )?;
                return Ok(None);
            };
            let min_sev = pref.get("min_severity").and_then(Value::as_str).unwrap_or("info");
            let type_ok = pref
                .get("event_types")
                .and_then(Value::as_array)
                .is_none_or(|arr| arr.is_empty() || arr.iter().any(|v| v.as_str() == Some(ev_kind.as_str())));
            if !type_ok || severity_rank(&ev_sev) < severity_rank(min_sev) {
                conn.execute(
                    "UPDATE agent_deliveries SET status='cancelled', error_code='subscription_changed' WHERE id=?1",
                    params![did],
                )?;
                return Ok(None);
            }
            let lease_until = future_iso(60);
            conn.execute(
                "UPDATE agent_deliveries SET status='sending', attempt=attempt+1, lease_until=?1 WHERE id=?2",
                params![lease_until, did],
            )?;

            let is_en = u_lang.as_deref() == Some("en");
            let mut text = if is_en {
                format!("WildString · {ev_title}\n{ev_summary}\nDiagnostic ID: {trace_id}")
            } else {
                format!("撒野 · {ev_title}\n{ev_summary}\n诊断编号：{trace_id}")
            };
            if let Some(tid) = task_id {
                text.push_str(&if is_en {
                    format!("\nTask: {tid}")
                } else {
                    format!("\n任务：{tid}")
                });
            }
            if let Some(drid) = draft_id {
                text.push_str(&if is_en {
                    format!("\nDraft: {drid}")
                } else {
                    format!("\n草案：{drid}")
                });
            }

            Ok(Some(ClaimedDelivery {
                id: did,
                target_id,
                attempt: attempt + 1,
                secret_ref,
                chat_id,
                topic_id,
                text,
            }))
        })
        .unwrap_or(None);

    let Some(item) = claimed else {
        return false;
    };

    let (status, error_code, message_id, retry_after) = match send_telegram_raw(
        state,
        &item.secret_ref,
        &item.chat_id,
        item.topic_id,
        &item.text,
    )
    .await
    {
        Ok(mid) => ("sent", None, Some(mid), None),
        Err(fail) => {
            let st = if fail.status == "retry_wait" && item.attempt >= 4 {
                "failed"
            } else {
                fail.status
            };
            (st, fail.error_code, None, fail.retry_after)
        }
    };

    let delay = match retry_after {
        Some(s) => s.clamp(1, 86_400),
        None => (30i64.saturating_mul(1i64 << item.attempt.min(6) as u32)).min(3600),
    };
    let next_attempt_at = future_iso(delay);
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_deliveries
             SET status=?1, error_code=?2, message_id=?3, next_attempt_at=?4, lease_until=NULL
             WHERE id=?5 AND status='sending'",
            params![status, error_code, message_id, next_attempt_at, item.id],
        )?;
        Ok(())
    });
    tracing::info!(
        delivery_id = %item.id,
        target_id = %item.target_id,
        status,
        error_code = ?error_code,
        "agent telegram delivery finished"
    );
    true
}

pub fn schedule_due(state: &AppState) {
    let now = now_iso();
    let due: Vec<(String, String, Option<String>, i64, String, String)> = state
        .db
        .read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, user_id, library_id, interval_hours, parameters, next_run_at
                 FROM agent_schedules WHERE enabled=1 AND next_run_at<=?1
                 ORDER BY next_run_at LIMIT 20",
            )?;
            let rows = stmt.query_map(params![now], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                ))
            })?;
            Ok(rows.filter_map(Result::ok).collect())
        })
        .unwrap_or_default();

    for (sid, user_id, library_id, interval_hours, params_raw, due_at) in due {
        let schedule_key = format!("{sid}:{due_at}");
        let next_run = future_iso(interval_hours.clamp(1, 720) * 3600);
        let task_id = Uuid::new_v4().simple().to_string();
        let trace_id = Uuid::new_v4().simple().to_string();
        let stamp = now_iso();
        let res = state.db.write(|conn| {
            let auth_ver: Option<i64> = conn
                .query_row(
                    "SELECT version FROM users WHERE id=?1 AND enabled=1",
                    params![user_id],
                    |r| r.get(0),
                )
                .optional()?;
            let Some(auth_ver) = auth_ver else {
                conn.execute(
                    "UPDATE agent_schedules SET enabled=0, version=version+1 WHERE id=?1",
                    params![sid],
                )?;
                return Ok(());
            };
            conn.execute(
                "INSERT OR IGNORE INTO agent_tasks
                 (id, user_id, library_id, auth_version, status, stage, parameters, counts, created_at, updated_at, trace_id, schedule_key)
                 VALUES (?1, ?2, ?3, ?4, 'queued', 'queued', ?5, '{}', ?6, ?6, ?7, ?8)",
                params![task_id, user_id, library_id, auth_ver, params_raw, stamp, trace_id, schedule_key],
            )?;
            conn.execute(
                "UPDATE agent_schedules SET next_run_at=?1 WHERE id=?2 AND next_run_at=?3",
                params![next_run, sid, due_at],
            )?;
            Ok(())
        });
        if let Err(err) = res {
            tracing::warn!(schedule_id = %sid, error = %err.detail(), "failed to schedule due agent task");
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE agent_schedules SET enabled=0, version=version+1 WHERE id=?1",
                    params![sid],
                )?;
                Ok(())
            });
        }
    }
}

pub fn run_one_queued_task(state: &AppState) -> bool {
    let now = now_iso();
    let claimed: Option<(String, String, Option<String>, String, String)> = state
        .db
        .write(|conn| {
            let lease_token = Uuid::new_v4().simple().to_string();
            let row: Option<(String, String, Option<String>, String, String)> = conn
                .query_row(
                    "SELECT id, user_id, library_id, parameters, trace_id
                     FROM agent_tasks WHERE status='queued' AND cancel_requested=0
                     ORDER BY created_at ASC LIMIT 1",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
                )
                .optional()?;
            let Some((tid, uid, lid, params_raw, trace_id)) = row else {
                return Ok(None);
            };
            conn.execute(
                "UPDATE agent_tasks SET status='running', stage='inspecting', attempts=attempts+1, lease_token=?1, lease_until=?2, heartbeat_at=?3, updated_at=?3 WHERE id=?4",
                params![lease_token, future_iso(120), now, tid],
            )?;
            Ok(Some((tid, uid, lid, params_raw, trace_id)))
        })
        .unwrap_or(None);

    let Some((task_id, user_id, library_id, params_raw, trace_id)) = claimed else {
        return false;
    };

    let params_val: Value = serde_json::from_str(&params_raw).unwrap_or_else(|_| json!({}));
    let max_tracks = params_val
        .get("max_tracks")
        .and_then(Value::as_i64)
        .unwrap_or(500)
        .clamp(1, 5000);

    let inspection = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, title, artists, album, has_cover, extra
             FROM tracks
             WHERE status='available' AND (?1 IS NULL OR library_id=?1)
             ORDER BY added_at DESC, id LIMIT ?2",
        )?;
        let rows: Vec<(String, String, String, Option<String>, i64, String)> = stmt
            .query_map(params![library_id, max_tracks], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                ))
            })?
            .filter_map(Result::ok)
            .collect();
        let checked = rows.len() as i64;
        let mut findings = Vec::new();
        let mut issues_count = 0i64;
        for (id, title, artists_raw, album, has_cover, extra_raw) in rows {
            let mut issues = Vec::new();
            let artists: Vec<String> = serde_json::from_str(&artists_raw).unwrap_or_default();
            let extra: Value = serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));
            if artists.is_empty() || artists.iter().all(|a| a.trim().is_empty()) {
                issues.push("missing_artist");
            }
            if album.as_deref().unwrap_or("").trim().is_empty() {
                issues.push("missing_album");
            }
            if extra
                .get("release_date")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .is_empty()
            {
                issues.push("missing_year");
            }
            let has_genre = extra
                .get("genres")
                .and_then(Value::as_array)
                .is_some_and(|arr| !arr.is_empty());
            if !has_genre {
                issues.push("missing_genre");
            }
            if has_cover == 0 {
                issues.push("missing_cover");
            }
            if !issues.is_empty() {
                issues_count += issues.len() as i64;
                findings.push(json!({
                    "track_id": id,
                    "title": title,
                    "issues": issues,
                }));
            }
        }
        Ok((checked, issues_count, findings))
    });

    match inspection {
        Ok((checked, issues_count, findings)) => {
            let counts = json!({
                "total": checked,
                "checked": checked,
                "findings": findings.len(),
                "issues": issues_count,
                "failed": 0,
            });
            let results_json = serde_json::to_string(&findings).unwrap_or_else(|_| "[]".into());
            let done_now = now_iso();
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE agent_tasks SET status='succeeded', stage='completed', counts=?1, results=?2, checkpoint=?3, lease_until=NULL, updated_at=?4, version=version+1 WHERE id=?5",
                    params![counts.to_string(), results_json, checked, done_now, task_id],
                )?;
                Ok(())
            });
            let _ = emit_event(
                state,
                &user_id,
                "inspection.completed",
                &format!("inspection:{task_id}"),
                "曲库巡检完成",
                &format!("已检查 {checked} 首，发现 {issues_count} 项，失败 0 首。"),
                if issues_count > 0 { "warning" } else { "info" },
                Some(&task_id),
                None,
                Some(&trace_id),
                Some(counts),
            );
        }
        Err(err) => {
            let done_now = now_iso();
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE agent_tasks SET status='failed', stage='failed', error_code=?1, lease_until=NULL, updated_at=?2, version=version+1 WHERE id=?3",
                    params![err.detail(), done_now, task_id],
                )?;
                Ok(())
            });
        }
    }
    true
}

pub fn cleanup_conversations(state: &AppState) {
    let rows: Vec<(String, String, String)> = state
        .db
        .read(|conn| {
            let mut stmt = conn.prepare(
                "SELECT id, user_id, updated_at FROM agent_conversations
                 WHERE id NOT IN (SELECT conversation_id FROM agent_runs WHERE status='running')",
            )?;
            let r = stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?;
            Ok(r.filter_map(Result::ok).collect())
        })
        .unwrap_or_default();

    for (conv_id, user_id, updated_at) in rows {
        let days: i64 = state
            .db
            .read(|conn| {
                let raw: Option<String> = conn
                    .query_row(
                        "SELECT value FROM agent_preferences WHERE user_id=?1",
                        params![user_id],
                        |r| r.get(0),
                    )
                    .optional()?;
                let d = raw
                    .and_then(|s| serde_json::from_str::<Value>(&s).ok())
                    .and_then(|v| {
                        v.get("retention_days").and_then(Value::as_i64).or_else(|| {
                            v.get("assistant")
                                .and_then(|a| a.get("retention_days"))
                                .and_then(Value::as_i64)
                        })
                    })
                    .unwrap_or(30)
                    .clamp(1, 365);
                Ok(d)
            })
            .unwrap_or(30);
        let cutoff = Utc::now() - chrono::Duration::days(days);
        let expired = DateTime::parse_from_rfc3339(&updated_at)
            .map(|dt| dt.with_timezone(&Utc) < cutoff)
            .unwrap_or(false);
        if expired {
            let _ = state.db.write(|conn| {
                conn.execute(
                    "DELETE FROM agent_conversations WHERE id=?1 AND id NOT IN (SELECT conversation_id FROM agent_runs WHERE status='running')",
                    params![conv_id],
                )?;
                Ok(())
            });
        }
    }
}

pub fn spawn_background(state: AppState) {
    recover_interrupted_runs(&state);

    let worker_state = state.clone();
    ws_core::spawn_periodic(&state, "agent.worker", Duration::from_secs(2), move || {
        let st = worker_state.clone();
        async move {
            recover_interrupted_runs(&st);
            schedule_due(&st);
            let _ = run_one_queued_task(&st);
            let _ = deliver_one(&st).await;
            Ok::<(), String>(())
        }
    });

    let retention_state = state.clone();
    ws_core::spawn_periodic(
        &state,
        "agent.retention",
        Duration::from_secs(3600),
        move || {
            let st = retention_state.clone();
            async move {
                cleanup_conversations(&st);
                Ok::<(), String>(())
            }
        },
    );
}

// Keep ApiError/ApiResult imported only if needed by future helpers
#[allow(dead_code)]
fn _assert_types(_: ApiResult<()>, _: ApiError) {}

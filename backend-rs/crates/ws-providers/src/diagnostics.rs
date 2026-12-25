use axum::{
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post, put},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser, APP_VERSION};

use crate::common::{now_iso, now_unix, read_kv_json, write_kv_json};

const DIAG_SETTINGS_KEY: &str = "diagnostics_settings";

#[derive(Debug, Default, Deserialize)]
pub struct EventsQuery {
    pub limit: Option<usize>,
    pub kind: Option<String>,
    pub level: Option<String>,
    pub trace_id: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct DiagSettingsBody {
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub debug_until: Option<f64>,
    #[serde(default)]
    pub retention_hours: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct DebugToggleBody {
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub minutes: Option<i64>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/manage/diagnostics/status", get(status))
        .route("/api/v1/manage/diagnostics/settings", put(configure))
        .route("/api/v1/manage/diagnostics/events", get(events))
        .route("/api/v1/manage/diagnostics/traces/{identity}", get(trace))
        .route("/api/v1/manage/diagnostics/debug", post(debug_toggle))
        .route("/api/v1/manage/diagnostics/bundle", get(bundle))
}

fn read_settings(state: &AppState) -> Value {
    let default = json!({
        "enabled": true,
        "debug_until": 0.0,
        "retention_hours": 24,
    });
    state
        .db
        .read(|conn| Ok(read_kv_json(conn, DIAG_SETTINGS_KEY, default.clone())))
        .unwrap_or(default)
}

async fn status(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let settings = read_settings(&state);
    let debug_until = settings
        .get("debug_until")
        .and_then(Value::as_f64)
        .unwrap_or(0.0);
    let event_count = state.diagnostics_events.lock().len();
    let db_ok = state.db.check_ready();
    let (data_version, schema_version) = state.db.total_changes_seq();

    let now = now_unix();
    let debug_active = debug_until > now;
    let enabled = settings
        .get("enabled")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    let retention_hours = settings
        .get("retention_hours")
        .and_then(Value::as_i64)
        .unwrap_or(24);
    let retention_days = (retention_hours / 24).max(1);
    let log_level = settings
        .get("level")
        .and_then(Value::as_str)
        .unwrap_or("INFO");
    let log_version = settings.get("version").and_then(Value::as_i64).unwrap_or(1);
    let debug_module = settings
        .get("debug_module")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let build_number = std::env::var("WILDSTRING_BUILD_NUMBER")
        .ok()
        .and_then(|s| s.trim().parse::<i64>().ok());
    let commit_sha = std::env::var("WILDSTRING_COMMIT_SHA")
        .ok()
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    let commit_time = std::env::var("WILDSTRING_COMMIT_TIME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let build = json!({
        "version": APP_VERSION,
        "commit_sha": commit_sha,
        "commit_time": commit_time,
        "build_number": build_number,
        "dirty": false,
    });
    let logging = json!({
        "retention_days": retention_days,
        "max_bytes": 50 * 1024 * 1024,
        "degraded": false,
        "dropped_events": 0,
        "debug_until": if debug_active { json!(debug_until) } else { Value::Null },
        "debug_module": debug_module,
        "capture_stack": false,
        "enabled": enabled,
        "level": log_level,
        "version": log_version,
    });

    Ok(Json(json!({
        "ok": db_ok,
        "version": APP_VERSION,
        "build": build,
        "schema_version": schema_version,
        "logging": logging,
        "external_services": ["musicbrainz", "lastfm", "caa", "acoustid"],
        "agent_available": true,
        "environment": state.config.environment,
        "runtime": "rust",
        "enabled": enabled,
        "debug_active": debug_active,
        "debug_until": if debug_active { json!(debug_until) } else { Value::Null },
        "retention_hours": retention_hours,
        "event_count": event_count,
        "db_ready": db_ok,
        "data_version": data_version,
        "server_time": now_iso(),
    })))
}

async fn configure(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<DiagSettingsBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let mut settings = read_settings(&state);
    if let Some(enabled) = body.enabled {
        settings["enabled"] = json!(enabled);
    }
    if let Some(debug_until) = body.debug_until {
        settings["debug_until"] = json!(debug_until);
    }
    if let Some(hours) = body.retention_hours {
        settings["retention_hours"] = json!(hours.clamp(1, 720));
    }
    state.db.write(|conn| {
        write_kv_json(conn, DIAG_SETTINGS_KEY, &settings)?;
        Ok(())
    })?;
    Ok(Json(settings))
}

async fn events(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<EventsQuery>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let limit = query.limit.unwrap_or(100).clamp(1, 500);
    let q = state.diagnostics_events.lock();
    let items: Vec<Value> = q
        .iter()
        .rev()
        .filter(|e| {
            if let Some(ref k) = query.kind {
                if e.get("kind").and_then(Value::as_str) != Some(k.as_str()) {
                    return false;
                }
            }
            if let Some(ref lvl) = query.level {
                if e.get("level").and_then(Value::as_str) != Some(lvl.as_str()) {
                    return false;
                }
            }
            if let Some(ref tid) = query.trace_id {
                if e.get("trace_id").and_then(Value::as_str) != Some(tid.as_str()) {
                    return false;
                }
            }
            true
        })
        .take(limit)
        .cloned()
        .collect();
    let total = items.len();
    Ok(Json(json!({ "items": items, "total": total })))
}

async fn trace(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let q = state.diagnostics_events.lock();
    let events: Vec<Value> = q
        .iter()
        .filter(|e| {
            e.get("trace_id").and_then(Value::as_str) == Some(identity.as_str())
                || e.get("id").and_then(Value::as_str) == Some(identity.as_str())
        })
        .cloned()
        .collect();
    if events.is_empty() {
        return Err(ApiError::not_found("trace_not_found"));
    }
    Ok(Json(json!({
        "trace_id": identity,
        "events": events,
    })))
}

async fn debug_toggle(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<DebugToggleBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let mut settings = read_settings(&state);
    let enabled = body.enabled.unwrap_or(true);
    let minutes = body.minutes.unwrap_or(15).clamp(1, 240);
    let debug_until = if enabled {
        now_unix() + (minutes * 60) as f64
    } else {
        0.0
    };
    settings["debug_until"] = json!(debug_until);
    state.db.write(|conn| {
        write_kv_json(conn, DIAG_SETTINGS_KEY, &settings)?;
        Ok(())
    })?;
    Ok(Json(json!({
        "debug_active": enabled,
        "debug_until": if enabled { json!(debug_until) } else { Value::Null },
    })))
}

async fn bundle(State(state): State<AppState>, user: AuthUser) -> ApiResult<Response> {
    user.require_owner()?;
    let settings = read_settings(&state);
    let events: Vec<Value> = state.diagnostics_events.lock().iter().cloned().collect();
    let payload = json!({
        "generated_at": now_iso(),
        "version": APP_VERSION,
        "runtime": "rust",
        "environment": state.config.environment,
        "db_ready": state.db.check_ready(),
        "settings": settings,
        "events": events,
    });
    let body = serde_json::to_vec_pretty(&payload)?;
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
            (
                header::CONTENT_DISPOSITION,
                "attachment; filename=\"wildstring-diagnostics.json\"",
            ),
            (header::CACHE_CONTROL, "no-store"),
        ],
        body,
    )
        .into_response())
}

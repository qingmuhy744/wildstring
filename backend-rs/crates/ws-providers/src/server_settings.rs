use axum::{
    extract::State,
    routing::get,
    Json, Router,
};
use rusqlite::params;
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::ensure_server_settings_row;

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ServerUpdateBody {
    pub name: Option<Option<String>>,
    pub connection_policy: Option<Option<String>>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/server", get(public_server))
        .route("/api/v1/manage/server", get(read_manage_server).patch(update_manage_server))
}

fn read_values(state: &AppState) -> ApiResult<Value> {
    state.db.write(|conn| {
        ensure_server_settings_row(conn)?;
        let (instance_id, name, policy): (String, Option<String>, Option<String>) = conn.query_row(
            "SELECT instance_id, name, connection_policy FROM server_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;

        let env_name = std::env::var("WILDSTRING_SERVER_NAME")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty() && s.chars().count() <= 80);
        let env_policy = std::env::var("WILDSTRING_CONNECTION_POLICY")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| matches!(s.as_str(), "mixed" | "https_only"));

        let (eff_name, name_source) = match name {
            Some(v) => (v, "database"),
            None => match env_name {
                Some(v) => (v, "environment"),
                None => ("撒野".to_string(), "default"),
            },
        };
        let (eff_policy, policy_source) = match policy {
            Some(v) => (v, "database"),
            None => match env_policy {
                Some(v) => (v, "environment"),
                None => ("legacy".to_string(), "default"),
            },
        };

        Ok(json!({
            "instance_id": instance_id,
            "name": eff_name,
            "connection_policy": eff_policy,
            "sources": {
                "name": name_source,
                "connection_policy": policy_source,
            }
        }))
    })
}

async fn public_server(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let mut vals = read_values(&state)?;
    if let Some(obj) = vals.as_object_mut() {
        obj.remove("sources");
    }
    Ok(Json(vals))
}

async fn read_manage_server(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    Ok(Json(read_values(&state)?))
}

async fn update_manage_server(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ServerUpdateBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;

    let name_update = match body.name {
        None => None,
        Some(None) => Some(None),
        Some(Some(raw)) => {
            let trimmed = raw.trim().to_string();
            if trimmed.is_empty() || trimmed.chars().count() > 80 {
                return Err(ApiError::unprocessable("invalid_server_name"));
            }
            Some(Some(trimmed))
        }
    };

    let policy_update = match body.connection_policy {
        None => None,
        Some(None) => Some(None),
        Some(Some(ref p)) => {
            if !matches!(p.as_str(), "mixed" | "https_only") {
                return Err(ApiError::unprocessable("invalid_connection_policy"));
            }
            Some(Some(p.clone()))
        }
    };

    let revoked_sessions = state.db.write(|conn| {
        ensure_server_settings_row(conn)?;
        let prev_policy: Option<String> = conn.query_row(
            "SELECT connection_policy FROM server_settings WHERE id = 1",
            [],
            |r| r.get(0),
        )?;
        let mut revoked = false;
        if let Some(ref next_policy) = policy_update {
            if prev_policy.as_deref() != next_policy.as_deref() {
                let count = conn.execute(
                    "DELETE FROM sessions WHERE transport != 'https'",
                    [],
                )?;
                revoked = count > 0;
            }
            conn.execute(
                "UPDATE server_settings SET connection_policy = ? WHERE id = 1",
                params![next_policy],
            )?;
        }
        if let Some(ref next_name) = name_update {
            conn.execute(
                "UPDATE server_settings SET name = ? WHERE id = 1",
                params![next_name],
            )?;
        }
        Ok(revoked)
    })?;

    if revoked_sessions {
        state.events.sessions_changed(user.id);
    }

    Ok(Json(read_values(&state)?))
}

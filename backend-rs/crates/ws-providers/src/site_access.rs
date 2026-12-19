use std::collections::HashSet;
use std::net::IpAddr;

use axum::{
    extract::State,
    routing::get,
    Json, Router,
};
use regex::Regex;
use rusqlite::params;
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{ensure_site_access_row, parse_string_list};

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct AccessUpdateBody {
    pub enabled: bool,
    pub hosts: Vec<String>,
    pub version: i64,
}

pub fn router() -> Router<AppState> {
    Router::new().route("/api/v1/manage/access", get(read_access).put(update_access))
}

pub fn normalize_host(value: &str) -> Result<String, ApiError> {
    if value.is_empty()
        || value != value.trim()
        || value.chars().any(|c| matches!(c, '/' | '\\' | '@' | '?' | '#' | '%'))
    {
        return Err(ApiError::unprocessable(
            "Use a hostname or IP without URL, port or path",
        ));
    }
    if let Ok(ip) = value.parse::<IpAddr>() {
        return Ok(ip.to_string());
    }
    let host = value.trim_end_matches('.').to_ascii_lowercase();
    let label_re = Regex::new(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        .map_err(|_| ApiError::internal("regex_error"))?;
    if host.is_empty()
        || host.len() > 253
        || !host.split('.').all(|label| label_re.is_match(label))
    {
        return Err(ApiError::unprocessable("Invalid hostname"));
    }
    Ok(host)
}

fn read_row(state: &AppState) -> ApiResult<Value> {
    state.db.write(|conn| {
        ensure_site_access_row(conn)?;
        let (enabled, hosts_raw, version): (i64, String, i64) = conn.query_row(
            "SELECT enabled, hosts, version FROM site_access WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        Ok(json!({
            "enabled": enabled != 0,
            "hosts": parse_string_list(Some(hosts_raw)),
            "version": version,
        }))
    })
}

async fn read_access(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    Ok(Json(read_row(&state)?))
}

async fn update_access(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccessUpdateBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if body.version < 1 {
        return Err(ApiError::unprocessable("invalid_version"));
    }
    if body.hosts.len() > 50 {
        return Err(ApiError::unprocessable("too_many_hosts"));
    }

    let mut seen = HashSet::new();
    let mut normalized = Vec::with_capacity(body.hosts.len());
    for h in &body.hosts {
        let norm = normalize_host(h)?;
        if seen.insert(norm.clone()) {
            normalized.push(norm);
        }
    }
    if body.enabled && normalized.is_empty() {
        return Err(ApiError::unprocessable(
            "An enabled allowlist must contain a host",
        ));
    }

    let hosts_json = serde_json::to_string(&normalized)?;
    state.db.write(|conn| {
        ensure_site_access_row(conn)?;
        let changed = conn.execute(
            "UPDATE site_access SET enabled = ?, hosts = ?, version = version + 1 WHERE id = 1 AND version = ?",
            params![i64::from(body.enabled), hosts_json, body.version],
        )?;
        if changed != 1 {
            return Err(ApiError::conflict("settings_version_conflict"));
        }
        Ok(())
    })?;

    Ok(Json(read_row(&state)?))
}

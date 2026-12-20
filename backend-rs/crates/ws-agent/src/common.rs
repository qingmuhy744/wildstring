use std::collections::HashSet;

use axum::http::HeaderMap;
use chrono::{Duration, Utc};
use rand::RngCore;
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use ws_core::auth::AuthUser;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

pub const SCOPES: &[&str] = &[
    "library:read",
    "lyrics:review",
    "books:review",
    "books:text",
    "personal:read",
    "drafts:write",
    "drafts:apply",
    "tasks:write",
    "diagnostics:read",
    "notifications:read",
    "library:manage",
    "personal:write",
    "web:search",
];

pub fn now_iso() -> String {
    Utc::now().to_rfc3339()
}

pub fn future_iso(seconds: i64) -> String {
    (Utc::now() + Duration::seconds(seconds)).to_rfc3339()
}

pub fn sha256_hex(input: &str) -> String {
    hex::encode(Sha256::digest(input.as_bytes()))
}

pub fn bad_gateway(msg: impl Into<String>) -> ApiError {
    ApiError::BadGateway(msg.into())
}

pub fn random_token(prefix: &str, bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    rand::thread_rng().fill_bytes(&mut buf);
    format!("{prefix}{}", hex::encode(buf))
}

pub fn page(items: Vec<Value>, limit: usize, offset: usize) -> Value {
    let total = items.len();
    let sliced: Vec<Value> = items.into_iter().skip(offset).take(limit).collect();
    json!({
        "items": sliced,
        "total": total,
        "limit": limit,
        "offset": offset,
    })
}

pub fn is_valid_scope(s: &str) -> bool {
    SCOPES.contains(&s)
}

pub fn default_scopes_for_profile(profile: &str) -> Vec<String> {
    match profile {
        "owner" => SCOPES.iter().map(|s| (*s).to_string()).collect(),
        "librarian" => SCOPES
            .iter()
            .filter(|s| **s != "diagnostics:read")
            .map(|s| (*s).to_string())
            .collect(),
        "editor" => vec![
            "library:read",
            "lyrics:review",
            "books:review",
            "books:text",
            "personal:read",
            "drafts:write",
            "notifications:read",
            "personal:write",
            "web:search",
        ]
        .into_iter()
        .map(String::from)
        .collect(),
        _ => vec![
            "library:read",
            "personal:read",
            "notifications:read",
            "personal:write",
        ]
        .into_iter()
        .map(String::from)
        .collect(),
    }
}

#[derive(Debug, Clone)]
pub struct Actor {
    pub user: AuthUser,
    pub scopes: HashSet<String>,
    pub credential_id: Option<String>,
}

impl Actor {
    pub fn from_auth(state: &AppState, user: AuthUser, session_only: bool) -> ApiResult<Self> {
        let is_bearer_cred = user.token_scopes.is_some();
        if session_only && is_bearer_cred {
            return Err(ApiError::forbidden("session_required"));
        }
        let (scopes, credential_id) = if let Some(ref raw_scopes) = user.token_scopes {
            let mut cred_id = None;
            if let Some(ref th) = user.session_token_hash {
                let row: Option<(String, String)> = state.db.read(|conn| {
                    conn.query_row(
                        "SELECT id, expires_at FROM agent_credentials WHERE token_hash=?1 AND revoked_at IS NULL",
                        params![th],
                        |r| Ok((r.get(0)?, r.get(1)?)),
                    )
                    .optional()
                    .map_err(ApiError::from)
                })?;
                if let Some((cid, expires_at)) = row {
                    if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(&expires_at) {
                        if dt.with_timezone(&Utc) < Utc::now() {
                            return Err(ApiError::unauthorized("agent_credential_expired"));
                        }
                    }
                    cred_id = Some(cid);
                }
            }
            (raw_scopes.iter().cloned().collect::<HashSet<_>>(), cred_id)
        } else {
            let set: HashSet<String> = default_scopes_for_profile(&user.profile)
                .into_iter()
                .collect();
            (set, None)
        };
        Ok(Self {
            user,
            scopes,
            credential_id,
        })
    }

    pub fn from_revert_auth(
        state: &AppState,
        headers: &HeaderMap,
        user: AuthUser,
    ) -> ApiResult<Self> {
        if headers.contains_key(axum::http::header::AUTHORIZATION) {
            return Err(ApiError::forbidden("draft_revert_session_required"));
        }
        Self::from_auth(state, user, true)
    }

    pub fn require(&self, scope: &str, admin: bool) -> ApiResult<()> {
        if !self.scopes.contains(scope) {
            return Err(ApiError::forbidden("agent_scope_required"));
        }
        if admin && !self.user.role.is_owner() {
            return Err(ApiError::forbidden("admin_required"));
        }
        Ok(())
    }

    pub fn user_id(&self) -> &str {
        &self.user.id
    }

    pub fn profile(&self) -> &str {
        &self.user.profile
    }
}

pub fn server_origin(headers: &HeaderMap) -> String {
    let scheme = headers
        .get("x-forwarded-proto")
        .and_then(|v| v.to_str().ok())
        .map(|s| {
            s.split(',')
                .next()
                .unwrap_or("http")
                .trim()
                .to_ascii_lowercase()
        })
        .filter(|s| s == "http" || s == "https")
        .unwrap_or_else(|| "http".to_string());
    let host = headers
        .get("x-forwarded-host")
        .or_else(|| headers.get("host"))
        .and_then(|v| v.to_str().ok())
        .map(|s| {
            s.split(',')
                .next()
                .unwrap_or("localhost")
                .trim()
                .to_string()
        })
        .unwrap_or_else(|| "localhost".to_string());
    let normalized_host = normalized_authority(&scheme, &host);
    format!("{scheme}://{normalized_host}")
}

pub fn normalized_authority(scheme: &str, netloc: &str) -> String {
    let lowered = netloc.trim().to_ascii_lowercase();
    if scheme == "http" && lowered.ends_with(":80") {
        lowered[..lowered.len() - 3].to_string()
    } else if scheme == "https" && lowered.ends_with(":443") {
        lowered[..lowered.len() - 4].to_string()
    } else {
        lowered
    }
}

pub fn parse_pagination(
    limit: Option<usize>,
    offset: Option<usize>,
    default_limit: usize,
    max_limit: usize,
) -> (usize, usize) {
    let l = limit.unwrap_or(default_limit).clamp(1, max_limit);
    let o = offset.unwrap_or(0).min(1_000_000);
    (l, o)
}

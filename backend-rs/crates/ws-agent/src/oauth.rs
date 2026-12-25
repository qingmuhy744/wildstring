use axum::{
    extract::{Path, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
    Json, Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use uuid::Uuid;
use ws_core::auth::AuthUser;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{
    default_scopes_for_profile, future_iso, is_valid_scope, now_iso, random_token, server_origin,
    sha256_hex, Actor, SCOPES,
};

const AUTH_CODE_TTL_SECS: i64 = 60;
const ACCESS_TOKEN_TTL_SECS: i64 = 3600;
const REFRESH_TOKEN_TTL_SECS: i64 = 30 * 24 * 60 * 60;
const AUTH_METHODS: &[&str] = &["none", "client_secret_post", "client_secret_basic"];

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/.well-known/oauth-protected-resource",
            get(protected_resource_metadata),
        )
        .route(
            "/.well-known/oauth-protected-resource/mcp",
            get(protected_resource_metadata),
        )
        .route(
            "/.well-known/oauth-authorization-server",
            get(authorization_server_metadata),
        )
        .route("/oauth/register", post(dynamic_register))
        .route("/oauth/token", post(token_exchange))
        .route("/oauth/revoke", post(token_revoke))
        .route("/api/v1/oauth/authorize/context", post(authorize_context))
        .route("/api/v1/oauth/authorize/decision", post(authorize_decision))
        .route(
            "/api/v1/oauth/clients",
            get(list_clients).post(create_client),
        )
        .route("/api/v1/oauth/clients/{client_id}", delete(delete_client))
        .route("/api/v1/oauth/grants", get(list_grants))
        .route("/api/v1/oauth/grants/{grant_id}", delete(delete_grant))
}

fn oauth_err(status: StatusCode, error: &str, desc: &str) -> Response {
    (
        status,
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::PRAGMA, "no-cache"),
        ],
        Json(json!({ "error": error, "error_description": desc })),
    )
        .into_response()
}

fn pkce_s256(verifier: &str) -> String {
    let hash = Sha256::digest(verifier.as_bytes());
    URL_SAFE_NO_PAD.encode(hash)
}

fn validate_redirect_uri(uri: &str) -> Result<String, &'static str> {
    let cleaned = uri.trim();
    if cleaned.is_empty() || cleaned.len() > 2048 || cleaned.chars().any(|c| (c as u32) < 32) {
        return Err("invalid_redirect_uri");
    }
    let parsed = url::Url::parse(cleaned).map_err(|_| "invalid_redirect_uri")?;
    let host = parsed.host_str().unwrap_or("").to_ascii_lowercase();
    if host.is_empty()
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || parsed.fragment().is_some()
    {
        return Err("invalid_redirect_uri");
    }
    if parsed.scheme() == "https" {
        return Ok(cleaned.to_string());
    }
    if parsed.scheme() == "http" && matches!(host.as_str(), "localhost" | "127.0.0.1" | "::1") {
        return Ok(cleaned.to_string());
    }
    Err("invalid_redirect_uri")
}

fn parse_scope_string(raw: Option<&str>) -> Result<Vec<String>, &'static str> {
    let Some(s) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(vec![]);
    };
    let mut out = Vec::new();
    for tok in s.split_whitespace() {
        if !is_valid_scope(tok) {
            return Err("invalid_scope");
        }
        if !out.iter().any(|x| x == tok) {
            out.push(tok.to_string());
        }
    }
    Ok(out)
}

async fn protected_resource_metadata(headers: HeaderMap) -> Response {
    let origin = server_origin(&headers);
    (
        StatusCode::OK,
        [(header::CACHE_CONTROL, "public, max-age=300")],
        Json(json!({
            "resource": format!("{origin}/mcp"),
            "authorization_servers": [origin],
            "bearer_methods_supported": ["header"],
            "scopes_supported": SCOPES,
            "resource_name": "WildString MCP",
        })),
    )
        .into_response()
}

async fn authorization_server_metadata(headers: HeaderMap) -> Response {
    let origin = server_origin(&headers);
    (
        StatusCode::OK,
        [(header::CACHE_CONTROL, "public, max-age=300")],
        Json(json!({
            "issuer": origin,
            "authorization_endpoint": format!("{origin}/oauth/authorize"),
            "token_endpoint": format!("{origin}/oauth/token"),
            "registration_endpoint": format!("{origin}/oauth/register"),
            "revocation_endpoint": format!("{origin}/oauth/revoke"),
            "response_types_supported": ["code"],
            "response_modes_supported": ["query"],
            "grant_types_supported": ["authorization_code", "refresh_token"],
            "token_endpoint_auth_methods_supported": AUTH_METHODS,
            "revocation_endpoint_auth_methods_supported": AUTH_METHODS,
            "code_challenge_methods_supported": ["S256"],
            "scopes_supported": SCOPES,
            "client_id_metadata_document_supported": false,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct DcrBody {
    #[serde(default = "default_client_name")]
    client_name: String,
    redirect_uris: Vec<String>,
    #[serde(default = "default_auth_method")]
    token_endpoint_auth_method: String,
}
fn default_client_name() -> String {
    "MCP Client".to_string()
}
fn default_auth_method() -> String {
    "none".to_string()
}

async fn dynamic_register(State(state): State<AppState>, body: axum::body::Bytes) -> Response {
    if body.len() > 32 * 1024 {
        return oauth_err(
            StatusCode::PAYLOAD_TOO_LARGE,
            "invalid_client_metadata",
            "Registration payload too large",
        );
    }
    let payload: DcrBody = match serde_json::from_slice(&body) {
        Ok(p) => p,
        Err(_) => {
            return oauth_err(
                StatusCode::BAD_REQUEST,
                "invalid_client_metadata",
                "Invalid registration JSON",
            );
        }
    };
    if payload.redirect_uris.is_empty() || payload.redirect_uris.len() > 16 {
        return oauth_err(
            StatusCode::BAD_REQUEST,
            "invalid_redirect_uri",
            "Must provide 1..16 redirect_uris",
        );
    }
    if !AUTH_METHODS.contains(&payload.token_endpoint_auth_method.as_str()) {
        return oauth_err(
            StatusCode::BAD_REQUEST,
            "invalid_client_metadata",
            "Unsupported token_endpoint_auth_method",
        );
    }
    let mut validated_uris = Vec::new();
    for u in &payload.redirect_uris {
        match validate_redirect_uri(u) {
            Ok(v) => validated_uris.push(v),
            Err(e) => return oauth_err(StatusCode::BAD_REQUEST, e, "Invalid redirect_uri"),
        }
    }
    let client_id = random_token("wsc_", 16);
    let client_secret = if payload.token_endpoint_auth_method == "none" {
        None
    } else {
        Some(random_token("wssec_", 24))
    };
    let secret_hash = client_secret.as_deref().map(sha256_hex);
    let uris_json = serde_json::to_string(&validated_uris).unwrap_or_else(|_| "[]".into());
    let now = now_iso();
    let res = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO oauth_clients (client_id, client_secret_hash, name, redirect_uris, token_endpoint_auth_method, registration_source, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, 'dynamic', ?6)",
            params![
                client_id,
                secret_hash,
                payload.client_name.trim(),
                uris_json,
                payload.token_endpoint_auth_method,
                now
            ],
        )?;
        Ok(())
    });
    if res.is_err() {
        return oauth_err(
            StatusCode::INTERNAL_SERVER_ERROR,
            "server_error",
            "Failed to register client",
        );
    }
    let mut out = json!({
        "client_id": client_id,
        "client_name": payload.client_name.trim(),
        "redirect_uris": validated_uris,
        "grant_types": ["authorization_code", "refresh_token"],
        "response_types": ["code"],
        "token_endpoint_auth_method": payload.token_endpoint_auth_method,
    });
    if let Some(sec) = client_secret {
        out["client_secret"] = json!(sec);
        out["client_secret_expires_at"] = json!(0);
    }
    (
        StatusCode::CREATED,
        [(header::CACHE_CONTROL, "no-store")],
        Json(out),
    )
        .into_response()
}

fn parse_form_or_json(
    headers: &HeaderMap,
    body: &[u8],
) -> std::collections::HashMap<String, String> {
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let mut map = std::collections::HashMap::new();
    if ct.contains("application/json") {
        if let Ok(Value::Object(obj)) = serde_json::from_slice::<Value>(body) {
            for (k, v) in obj {
                if let Some(s) = v.as_str() {
                    map.insert(k, s.to_string());
                }
            }
        }
    } else {
        for (k, v) in url::form_urlencoded::parse(body) {
            map.insert(k.to_string(), v.to_string());
        }
    }
    map
}

fn verify_client_secret(stored_hash: Option<&str>, candidate: Option<&str>) -> bool {
    let Some(expected) = stored_hash else {
        return true;
    };
    let Some(raw) = candidate else {
        return false;
    };
    let computed = sha256_hex(raw);
    computed.as_bytes().ct_eq(expected.as_bytes()).into()
}

fn issue_tokens(
    state: &AppState,
    grant_id: &str,
    user_id: &str,
    scopes: &[String],
) -> ApiResult<(String, String, String)> {
    let access_token = random_token("ws_", 24);
    let access_hash = sha256_hex(&access_token);
    let refresh_token = random_token("wsr_", 24);
    let refresh_hash = sha256_hex(&refresh_token);
    let cred_id = Uuid::new_v4().to_string();
    let now = now_iso();
    let access_exp = future_iso(ACCESS_TOKEN_TTL_SECS);
    let refresh_exp = future_iso(REFRESH_TOKEN_TTL_SECS);
    let scopes_json = serde_json::to_string(scopes).unwrap_or_else(|_| "[]".into());
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO agent_credentials (id, user_id, name, token_hash, scopes, created_at, expires_at, version, oauth_grant_id)
             VALUES (?1, ?2, 'OAuth MCP', ?3, ?4, ?5, ?6, 1, ?7)",
            params![cred_id, user_id, access_hash, scopes_json, now, access_exp, grant_id],
        )?;
        conn.execute(
            "UPDATE oauth_grants SET credential_id=?1, last_used_at=?2 WHERE id=?3",
            params![cred_id, now, grant_id],
        )?;
        conn.execute(
            "INSERT INTO oauth_refresh_tokens (token_hash, grant_id, created_at, expires_at) VALUES (?1, ?2, ?3, ?4)",
            params![refresh_hash, grant_id, now, refresh_exp],
        )?;
        Ok(())
    })?;
    Ok((access_token, refresh_token, cred_id))
}

async fn token_exchange(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let params_map = parse_form_or_json(&headers, &body);
    let grant_type = params_map
        .get("grant_type")
        .map(String::as_str)
        .unwrap_or("");
    match grant_type {
        "authorization_code" => {
            let Some(code) = params_map.get("code") else {
                return oauth_err(StatusCode::BAD_REQUEST, "invalid_request", "Missing code");
            };
            let Some(verifier) = params_map.get("code_verifier") else {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_request",
                    "Missing code_verifier",
                );
            };
            let code_hash = sha256_hex(code);
            let row = state.db.read(|conn| {
                conn.query_row(
                    "SELECT c.client_id, c.user_id, c.redirect_uri, c.scopes, c.code_challenge, c.expires_at, c.used_at, c.grant_id, cl.client_secret_hash
                     FROM oauth_codes c JOIN oauth_clients cl ON cl.client_id=c.client_id
                     WHERE c.code_hash=?1",
                    params![code_hash],
                    |r| {
                        Ok((
                            r.get::<_, String>(0)?,
                            r.get::<_, String>(1)?,
                            r.get::<_, String>(2)?,
                            r.get::<_, String>(3)?,
                            r.get::<_, String>(4)?,
                            r.get::<_, String>(5)?,
                            r.get::<_, Option<String>>(6)?,
                            r.get::<_, Option<String>>(7)?,
                            r.get::<_, Option<String>>(8)?,
                        ))
                    },
                )
                .optional()
                .map_err(ApiError::from)
            });
            let Ok(Some((
                client_id,
                user_id,
                redirect_uri,
                scopes_json,
                challenge,
                expires_at,
                used_at,
                grant_id_opt,
                secret_hash,
            ))) = row
            else {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_grant",
                    "Unknown authorization code",
                );
            };
            if used_at.is_some() {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_grant",
                    "Authorization code already used",
                );
            }
            if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(&expires_at) {
                if dt.with_timezone(&chrono::Utc) < chrono::Utc::now() {
                    return oauth_err(
                        StatusCode::BAD_REQUEST,
                        "invalid_grant",
                        "Authorization code expired",
                    );
                }
            }
            if let Some(req_cid) = params_map.get("client_id") {
                if req_cid != &client_id {
                    return oauth_err(
                        StatusCode::BAD_REQUEST,
                        "invalid_grant",
                        "client_id mismatch",
                    );
                }
            }
            if let Some(req_ru) = params_map.get("redirect_uri") {
                if req_ru != &redirect_uri {
                    return oauth_err(
                        StatusCode::BAD_REQUEST,
                        "invalid_grant",
                        "redirect_uri mismatch",
                    );
                }
            }
            if !verify_client_secret(
                secret_hash.as_deref(),
                params_map.get("client_secret").map(String::as_str),
            ) {
                return oauth_err(
                    StatusCode::UNAUTHORIZED,
                    "invalid_client",
                    "Invalid client_secret",
                );
            }
            let computed = pkce_s256(verifier);
            if !bool::from(computed.as_bytes().ct_eq(challenge.as_bytes())) {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_grant",
                    "PKCE verification failed",
                );
            }
            let scopes: Vec<String> = serde_json::from_str(&scopes_json).unwrap_or_default();
            let now = now_iso();
            let grant_id = grant_id_opt.unwrap_or_else(|| Uuid::new_v4().to_string());
            let mark_res = state.db.write(|conn| {
                conn.execute(
                    "INSERT OR IGNORE INTO oauth_grants (id, client_id, user_id, scopes, created_at) VALUES (?1, ?2, ?3, ?4, ?5)",
                    params![grant_id, client_id, user_id, scopes_json, now],
                )?;
                conn.execute(
                    "UPDATE oauth_codes SET used_at=?1, grant_id=?2 WHERE code_hash=?3 AND used_at IS NULL",
                    params![now, grant_id, code_hash],
                )?;
                Ok(())
            });
            if mark_res.is_err() {
                return oauth_err(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "server_error",
                    "Grant creation failed",
                );
            }
            let Ok((access, refresh, _)) = issue_tokens(&state, &grant_id, &user_id, &scopes)
            else {
                return oauth_err(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "server_error",
                    "Token issue failed",
                );
            };
            (
                StatusCode::OK,
                [
                    (header::CACHE_CONTROL, "no-store"),
                    (header::PRAGMA, "no-cache"),
                ],
                Json(json!({
                    "access_token": access,
                    "token_type": "Bearer",
                    "expires_in": ACCESS_TOKEN_TTL_SECS,
                    "refresh_token": refresh,
                    "scope": scopes.join(" "),
                })),
            )
                .into_response()
        }
        "refresh_token" => {
            let Some(rt) = params_map.get("refresh_token") else {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_request",
                    "Missing refresh_token",
                );
            };
            let rt_hash = sha256_hex(rt);
            let row = state.db.read(|conn| {
                conn.query_row(
                    "SELECT r.grant_id, r.expires_at, r.rotated_at, r.revoked_at, g.user_id, g.scopes, g.revoked_at
                     FROM oauth_refresh_tokens r JOIN oauth_grants g ON g.id=r.grant_id
                     WHERE r.token_hash=?1",
                    params![rt_hash],
                    |r| {
                        Ok((
                            r.get::<_, String>(0)?,
                            r.get::<_, String>(1)?,
                            r.get::<_, Option<String>>(2)?,
                            r.get::<_, Option<String>>(3)?,
                            r.get::<_, String>(4)?,
                            r.get::<_, String>(5)?,
                            r.get::<_, Option<String>>(6)?,
                        ))
                    },
                )
                .optional()
                .map_err(ApiError::from)
            });
            let Ok(Some((
                grant_id,
                expires_at,
                rotated_at,
                rt_revoked,
                user_id,
                scopes_json,
                grant_revoked,
            ))) = row
            else {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_grant",
                    "Unknown refresh_token",
                );
            };
            if rotated_at.is_some() || rt_revoked.is_some() || grant_revoked.is_some() {
                return oauth_err(
                    StatusCode::BAD_REQUEST,
                    "invalid_grant",
                    "Refresh token revoked or rotated",
                );
            }
            if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(&expires_at) {
                if dt.with_timezone(&chrono::Utc) < chrono::Utc::now() {
                    return oauth_err(
                        StatusCode::BAD_REQUEST,
                        "invalid_grant",
                        "Refresh token expired",
                    );
                }
            }
            let now = now_iso();
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE oauth_refresh_tokens SET rotated_at=?1 WHERE token_hash=?2",
                    params![now, rt_hash],
                )?;
                Ok(())
            });
            let scopes: Vec<String> = serde_json::from_str(&scopes_json).unwrap_or_default();
            let Ok((access, new_refresh, _)) = issue_tokens(&state, &grant_id, &user_id, &scopes)
            else {
                return oauth_err(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "server_error",
                    "Token rotation failed",
                );
            };
            (
                StatusCode::OK,
                [
                    (header::CACHE_CONTROL, "no-store"),
                    (header::PRAGMA, "no-cache"),
                ],
                Json(json!({
                    "access_token": access,
                    "token_type": "Bearer",
                    "expires_in": ACCESS_TOKEN_TTL_SECS,
                    "refresh_token": new_refresh,
                    "scope": scopes.join(" "),
                })),
            )
                .into_response()
        }
        _ => oauth_err(
            StatusCode::BAD_REQUEST,
            "unsupported_grant_type",
            "Unsupported grant_type",
        ),
    }
}

async fn token_revoke(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let params_map = parse_form_or_json(&headers, &body);
    if let Some(tok) = params_map.get("token") {
        let th = sha256_hex(tok);
        let now = now_iso();
        let _ = state.db.write(|conn| {
            conn.execute(
                "UPDATE agent_credentials SET revoked_at=?1 WHERE token_hash=?2 AND revoked_at IS NULL",
                params![now, th],
            )?;
            conn.execute(
                "UPDATE oauth_refresh_tokens SET revoked_at=?1 WHERE token_hash=?2 AND revoked_at IS NULL",
                params![now, th],
            )?;
            Ok(())
        });
    }
    (
        StatusCode::OK,
        [(header::CACHE_CONTROL, "no-store")],
        Json(json!({ "ok": true })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct AuthorizeContextBody {
    client_id: String,
    redirect_uri: String,
    #[serde(default)]
    scope: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    code_challenge: Option<String>,
    #[serde(default)]
    code_challenge_method: Option<String>,
    #[serde(default)]
    state: Option<String>,
    #[serde(default)]
    resource: Option<String>,
}

async fn authorize_context(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AuthorizeContextBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let client: Option<(String, String, String)> = state.db.read(|conn| {
        conn.query_row(
            "SELECT client_id, name, redirect_uris FROM oauth_clients WHERE client_id=?1",
            params![body.client_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((cid, cname, uris_json)) = client else {
        return Err(ApiError::not_found("oauth_client_not_found"));
    };
    let uris: Vec<String> = serde_json::from_str(&uris_json).unwrap_or_default();
    if !uris.iter().any(|u| u == &body.redirect_uri) {
        return Err(ApiError::bad_request("invalid_redirect_uri"));
    }
    let requested = parse_scope_string(body.scope.as_deref()).map_err(ApiError::bad_request)?;
    let allowed = default_scopes_for_profile(actor.profile());
    let scopes: Vec<String> = if requested.is_empty() {
        vec!["library:read".into(), "personal:read".into()]
    } else {
        requested
            .into_iter()
            .filter(|s| allowed.contains(s))
            .collect()
    };
    Ok(Json(json!({
        "client_id": cid,
        "client_name": cname,
        "redirect_uri": body.redirect_uri,
        "scopes": scopes,
        "allowed_scopes": allowed,
        "state": body.state,
        "resource": body.resource,
        "code_challenge_method": body.code_challenge_method.unwrap_or_else(|| "S256".into()),
    })))
}

#[derive(Deserialize)]
struct AuthorizeDecisionBody {
    approve: bool,
    client_id: String,
    redirect_uri: String,
    #[serde(default)]
    scopes: Vec<String>,
    #[serde(default)]
    #[allow(dead_code)]
    code_challenge: Option<String>,
    #[serde(default)]
    code_challenge_method: Option<String>,
    #[serde(default)]
    state: Option<String>,
    #[serde(default)]
    resource: Option<String>,
}

async fn authorize_decision(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AuthorizeDecisionBody>,
) -> ApiResult<Json<Value>> {
    let actor = Actor::from_auth(&state, user, true)?;
    let mut url = url::Url::parse(&body.redirect_uri)
        .map_err(|_| ApiError::bad_request("invalid_redirect_uri"))?;
    if !body.approve {
        {
            let mut pairs = url.query_pairs_mut();
            pairs.append_pair("error", "access_denied");
            if let Some(ref st) = body.state {
                pairs.append_pair("state", st);
            }
        }
        return Ok(Json(json!({ "redirect_url": url.to_string() })));
    }
    let challenge = body
        .code_challenge
        .as_deref()
        .filter(|s| s.len() >= 43)
        .ok_or_else(|| ApiError::bad_request("pkce_required"))?;
    let method = body.code_challenge_method.as_deref().unwrap_or("S256");
    if method != "S256" {
        return Err(ApiError::bad_request("pkce_s256_required"));
    }
    let allowed = default_scopes_for_profile(actor.profile());
    let scopes: Vec<String> = body
        .scopes
        .into_iter()
        .filter(|s| is_valid_scope(s) && allowed.contains(s))
        .collect();
    let code = random_token("wscode_", 24);
    let code_hash = sha256_hex(&code);
    let now = now_iso();
    let expires = future_iso(AUTH_CODE_TTL_SECS);
    let scopes_json = serde_json::to_string(&scopes).unwrap_or_else(|_| "[]".into());
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO oauth_codes (code_hash, client_id, user_id, redirect_uri, scopes, code_challenge, code_challenge_method, resource, created_at, expires_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'S256', ?7, ?8, ?9)",
            params![code_hash, body.client_id, actor.user_id(), body.redirect_uri, scopes_json, challenge, body.resource, now, expires],
        )?;
        Ok(())
    })?;
    {
        let mut pairs = url.query_pairs_mut();
        pairs.append_pair("code", &code);
        if let Some(ref st) = body.state {
            pairs.append_pair("state", st);
        }
    }
    Ok(Json(json!({ "redirect_url": url.to_string() })))
}

async fn list_clients(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT client_id, name, redirect_uris, token_endpoint_auth_method, registration_source, created_at, last_used_at
             FROM oauth_clients ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([], |r| {
            let uris: Value = serde_json::from_str(&r.get::<_, String>(2)?).unwrap_or_else(|_| json!([]));
            Ok(json!({
                "client_id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(1)?,
                "redirect_uris": uris,
                "token_endpoint_auth_method": r.get::<_, String>(3)?,
                "registration_source": r.get::<_, String>(4)?,
                "created_at": r.get::<_, String>(5)?,
                "last_used_at": r.get::<_, Option<String>>(6)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    let total = items.len();
    Ok(Json(json!({
        "items": items,
        "total": total,
        "limit": 50,
        "offset": 0,
    })))
}

#[derive(Deserialize)]
struct CreateClientBody {
    name: String,
    redirect_uris: Vec<String>,
    #[serde(default = "default_auth_method")]
    token_endpoint_auth_method: String,
}

async fn create_client(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateClientBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_owner()?;
    let mut validated = Vec::new();
    for u in &body.redirect_uris {
        validated.push(validate_redirect_uri(u).map_err(ApiError::unprocessable)?);
    }
    let client_id = random_token("wsc_", 16);
    let client_secret = if body.token_endpoint_auth_method == "none" {
        None
    } else {
        Some(random_token("wssec_", 24))
    };
    let secret_hash = client_secret.as_deref().map(sha256_hex);
    let uris_json = serde_json::to_string(&validated).unwrap_or_else(|_| "[]".into());
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO oauth_clients (client_id, client_secret_hash, name, redirect_uris, token_endpoint_auth_method, registration_source, owner_user_id, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, 'manual', ?6, ?7)",
            params![client_id, secret_hash, body.name.trim(), uris_json, body.token_endpoint_auth_method, user.id, now],
        )?;
        Ok(())
    })?;
    let mut out = json!({
        "client_id": client_id,
        "name": body.name.trim(),
        "redirect_uris": validated,
        "token_endpoint_auth_method": body.token_endpoint_auth_method,
        "registration_source": "manual",
        "created_at": now,
    });
    if let Some(sec) = client_secret {
        out["client_secret"] = json!(sec);
    }
    Ok((StatusCode::CREATED, Json(out)))
}

async fn delete_client(
    State(state): State<AppState>,
    user: AuthUser,
    Path(client_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let n = state.db.write(|conn| {
        let n = conn.execute(
            "DELETE FROM oauth_clients WHERE client_id=?1",
            params![client_id],
        )?;
        Ok(n)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("oauth_client_not_found"));
    }
    Ok(Json(json!({ "ok": true, "client_id": client_id })))
}

async fn list_grants(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT g.id, g.client_id, c.name, g.scopes, g.resource, g.created_at, g.last_used_at, g.revoked_at
             FROM oauth_grants g LEFT JOIN oauth_clients c ON c.client_id=g.client_id
             WHERE g.user_id=?1 AND g.revoked_at IS NULL ORDER BY g.created_at DESC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            let scopes: Value = serde_json::from_str(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!([]));
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "client_id": r.get::<_, String>(1)?,
                "client_name": r.get::<_, Option<String>>(2)?,
                "scopes": scopes,
                "resource": r.get::<_, Option<String>>(4)?,
                "created_at": r.get::<_, String>(5)?,
                "last_used_at": r.get::<_, Option<String>>(6)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    let total = items.len();
    Ok(Json(json!({
        "items": items,
        "total": total,
        "limit": 50,
        "offset": 0,
    })))
}

async fn delete_grant(
    State(state): State<AppState>,
    user: AuthUser,
    Path(grant_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let now = now_iso();
    let n = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE oauth_grants SET revoked_at=?1 WHERE id=?2 AND user_id=?3 AND revoked_at IS NULL",
            params![now, grant_id, user.id],
        )?;
        if n > 0 {
            conn.execute(
                "UPDATE agent_credentials SET revoked_at=?1 WHERE oauth_grant_id=?2 AND revoked_at IS NULL",
                params![now, grant_id],
            )?;
            conn.execute(
                "UPDATE oauth_refresh_tokens SET revoked_at=?1 WHERE grant_id=?2 AND revoked_at IS NULL",
                params![now, grant_id],
            )?;
        }
        Ok(n)
    })?;
    if n == 0 {
        return Err(ApiError::not_found("oauth_grant_not_found"));
    }
    Ok(Json(json!({ "ok": true, "id": grant_id })))
}

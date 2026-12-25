use std::collections::HashSet;
use std::time::{SystemTime, UNIX_EPOCH};

use axum::{
    extract::{FromRequestParts, Path, State},
    http::{header, request::Parts, HeaderMap, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post, put},
    Json, Router,
};
use rand::RngCore;
use rusqlite::{params, OptionalExtension};
use scrypt::{scrypt, Params as ScryptParams};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use uuid::Uuid;

use crate::db::{Db, SqlScope};
use crate::error::{ApiError, ApiResult};
use crate::state::AppState;
use crate::APP_VERSION;

pub const COOKIE: &str = "wildstring_session";
pub const HTTPS_COOKIE: &str = "wildstring_session_https";
pub const HTTP_COOKIE: &str = "wildstring_session_http";
pub const SESSION_SECONDS: i64 = 7 * 24 * 60 * 60;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    Owner,
    Librarian,
    Editor,
    Listener,
}

impl Role {
    pub fn parse(s: &str) -> Self {
        match s {
            "owner" => Self::Owner,
            "librarian" => Self::Librarian,
            "editor" => Self::Editor,
            _ => Self::Listener,
        }
    }
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Owner => "owner",
            Self::Librarian => "librarian",
            Self::Editor => "editor",
            Self::Listener => "listener",
        }
    }
    pub fn is_owner(&self) -> bool {
        matches!(self, Self::Owner)
    }
    pub fn can_manage_library(&self) -> bool {
        matches!(self, Self::Owner | Self::Librarian)
    }
    pub fn can_edit(&self) -> bool {
        matches!(self, Self::Owner | Self::Librarian | Self::Editor)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuthUser {
    pub id: String,
    pub username: String,
    pub profile: String,
    pub role: Role,
    pub version: i64,
    pub display_name: String,
    pub email: String,
    pub enabled: bool,
    pub language: String,
    #[serde(skip_serializing)]
    pub token_scopes: Option<Vec<String>>,
    #[serde(skip_serializing)]
    pub session_token_hash: Option<String>,
    #[serde(skip_serializing)]
    pub allowed_libraries: Option<HashSet<String>>,
    #[serde(skip_serializing)]
    pub requested_library_id: Option<String>,
}

impl AuthUser {
    pub fn sql_scope(&self) -> SqlScope {
        SqlScope {
            user_id: self.id.clone(),
            library_id: self.requested_library_id.clone(),
            allowed_libraries: if self.role.is_owner() {
                None
            } else {
                self.allowed_libraries.clone()
            },
        }
    }

    pub fn require_owner(&self) -> ApiResult<()> {
        if self.role.is_owner() {
            Ok(())
        } else {
            Err(ApiError::forbidden("owner_required"))
        }
    }

    pub fn require_librarian(&self) -> ApiResult<()> {
        if self.role.can_manage_library() {
            Ok(())
        } else {
            Err(ApiError::forbidden("library_admin_required"))
        }
    }

    pub fn require_editor(&self) -> ApiResult<()> {
        if self.role.can_edit() {
            Ok(())
        } else {
            Err(ApiError::forbidden("editor_required"))
        }
    }

    pub fn can_access_library(&self, library_id: &str) -> bool {
        if self.role.is_owner() {
            return true;
        }
        match &self.allowed_libraries {
            None => true,
            Some(set) => set.contains(library_id),
        }
    }

    pub fn to_public_json(&self) -> Value {
        json!({
            "id": self.id,
            "username": self.username,
            "profile": self.profile,
            "version": self.version,
            "display_name": self.display_name,
            "email": self.email,
            "enabled": self.enabled,
            "language": self.language,
        })
    }
}

/// Password hash matching Python `auth.py`: scrypt(n=16384, r=8, p=1, dklen=64) stored as `salt_hex:digest_hex`.
pub fn hash_password(password: &str, salt_hex: Option<&str>) -> ApiResult<String> {
    let char_len = password.chars().count();
    if !(12..=128).contains(&char_len) || password.len() > 512 {
        return Err(ApiError::unprocessable("password_length_invalid"));
    }
    let salt_bytes = if let Some(sh) = salt_hex {
        hex::decode(sh).map_err(|_| ApiError::unprocessable("invalid_salt"))?
    } else {
        let mut s = [0u8; 16];
        rand::thread_rng().fill_bytes(&mut s);
        s.to_vec()
    };
    let params = ScryptParams::new(14, 8, 1, 64)
        .map_err(|e| ApiError::internal(format!("scrypt_params: {e}")))?;
    let mut output = [0u8; 64];
    scrypt(password.as_bytes(), &salt_bytes, &params, &mut output)
        .map_err(|e| ApiError::internal(format!("scrypt_failed: {e}")))?;
    Ok(format!(
        "{}:{}",
        hex::encode(&salt_bytes),
        hex::encode(output)
    ))
}

pub fn verify_password(stored_hash: Option<&str>, password: &str) -> bool {
    let dummy = "00000000000000000000000000000000:00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000";
    let expected = stored_hash.unwrap_or(dummy);
    let Some((salt_hex, _)) = expected.split_once(':') else {
        return false;
    };
    let Ok(computed) = hash_password(password, Some(salt_hex)) else {
        return false;
    };
    let eq: bool = computed.as_bytes().ct_eq(expected.as_bytes()).into();
    eq && stored_hash.is_some()
}

pub fn token_hash(token: &str) -> String {
    hex::encode(Sha256::digest(token.as_bytes()))
}

pub fn new_session_token() -> String {
    let mut buf = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut buf);
    hex::encode(buf)
}

pub fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

pub fn bootstrap_admin(db: &Db, password: &str) -> anyhow::Result<()> {
    let configured: bool = db
        .read(|conn| {
            let exists: Option<i64> = conn
                .query_row(
                    "SELECT 1 FROM users WHERE profile='owner' AND enabled=1 AND password_hash IS NOT NULL LIMIT 1",
                    [],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(exists.is_some())
        })
        .unwrap_or(false);
    if configured {
        return Ok(());
    }
    let hashed = hash_password(password, None).map_err(|e| anyhow::anyhow!("{e}"))?;
    db.write(|conn| {
        conn.execute(
            "UPDATE users SET password_hash=?1, profile='owner', enabled=1, version=version+1 WHERE id='admin' AND password_hash IS NULL",
            params![hashed],
        )?;
        Ok(())
    })
    .map_err(|e| anyhow::anyhow!("{e}"))?;
    Ok(())
}

pub fn extract_session_token(headers: &HeaderMap) -> Option<(String, bool)> {
    // Check Bearer token first (API/MCP credential)
    if let Some(auth_val) = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    {
        if let Some(tok) = auth_val
            .strip_prefix("Bearer ")
            .or_else(|| auth_val.strip_prefix("bearer "))
        {
            let t = tok.trim();
            if !t.is_empty() {
                return Some((t.to_string(), true));
            }
        }
    }
    // Check cookies
    if let Some(cookie_hdr) = headers.get(header::COOKIE).and_then(|v| v.to_str().ok()) {
        for name in [COOKIE, HTTPS_COOKIE, HTTP_COOKIE] {
            for part in cookie_hdr.split(';') {
                if let Some((k, v)) = part.trim().split_once('=') {
                    if k.trim() == name {
                        let val = v.trim();
                        if !val.is_empty() {
                            return Some((val.to_string(), false));
                        }
                    }
                }
            }
        }
    }
    None
}

pub fn load_allowed_libraries(db: &Db, user_id: &str, role: Role) -> HashSet<String> {
    if role.is_owner() {
        return db
            .read(|conn| {
                let mut stmt =
                    conn.prepare_cached("SELECT id FROM libraries WHERE enabled=1 ORDER BY rowid")?;
                let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
                Ok(rows.filter_map(Result::ok).collect())
            })
            .unwrap_or_default();
    }
    db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT l.id FROM libraries l JOIN user_library_access a ON a.library_id=l.id \
             WHERE a.user_id=?1 AND l.enabled=1 ORDER BY l.rowid",
        )?;
        let rows = stmt.query_map(params![user_id], |r| r.get::<_, String>(0))?;
        Ok(rows.filter_map(Result::ok).collect())
    })
    .unwrap_or_default()
}

type SessionRow = (String, String, String, i64, String, String, i64, String);
type CredRow = (
    String,
    String,
    String,
    i64,
    String,
    String,
    i64,
    String,
    String,
);
type LoginUserRow = (
    String,
    String,
    Option<String>,
    String,
    i64,
    String,
    String,
    String,
);

pub fn authenticate_request(
    state: &AppState,
    headers: &HeaderMap,
    query: Option<&str>,
) -> ApiResult<AuthUser> {
    let Some((raw_token, is_bearer)) = extract_session_token(headers) else {
        return Err(ApiError::unauthorized("authentication_required"));
    };
    let hash = token_hash(&raw_token);
    let requested_lib = headers
        .get("x-wildstring-library")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
        .map(ToString::to_string)
        .or_else(|| {
            query.and_then(|q| {
                url::form_urlencoded::parse(q.as_bytes())
                    .find(|(k, _)| k == "library_id")
                    .map(|(_, v)| v.trim().to_string())
                    .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
            })
        });

    // Fast path: check session cache
    if !is_bearer {
        if let Some(mut cached) = state.session_cache.get(&hash) {
            cached.requested_library_id = requested_lib;
            return Ok(cached);
        }
    }

    let now = now_unix();
    let user_opt = if is_bearer {
        // Check agent_credentials first, then sessions
        state.db.read(|conn| {
            let cred: Option<CredRow> = conn
                .query_row(
                    "SELECT u.id, u.username, u.profile, u.version, u.display_name, u.email, u.enabled, u.language, c.scopes
                     FROM agent_credentials c JOIN users u ON u.id=c.user_id
                     WHERE c.token_hash=?1 AND c.revoked_at IS NULL AND u.enabled=1",
                    params![hash],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?)),
                )
                .optional()?;
            if let Some((id, username, profile, version, display_name, email, enabled, language, scopes_json)) = cred {
                let role = Role::parse(&profile);
                let scopes: Vec<String> = serde_json::from_str(&scopes_json).unwrap_or_default();
                return Ok(Some((id, username, profile, role, version, display_name, email, enabled != 0, language, Some(scopes))));
            }
            let sess: Option<SessionRow> = conn
                .query_row(
                    "SELECT u.id, u.username, u.profile, u.version, u.display_name, u.email, u.enabled, u.language
                     FROM sessions s JOIN users u ON u.id=s.user_id
                     WHERE s.token_hash=?1 AND s.expires_at>?2 AND u.enabled=1",
                    params![hash, now],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?)),
                )
                .optional()?;
            Ok(sess.map(|(id, username, profile, version, display_name, email, enabled, language)| {
                let role = Role::parse(&profile);
                (id, username, profile, role, version, display_name, email, enabled != 0, language, None)
            }))
        })?
    } else {
        state.db.read(|conn| {
            let sess: Option<SessionRow> = conn
                .query_row(
                    "SELECT u.id, u.username, u.profile, u.version, u.display_name, u.email, u.enabled, u.language
                     FROM sessions s JOIN users u ON u.id=s.user_id
                     WHERE s.token_hash=?1 AND s.expires_at>?2 AND u.enabled=1",
                    params![hash, now],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?)),
                )
                .optional()?;
            Ok(sess.map(|(id, username, profile, version, display_name, email, enabled, language)| {
                let role = Role::parse(&profile);
                (id, username, profile, role, version, display_name, email, enabled != 0, language, None)
            }))
        })?
    };

    let Some((
        id,
        username,
        profile,
        role,
        version,
        display_name,
        email,
        enabled,
        language,
        token_scopes,
    )) = user_opt
    else {
        return Err(ApiError::unauthorized("invalid_session"));
    };

    let allowed = if role.is_owner() {
        None
    } else {
        Some(load_allowed_libraries(&state.db, &id, role))
    };

    let mut user = AuthUser {
        id,
        username,
        profile,
        role,
        version,
        display_name,
        email,
        enabled,
        language,
        token_scopes,
        session_token_hash: Some(hash.clone()),
        allowed_libraries: allowed,
        requested_library_id: None,
    };
    if !is_bearer {
        state.cache_session(hash, user.clone());
    }
    user.requested_library_id = requested_lib;
    Ok(user)
}

impl FromRequestParts<AppState> for AuthUser {
    type Rejection = ApiError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        authenticate_request(state, &parts.headers, parts.uri.query())
    }
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/auth/status", get(auth_status))
        .route("/api/v1/auth/login", post(login))
        .route("/api/v1/auth/logout", post(logout))
        .route("/api/v1/auth/password", post(change_password))
        .route("/api/v1/auth/profile", put(update_profile))
        .route("/api/v1/auth/preferences", put(update_preferences))
        .route("/api/v1/auth/{user_id}", put(admin_update_user))
        .route(
            "/api/v1/auth/{user_id}/password",
            post(admin_reset_password),
        )
        .route("/api/v1/manage/users", get(list_users).post(create_user))
        .route("/api/v1/manage/users/{user_id}", put(admin_update_user))
        .route(
            "/api/v1/manage/users/{user_id}/password",
            post(admin_reset_password),
        )
}

/// Build metadata matching Python `wildstring.get_build_info()`.
pub fn build_info() -> Value {
    let build_number = std::env::var("WILDSTRING_BUILD_NUMBER")
        .ok()
        .and_then(|s| s.trim().parse::<i64>().ok());
    let commit_sha = std::env::var("WILDSTRING_COMMIT_SHA")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let commit_time = std::env::var("WILDSTRING_COMMIT_TIME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let dirty = matches!(
        std::env::var("WILDSTRING_BUILD_DIRTY")
            .ok()
            .as_deref()
            .map(str::trim),
        Some("1") | Some("true") | Some("TRUE")
    );
    json!({
        "build_number": build_number,
        "commit_sha": commit_sha,
        "commit_time": commit_time,
        "dirty": dirty,
    })
}

/// Resolve concrete UI language (`"zh"` or `"en"`) matching Python `resolve_language()`.
pub fn resolve_language(preference: Option<&str>, accept_language: Option<&str>) -> &'static str {
    match preference {
        Some("zh") => return "zh",
        Some("en") => return "en",
        _ => {}
    }
    let header_val = accept_language.unwrap_or("");
    let truncated = if header_val.len() > 512 {
        let mut end = 512;
        while !header_val.is_char_boundary(end) {
            end -= 1;
        }
        &header_val[..end]
    } else {
        header_val
    };
    let mut ranked: Vec<(f64, usize, String)> = Vec::new();
    for (index, part) in truncated.split(',').enumerate() {
        let (tag_raw, params) = part.trim().split_once(';').unwrap_or((part.trim(), ""));
        let tag = tag_raw.trim().to_ascii_lowercase();
        if tag.is_empty() || tag == "*" {
            continue;
        }
        let mut quality = 1.0f64;
        for param in params.split(';') {
            if let Some((k, v)) = param.trim().split_once('=') {
                if k.trim().eq_ignore_ascii_case("q") {
                    quality = v.trim().parse::<f64>().unwrap_or(0.0);
                }
            }
        }
        if quality > 0.0 {
            ranked.push((-quality, index, tag));
        }
    }
    ranked.sort_by(|a, b| a.0.total_cmp(&b.0).then_with(|| a.1.cmp(&b.1)));
    for (_, _, tag) in ranked {
        let primary = tag.split('-').next().unwrap_or("");
        if primary == "zh" {
            return "zh";
        }
        if primary == "en" {
            return "en";
        }
    }
    "en"
}

async fn auth_status(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Response> {
    let (configured, server) = state.db.read(|conn| {
        let row: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM users WHERE profile='owner' AND enabled=1 AND password_hash IS NOT NULL LIMIT 1",
                [],
                |r| r.get(0),
            )
            .optional()?;
        let srv: Option<(String, Option<String>, Option<String>)> = conn
            .query_row(
                "SELECT instance_id, name, connection_policy FROM server_settings WHERE id=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (instance_id, name_opt, policy_opt) = srv.unwrap_or_else(|| (String::new(), None, None));
        let name = name_opt
            .or_else(|| {
                std::env::var("WILDSTRING_SERVER_NAME")
                    .ok()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
            })
            .unwrap_or_else(|| "撒野".to_string());
        let connection_policy = policy_opt
            .or_else(|| {
                std::env::var("WILDSTRING_CONNECTION_POLICY")
                    .ok()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
            })
            .unwrap_or_else(|| "legacy".to_string());
        Ok((
            row.is_some(),
            json!({
                "instance_id": instance_id,
                "name": name,
                "connection_policy": connection_policy,
            }),
        ))
    })?;
    let user = authenticate_request(&state, &headers, None).ok();
    let authenticated = user.is_some();
    let accept_lang = headers
        .get(header::ACCEPT_LANGUAGE)
        .and_then(|v| v.to_str().ok());
    let pref = user.as_ref().map(|u| u.language.as_str());
    let language = resolve_language(pref, accept_lang);

    let mut body = json!({
        "server": server,
        "configured": configured,
        "authenticated": authenticated,
        "version": APP_VERSION,
        "build": build_info(),
        "language": language,
    });
    if let Some(u) = user {
        body["user"] = u.to_public_json();
        body["capabilities"] = json!(["rich_metadata_filters"]);
    }

    let mut resp = (StatusCode::OK, Json(body)).into_response();
    resp.headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    Ok(resp)
}

#[derive(Deserialize)]
struct LoginBody {
    username: String,
    password: String,
}

async fn login(State(state): State<AppState>, Json(body): Json<LoginBody>) -> ApiResult<Response> {
    let username = body.username.clone();
    let password = body.password.clone();
    let row = state.db.read(|conn| {
        let configured: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM users WHERE profile='owner' AND enabled=1 AND password_hash IS NOT NULL LIMIT 1",
                [],
                |r| r.get(0),
            )
            .optional()?;
        if configured.is_none() {
            return Err(ApiError::service_unavailable("owner_setup_required"));
        }
        let user: Option<LoginUserRow> = conn
            .query_row(
                "SELECT id, username, password_hash, profile, version, display_name, email, language FROM users WHERE username=?1 COLLATE NOCASE AND enabled=1",
                params![username],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?)),
            )
            .optional()?;
        Ok(user)
    })?;

    let stored = row.as_ref().and_then(|r| r.2.clone());
    // Offload scrypt to blocking pool so async executor stays hot
    let ok = tokio::task::spawn_blocking(move || verify_password(stored.as_deref(), &password))
        .await
        .unwrap_or(false);

    let Some((id, uname, _, profile, version, display_name, email, language)) = row.filter(|_| ok)
    else {
        return Err(ApiError::unauthorized("invalid_credentials"));
    };

    let token = new_session_token();
    let hash = token_hash(&token);
    let expires_at = now_unix() + SESSION_SECONDS;
    let uid_clone = id.clone();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO sessions (token_hash, expires_at, user_id, transport) VALUES (?1, ?2, ?3, '')",
            params![hash, expires_at, uid_clone],
        )?;
        Ok(())
    })?;

    let user_json = json!({
        "id": id,
        "username": uname,
        "profile": profile,
        "version": version,
        "display_name": display_name,
        "email": email,
        "enabled": true,
        "language": language,
    });

    let cookie_val = if state.config.cookie_secure {
        format!(
            "{COOKIE}={token}; Path=/; HttpOnly; SameSite=Lax; Secure; Max-Age={SESSION_SECONDS}"
        )
    } else {
        format!("{COOKIE}={token}; Path=/; HttpOnly; SameSite=Lax; Max-Age={SESSION_SECONDS}")
    };

    let mut resp = (StatusCode::OK, Json(user_json)).into_response();
    if let Ok(hv) = HeaderValue::from_str(&cookie_val) {
        resp.headers_mut().append(header::SET_COOKIE, hv);
    }
    resp.headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    Ok(resp)
}

async fn logout(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Response> {
    if let Some((tok, _)) = extract_session_token(&headers) {
        let hash = token_hash(&tok);
        state.invalidate_session(&hash);
        state.db.write(|conn| {
            conn.execute("DELETE FROM sessions WHERE token_hash=?1", params![hash])?;
            Ok(())
        })?;
    }
    let mut resp = (StatusCode::OK, Json(json!({ "authenticated": false }))).into_response();
    if let Ok(hv) = HeaderValue::from_str(&format!(
        "{COOKIE}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"
    )) {
        resp.headers_mut().append(header::SET_COOKIE, hv);
    }
    Ok(resp)
}

#[derive(Deserialize)]
struct ChangePasswordBody {
    current_password: String,
    new_password: String,
}

async fn change_password(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ChangePasswordBody>,
) -> ApiResult<Json<Value>> {
    let current_hash: Option<String> = state.db.read(|conn| {
        conn.query_row(
            "SELECT password_hash FROM users WHERE id=?1",
            params![user.id],
            |r| r.get(0),
        )
        .map_err(ApiError::from)
    })?;
    let cp = body.current_password.clone();
    let ok = tokio::task::spawn_blocking(move || verify_password(current_hash.as_deref(), &cp))
        .await
        .unwrap_or(false);
    if !ok {
        return Err(ApiError::unauthorized("invalid_credentials"));
    }
    let np = body.new_password.clone();
    let new_hash = tokio::task::spawn_blocking(move || hash_password(&np, None))
        .await
        .map_err(|_| ApiError::internal("hash_join_error"))??;
    state.db.write(|conn| {
        conn.execute(
            "UPDATE users SET password_hash=?1, version=version+1 WHERE id=?2",
            params![new_hash, user.id],
        )?;
        conn.execute("DELETE FROM sessions WHERE user_id=?1", params![user.id])?;
        Ok(())
    })?;
    state.invalidate_user_sessions(&user.id);
    state.events.sessions_changed(&user.id);
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
struct ProfileBody {
    version: i64,
    username: String,
    #[serde(default)]
    display_name: String,
    #[serde(default)]
    email: String,
}

async fn update_profile(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ProfileBody>,
) -> ApiResult<Json<Value>> {
    let row = state.db.write(|conn| {
        let updated = conn.execute(
            "UPDATE users SET username=?1, display_name=?2, email=?3, version=version+1 WHERE id=?4 AND version=?5",
            params![body.username.trim(), body.display_name.trim(), body.email.trim(), user.id, body.version],
        )?;
        if updated == 0 {
            return Err(ApiError::conflict("version_conflict"));
        }
        conn.query_row(
            "SELECT id, username, profile, version, display_name, email, enabled, language FROM users WHERE id=?1",
            params![user.id],
            |r| Ok(json!({
                "id": r.get::<_, String>(0)?,
                "username": r.get::<_, String>(1)?,
                "profile": r.get::<_, String>(2)?,
                "version": r.get::<_, i64>(3)?,
                "display_name": r.get::<_, String>(4)?,
                "email": r.get::<_, String>(5)?,
                "enabled": r.get::<_, i64>(6)? != 0,
                "language": r.get::<_, String>(7)?,
            })),
        )
        .map_err(ApiError::from)
    })?;
    state.invalidate_user_sessions(&user.id);
    Ok(Json(row))
}

#[derive(Deserialize)]
struct PrefsBody {
    language: String,
}

async fn update_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<PrefsBody>,
) -> ApiResult<Json<Value>> {
    if !matches!(body.language.as_str(), "auto" | "zh" | "en") {
        return Err(ApiError::unprocessable("invalid_language"));
    }
    let row = state.db.write(|conn| {
        conn.execute(
            "UPDATE users SET language=?1 WHERE id=?2",
            params![body.language, user.id],
        )?;
        conn.query_row(
            "SELECT id, username, profile, version, display_name, email, enabled, language FROM users WHERE id=?1",
            params![user.id],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "username": r.get::<_, String>(1)?,
                    "profile": r.get::<_, String>(2)?,
                    "version": r.get::<_, i64>(3)?,
                    "display_name": r.get::<_, String>(4)?,
                    "email": r.get::<_, String>(5)?,
                    "enabled": r.get::<_, i64>(6)? != 0,
                    "language": r.get::<_, String>(7)?,
                }))
            },
        )
        .map_err(ApiError::from)
    })?;
    state.invalidate_user_sessions(&user.id);
    Ok(Json(row))
}

async fn list_users(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, username, profile, version, display_name, email, enabled, language FROM users ORDER BY username COLLATE NOCASE",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "username": r.get::<_, String>(1)?,
                "profile": r.get::<_, String>(2)?,
                "version": r.get::<_, i64>(3)?,
                "display_name": r.get::<_, String>(4)?,
                "email": r.get::<_, String>(5)?,
                "enabled": r.get::<_, i64>(6)? != 0,
                "language": r.get::<_, String>(7)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

#[derive(Deserialize)]
struct CreateUserBody {
    username: String,
    password: String,
    #[serde(default = "default_listener")]
    profile: String,
    #[serde(default)]
    library_ids: Option<Vec<String>>,
}
fn default_listener() -> String {
    "listener".to_string()
}

async fn create_user(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateUserBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_owner()?;
    if !matches!(
        body.profile.as_str(),
        "owner" | "librarian" | "editor" | "listener"
    ) {
        return Err(ApiError::unprocessable("invalid_profile"));
    }
    let pw = body.password.clone();
    let hashed = tokio::task::spawn_blocking(move || hash_password(&pw, None))
        .await
        .map_err(|_| ApiError::internal("hash_join"))??;
    let id = Uuid::new_v4().to_string();
    let uname = body.username.trim().to_string();
    let profile = body.profile.clone();
    let libs = body.library_ids.clone();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO users (id, username, password_hash, enabled, version, profile, display_name, email, language) VALUES (?1, ?2, ?3, 1, 1, ?4, '', '', 'auto')",
            params![id, uname, hashed, profile],
        ).map_err(|e| {
            if e.to_string().contains("UNIQUE") {
                ApiError::conflict("username_exists")
            } else {
                ApiError::from(e)
            }
        })?;
        let target_libs: Vec<String> = match libs {
            Some(explicit) => {
                let mut stmt = conn.prepare("SELECT id FROM libraries WHERE enabled=1")?;
                let available: HashSet<String> = stmt
                    .query_map([], |r| r.get::<_, String>(0))?
                    .filter_map(Result::ok)
                    .collect();
                for lib_id in &explicit {
                    if !available.contains(lib_id) {
                        return Err(ApiError::not_found("library_not_found"));
                    }
                }
                explicit
            }
            None => {
                let mut stmt = conn.prepare(
                    "SELECT id FROM libraries WHERE default_access=1 AND enabled=1",
                )?;
                let ids: Vec<String> = stmt
                    .query_map([], |r| r.get::<_, String>(0))?
                    .filter_map(Result::ok)
                    .collect();
                ids
            }
        };
        for lib_id in target_libs {
            conn.execute(
                "INSERT OR IGNORE INTO user_library_access (user_id, library_id) VALUES (?1, ?2)",
                params![id, lib_id],
            )?;
        }
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "username": uname,
            "profile": profile,
            "version": 1,
            "display_name": "",
            "email": "",
            "enabled": true,
            "language": "auto",
        })),
    ))
}

#[derive(Deserialize)]
struct UpdateUserBody {
    version: i64,
    profile: String,
    enabled: bool,
}

async fn admin_update_user(
    State(state): State<AppState>,
    user: AuthUser,
    Path(target_id): Path<String>,
    Json(body): Json<UpdateUserBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if !matches!(
        body.profile.as_str(),
        "owner" | "librarian" | "editor" | "listener"
    ) {
        return Err(ApiError::unprocessable("invalid_profile"));
    }
    let row = state.db.write(|conn| {
        let updated = conn.execute(
            "UPDATE users SET profile=?1, enabled=?2, version=version+1 WHERE id=?3 AND version=?4",
            params![body.profile, if body.enabled { 1i64 } else { 0i64 }, target_id, body.version],
        )?;
        if updated == 0 {
            return Err(ApiError::conflict("version_conflict"));
        }
        if !body.enabled {
            conn.execute("DELETE FROM sessions WHERE user_id=?1", params![target_id])?;
        }
        conn.query_row(
            "SELECT id, username, profile, version, display_name, email, enabled, language FROM users WHERE id=?1",
            params![target_id],
            |r| Ok(json!({
                "id": r.get::<_, String>(0)?,
                "username": r.get::<_, String>(1)?,
                "profile": r.get::<_, String>(2)?,
                "version": r.get::<_, i64>(3)?,
                "display_name": r.get::<_, String>(4)?,
                "email": r.get::<_, String>(5)?,
                "enabled": r.get::<_, i64>(6)? != 0,
                "language": r.get::<_, String>(7)?,
            })),
        )
        .map_err(ApiError::from)
    })?;
    state.invalidate_user_sessions(&target_id);
    Ok(Json(row))
}

#[derive(Deserialize)]
struct ResetPasswordBody {
    version: i64,
    new_password: String,
}

async fn admin_reset_password(
    State(state): State<AppState>,
    user: AuthUser,
    Path(target_id): Path<String>,
    Json(body): Json<ResetPasswordBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let pw = body.new_password.clone();
    let hashed = tokio::task::spawn_blocking(move || hash_password(&pw, None))
        .await
        .map_err(|_| ApiError::internal("hash_join"))??;
    state.db.write(|conn| {
        let updated = conn.execute(
            "UPDATE users SET password_hash=?1, version=version+1 WHERE id=?2 AND version=?3",
            params![hashed, target_id, body.version],
        )?;
        if updated == 0 {
            return Err(ApiError::conflict("version_conflict"));
        }
        conn.execute("DELETE FROM sessions WHERE user_id=?1", params![target_id])?;
        Ok(())
    })?;
    state.invalidate_user_sessions(&target_id);
    Ok(Json(json!({ "ok": true })))
}

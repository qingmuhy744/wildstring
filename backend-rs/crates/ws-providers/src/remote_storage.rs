//! Google Drive v3 remote storage: encrypted BYO OAuth secrets, code exchange + refresh,
//! folder validation, tree listing, incremental changes polling, LRU download cache, and
//! resumable upload with configurable endpoints for testing.

use std::path::{Path, PathBuf};
use std::time::Duration;

use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use axum::{
    extract::{Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use rand::RngCore;
use regex::Regex;
use reqwest::header::{
    AUTHORIZATION, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, LOCATION, RANGE,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{now_iso, now_unix, sha256_hex};

const FOLDER_MIME: &str = "application/vnd.google-apps.folder";
const DRIVE_FIELDS: &str = "id,name,mimeType,parents,trashed,size,md5Checksum,modifiedTime,version";
const MAX_JSON_BYTES: usize = 4 * 1024 * 1024;
const MIB: u64 = 1024 * 1024;
const UPLOAD_CHUNK_BYTES: usize = 8 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct DriveEndpoints {
    pub api_base: String,
    pub oauth_base: String,
    pub auth_url: String,
}

impl DriveEndpoints {
    pub fn from_env() -> Self {
        let env_or = |key: &str, default: &str| {
            std::env::var(key)
                .ok()
                .map(|s| s.trim().trim_end_matches('/').to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| default.to_string())
        };
        Self {
            api_base: env_or("WILDSTRING_GDRIVE_BASE_URL", "https://www.googleapis.com"),
            oauth_base: env_or(
                "WILDSTRING_GDRIVE_OAUTH_BASE_URL",
                "https://oauth2.googleapis.com",
            ),
            auth_url: env_or(
                "WILDSTRING_GDRIVE_AUTH_URL",
                "https://accounts.google.com/o/oauth2/v2/auth",
            ),
        }
    }
}

#[derive(Debug, Deserialize)]
pub struct CreateAccountBody {
    pub name: String,
    #[serde(default = "default_scope")]
    pub scope_mode: String,
    pub client_id: String,
    pub client_secret: String,
}

fn default_scope() -> String {
    "drive_file".to_string()
}

#[derive(Debug, Deserialize)]
pub struct AccountIdBody {
    pub account_id: String,
}

#[derive(Debug, Deserialize)]
pub struct FinishAuthBody {
    pub account_id: Option<String>,
    pub code: Option<String>,
    pub state: String,
}

#[derive(Debug, Deserialize)]
pub struct CreateLibraryBody {
    pub account_id: String,
    #[serde(default = "default_collection")]
    pub collection: String,
    #[serde(default)]
    pub library_id: Option<String>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub folder_id: Option<String>,
    #[serde(default)]
    pub root_folder_id: Option<String>,
    #[serde(default)]
    pub root_folder_name: Option<String>,
    #[serde(default = "default_cache_mb")]
    pub cache_max_mb: i64,
    #[serde(default)]
    pub default_access: bool,
    #[serde(default = "default_true")]
    pub auto_pair: bool,
}

fn default_collection() -> String {
    "music".to_string()
}

fn default_cache_mb() -> i64 {
    2048
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Deserialize)]
pub struct SyncBody {
    #[serde(default = "default_collection")]
    pub collection: String,
    pub library_id: String,
}

#[derive(Debug, Deserialize)]
pub struct CacheUpdateBody {
    #[serde(default = "default_collection")]
    pub collection: String,
    pub library_id: String,
    pub cache_max_mb: i64,
}

#[derive(Debug, Default, Deserialize)]
pub struct CallbackQuery {
    pub code: Option<String>,
    pub state: Option<String>,
    pub error: Option<String>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/remote-storage/accounts",
            get(list_accounts).post(create_account),
        )
        .route("/api/v1/remote-storage/authorize", post(authorize))
        .route("/api/v1/remote-storage/callback", get(callback))
        .route("/api/v1/remote-storage/callback.js", get(callback_script))
        .route("/api/v1/remote-storage/finish", post(finish_auth))
        .route("/api/v1/remote-storage/libraries", post(bind_library))
        .route("/api/v1/remote-storage/revoke", post(revoke))
        .route("/api/v1/remote-storage/sync", post(sync_library))
        .route("/api/v1/remote-storage/test", post(test_connection))
        .route("/api/v1/remote-storage/cache", post(update_cache))
        .route("/api/v1/remote-storage/cache/clear", post(clear_cache))
}

fn secrets_dir(state: &AppState) -> PathBuf {
    state.config.data_dir.join("storage-secrets")
}

fn remote_cache_dir(state: &AppState) -> PathBuf {
    state.config.data_dir.join("remote-cache")
}

fn valid_drive_file_id(id: &str) -> bool {
    let re = Regex::new(r"^[A-Za-z0-9_-]{1,256}$").expect("valid regex");
    re.is_match(id)
}

fn load_or_create_master_key(state: &AppState) -> ApiResult<[u8; 32]> {
    let dir = secrets_dir(state);
    std::fs::create_dir_all(&dir)?;
    let key_path = dir.join(".master.key");
    if key_path.is_file() {
        let bytes = std::fs::read(&key_path)?;
        if bytes.len() == 32 {
            let mut key = [0u8; 32];
            key.copy_from_slice(&bytes);
            return Ok(key);
        }
    }
    let mut key = [0u8; 32];
    rand::thread_rng().fill_bytes(&mut key);
    std::fs::write(&key_path, key)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&key_path, std::fs::Permissions::from_mode(0o600));
    }
    Ok(key)
}

fn save_encrypted_secret(state: &AppState, name: &str, value: &Value) -> ApiResult<()> {
    if name.contains('/') || name.contains('\\') || name.contains("..") {
        return Err(ApiError::unprocessable("remote_storage_invalid_secret_ref"));
    }
    let key = load_or_create_master_key(state)?;
    let cipher = Aes256Gcm::new_from_slice(&key)
        .map_err(|_| ApiError::internal("remote_storage_cipher_error"))?;
    let mut nonce_bytes = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut nonce_bytes);
    let nonce = Nonce::from_slice(&nonce_bytes);
    let plaintext = serde_json::to_vec(value)?;
    let ct = cipher
        .encrypt(nonce, plaintext.as_slice())
        .map_err(|_| ApiError::internal("remote_storage_encrypt_failed"))?;
    let mut out = Vec::with_capacity(12 + ct.len());
    out.extend_from_slice(&nonce_bytes);
    out.extend_from_slice(&ct);
    let path = secrets_dir(state).join(name);
    std::fs::write(&path, out)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

fn read_encrypted_secret(state: &AppState, name: &str) -> Option<Value> {
    if name.contains('/') || name.contains('\\') || name.contains("..") {
        return None;
    }
    let data = std::fs::read(secrets_dir(state).join(name)).ok()?;
    if data.len() < 13 {
        return None;
    }
    let key = load_or_create_master_key(state).ok()?;
    let cipher = Aes256Gcm::new_from_slice(&key).ok()?;
    let nonce = Nonce::from_slice(&data[..12]);
    let pt = cipher.decrypt(nonce, &data[12..]).ok()?;
    serde_json::from_slice(&pt).ok()
}

fn remove_secret(state: &AppState, name: &str) {
    if !name.contains('/') && !name.contains('\\') && !name.contains("..") {
        let _ = std::fs::remove_file(secrets_dir(state).join(name));
    }
}

fn map_drive_status(status: reqwest::StatusCode) -> ApiError {
    match status.as_u16() {
        401 => ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        },
        403 => ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_forbidden".to_string(),
        },
        404 => ApiError::Custom {
            status: StatusCode::UNPROCESSABLE_ENTITY,
            detail: "remote_storage_file_not_found".to_string(),
        },
        429 => ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_rate_limited".to_string(),
        },
        _ => ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        },
    }
}

#[derive(Debug, Clone)]
pub struct AccountRecord {
    pub id: String,
    pub scope_mode: String,
    pub client_id: String,
    pub secret_ref: String,
    pub token_ref: String,
    pub status: String,
    pub version: i64,
}

pub fn load_account_pub(state: &AppState, account_id: &str) -> ApiResult<AccountRecord> {
    load_account(state, account_id)
}

fn load_account(state: &AppState, account_id: &str) -> ApiResult<AccountRecord> {
    state.db.read(|conn| {
        conn.query_row(
            "SELECT id, scope_mode, client_id, secret_ref, token_ref, status, version
             FROM remote_storage_accounts WHERE id = ?",
            params![account_id],
            |r| {
                Ok(AccountRecord {
                    id: r.get(0)?,
                    scope_mode: r.get(1)?,
                    client_id: r.get(2)?,
                    secret_ref: r.get(3)?,
                    token_ref: r.get(4)?,
                    status: r.get(5)?,
                    version: r.get(6)?,
                })
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("remote_storage_account_not_found"))
    })
}

fn public_account_json(state: &AppState, account_id: &str) -> ApiResult<Value> {
    state.db.read(|conn| {
        conn.query_row(
            "SELECT id, provider, name, scope_mode, client_id, account_email, status, last_error, created_at, updated_at, version
             FROM remote_storage_accounts WHERE id = ?",
            params![account_id],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "provider": r.get::<_, String>(1)?,
                    "name": r.get::<_, String>(2)?,
                    "scope_mode": r.get::<_, String>(3)?,
                    "client_id": r.get::<_, String>(4)?,
                    "account_email": r.get::<_, Option<String>>(5)?,
                    "status": r.get::<_, String>(6)?,
                    "last_error": r.get::<_, Option<String>>(7)?,
                    "created_at": r.get::<_, String>(8)?,
                    "updated_at": r.get::<_, String>(9)?,
                    "version": r.get::<_, i64>(10)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("remote_storage_account_not_found"))
    })
}

fn binding_public_json(state: &AppState, collection: &str, library_id: &str) -> ApiResult<Value> {
    state.db.read(|conn| {
        conn.query_row(
            "SELECT l.collection, l.library_id, l.account_id, l.root_folder_id, l.root_folder_name,
                    l.last_synced_at, l.cache_max_mb, l.version,
                    a.scope_mode, a.status, a.last_error,
                    (SELECT COALESCE(SUM(c.size_bytes), 0) FROM remote_media_cache c
                     WHERE c.collection = l.collection AND c.library_id = l.library_id)
             FROM library_remote_storage l
             JOIN remote_storage_accounts a ON a.id = l.account_id
             WHERE l.collection = ? AND l.library_id = ?",
            params![collection, library_id],
            |r| {
                Ok(json!({
                    "collection": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "account_id": r.get::<_, String>(2)?,
                    "root_folder_id": r.get::<_, String>(3)?,
                    "root_folder_name": r.get::<_, String>(4)?,
                    "last_synced_at": r.get::<_, Option<String>>(5)?,
                    "cache_max_mb": r.get::<_, i64>(6)?,
                    "version": r.get::<_, i64>(7)?,
                    "scope_mode": r.get::<_, String>(8)?,
                    "account_status": r.get::<_, String>(9)?,
                    "last_error": r.get::<_, Option<String>>(10)?,
                    "cache_used_bytes": r.get::<_, i64>(11)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("remote_storage_library_not_found"))
    })
}

fn record_account_error(state: &AppState, account: &AccountRecord, code: Option<&str>) {
    let next_status = if code == Some("remote_storage_auth_required") {
        "auth_required"
    } else if code.is_none() {
        "connected"
    } else {
        account.status.as_str()
    };
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE remote_storage_accounts
             SET status = ?, last_error = ?, updated_at = ?, version = version + 1
             WHERE id = ? AND version = ?",
            params![next_status, code, now_iso(), account.id, account.version],
        )?;
        Ok(())
    });
}

/// Exchange an OAuth grant (authorization_code or refresh_token) against Google's token endpoint.
pub async fn oauth_token_exchange(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    extra_fields: &[(&str, &str)],
) -> ApiResult<Value> {
    let secret = read_encrypted_secret(state, &account.secret_ref)
        .and_then(|v| {
            v.get("client_secret")
                .and_then(Value::as_str)
                .map(str::to_string)
        })
        .ok_or_else(|| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        })?;
    let mut form: Vec<(&str, &str)> = vec![
        ("client_id", account.client_id.as_str()),
        ("client_secret", secret.as_str()),
    ];
    form.extend_from_slice(extra_fields);

    let url = format!("{}/token", endpoints.oauth_base);
    let resp = state
        .http
        .post(&url)
        .form(&form)
        .timeout(Duration::from_secs(15))
        .send()
        .await
        .map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        })?;
    if resp.status().as_u16() == 400 || resp.status().as_u16() == 401 {
        return Err(ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        });
    }
    if !resp.status().is_success() {
        return Err(map_drive_status(resp.status()));
    }
    let body: Value = resp.json().await.map_err(|_| ApiError::Custom {
        status: StatusCode::SERVICE_UNAVAILABLE,
        detail: "remote_storage_invalid_response".to_string(),
    })?;
    let Some(access_token) = body.get("access_token").and_then(Value::as_str) else {
        return Err(ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        });
    };
    let expires_in = body
        .get("expires_in")
        .and_then(Value::as_f64)
        .unwrap_or(3600.0);
    let prev_refresh = extra_fields
        .iter()
        .find(|(k, _)| *k == "refresh_token")
        .map(|(_, v)| v.to_string());
    let refresh_token = body
        .get("refresh_token")
        .and_then(Value::as_str)
        .map(str::to_string)
        .or(prev_refresh);
    let token_obj = json!({
        "access_token": access_token,
        "refresh_token": refresh_token,
        "expires_at": now_unix() + expires_in,
    });
    save_encrypted_secret(state, &account.token_ref, &token_obj)?;
    Ok(token_obj)
}

/// Return a valid Drive access token, refreshing automatically when expired or rejected.
pub async fn get_access_token(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    rejected_token: Option<&str>,
) -> ApiResult<String> {
    let tok = read_encrypted_secret(state, &account.token_ref).ok_or_else(|| ApiError::Custom {
        status: StatusCode::SERVICE_UNAVAILABLE,
        detail: "remote_storage_auth_required".to_string(),
    })?;
    let cur_access = tok.get("access_token").and_then(Value::as_str);
    let expires_at = tok.get("expires_at").and_then(Value::as_f64).unwrap_or(0.0);
    let rejected = rejected_token.is_some() && rejected_token == cur_access;
    if !rejected && expires_at > now_unix() + 30.0 {
        if let Some(a) = cur_access {
            if !a.is_empty() {
                return Ok(a.to_string());
            }
        }
    }
    let refresh = tok
        .get("refresh_token")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        })?;
    let refreshed = oauth_token_exchange(
        state,
        endpoints,
        account,
        &[("grant_type", "refresh_token"), ("refresh_token", refresh)],
    )
    .await?;
    refreshed
        .get("access_token")
        .and_then(Value::as_str)
        .map(str::to_string)
        .ok_or_else(|| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_auth_required".to_string(),
        })
}

/// Perform an authenticated Drive v3 JSON request with automatic 401 refresh retry.
pub async fn drive_json_request(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    method: reqwest::Method,
    path: &str,
    query: &[(&str, String)],
    payload: Option<&Value>,
) -> ApiResult<Value> {
    let mut token = get_access_token(state, endpoints, account, None).await?;
    let url = format!("{}{}", endpoints.api_base, path);
    for attempt in 0..2 {
        let mut req = state
            .http
            .request(method.clone(), &url)
            .query(query)
            .header(AUTHORIZATION, format!("Bearer {token}"))
            .timeout(Duration::from_secs(20));
        if let Some(body) = payload {
            req = req.json(body);
        }
        let resp = req.send().await.map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        })?;
        if resp.status().as_u16() == 401 && attempt == 0 {
            token = get_access_token(state, endpoints, account, Some(&token)).await?;
            continue;
        }
        if !resp.status().is_success() {
            return Err(map_drive_status(resp.status()));
        }
        let bytes = resp.bytes().await.map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        })?;
        if bytes.len() > MAX_JSON_BYTES {
            return Err(ApiError::Custom {
                status: StatusCode::SERVICE_UNAVAILABLE,
                detail: "remote_storage_invalid_response".to_string(),
            });
        }
        let v: Value = serde_json::from_slice(&bytes).map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_invalid_response".to_string(),
        })?;
        return Ok(v);
    }
    Err(ApiError::Custom {
        status: StatusCode::SERVICE_UNAVAILABLE,
        detail: "remote_storage_auth_required".to_string(),
    })
}

/// List direct children of a Google Drive folder (following `nextPageToken`).
pub async fn drive_list_children(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    folder_id: &str,
) -> ApiResult<Vec<Value>> {
    if !valid_drive_file_id(folder_id) {
        return Err(ApiError::unprocessable("remote_storage_folder_invalid"));
    }
    let mut out = Vec::new();
    let mut page_token: Option<String> = None;
    let fields = format!("nextPageToken,files({DRIVE_FIELDS})");
    let q = format!("'{folder_id}' in parents and trashed=false");
    loop {
        let mut params = vec![
            ("q", q.clone()),
            ("pageSize", "1000".to_string()),
            ("fields", fields.clone()),
            ("spaces", "drive".to_string()),
        ];
        if let Some(ref pt) = page_token {
            params.push(("pageToken", pt.clone()));
        }
        let page = drive_json_request(
            state,
            endpoints,
            account,
            reqwest::Method::GET,
            "/drive/v3/files",
            &params,
            None,
        )
        .await?;
        if let Some(files) = page.get("files").and_then(Value::as_array) {
            out.extend(files.iter().cloned());
        }
        page_token = page
            .get("nextPageToken")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        if page_token.is_none() {
            break;
        }
    }
    Ok(out)
}

/// Poll incremental changes from `/drive/v3/changes`.
pub async fn drive_list_changes(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    start_page_token: &str,
) -> ApiResult<(Vec<(String, Option<Value>)>, String)> {
    let mut changes_out = Vec::new();
    let mut page_token = start_page_token.to_string();
    let fields =
        format!("nextPageToken,newStartPageToken,changes(fileId,removed,file({DRIVE_FIELDS}))");
    loop {
        let page = drive_json_request(
            state,
            endpoints,
            account,
            reqwest::Method::GET,
            "/drive/v3/changes",
            &[
                ("pageToken", page_token.clone()),
                ("pageSize", "1000".to_string()),
                ("spaces", "drive".to_string()),
                ("includeRemoved", "true".to_string()),
                ("fields", fields.clone()),
            ],
            None,
        )
        .await?;
        if let Some(changes) = page.get("changes").and_then(Value::as_array) {
            for ch in changes {
                if let Some(fid) = ch.get("fileId").and_then(Value::as_str) {
                    let removed = ch.get("removed").and_then(Value::as_bool).unwrap_or(false);
                    let file = if removed {
                        None
                    } else {
                        ch.get("file").cloned()
                    };
                    changes_out.push((fid.to_string(), file));
                }
            }
        }
        if let Some(next) = page
            .get("nextPageToken")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            page_token = next.to_string();
            continue;
        }
        let new_start = page
            .get("newStartPageToken")
            .and_then(Value::as_str)
            .unwrap_or(&page_token)
            .to_string();
        return Ok((changes_out, new_start));
    }
}

#[derive(Debug, Clone)]
pub struct DriveDownloadTarget<'a> {
    pub collection: &'a str,
    pub library_id: &'a str,
    pub cache_key: &'a str,
    pub remote_file_id: &'a str,
    pub remote_version: &'a str,
    pub remote_md5: Option<&'a str>,
}

/// Download a file (or byte range) from Google Drive and store in the per-library LRU cache
/// enforcing `cache_max_mb`.
pub async fn drive_download_to_cache(
    state: &AppState,
    endpoints: &DriveEndpoints,
    target: DriveDownloadTarget<'_>,
) -> ApiResult<Vec<u8>> {
    let DriveDownloadTarget {
        collection,
        library_id,
        cache_key,
        remote_file_id,
        remote_version,
        remote_md5,
    } = target;
    if !valid_drive_file_id(remote_file_id) {
        return Err(ApiError::unprocessable("remote_storage_folder_invalid"));
    }
    let cache_dir = remote_cache_dir(state);
    // Check existing cache hit.
    let cached_filename: Option<String> = state.db.write(|conn| {
        let row: Option<(String, String, Option<String>)> = conn
            .query_row(
                "SELECT filename, remote_version, remote_md5 FROM remote_media_cache WHERE cache_key = ?",
                params![cache_key],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        if let Some((fname, ver, md5)) = row {
            if ver == remote_version && md5.as_deref() == remote_md5 {
                conn.execute(
                    "UPDATE remote_media_cache SET accessed_at = ? WHERE cache_key = ?",
                    params![now_unix(), cache_key],
                )?;
                return Ok(Some(fname));
            }
            conn.execute("DELETE FROM remote_media_cache WHERE cache_key = ?", params![cache_key])?;
        }
        Ok(None)
    })?;
    if let Some(ref fname) = cached_filename {
        let path = cache_dir.join(fname);
        if let Ok(bytes) = std::fs::read(&path) {
            return Ok(bytes);
        }
    }

    let (account_id, cache_max_mb): (String, i64) = state.db.read(|conn| {
        conn.query_row(
            "SELECT account_id, cache_max_mb FROM library_remote_storage WHERE collection = ? AND library_id = ?",
            params![collection, library_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("remote_storage_library_not_found"))
    })?;
    let account = load_account(state, &account_id)?;
    let token = get_access_token(state, endpoints, &account, None).await?;
    let url = format!("{}/drive/v3/files/{remote_file_id}", endpoints.api_base);
    let resp = state
        .http
        .get(&url)
        .query(&[("alt", "media")])
        .header(AUTHORIZATION, format!("Bearer {token}"))
        .header(RANGE, "bytes=0-")
        .timeout(Duration::from_secs(60))
        .send()
        .await
        .map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        })?;
    if !resp.status().is_success() {
        return Err(map_drive_status(resp.status()));
    }
    let bytes = resp.bytes().await.map_err(|_| ApiError::Custom {
        status: StatusCode::SERVICE_UNAVAILABLE,
        detail: "remote_storage_incomplete".to_string(),
    })?;

    let budget = (cache_max_mb.max(0) as u64).saturating_mul(MIB);
    let size = bytes.len() as u64;
    if budget > 0 && size > 0 && size <= budget {
        std::fs::create_dir_all(&cache_dir)?;
        let fname = format!("{}.bin", sha256_hex(cache_key.as_bytes()));
        let full_path = cache_dir.join(&fname);
        std::fs::write(&full_path, &bytes)?;
        let now = now_unix();
        state.db.write(|conn| {
            conn.execute(
                "INSERT INTO remote_media_cache(cache_key, collection, library_id, remote_version, remote_md5, filename, size_bytes, accessed_at)
                 VALUES(?, ?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT(cache_key) DO UPDATE SET
                   remote_version = excluded.remote_version,
                   remote_md5 = excluded.remote_md5,
                   filename = excluded.filename,
                   size_bytes = excluded.size_bytes,
                   accessed_at = excluded.accessed_at",
                params![cache_key, collection, library_id, remote_version, remote_md5, fname, size as i64, now],
            )?;
            trim_remote_cache_conn(conn, &cache_dir, collection, library_id, budget)?;
            Ok(())
        })?;
    }
    Ok(bytes.to_vec())
}

fn trim_remote_cache_conn(
    conn: &rusqlite::Connection,
    cache_dir: &Path,
    collection: &str,
    library_id: &str,
    budget_bytes: u64,
) -> rusqlite::Result<()> {
    let mut stmt = conn.prepare(
        "SELECT cache_key, filename, size_bytes
         FROM remote_media_cache
         WHERE collection = ? AND library_id = ?
         ORDER BY accessed_at ASC, cache_key ASC",
    )?;
    let rows: Vec<(String, String, i64)> = stmt
        .query_map(params![collection, library_id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })?
        .collect::<Result<_, _>>()?;
    let mut total: u64 = rows.iter().map(|(_, _, sz)| (*sz).max(0) as u64).sum();
    for (key, fname, sz) in rows {
        if total <= budget_bytes {
            break;
        }
        let _ = std::fs::remove_file(cache_dir.join(&fname));
        conn.execute(
            "DELETE FROM remote_media_cache WHERE cache_key = ?",
            params![key],
        )?;
        total = total.saturating_sub(sz.max(0) as u64);
    }
    Ok(())
}

/// Resumable upload to Google Drive v3 (`/upload/drive/v3/files?uploadType=resumable`).
pub async fn drive_upload_bytes(
    state: &AppState,
    endpoints: &DriveEndpoints,
    account: &AccountRecord,
    folder_id: &str,
    filename: &str,
    mime_type: &str,
    data: &[u8],
) -> ApiResult<Value> {
    if account.scope_mode != "drive_file" {
        return Err(ApiError::conflict("remote_storage_read_only"));
    }
    if !valid_drive_file_id(folder_id) {
        return Err(ApiError::unprocessable("remote_storage_folder_invalid"));
    }
    let token = get_access_token(state, endpoints, account, None).await?;
    let init_url = format!("{}/upload/drive/v3/files", endpoints.api_base);
    let total = data.len();
    let init_resp = state
        .http
        .post(&init_url)
        .query(&[("uploadType", "resumable"), ("fields", DRIVE_FIELDS)])
        .header(AUTHORIZATION, format!("Bearer {token}"))
        .header(CONTENT_TYPE, "application/json")
        .header("X-Upload-Content-Type", mime_type)
        .header("X-Upload-Content-Length", total.to_string())
        .json(&json!({ "name": filename, "parents": [folder_id] }))
        .timeout(Duration::from_secs(20))
        .send()
        .await
        .map_err(|_| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_unavailable".to_string(),
        })?;
    if !init_resp.status().is_success() {
        return Err(map_drive_status(init_resp.status()));
    }
    let upload_url = init_resp
        .headers()
        .get(LOCATION)
        .and_then(|v| v.to_str().ok())
        .ok_or_else(|| ApiError::Custom {
            status: StatusCode::SERVICE_UNAVAILABLE,
            detail: "remote_storage_invalid_upload_session".to_string(),
        })?
        .to_string();

    let mut offset = 0usize;
    loop {
        let end = (offset + UPLOAD_CHUNK_BYTES).min(total);
        let chunk = data[offset..end].to_vec();
        let range = if total == 0 {
            "bytes */0".to_string()
        } else {
            format!("bytes {offset}-{}/{total}", end - 1)
        };
        let put_resp = state
            .http
            .put(&upload_url)
            .header(AUTHORIZATION, format!("Bearer {token}"))
            .header(CONTENT_TYPE, mime_type)
            .header(CONTENT_LENGTH, chunk.len().to_string())
            .header(CONTENT_RANGE, range)
            .body(chunk)
            .timeout(Duration::from_secs(60))
            .send()
            .await
            .map_err(|_| ApiError::Custom {
                status: StatusCode::SERVICE_UNAVAILABLE,
                detail: "remote_storage_unavailable".to_string(),
            })?;
        let status = put_resp.status().as_u16();
        if status == 308 {
            offset = end;
            if offset >= total {
                return Err(ApiError::Custom {
                    status: StatusCode::SERVICE_UNAVAILABLE,
                    detail: "remote_storage_incomplete".to_string(),
                });
            }
            continue;
        }
        if !put_resp.status().is_success() {
            return Err(map_drive_status(put_resp.status()));
        }
        return put_resp
            .json::<Value>()
            .await
            .map_err(|_| ApiError::Custom {
                status: StatusCode::SERVICE_UNAVAILABLE,
                detail: "remote_storage_invalid_response".to_string(),
            });
    }
}

/// Synchronize a bound Google Drive library using incremental `/drive/v3/changes` when a cursor
/// exists, or full tree listing on first sync.
pub async fn run_drive_sync(
    state: &AppState,
    endpoints: &DriveEndpoints,
    collection: &str,
    library_id: &str,
) -> ApiResult<Value> {
    let binding: (String, String, Option<String>) = state.db.read(|conn| {
        conn.query_row(
            "SELECT account_id, root_folder_id, changes_page_token
             FROM library_remote_storage
             WHERE collection = ? AND library_id = ?",
            params![collection, library_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("remote_storage_library_not_found"))
    })?;
    let (account_id, root_folder_id, cursor) = binding;
    let account = load_account(state, &account_id)?;

    let (changes_count, new_cursor, tree_size) = match cursor {
        Some(ref page_token) if !page_token.is_empty() => {
            let (changes, next_token) =
                drive_list_changes(state, endpoints, &account, page_token).await?;
            let ch_len = changes.len();
            let count = state.db.write(|conn| {
                for (fid, maybe_file) in changes {
                    match maybe_file {
                        None => {
                            conn.execute(
                                "DELETE FROM remote_drive_tree WHERE collection = ? AND library_id = ? AND file_id = ?",
                                params![collection, library_id, fid],
                            )?;
                            conn.execute(
                                "UPDATE remote_media_objects SET available = 0 WHERE collection = ? AND library_id = ? AND remote_file_id = ?",
                                params![collection, library_id, fid],
                            )?;
                        }
                        Some(meta) => {
                            let trashed = meta.get("trashed").and_then(Value::as_bool).unwrap_or(false);
                            if trashed {
                                conn.execute(
                                    "DELETE FROM remote_drive_tree WHERE collection = ? AND library_id = ? AND file_id = ?",
                                    params![collection, library_id, fid],
                                )?;
                            } else {
                                conn.execute(
                                    "INSERT INTO remote_drive_tree(collection, library_id, file_id, metadata)
                                     VALUES(?, ?, ?, ?)
                                     ON CONFLICT(collection, library_id, file_id) DO UPDATE SET metadata = excluded.metadata",
                                    params![
                                        collection,
                                        library_id,
                                        fid,
                                        serde_json::to_string(&meta).unwrap_or_else(|_| "{}".to_string()),
                                    ],
                                )?;
                            }
                        }
                    }
                }
                let n: i64 = conn.query_row(
                    "SELECT COUNT(*) FROM remote_drive_tree WHERE collection = ? AND library_id = ?",
                    params![collection, library_id],
                    |r| r.get(0),
                )?;
                Ok(n)
            })?;
            (ch_len, next_token, count)
        }
        _ => {
            let start_tok = drive_json_request(
                state,
                endpoints,
                &account,
                reqwest::Method::GET,
                "/drive/v3/changes/startPageToken",
                &[],
                None,
            )
            .await?
            .get("startPageToken")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();

            let mut stack = vec![root_folder_id.clone()];
            let mut visited = std::collections::HashSet::new();
            visited.insert(root_folder_id.clone());
            let mut items = Vec::new();
            while let Some(folder) = stack.pop() {
                let children = drive_list_children(state, endpoints, &account, &folder).await?;
                for item in children {
                    let Some(fid) = item.get("id").and_then(Value::as_str) else {
                        continue;
                    };
                    if !visited.insert(fid.to_string()) {
                        continue;
                    }
                    if item.get("mimeType").and_then(Value::as_str) == Some(FOLDER_MIME) {
                        stack.push(fid.to_string());
                    }
                    items.push((fid.to_string(), item));
                }
            }
            let item_count = items.len();
            state.db.write(|conn| {
                conn.execute(
                    "DELETE FROM remote_drive_tree WHERE collection = ? AND library_id = ?",
                    params![collection, library_id],
                )?;
                for (fid, meta) in items {
                    conn.execute(
                        "INSERT INTO remote_drive_tree(collection, library_id, file_id, metadata)
                         VALUES(?, ?, ?, ?)",
                        params![
                            collection,
                            library_id,
                            fid,
                            serde_json::to_string(&meta).unwrap_or_else(|_| "{}".to_string()),
                        ],
                    )?;
                }
                Ok(())
            })?;
            (item_count, start_tok, item_count as i64)
        }
    };

    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE library_remote_storage
             SET changes_page_token = ?, last_synced_at = ?
             WHERE collection = ? AND library_id = ?",
            params![new_cursor, now, collection, library_id],
        )?;
        Ok(())
    })?;
    record_account_error(state, &account, None);

    Ok(json!({
        "ok": true,
        "collection": collection,
        "library_id": library_id,
        "last_synced_at": now,
        "changes": changes_count,
        "items": tree_size,
        "changes_page_token": new_cursor,
    }))
}

// ---------------------------------------------------------------------------
// HTTP Handlers
// ---------------------------------------------------------------------------

async fn list_accounts(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let accounts = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, provider, name, scope_mode, client_id, account_email, status, last_error, created_at, updated_at, version
             FROM remote_storage_accounts
             ORDER BY name ASC, id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "provider": r.get::<_, String>(1)?,
                "name": r.get::<_, String>(2)?,
                "scope_mode": r.get::<_, String>(3)?,
                "client_id": r.get::<_, String>(4)?,
                "account_email": r.get::<_, Option<String>>(5)?,
                "status": r.get::<_, String>(6)?,
                "last_error": r.get::<_, Option<String>>(7)?,
                "created_at": r.get::<_, String>(8)?,
                "updated_at": r.get::<_, String>(9)?,
                "version": r.get::<_, i64>(10)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    let bindings = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT collection, library_id, account_id, root_folder_id, root_folder_name, last_synced_at, cache_max_mb, version
             FROM library_remote_storage",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "collection": r.get::<_, String>(0)?,
                "library_id": r.get::<_, String>(1)?,
                "account_id": r.get::<_, String>(2)?,
                "root_folder_id": r.get::<_, String>(3)?,
                "root_folder_name": r.get::<_, String>(4)?,
                "last_synced_at": r.get::<_, Option<String>>(5)?,
                "cache_max_mb": r.get::<_, i64>(6)?,
                "version": r.get::<_, i64>(7)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(
        json!({ "items": accounts, "accounts": accounts, "libraries": bindings }),
    ))
}

async fn create_account(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateAccountBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_owner()?;
    if !matches!(body.scope_mode.as_str(), "drive_file" | "drive_readonly") {
        return Err(ApiError::unprocessable(
            "remote_storage_credentials_invalid",
        ));
    }
    if body.name.trim().is_empty()
        || body.client_id.trim().is_empty()
        || body.client_secret.trim().is_empty()
    {
        return Err(ApiError::unprocessable(
            "remote_storage_credentials_invalid",
        ));
    }
    let id = uuid::Uuid::new_v4().simple().to_string();
    let now = now_iso();
    let secret_ref = format!("{id}.client");
    let token_ref = format!("{id}.token");
    save_encrypted_secret(
        &state,
        &secret_ref,
        &json!({ "client_secret": body.client_secret.trim() }),
    )?;
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO remote_storage_accounts(id, provider, name, scope_mode, client_id, secret_ref, token_ref, status, created_at, updated_at, version)
             VALUES(?, 'gdrive', ?, ?, ?, ?, ?, 'auth_required', ?, ?, 1)",
            params![id, body.name.trim(), body.scope_mode, body.client_id.trim(), secret_ref, token_ref, now, now],
        )?;
        Ok(())
    })?;
    Ok((StatusCode::CREATED, Json(public_account_json(&state, &id)?)))
}

async fn authorize(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let account = load_account(&state, &body.account_id)?;
    let state_token = uuid::Uuid::new_v4().simple().to_string();
    let state_hash = sha256_hex(state_token.as_bytes());
    let session_hash = user.session_token_hash.clone().unwrap_or_default();
    let redirect_uri = "/api/v1/remote-storage/callback";
    let scope = if account.scope_mode == "drive_readonly" {
        "https://www.googleapis.com/auth/drive.readonly"
    } else {
        "https://www.googleapis.com/auth/drive.file"
    };
    state.db.write(|conn| {
        conn.execute(
            "DELETE FROM remote_oauth_states WHERE expires_at <= ?",
            params![now_unix()],
        )?;
        conn.execute(
            "INSERT INTO remote_oauth_states(state_hash, session_hash, account_id, redirect_uri, expires_at)
             VALUES(?, ?, ?, ?, ?)",
            params![state_hash, session_hash, body.account_id, redirect_uri, now_unix() + 600.0],
        )?;
        Ok(())
    })?;
    let endpoints = DriveEndpoints::from_env();
    let url = format!(
        "{}?client_id={}&redirect_uri={}&response_type=code&scope={}&state={}&access_type=offline&prompt=consent",
        endpoints.auth_url,
        url::form_urlencoded::byte_serialize(account.client_id.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(redirect_uri.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(scope.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(state_token.as_bytes()).collect::<String>(),
    );
    Ok(Json(json!({
        "authorization_url": url,
        "authorize_url": url,
        "state": state_token,
    })))
}

async fn callback(Query(_query): Query<CallbackQuery>) -> Response {
    let html = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><title>WildString · Google Drive</title>\
<p role=\"status\">Google Drive</p>\
<noscript>Enable JavaScript, then reconnect from WildString.</noscript>\
<script src=\"./callback.js\" defer></script></html>";
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "text/html; charset=utf-8"),
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
            ),
        ],
        html,
    )
        .into_response()
}

async fn callback_script() -> Response {
    let js = r#"const query = new URLSearchParams(location.search);
history.replaceState(null, '', './callback');
async function finish() {
    let result = 'failed';
    try {
        const response = await fetch('./finish', {
            method: 'POST',
            headers: {'Content-Type': 'application/json', 'X-Wildstring-Client': 'web'},
            body: JSON.stringify({state: query.get('state'), code: query.get('code')}),
        });
        result = response.ok ? 'connected' : 'failed';
    } finally {
        sessionStorage.setItem('wildstring-drive-callback', result);
        location.replace('../../../');
    }
}
void finish();
"#;
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "text/javascript; charset=utf-8"),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
        ],
        js,
    )
        .into_response()
}

async fn finish_auth(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<FinishAuthBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let state_hash = sha256_hex(body.state.as_bytes());
    let valid: Option<(String, String, f64)> = state.db.write(|conn| {
        let row = conn
            .query_row(
                "SELECT account_id, redirect_uri, expires_at FROM remote_oauth_states WHERE state_hash = ?",
                params![state_hash],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        conn.execute(
            "DELETE FROM remote_oauth_states WHERE state_hash = ?",
            params![state_hash],
        )?;
        Ok(row)
    })?;
    let Some((account_id, redirect_uri, exp)) = valid else {
        return Err(ApiError::bad_request("remote_storage_oauth_state_invalid"));
    };
    if exp < now_unix() {
        return Err(ApiError::bad_request("remote_storage_oauth_state_invalid"));
    }
    if let Some(ref req_acc) = body.account_id {
        if req_acc != &account_id {
            return Err(ApiError::bad_request("remote_storage_oauth_state_invalid"));
        }
    }
    let Some(code) = body.code.filter(|c| !c.trim().is_empty()) else {
        return Err(ApiError::bad_request("remote_storage_oauth_cancelled"));
    };

    let account = load_account(&state, &account_id)?;
    let endpoints = DriveEndpoints::from_env();
    let _tok = oauth_token_exchange(
        &state,
        &endpoints,
        &account,
        &[
            ("grant_type", "authorization_code"),
            ("code", code.trim()),
            ("redirect_uri", redirect_uri.as_str()),
        ],
    )
    .await?;

    // Best-effort account email lookup via Drive about endpoint.
    let email = drive_json_request(
        &state,
        &endpoints,
        &account,
        reqwest::Method::GET,
        "/drive/v3/about",
        &[("fields", "user(emailAddress,permissionId)".to_string())],
        None,
    )
    .await
    .ok()
    .and_then(|v| {
        v.get("user")
            .and_then(|u| u.get("emailAddress"))
            .and_then(Value::as_str)
            .map(str::to_string)
    });

    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE remote_storage_accounts
             SET status = 'connected', account_email = COALESCE(?, account_email), last_error = NULL, updated_at = ?, version = version + 1
             WHERE id = ?",
            params![email, now, account_id],
        )?;
        Ok(())
    })?;
    Ok(Json(public_account_json(&state, &account_id)?))
}

async fn bind_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateLibraryBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_owner()?;
    if !matches!(body.collection.as_str(), "music" | "books") {
        return Err(ApiError::unprocessable("invalid_collection"));
    }
    let _account = load_account(&state, &body.account_id)?;
    let library_id = body
        .library_id
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| uuid::Uuid::new_v4().simple().to_string());
    let root_folder_id = body
        .root_folder_id
        .or(body.folder_id)
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| ApiError::unprocessable("remote_storage_folder_required"))?;
    if !valid_drive_file_id(&root_folder_id) {
        return Err(ApiError::unprocessable("remote_storage_folder_invalid"));
    }
    let root_folder_name = body
        .root_folder_name
        .or(body.name)
        .unwrap_or_else(|| root_folder_id.clone());
    let cache_max = body.cache_max_mb.clamp(0, 1_048_576);

    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO library_remote_storage(collection, library_id, account_id, root_folder_id, root_folder_name, cache_max_mb, version)
             VALUES(?, ?, ?, ?, ?, ?, 1)
             ON CONFLICT(collection, library_id) DO UPDATE SET
               account_id = excluded.account_id,
               root_folder_id = excluded.root_folder_id,
               root_folder_name = excluded.root_folder_name,
               cache_max_mb = excluded.cache_max_mb,
               version = library_remote_storage.version + 1",
            params![
                body.collection,
                library_id,
                body.account_id,
                root_folder_id,
                root_folder_name,
                cache_max
            ],
        )?;
        Ok(())
    })?;
    let remote = binding_public_json(&state, &body.collection, &library_id)?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "ok": true,
            "id": library_id,
            "storage_backend": "gdrive",
            "collection": body.collection,
            "library_id": library_id,
            "account_id": body.account_id,
            "cache_max_mb": cache_max,
            "remote": remote,
        })),
    ))
}

async fn revoke(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let account = load_account(&state, &body.account_id)?;
    remove_secret(&state, &account.token_ref);
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE remote_storage_accounts SET status = 'revoked', last_error = NULL, updated_at = ?, version = version + 1 WHERE id = ?",
            params![now, body.account_id],
        )?;
        Ok(())
    })?;
    Ok(Json(public_account_json(&state, &body.account_id)?))
}

async fn sync_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SyncBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let endpoints = DriveEndpoints::from_env();
    let res = run_drive_sync(&state, &endpoints, &body.collection, &body.library_id).await?;
    Ok(Json(res))
}

async fn test_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let account = load_account(&state, &body.account_id)?;
    let endpoints = DriveEndpoints::from_env();
    match drive_json_request(
        &state,
        &endpoints,
        &account,
        reqwest::Method::GET,
        "/drive/v3/about",
        &[("fields", "user(permissionId,emailAddress)".to_string())],
        None,
    )
    .await
    {
        Ok(_) => {
            record_account_error(&state, &account, None);
            Ok(Json(public_account_json(&state, &body.account_id)?))
        }
        Err(err) => {
            record_account_error(&state, &account, Some(err.detail()));
            Err(err)
        }
    }
}

async fn update_cache(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CacheUpdateBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let max_mb = body.cache_max_mb.clamp(0, 1_048_576);
    let cache_dir = remote_cache_dir(&state);
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_remote_storage SET cache_max_mb = ?, version = version + 1 WHERE collection = ? AND library_id = ?",
            params![max_mb, body.collection, body.library_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("remote_storage_library_not_found"));
        }
        trim_remote_cache_conn(
            conn,
            &cache_dir,
            &body.collection,
            &body.library_id,
            (max_mb as u64).saturating_mul(MIB),
        )?;
        Ok(())
    })?;
    Ok(Json(binding_public_json(
        &state,
        &body.collection,
        &body.library_id,
    )?))
}

async fn clear_cache(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SyncBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let cache_dir = remote_cache_dir(&state);
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_remote_storage SET version = version + 1 WHERE collection = ? AND library_id = ?",
            params![body.collection, body.library_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("remote_storage_library_not_found"));
        }
        trim_remote_cache_conn(conn, &cache_dir, &body.collection, &body.library_id, 0)?;
        Ok(())
    })?;
    Ok(Json(binding_public_json(
        &state,
        &body.collection,
        &body.library_id,
    )?))
}

use axum::{
    extract::{Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{now_iso, now_unix, sha256_hex};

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
    pub account_id: String,
    pub code: String,
    pub state: String,
}

#[derive(Debug, Deserialize)]
pub struct CreateLibraryBody {
    pub account_id: String,
    #[serde(default = "default_collection")]
    pub collection: String,
    pub library_id: String,
    pub root_folder_id: String,
    pub root_folder_name: String,
    #[serde(default = "default_cache_mb")]
    pub cache_max_mb: i64,
}

fn default_collection() -> String {
    "music".to_string()
}

fn default_cache_mb() -> i64 {
    2048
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

async fn list_accounts(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let accounts = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, provider, name, scope_mode, client_id, account_email, status, last_error, created_at, updated_at, version
             FROM remote_storage_accounts
             ORDER BY created_at DESC",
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
    Ok(Json(json!({ "accounts": accounts, "libraries": bindings })))
}

async fn create_account(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateAccountBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if !matches!(body.scope_mode.as_str(), "drive_file" | "drive_readonly") {
        return Err(ApiError::unprocessable("invalid_scope_mode"));
    }
    if body.name.trim().is_empty() || body.client_id.trim().is_empty() || body.client_secret.trim().is_empty() {
        return Err(ApiError::unprocessable("missing_required_fields"));
    }
    let id = uuid::Uuid::new_v4().to_string();
    let now = now_iso();
    let secret_ref = format!("gdrive:secret:{id}");
    let token_ref = format!("gdrive:token:{id}");
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO remote_storage_accounts(id, provider, name, scope_mode, client_id, secret_ref, token_ref, status, created_at, updated_at, version)
             VALUES(?, 'gdrive', ?, ?, ?, ?, ?, 'auth_required', ?, ?, 1)",
            params![id, body.name.trim(), body.scope_mode, body.client_id.trim(), secret_ref, token_ref, now, now],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "id": id,
        "provider": "gdrive",
        "name": body.name.trim(),
        "scope_mode": body.scope_mode,
        "status": "auth_required",
        "created_at": now,
    })))
}

async fn authorize(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let account: Option<(String, String)> = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT client_id, scope_mode FROM remote_storage_accounts WHERE id = ?",
                params![body.account_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?)
    })?;
    let (client_id, scope_mode) =
        account.ok_or_else(|| ApiError::not_found("remote_account_not_found"))?;
    let state_token = uuid::Uuid::new_v4().to_string();
    let state_hash = sha256_hex(state_token.as_bytes());
    let session_hash = user.session_token_hash.clone().unwrap_or_default();
    let redirect_uri = "/api/v1/remote-storage/callback";
    let scope = if scope_mode == "drive_readonly" {
        "https://www.googleapis.com/auth/drive.readonly"
    } else {
        "https://www.googleapis.com/auth/drive.file"
    };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO remote_oauth_states(state_hash, session_hash, account_id, redirect_uri, expires_at)
             VALUES(?, ?, ?, ?, ?)",
            params![state_hash, session_hash, body.account_id, redirect_uri, now_unix() + 600.0],
        )?;
        Ok(())
    })?;
    let url = format!(
        "https://accounts.google.com/o/oauth2/v2/auth?client_id={}&response_type=code&scope={}&state={}&access_type=offline&prompt=consent",
        url::form_urlencoded::byte_serialize(client_id.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(scope.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(state_token.as_bytes()).collect::<String>(),
    );
    Ok(Json(json!({ "authorize_url": url, "state": state_token })))
}

async fn callback(Query(query): Query<CallbackQuery>) -> Response {
    let payload = json!({
        "code": query.code,
        "state": query.state,
        "error": query.error,
    });
    let html = format!(
        "<!doctype html><html><head><meta charset='utf-8'><title>WildString Drive Auth</title></head>\
         <body><script src='/api/v1/remote-storage/callback.js' data-payload='{}'></script>\
         <p>Authorization complete. You may close this window.</p></body></html>",
        serde_json::to_string(&payload).unwrap_or_else(|_| "{}".to_string()).replace('\'', "&#39;")
    );
    (
        StatusCode::OK,
        [(header::CONTENT_TYPE, "text/html; charset=utf-8")],
        html,
    )
        .into_response()
}

async fn callback_script() -> Response {
    let js = r#"(function(){
  var s = document.currentScript;
  if (!s) return;
  try {
    var data = JSON.parse(s.getAttribute('data-payload') || '{}');
    if (window.opener && window.opener.postMessage) {
      window.opener.postMessage({ type: 'wildstring:gdrive-oauth', payload: data }, window.location.origin);
    }
  } catch (e) {}
})();"#;
    (
        StatusCode::OK,
        [(header::CONTENT_TYPE, "application/javascript; charset=utf-8")],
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
    let valid: Option<(String, f64)> = state.db.write(|conn| {
        let row = conn
            .query_row(
                "SELECT account_id, expires_at FROM remote_oauth_states WHERE state_hash = ?",
                params![state_hash],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        conn.execute(
            "DELETE FROM remote_oauth_states WHERE state_hash = ?",
            params![state_hash],
        )?;
        Ok(row)
    })?;
    match valid {
        Some((acc, exp)) if acc == body.account_id && exp >= now_unix() && !body.code.is_empty() => {
            let now = now_iso();
            state.db.write(|conn| {
                conn.execute(
                    "UPDATE remote_storage_accounts SET status = 'connected', last_error = NULL, updated_at = ?, version = version + 1 WHERE id = ?",
                    params![now, body.account_id],
                )?;
                Ok(())
            })?;
            Ok(Json(json!({ "ok": true, "account_id": body.account_id, "status": "connected" })))
        }
        _ => Err(ApiError::unprocessable("invalid_oauth_state")),
    }
}

async fn bind_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateLibraryBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if !matches!(body.collection.as_str(), "music" | "books") {
        return Err(ApiError::unprocessable("invalid_collection"));
    }
    let cache_max = body.cache_max_mb.max(0);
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
                body.library_id,
                body.account_id,
                body.root_folder_id,
                body.root_folder_name,
                cache_max
            ],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "ok": true,
        "collection": body.collection,
        "library_id": body.library_id,
        "account_id": body.account_id,
        "cache_max_mb": cache_max,
    })))
}

async fn revoke(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let now = now_iso();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE remote_storage_accounts SET status = 'revoked', updated_at = ?, version = version + 1 WHERE id = ?",
            params![now, body.account_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("remote_account_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "account_id": body.account_id, "status": "revoked" })))
}

async fn sync_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SyncBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let now = now_iso();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_remote_storage SET last_synced_at = ? WHERE collection = ? AND library_id = ?",
            params![now, body.collection, body.library_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("remote_library_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({
        "ok": true,
        "collection": body.collection,
        "library_id": body.library_id,
        "last_synced_at": now,
    })))
}

async fn test_connection(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<AccountIdBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let status: Option<String> = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT status FROM remote_storage_accounts WHERE id = ?",
                params![body.account_id],
                |r| r.get(0),
            )
            .optional()?)
    })?;
    let s = status.ok_or_else(|| ApiError::not_found("remote_account_not_found"))?;
    Ok(Json(json!({
        "ok": s == "connected",
        "account_id": body.account_id,
        "status": s,
    })))
}

async fn update_cache(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CacheUpdateBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let max_mb = body.cache_max_mb.max(0);
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_remote_storage SET cache_max_mb = ?, version = version + 1 WHERE collection = ? AND library_id = ?",
            params![max_mb, body.collection, body.library_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("remote_library_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({
        "ok": true,
        "collection": body.collection,
        "library_id": body.library_id,
        "cache_max_mb": max_mb,
    })))
}

async fn clear_cache(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SyncBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let cleared = state.db.write(|conn| {
        Ok(conn.execute(
            "DELETE FROM remote_media_cache WHERE collection = ? AND library_id = ?",
            params![body.collection, body.library_id],
        )? as i64)
    })?;
    Ok(Json(json!({
        "ok": true,
        "collection": body.collection,
        "library_id": body.library_id,
        "cleared_entries": cleared,
    })))
}

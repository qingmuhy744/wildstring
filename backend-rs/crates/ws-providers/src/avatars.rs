use std::path::PathBuf;

use axum::{
    body::Bytes,
    extract::{Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};
use ws_media::encode_resized_cover;

use crate::common::sha256_hex;

const MAX_AVATAR_BYTES: usize = 5 * 1024 * 1024;

#[derive(Debug, Default, Deserialize)]
pub struct AccountQuery {
    pub account: Option<String>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/auth/avatar/info", get(avatar_info))
        .route(
            "/api/v1/auth/avatar",
            get(get_avatar).post(upload_avatar).delete(delete_avatar),
        )
}

fn check_account_guard(
    user: &AuthUser,
    headers: &HeaderMap,
    query: &AccountQuery,
) -> ApiResult<()> {
    if let Some(expected) = headers
        .get("x-wildstring-account")
        .and_then(|v| v.to_str().ok())
    {
        if expected != user.id {
            return Err(ApiError::conflict("avatar_account_changed"));
        }
    }
    if let Some(ref expected) = query.account {
        if expected != &user.id {
            return Err(ApiError::conflict("avatar_account_changed"));
        }
    }
    Ok(())
}

fn avatar_path(state: &AppState, user_id: &str) -> PathBuf {
    state
        .config
        .data_dir
        .join("avatars")
        .join(format!("{}.jpg", sha256_hex(user_id.as_bytes())))
}

fn read_version(path: &PathBuf) -> Option<String> {
    std::fs::read(path).ok().map(|b| sha256_hex(&b))
}

async fn avatar_info(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Query(query): Query<AccountQuery>,
) -> ApiResult<Response> {
    check_account_guard(&user, &headers, &query)?;
    let version = read_version(&avatar_path(&state, &user.id));
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(json!({ "version": version })),
    )
        .into_response())
}

async fn get_avatar(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Query(query): Query<AccountQuery>,
) -> ApiResult<Response> {
    check_account_guard(&user, &headers, &query)?;
    let path = avatar_path(&state, &user.id);
    if !path.is_file() {
        return Err(ApiError::not_found("avatar_not_found"));
    }
    let bytes = std::fs::read(&path)?;
    let etag = format!("\"{}\"", &sha256_hex(&bytes)[..32]);
    if let Some(inm) = headers
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
    {
        if inm.trim() == etag {
            return Ok((
                StatusCode::NOT_MODIFIED,
                [
                    (header::ETAG, etag.as_str()),
                    (header::CACHE_CONTROL, "private, no-cache"),
                ],
            )
                .into_response());
        }
    }
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "image/jpeg".to_string()),
            (header::ETAG, etag),
            (header::CACHE_CONTROL, "private, no-cache".to_string()),
        ],
        bytes,
    )
        .into_response())
}

async fn upload_avatar(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Query(query): Query<AccountQuery>,
    body: Bytes,
) -> ApiResult<Response> {
    check_account_guard(&user, &headers, &query)?;
    if body.len() > MAX_AVATAR_BYTES {
        return Err(ApiError::Custom {
            status: StatusCode::PAYLOAD_TOO_LARGE,
            detail: "avatar_too_large".to_string(),
        });
    }
    let raw = body.to_vec();
    let encoded = tokio::task::spawn_blocking(move || encode_resized_cover(&raw, 256))
        .await
        .map_err(|_| ApiError::internal("avatar_task_failed"))?
        .map_err(|_| ApiError::unprocessable("invalid_avatar"))?;

    let target = avatar_path(&state, &user.id);
    if let Some(parent) = target.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let tmp = target.with_extension("jpg.tmp");
    std::fs::write(&tmp, &encoded.bytes)?;
    std::fs::rename(&tmp, &target)?;

    let version = sha256_hex(&encoded.bytes);
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(Value::Object(
            [(String::from("version"), Value::String(version))]
                .into_iter()
                .collect(),
        )),
    )
        .into_response())
}

async fn delete_avatar(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Query(query): Query<AccountQuery>,
) -> ApiResult<Response> {
    check_account_guard(&user, &headers, &query)?;
    let target = avatar_path(&state, &user.id);
    if target.exists() {
        let _ = std::fs::remove_file(&target);
    }
    Ok((
        StatusCode::NO_CONTENT,
        [(header::CACHE_CONTROL, "no-store")],
    )
        .into_response())
}

use axum::{
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{http_cache::compute_etag, ApiError, ApiResult, AppState, AuthUser};

use crate::common::{now_iso, resolve_and_validate_url, sha256_hex};
use crate::feed::parse_feed;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/podcasts/search", get(search_podcasts))
        .route("/api/v1/podcasts/discover", get(discover_podcasts))
        .route("/api/v1/podcasts/preview", post(preview_podcast))
        .route(
            "/api/v1/podcasts/search-settings",
            get(get_search_settings).put(update_search_settings),
        )
        .route(
            "/api/v1/podcasts/directory-cover/{key}",
            get(get_directory_cover),
        )
}

fn directory_cover_key(url: &str) -> String {
    sha256_hex(url.as_bytes())[..32].to_string()
}

fn cache_directory_cover_url(state: &AppState, url: &str) -> String {
    let key = directory_cover_key(url);
    state.browse_cache.insert(
        format!("pod_dircover:{key}"),
        Value::String(url.to_string()),
    );
    format!("/api/v1/podcasts/directory-cover/{key}")
}

const SUPPORTED_REGIONS: &[&str] = &[
    "ae", "ar", "at", "au", "be", "bg", "br", "ca", "ch", "cl", "cn", "co", "cz", "de", "dk", "ee",
    "eg", "es", "fi", "fr", "gb", "gr", "hk", "hr", "hu", "id", "ie", "il", "in", "it", "jp", "kr",
    "kz", "lt", "lu", "lv", "mo", "mx", "my", "nl", "no", "nz", "pe", "ph", "pl", "pt", "ro", "ru",
    "sa", "se", "sg", "sk", "th", "tr", "tw", "ua", "us", "vn", "za",
];
const MAX_REGIONS: usize = 5;

fn read_search_settings_payload(state: &AppState, user: &AuthUser) -> ApiResult<Value> {
    let default_regions: Vec<String> = state
        .config
        .podcast_search_regions
        .iter()
        .map(|s| s.to_lowercase())
        .collect();
    let (regions, custom_regions, filter_explicit, version) = state.db.read(|conn| {
        let row: Option<(Option<String>, i64, i64)> = conn
            .query_row(
                "SELECT regions, filter_explicit, version FROM podcast_search_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .ok();
        match row {
            Some((regions_raw, filter_explicit, version)) => {
                let stored: Option<Vec<String>> = regions_raw.and_then(|s| {
                    let trimmed = s.trim();
                    if trimmed.is_empty() {
                        return None;
                    }
                    serde_json::from_str::<Vec<String>>(trimmed)
                        .ok()
                        .or_else(|| {
                            Some(
                                trimmed
                                    .split(',')
                                    .map(|p| p.trim().to_lowercase())
                                    .filter(|p| !p.is_empty())
                                    .collect(),
                            )
                        })
                        .filter(|v| !v.is_empty())
                });
                let custom = stored.is_some();
                let eff = stored.unwrap_or_else(|| default_regions.clone());
                Ok((eff, custom, filter_explicit != 0, version))
            }
            None => Ok((default_regions.clone(), false, false, 1)),
        }
    })?;
    Ok(json!({
        "version": version,
        "regions": regions,
        "custom_regions": custom_regions,
        "default_regions": default_regions,
        "filter_explicit": filter_explicit,
        "supported_regions": SUPPORTED_REGIONS,
        "max_regions": MAX_REGIONS,
        "can_manage": user.role.can_manage_library(),
    }))
}

fn read_search_settings_row(
    state: &AppState,
) -> ApiResult<(Vec<String>, bool, i64, Option<String>)> {
    let default_regions = state.config.podcast_search_regions.clone();
    state.db.read(|conn| {
        let row: Option<(Option<String>, i64, i64, Option<String>)> = conn
            .query_row(
                "SELECT regions, filter_explicit, version, updated_at FROM podcast_search_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .ok();
        match row {
            Some((regions_json, filter_explicit, version, updated_at)) => {
                let regions = regions_json
                    .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
                    .filter(|v| !v.is_empty())
                    .unwrap_or_else(|| default_regions.clone());
                Ok((regions, filter_explicit != 0, version, updated_at))
            }
            None => Ok((default_regions.clone(), false, 1, None)),
        }
    })
}

async fn get_search_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    Ok(Json(read_search_settings_payload(&state, &user)?))
}

#[derive(Deserialize)]
struct SearchSettingsUpdate {
    version: i64,
    regions: Option<Vec<String>>,
    filter_explicit: Option<bool>,
}

async fn update_search_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<SearchSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let (cur_regions, cur_filter, _, _) = read_search_settings_row(&state)?;
    let regions: Vec<String> = body
        .regions
        .unwrap_or(cur_regions)
        .into_iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty() && s.len() <= 8)
        .collect();
    if regions.is_empty() {
        return Err(ApiError::unprocessable("regions_required"));
    }
    let filter_explicit = body.filter_explicit.unwrap_or(cur_filter);
    let now = now_iso();
    let regions_json = serde_json::to_string(&regions)?;

    state.db.write(|conn| {
        conn.execute(
            "INSERT OR IGNORE INTO podcast_search_settings (id, regions, filter_explicit, version, updated_at)
             VALUES (1, ?1, ?2, 1, ?3)",
            rusqlite::params![regions_json, filter_explicit as i64, now],
        )?;
        let changed = conn.execute(
            "UPDATE podcast_search_settings
             SET regions = ?1, filter_explicit = ?2, version = version + 1, updated_at = ?3
             WHERE id = 1 AND version = ?4",
            rusqlite::params![regions_json, filter_explicit as i64, now, body.version],
        )?;
        if changed == 0 {
            return Err(ApiError::conflict("podcast_search_settings_conflict"));
        }
        Ok(())
    })?;

    Ok(Json(read_search_settings_payload(&state, &user)?))
}

#[derive(Deserialize)]
struct SearchQuery {
    q: Option<String>,
    country: Option<String>,
    limit: Option<usize>,
}

async fn search_podcasts(
    State(state): State<AppState>,
    _user: AuthUser,
    Query(query): Query<SearchQuery>,
) -> ApiResult<Json<Value>> {
    let q = query.q.unwrap_or_default().trim().to_string();
    if q.is_empty() {
        return Ok(Json(json!({ "results": [], "items": [], "query": q })));
    }
    let (regions, filter_explicit, _, _) = read_search_settings_row(&state)?;
    let country = query
        .country
        .filter(|s| !s.trim().is_empty())
        .or_else(|| regions.first().cloned())
        .unwrap_or_else(|| "US".to_string())
        .to_lowercase();
    let limit = query.limit.unwrap_or(20).clamp(1, 50);

    let url = format!(
        "https://itunes.apple.com/search?media=podcast&entity=podcast&term={}&country={}&limit={}",
        url::form_urlencoded::byte_serialize(q.as_bytes()).collect::<String>(),
        url::form_urlencoded::byte_serialize(country.as_bytes()).collect::<String>(),
        limit
    );
    let resp = state
        .http
        .get(&url)
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("search_upstream_error: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::BadGateway(format!(
            "search_upstream_status: {}",
            resp.status()
        )));
    }
    let payload: Value = resp
        .json()
        .await
        .map_err(|e| ApiError::BadGateway(format!("search_decode_error: {e}")))?;
    let mut results = Vec::new();
    if let Some(arr) = payload.get("results").and_then(Value::as_array) {
        for item in arr {
            let explicit = item
                .get("collectionExplicitness")
                .and_then(Value::as_str)
                .map(|s| s == "explicit")
                .unwrap_or(false);
            if filter_explicit && explicit {
                continue;
            }
            let feed_url = item
                .get("feedUrl")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            if feed_url.is_empty() {
                continue;
            }
            let raw_cover = item
                .get("artworkUrl600")
                .or_else(|| item.get("artworkUrl100"))
                .and_then(Value::as_str)
                .unwrap_or("");
            let cover_proxy = if !raw_cover.is_empty() {
                cache_directory_cover_url(&state, raw_cover)
            } else {
                String::new()
            };
            results.push(json!({
                "itunes_id": item.get("collectionId").map(|v| v.to_string()),
                "title": item.get("collectionName").and_then(Value::as_str).unwrap_or(""),
                "author": item.get("artistName").and_then(Value::as_str).unwrap_or(""),
                "feed_url": feed_url,
                "cover_url": raw_cover,
                "cover_proxy_url": cover_proxy,
                "genre": item.get("primaryGenreName").and_then(Value::as_str).unwrap_or(""),
                "episode_count": item.get("trackCount").and_then(Value::as_i64).unwrap_or(0),
                "explicit": explicit,
            }));
        }
    }
    Ok(Json(json!({
        "query": q,
        "country": country.to_uppercase(),
        "results": results,
        "items": results,
    })))
}

#[derive(Deserialize)]
struct DiscoverQuery {
    country: Option<String>,
    limit: Option<usize>,
    genre: Option<String>,
}

async fn discover_podcasts(
    State(state): State<AppState>,
    _user: AuthUser,
    Query(query): Query<DiscoverQuery>,
) -> ApiResult<Json<Value>> {
    let (regions, _, _, _) = read_search_settings_row(&state)?;
    let country = query
        .country
        .filter(|s| !s.trim().is_empty())
        .or_else(|| regions.first().cloned())
        .unwrap_or_else(|| "US".to_string())
        .to_lowercase();
    let limit = query.limit.unwrap_or(20).clamp(1, 50);
    let cache_key = format!(
        "pod_discover:{}:{}:{}",
        country,
        limit,
        query.genre.as_deref().unwrap_or("")
    );
    if let Some(cached) = state.browse_cache.get(&cache_key) {
        return Ok(Json(cached));
    }

    let url = format!(
        "https://itunes.apple.com/{}/rss/toppodcasts/limit={}/json",
        country, limit
    );
    let resp = state
        .http
        .get(&url)
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("discover_upstream_error: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::BadGateway(format!(
            "discover_upstream_status: {}",
            resp.status()
        )));
    }
    let payload: Value = resp
        .json()
        .await
        .map_err(|e| ApiError::BadGateway(format!("discover_decode_error: {e}")))?;
    let mut items = Vec::new();
    if let Some(entries) = payload
        .get("feed")
        .and_then(|f| f.get("entry"))
        .and_then(Value::as_array)
    {
        for entry in entries {
            let title = entry
                .get("im:name")
                .and_then(|v| v.get("label"))
                .and_then(Value::as_str)
                .unwrap_or("");
            let author = entry
                .get("im:artist")
                .and_then(|v| v.get("label"))
                .and_then(Value::as_str)
                .unwrap_or("");
            let itunes_id = entry
                .get("id")
                .and_then(|v| v.get("attributes"))
                .and_then(|v| v.get("im:id"))
                .and_then(Value::as_str)
                .map(|s| s.to_string());
            let raw_cover = entry
                .get("im:image")
                .and_then(Value::as_array)
                .and_then(|arr| arr.last())
                .and_then(|v| v.get("label"))
                .and_then(Value::as_str)
                .unwrap_or("");
            let cover_proxy = if !raw_cover.is_empty() {
                cache_directory_cover_url(&state, raw_cover)
            } else {
                String::new()
            };
            items.push(json!({
                "itunes_id": itunes_id,
                "title": title,
                "author": author,
                "cover_url": raw_cover,
                "cover_proxy_url": cover_proxy,
                "summary": entry.get("summary").and_then(|v| v.get("label")).and_then(Value::as_str).unwrap_or(""),
            }));
        }
    }
    let out = json!({
        "country": country.to_uppercase(),
        "results": items,
        "items": items,
    });
    state.browse_cache.insert(cache_key, out.clone());
    Ok(Json(out))
}

#[derive(Deserialize)]
struct PreviewRequest {
    feed_url: String,
    limit: Option<usize>,
}

async fn preview_podcast(
    State(state): State<AppState>,
    _user: AuthUser,
    Json(body): Json<PreviewRequest>,
) -> ApiResult<Json<Value>> {
    let url = resolve_and_validate_url(&body.feed_url, &state.config).await?;
    let resp = state
        .http
        .get(url)
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("feed_fetch_error: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::BadGateway(format!(
            "feed_http_status: {}",
            resp.status()
        )));
    }
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("feed_read_error: {e}")))?;
    let feed = parse_feed(&bytes)?;
    let limit = body.limit.unwrap_or(20).clamp(1, 100);
    let total = feed.episodes.len();
    let episodes: Vec<_> = feed.episodes.into_iter().take(limit).collect();
    Ok(Json(json!({
        "title": feed.title,
        "author": feed.author,
        "description": feed.description,
        "cover_url": feed.cover_url,
        "feed_url": body.feed_url.trim(),
        "show_type": feed.show_type,
        "episode_count": total,
        "episodes": episodes,
    })))
}

async fn get_directory_cover(
    State(state): State<AppState>,
    Path(key): Path<String>,
) -> ApiResult<Response> {
    if key.len() < 8 || !key.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err(ApiError::bad_request("invalid_cover_key"));
    }
    let cache_id = format!("pod_dircover_bytes:{key}");
    if let Some(cached) = state.cover_cache.get(&cache_id) {
        return Ok((
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, cached.content_type),
                (header::ETAG, cached.etag),
                (header::CACHE_CONTROL, "public, max-age=86400".to_string()),
            ],
            cached.bytes,
        )
            .into_response());
    }
    let Some(Value::String(raw_url)) = state.browse_cache.get(&format!("pod_dircover:{key}"))
    else {
        return Err(ApiError::not_found("directory_cover_not_found"));
    };
    let url = resolve_and_validate_url(&raw_url, &state.config).await?;
    let resp = state
        .http
        .get(url)
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_fetch_error: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::not_found("cover_upstream_not_found"));
    }
    let content_type = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("image/jpeg")
        .to_string();
    if !content_type.starts_with("image/") {
        return Err(ApiError::BadGateway("cover_not_an_image".to_string()));
    }
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_read_error: {e}")))?
        .to_vec();
    if bytes.len() > 10 * 1024 * 1024 {
        return Err(ApiError::PayloadTooLarge("cover_too_large".to_string()));
    }
    let etag = compute_etag(&bytes);
    state.cover_cache.insert(
        cache_id,
        ws_core::state::CachedCover {
            bytes: bytes.clone(),
            content_type: content_type.clone(),
            etag: etag.clone(),
            source: "directory".to_string(),
        },
    );
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, content_type),
            (header::ETAG, etag),
            (header::CACHE_CONTROL, "public, max-age=86400".to_string()),
        ],
        bytes,
    )
        .into_response())
}

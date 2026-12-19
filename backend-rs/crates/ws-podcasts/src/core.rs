use std::collections::HashMap;
use std::path::Path;

use axum::{
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Redirect, Response},
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{
    http_cache::{compute_etag, stream_file_range},
    ApiError, ApiResult, AppState, AuthUser,
};

use crate::common::{
    episode_row_to_json, is_catalog_manager, new_id, normalize_feed_url, now_iso,
    podcast_row_to_json, require_episode, require_podcast, resolve_and_validate_url,
};
use crate::feed::{parse_feed, parse_opml, render_opml, ParsedFeed};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/podcasts",
            get(list_podcasts).post(create_podcast),
        )
        .route(
            "/api/v1/podcasts/catalog-settings",
            get(get_catalog_settings).put(update_catalog_settings),
        )
        .route("/api/v1/podcasts/refresh-all", post(refresh_all_podcasts))
        .route("/api/v1/podcasts/publishers", get(list_publishers))
        .route(
            "/api/v1/podcasts/publishers/{publisher_id}",
            get(get_publisher),
        )
        .route("/api/v1/podcasts/opml/parse", post(opml_parse))
        .route("/api/v1/podcasts/opml/import", post(opml_import))
        .route("/api/v1/podcasts/opml/export", get(opml_export))
        .route(
            "/api/v1/podcasts/identity/backfill",
            get(get_identity_backfill).post(run_identity_backfill),
        )
        .route(
            "/api/v1/podcasts/identity/duplicates",
            get(list_identity_duplicates),
        )
        .route("/api/v1/podcasts/identity/merge", post(merge_podcasts))
        .route(
            "/api/v1/podcasts/{podcast_id}",
            get(get_podcast).delete(delete_podcast),
        )
        .route("/api/v1/podcasts/{podcast_id}/cover", get(get_podcast_cover))
        .route(
            "/api/v1/podcasts/{podcast_id}/follow",
            put(set_podcast_follow),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/settings",
            put(update_podcast_settings),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/publisher",
            put(update_podcast_publisher),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/refresh",
            post(refresh_podcast),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/episodes",
            get(list_episodes),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/episode-selection",
            get(get_episode_selection),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/episode-actions",
            post(run_episode_actions),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}",
            get(get_episode),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/stream",
            get(stream_episode_get).head(stream_episode_head),
        )
}

fn read_catalog_settings(conn: &rusqlite::Connection, user: &AuthUser) -> ApiResult<Value> {
    let row: Option<(i64, i64)> = conn
        .query_row(
            "SELECT allow_user_subscriptions, version FROM podcast_catalog_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let (allowed, version) = row.unwrap_or((0, 1));
    let allow_bool = allowed != 0;
    Ok(json!({
        "version": version,
        "allow_user_subscriptions": allow_bool,
        "can_add": allow_bool || is_catalog_manager(user),
    }))
}

async fn get_catalog_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| read_catalog_settings(conn, &user))?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct CatalogSettingsUpdate {
    version: i64,
    allow_user_subscriptions: bool,
}

async fn update_catalog_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CatalogSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let out = state.db.write(|conn| {
        conn.execute(
            "INSERT OR IGNORE INTO podcast_catalog_settings (id, allow_user_subscriptions, version) VALUES (1, 0, 1)",
            [],
        )?;
        let changed = conn.execute(
            "UPDATE podcast_catalog_settings
             SET allow_user_subscriptions = ?1, version = version + 1
             WHERE id = 1 AND version = ?2",
            params![body.allow_user_subscriptions as i64, body.version],
        )?;
        if changed == 0 {
            return Err(ApiError::conflict("podcast_catalog_settings_conflict"));
        }
        read_catalog_settings(conn, &user)
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct ListPodcastsQuery {
    followed: Option<bool>,
    publisher_id: Option<String>,
}

async fn list_podcasts(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListPodcastsQuery>,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let is_mgr = is_catalog_manager(&user);
        let mut sql = String::from(
            "SELECT p.id FROM podcasts p WHERE (?1 OR EXISTS (
                SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?2 AND c.podcast_id = p.id
            ))",
        );
        if query.followed == Some(true) {
            sql.push_str(
                " AND EXISTS (SELECT 1 FROM podcast_follows f WHERE f.user_id = ?2 AND f.podcast_id = p.id)",
            );
        }
        if query.publisher_id.is_some() {
            sql.push_str(" AND p.publisher_id = ?3");
        }
        sql.push_str(" ORDER BY p.created_at DESC");
        let mut stmt = conn.prepare(&sql)?;
        let ids: Vec<String> = if let Some(ref pub_id) = query.publisher_id {
            stmt.query_map(params![is_mgr, user.id, pub_id], |r| r.get(0))?
                .collect::<Result<Vec<_>, _>>()?
        } else {
            stmt.query_map(params![is_mgr, user.id], |r| r.get(0))?
                .collect::<Result<Vec<_>, _>>()?
        };
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            out.push(podcast_row_to_json(conn, &user.id, &id)?);
        }
        Ok(out)
    })?;
    Ok(Json(json!({ "podcasts": items, "items": items })))
}

#[derive(Deserialize)]
struct CreatePodcastBody {
    feed_url: String,
    itunes_id: Option<String>,
    auto_update: Option<bool>,
    update_interval_minutes: Option<i64>,
    download_policy: Option<String>,
    retention_policy: Option<String>,
    slow_download: Option<bool>,
    max_retries: Option<i64>,
    retry_backoff_base: Option<i64>,
}

fn upsert_episodes(
    conn: &rusqlite::Connection,
    podcast_id: &str,
    feed: &ParsedFeed,
) -> ApiResult<usize> {
    let now = now_iso();
    let mut inserted = 0usize;
    for ep in &feed.episodes {
        let ep_id = new_id();
        let n = conn.execute(
            "INSERT OR IGNORE INTO podcast_episodes
             (id, podcast_id, guid, title, description, audio_url, duration_seconds,
              pub_date, episode_number, season_number, created_at, download_status)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 'none')",
            params![
                ep_id,
                podcast_id,
                ep.guid,
                ep.title,
                ep.description,
                ep.audio_url,
                ep.duration_seconds,
                ep.pub_date,
                ep.episode_number,
                ep.season_number,
                now,
            ],
        )?;
        inserted += n;
    }
    Ok(inserted)
}

async fn create_podcast(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreatePodcastBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let feed_url = body.feed_url.trim().to_string();
    if feed_url.is_empty() {
        return Err(ApiError::unprocessable("feed_url_required"));
    }
    let has_admin_fields = body.auto_update.is_some()
        || body.update_interval_minutes.is_some()
        || body.download_policy.is_some()
        || body.retention_policy.is_some()
        || body.slow_download.is_some()
        || body.max_retries.is_some()
        || body.retry_backoff_base.is_some();

    state.db.read(|conn| {
        let cs = read_catalog_settings(conn, &user)?;
        if !cs["can_add"].as_bool().unwrap_or(false) {
            return Err(ApiError::forbidden("podcast_subscriptions_disabled"));
        }
        if has_admin_fields && !is_catalog_manager(&user) {
            return Err(ApiError::forbidden("podcast_catalog_management_required"));
        }
        Ok(())
    })?;

    // Check if feed already exists
    let norm = normalize_feed_url(&feed_url);
    let existing_id: Option<String> = state.db.read(|conn| {
        conn.query_row(
            "SELECT id FROM podcasts WHERE feed_url = ?1 OR feed_url_normalized = ?2",
            params![feed_url, norm],
            |r| r.get(0),
        )
        .optional()
        .map_err(ApiError::from)
    })?;

    if let Some(pid) = existing_id {
        let out = state.db.write(|conn| {
            conn.execute(
                "INSERT OR IGNORE INTO podcast_user_catalog (user_id, podcast_id) VALUES (?1, ?2)",
                params![user.id, pid],
            )?;
            conn.execute(
                "INSERT OR IGNORE INTO podcast_follows (user_id, podcast_id) VALUES (?1, ?2)",
                params![user.id, pid],
            )?;
            podcast_row_to_json(conn, &user.id, &pid)
        })?;
        return Ok((StatusCode::OK, Json(out)));
    }

    let url = resolve_and_validate_url(&feed_url, &state.config).await?;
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

    let pid = new_id();
    let now = now_iso();
    let title = if feed.title.is_empty() {
        feed_url.clone()
    } else {
        feed.title.clone()
    };

    let out = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO podcasts
             (id, title, author, description, feed_url, cover_url, auto_update,
              update_interval_minutes, download_policy, retention_policy, slow_download,
              max_retries, retry_backoff_base, last_updated_at, created_at, itunes_id,
              feed_url_normalized, show_type)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18)",
            params![
                pid,
                title,
                feed.author,
                feed.description,
                feed_url,
                feed.cover_url,
                body.auto_update.unwrap_or(true) as i64,
                body.update_interval_minutes.unwrap_or(60).clamp(5, 10080),
                body.download_policy.as_deref().unwrap_or("latest_3"),
                body.retention_policy.as_deref().unwrap_or("keep"),
                body.slow_download.unwrap_or(false) as i64,
                body.max_retries.unwrap_or(3).clamp(0, 20),
                body.retry_backoff_base.unwrap_or(5).clamp(1, 300),
                now,
                now,
                body.itunes_id,
                norm,
                feed.show_type,
            ],
        )?;
        upsert_episodes(conn, &pid, &feed)?;
        conn.execute(
            "INSERT OR IGNORE INTO podcast_user_catalog (user_id, podcast_id) VALUES (?1, ?2)",
            params![user.id, pid],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO podcast_follows (user_id, podcast_id) VALUES (?1, ?2)",
            params![user.id, pid],
        )?;
        podcast_row_to_json(conn, &user.id, &pid)
    })?;

    Ok((StatusCode::CREATED, Json(out)))
}

async fn get_podcast(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        podcast_row_to_json(conn, &user.id, &podcast_id)
    })?;
    Ok(Json(out))
}

async fn delete_podcast(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let paths: Vec<String> = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        if !is_catalog_manager(&user) {
            conn.execute(
                "DELETE FROM podcast_user_catalog WHERE user_id = ?1 AND podcast_id = ?2",
                params![user.id, podcast_id],
            )?;
            conn.execute(
                "DELETE FROM podcast_follows WHERE user_id = ?1 AND podcast_id = ?2",
                params![user.id, podcast_id],
            )?;
            return Ok(Vec::new());
        }
        let mut stmt = conn.prepare(
            "SELECT local_path FROM podcast_episodes WHERE podcast_id = ?1 AND local_path IS NOT NULL",
        )?;
        let paths: Vec<String> = stmt
            .query_map(params![podcast_id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        conn.execute("DELETE FROM podcasts WHERE id = ?1", params![podcast_id])?;
        Ok(paths)
    })?;
    for p in paths {
        let _ = tokio::fs::remove_file(p).await;
    }
    Ok(Json(json!({ "deleted": true, "id": podcast_id })))
}

async fn get_podcast_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
) -> ApiResult<Response> {
    let cover_url: String = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let url: String = conn.query_row(
            "SELECT cover_url FROM podcasts WHERE id = ?1",
            params![podcast_id],
            |r| r.get(0),
        )?;
        Ok(url)
    })?;
    if cover_url.is_empty() {
        return Err(ApiError::not_found("cover_not_found"));
    }
    let cache_key = format!("pod_cover:{podcast_id}");
    if let Some(cached) = state.cover_cache.get(&cache_key) {
        return Ok((
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, cached.content_type),
                (header::ETAG, cached.etag),
                (
                    header::CACHE_CONTROL,
                    "private, max-age=3600".to_string(),
                ),
            ],
            cached.bytes,
        )
            .into_response());
    }
    let url = resolve_and_validate_url(&cover_url, &state.config).await?;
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
    let bytes = resp
        .bytes()
        .await
        .map_err(|e| ApiError::BadGateway(format!("cover_read_error: {e}")))?
        .to_vec();
    let etag = compute_etag(&bytes);
    state.cover_cache.insert(
        cache_key,
        ws_core::state::CachedCover {
            bytes: bytes.clone(),
            content_type: content_type.clone(),
            etag: etag.clone(),
            source: "podcast".to_string(),
        },
    );
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, content_type),
            (header::ETAG, etag),
            (
                header::CACHE_CONTROL,
                "private, max-age=3600".to_string(),
            ),
        ],
        bytes,
    )
        .into_response())
}

#[derive(Deserialize)]
struct FollowBody {
    followed: bool,
}

async fn set_podcast_follow(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    Json(body): Json<FollowBody>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        if body.followed {
            conn.execute(
                "INSERT OR IGNORE INTO podcast_follows (user_id, podcast_id) VALUES (?1, ?2)",
                params![user.id, podcast_id],
            )?;
        } else {
            conn.execute(
                "DELETE FROM podcast_follows WHERE user_id = ?1 AND podcast_id = ?2",
                params![user.id, podcast_id],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(json!({ "podcast_id": podcast_id, "followed": body.followed })))
}

#[derive(Deserialize)]
struct PodcastSettingsUpdate {
    auto_update: Option<bool>,
    update_interval_minutes: Option<i64>,
    download_policy: Option<String>,
    retention_policy: Option<String>,
    slow_download: Option<bool>,
    max_retries: Option<i64>,
    retry_backoff_base: Option<i64>,
}

async fn update_podcast_settings(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    Json(body): Json<PodcastSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let out = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        if let Some(v) = body.auto_update {
            conn.execute(
                "UPDATE podcasts SET auto_update = ?1 WHERE id = ?2",
                params![v as i64, podcast_id],
            )?;
        }
        if let Some(v) = body.update_interval_minutes {
            conn.execute(
                "UPDATE podcasts SET update_interval_minutes = ?1 WHERE id = ?2",
                params![v.clamp(5, 10080), podcast_id],
            )?;
        }
        if let Some(ref v) = body.download_policy {
            conn.execute(
                "UPDATE podcasts SET download_policy = ?1 WHERE id = ?2",
                params![v, podcast_id],
            )?;
        }
        if let Some(ref v) = body.retention_policy {
            conn.execute(
                "UPDATE podcasts SET retention_policy = ?1 WHERE id = ?2",
                params![v, podcast_id],
            )?;
        }
        if let Some(v) = body.slow_download {
            conn.execute(
                "UPDATE podcasts SET slow_download = ?1 WHERE id = ?2",
                params![v as i64, podcast_id],
            )?;
        }
        if let Some(v) = body.max_retries {
            conn.execute(
                "UPDATE podcasts SET max_retries = ?1 WHERE id = ?2",
                params![v.clamp(0, 20), podcast_id],
            )?;
        }
        if let Some(v) = body.retry_backoff_base {
            conn.execute(
                "UPDATE podcasts SET retry_backoff_base = ?1 WHERE id = ?2",
                params![v.clamp(1, 300), podcast_id],
            )?;
        }
        podcast_row_to_json(conn, &user.id, &podcast_id)
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct PublisherAssignBody {
    publisher_id: Option<String>,
    publisher_name: Option<String>,
    version: Option<i64>,
}

async fn update_podcast_publisher(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    Json(body): Json<PublisherAssignBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let out = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let cur_ver: i64 = conn.query_row(
            "SELECT publisher_version FROM podcasts WHERE id = ?1",
            params![podcast_id],
            |r| r.get(0),
        )?;
        if let Some(exp) = body.version {
            if exp != cur_ver {
                return Err(ApiError::conflict("publisher_version_conflict"));
            }
        }
        let pub_id: Option<String> = if let Some(ref pid) = body.publisher_id {
            let exists: Option<String> = conn
                .query_row(
                    "SELECT id FROM podcast_publishers WHERE id = ?1",
                    params![pid],
                    |r| r.get(0),
                )
                .optional()?;
            if exists.is_none() {
                return Err(ApiError::not_found("publisher_not_found"));
            }
            Some(pid.clone())
        } else if let Some(ref name) = body.publisher_name {
            let trimmed = name.trim();
            if trimmed.is_empty() {
                None
            } else {
                let key = trimmed.to_lowercase();
                let found: Option<String> = conn
                    .query_row(
                        "SELECT id FROM podcast_publishers WHERE name_key = ?1",
                        params![key],
                        |r| r.get(0),
                    )
                    .optional()?;
                if let Some(id) = found {
                    Some(id)
                } else {
                    let id = new_id();
                    conn.execute(
                        "INSERT INTO podcast_publishers (id, name, name_key) VALUES (?1, ?2, ?3)",
                        params![id, trimmed, key],
                    )?;
                    Some(id)
                }
            }
        } else {
            None
        };
        conn.execute(
            "UPDATE podcasts SET publisher_id = ?1, publisher_version = publisher_version + 1 WHERE id = ?2",
            params![pub_id, podcast_id],
        )?;
        podcast_row_to_json(conn, &user.id, &podcast_id)
    })?;
    Ok(Json(out))
}

async fn list_publishers(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let is_mgr = is_catalog_manager(&user);
        let mut stmt = conn.prepare(
            "SELECT pub.id, pub.name, pub.created_at, COUNT(p.id) AS show_count
             FROM podcast_publishers pub
             LEFT JOIN podcasts p ON p.publisher_id = pub.id
               AND (?1 OR EXISTS (SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?2 AND c.podcast_id = p.id))
             GROUP BY pub.id
             ORDER BY pub.name ASC",
        )?;
        let rows = stmt
            .query_map(params![is_mgr, user.id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "created_at": r.get::<_, String>(2)?,
                    "podcast_count": r.get::<_, i64>(3)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "publishers": items, "items": items })))
}

async fn get_publisher(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(publisher_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let (id, name, created_at): (String, String, String) = conn
            .query_row(
                "SELECT id, name, created_at FROM podcast_publishers WHERE id = ?1",
                params![publisher_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("publisher_not_found"))?;
        let is_mgr = is_catalog_manager(&user);
        let mut stmt = conn.prepare(
            "SELECT p.id FROM podcasts p WHERE p.publisher_id = ?1
             AND (?2 OR EXISTS (SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?3 AND c.podcast_id = p.id))
             ORDER BY p.title ASC",
        )?;
        let pids: Vec<String> = stmt
            .query_map(params![id, is_mgr, user.id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        let mut podcasts = Vec::with_capacity(pids.len());
        for pid in pids {
            podcasts.push(podcast_row_to_json(conn, &user.id, &pid)?);
        }
        Ok(json!({
            "id": id,
            "name": name,
            "created_at": created_at,
            "podcasts": podcasts,
        }))
    })?;
    Ok(Json(out))
}

async fn refresh_podcast(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let feed_url: String = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        conn.query_row(
            "SELECT feed_url FROM podcasts WHERE id = ?1",
            params![podcast_id],
            |r| r.get(0),
        )
        .map_err(ApiError::from)
    })?;
    let url = resolve_and_validate_url(&feed_url, &state.config).await?;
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
    let now = now_iso();
    let (added, podcast) = state.db.write(|conn| {
        if !feed.title.is_empty() {
            conn.execute(
                "UPDATE podcasts SET title = ?1, author = ?2, description = ?3,
                 cover_url = CASE WHEN ?4 != '' THEN ?4 ELSE cover_url END,
                 show_type = CASE WHEN ?5 != '' THEN ?5 ELSE show_type END,
                 last_updated_at = ?6
                 WHERE id = ?7",
                params![
                    feed.title,
                    feed.author,
                    feed.description,
                    feed.cover_url,
                    feed.show_type,
                    now,
                    podcast_id
                ],
            )?;
        }
        let added = upsert_episodes(conn, &podcast_id, &feed)?;
        let podcast = podcast_row_to_json(conn, &user.id, &podcast_id)?;
        Ok((added, podcast))
    })?;
    Ok(Json(json!({
        "podcast_id": podcast_id,
        "new_episodes": added,
        "podcast": podcast,
    })))
}

async fn refresh_all_podcasts(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let list: Vec<(String, String)> = state.db.read(|conn| {
        let mut stmt = conn.prepare("SELECT id, feed_url FROM podcasts WHERE auto_update = 1")?;
        let rows = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let mut refreshed = 0usize;
    let mut new_episodes = 0usize;
    let mut failed = 0usize;
    for (pid, feed_url) in list {
        let Ok(url) = resolve_and_validate_url(&feed_url, &state.config).await else {
            failed += 1;
            continue;
        };
        let Ok(resp) = state.http.get(url).send().await else {
            failed += 1;
            continue;
        };
        if !resp.status().is_success() {
            failed += 1;
            continue;
        }
        let Ok(bytes) = resp.bytes().await else {
            failed += 1;
            continue;
        };
        let Ok(feed) = parse_feed(&bytes) else {
            failed += 1;
            continue;
        };
        if let Ok(added) = state.db.write(|conn| {
            conn.execute(
                "UPDATE podcasts SET last_updated_at = ?1 WHERE id = ?2",
                params![now_iso(), pid],
            )?;
            upsert_episodes(conn, &pid, &feed)
        }) {
            refreshed += 1;
            new_episodes += added;
        } else {
            failed += 1;
        }
    }
    Ok(Json(json!({
        "refreshed": refreshed,
        "new_episodes": new_episodes,
        "failed": failed,
    })))
}

#[derive(Deserialize)]
struct ListEpisodesQuery {
    limit: Option<usize>,
    offset: Option<usize>,
    q: Option<String>,
}

async fn list_episodes(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    Query(query): Query<ListEpisodesQuery>,
) -> ApiResult<Json<Value>> {
    let limit = query.limit.unwrap_or(100).clamp(1, 500) as i64;
    let offset = query.offset.unwrap_or(0) as i64;
    let search = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| format!("%{}%", s));
    let out = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let (total, ids): (i64, Vec<String>) = if let Some(ref pat) = search {
            let total: i64 = conn.query_row(
                "SELECT COUNT(*) FROM podcast_episodes WHERE podcast_id = ?1 AND (title LIKE ?2 OR description LIKE ?2)",
                params![podcast_id, pat],
                |r| r.get(0),
            )?;
            let mut stmt = conn.prepare(
                "SELECT id FROM podcast_episodes WHERE podcast_id = ?1 AND (title LIKE ?2 OR description LIKE ?2)
                 ORDER BY pub_date DESC, created_at DESC LIMIT ?3 OFFSET ?4",
            )?;
            let ids = stmt
                .query_map(params![podcast_id, pat, limit, offset], |r| r.get(0))?
                .collect::<Result<Vec<_>, _>>()?;
            (total, ids)
        } else {
            let total: i64 = conn.query_row(
                "SELECT COUNT(*) FROM podcast_episodes WHERE podcast_id = ?1",
                params![podcast_id],
                |r| r.get(0),
            )?;
            let mut stmt = conn.prepare(
                "SELECT id FROM podcast_episodes WHERE podcast_id = ?1
                 ORDER BY pub_date DESC, created_at DESC LIMIT ?2 OFFSET ?3",
            )?;
            let ids = stmt
                .query_map(params![podcast_id, limit, offset], |r| r.get(0))?
                .collect::<Result<Vec<_>, _>>()?;
            (total, ids)
        };
        let mut items = Vec::with_capacity(ids.len());
        for id in ids {
            items.push(episode_row_to_json(conn, &user.id, &id)?);
        }
        Ok(json!({
            "episodes": items,
            "items": items,
            "total": total,
            "limit": limit,
            "offset": offset,
        }))
    })?;
    Ok(Json(out))
}

async fn get_episode(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_episode(conn, &user, &episode_id)?;
        episode_row_to_json(conn, &user.id, &episode_id)
    })?;
    Ok(Json(out))
}

async fn get_episode_selection(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT e.id, COALESCE(pr.completed, 0), COALESCE(pr.version, 0)
             FROM podcast_episodes e
             LEFT JOIN podcast_progress pr ON pr.user_id = ?2 AND pr.episode_id = e.id
             WHERE e.podcast_id = ?1",
        )?;
        let mut completed = 0i64;
        let mut unplayed = 0i64;
        let mut versions = serde_json::Map::new();
        let rows = stmt.query_map(params![podcast_id, user.id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, i64>(1)? != 0,
                r.get::<_, i64>(2)?,
            ))
        })?;
        for row in rows {
            let (id, done, ver) = row?;
            if done {
                completed += 1;
            } else {
                unplayed += 1;
            }
            versions.insert(id, json!(ver));
        }
        Ok(json!({
            "podcast_id": podcast_id,
            "completed_count": completed,
            "unplayed_count": unplayed,
            "total": completed + unplayed,
            "versions": versions,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct EpisodeActionsBody {
    action: String,
    episode_ids: Vec<String>,
    versions: Option<HashMap<String, i64>>,
    device_id: Option<String>,
}

async fn run_episode_actions(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    Json(body): Json<EpisodeActionsBody>,
) -> ApiResult<Json<Value>> {
    let now = now_iso();
    let device_id = body.device_id.unwrap_or_else(|| "web".to_string());
    let versions = body.versions.unwrap_or_default();
    let out = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut changed = 0usize;
        let mut conflicts = serde_json::Map::new();
        match body.action.as_str() {
            "mark_completed" | "mark_played" | "mark_unplayed" => {
                let completed = body.action != "mark_unplayed";
                for eid in &body.episode_ids {
                    let cur: Option<(i64, i64, i64)> = conn
                        .query_row(
                            "SELECT duration_seconds, version, completed FROM podcast_progress WHERE user_id = ?1 AND episode_id = ?2",
                            params![user.id, eid],
                            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                        )
                        .optional()?;
                    let (ep_dur, cur_ver, cur_done) = match cur {
                        Some((d, v, c)) => (d, v, c != 0),
                        None => {
                            let d: i64 = conn
                                .query_row(
                                    "SELECT duration_seconds FROM podcast_episodes WHERE id = ?1 AND podcast_id = ?2",
                                    params![eid, podcast_id],
                                    |r| r.get(0),
                                )
                                .unwrap_or(0);
                            (d, 0, false)
                        }
                    };
                    if cur_done == completed {
                        continue;
                    }
                    if let Some(&exp) = versions.get(eid) {
                        if exp != cur_ver {
                            conflicts.insert(eid.clone(), json!(cur_ver));
                            continue;
                        }
                    }
                    let dur = ep_dur.max(1);
                    let pos = if completed { dur } else { 0 };
                    conn.execute(
                        "INSERT INTO podcast_progress
                         (user_id, episode_id, position_seconds, duration_seconds, completed,
                          last_listened_at, version, session_id, device_id, sequence)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, 1)
                         ON CONFLICT(user_id, episode_id) DO UPDATE SET
                           position_seconds = excluded.position_seconds,
                           duration_seconds = excluded.duration_seconds,
                           completed = excluded.completed,
                           last_listened_at = excluded.last_listened_at,
                           version = excluded.version,
                           session_id = excluded.session_id,
                           device_id = excluded.device_id,
                           sequence = excluded.sequence",
                        params![user.id, eid, pos, dur, completed as i64, now, cur_ver + 1, new_id(), device_id],
                    )?;
                    changed += 1;
                }
            }
            "favorite" | "unfavorite" => {
                let fav = body.action == "favorite";
                for eid in &body.episode_ids {
                    if fav {
                        changed += conn.execute(
                            "INSERT OR IGNORE INTO podcast_episode_favorites (user_id, episode_id, created_at) VALUES (?1, ?2, ?3)",
                            params![user.id, eid, now],
                        )?;
                    } else {
                        changed += conn.execute(
                            "DELETE FROM podcast_episode_favorites WHERE user_id = ?1 AND episode_id = ?2",
                            params![user.id, eid],
                        )?;
                    }
                }
            }
            _ => return Err(ApiError::unprocessable("unsupported_episode_action")),
        }
        Ok(json!({
            "podcast_id": podcast_id,
            "action": body.action,
            "changed": changed,
            "conflicts": conflicts,
        }))
    })?;
    Ok(Json(out))
}

async fn stream_episode_inner(
    state: AppState,
    user: AuthUser,
    episode_id: String,
    headers: HeaderMap,
    head_only: bool,
) -> ApiResult<Response> {
    let (local_path, audio_url) = state.db.read(|conn| {
        require_episode(conn, &user, &episode_id)?;
        conn.query_row(
            "SELECT local_path, audio_url FROM podcast_episodes WHERE id = ?1",
            params![episode_id],
            |r| Ok((r.get::<_, Option<String>>(0)?, r.get::<_, String>(1)?)),
        )
        .map_err(ApiError::from)
    })?;

    if let Some(ref p) = local_path {
        let path = Path::new(p);
        if path.is_file() {
            let ct = mime_guess::from_path(path)
                .first_or_octet_stream()
                .essence_str()
                .to_string();
            return stream_file_range(path, &ct, &headers, head_only).await;
        }
    }

    let url = resolve_and_validate_url(&audio_url, &state.config).await?;
    Ok(Redirect::temporary(url.as_str()).into_response())
}

async fn stream_episode_get(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    stream_episode_inner(state, user, episode_id, headers, false).await
}

async fn stream_episode_head(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    stream_episode_inner(state, user, episode_id, headers, true).await
}

#[derive(Deserialize)]
struct OpmlBody {
    content: Option<String>,
    xml: Option<String>,
}

async fn opml_parse(
    _user: AuthUser,
    Json(body): Json<OpmlBody>,
) -> ApiResult<Json<Value>> {
    let xml = body
        .content
        .or(body.xml)
        .ok_or_else(|| ApiError::unprocessable("opml_content_required"))?;
    let entries = parse_opml(&xml)?;
    Ok(Json(json!({ "feeds": entries, "items": entries, "count": entries.len() })))
}

async fn opml_import(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<OpmlBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let xml = body
        .content
        .or(body.xml)
        .ok_or_else(|| ApiError::unprocessable("opml_content_required"))?;
    let entries = parse_opml(&xml)?;
    let mut imported = 0usize;
    let mut skipped = 0usize;
    let now = now_iso();
    for entry in entries {
        let norm = normalize_feed_url(&entry.feed_url);
        let exists: Option<String> = state.db.read(|conn| {
            conn.query_row(
                "SELECT id FROM podcasts WHERE feed_url = ?1 OR feed_url_normalized = ?2",
                params![entry.feed_url, norm],
                |r| r.get(0),
            )
            .optional()
            .map_err(ApiError::from)
        })?;
        if let Some(pid) = exists {
            let _ = state.db.write(|conn| {
                conn.execute(
                    "INSERT OR IGNORE INTO podcast_user_catalog (user_id, podcast_id) VALUES (?1, ?2)",
                    params![user.id, pid],
                )?;
                Ok(())
            });
            skipped += 1;
            continue;
        }
        let pid = new_id();
        state.db.write(|conn| {
            conn.execute(
                "INSERT INTO podcasts (id, title, feed_url, created_at, feed_url_normalized)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![pid, entry.title, entry.feed_url, now, norm],
            )?;
            conn.execute(
                "INSERT OR IGNORE INTO podcast_user_catalog (user_id, podcast_id) VALUES (?1, ?2)",
                params![user.id, pid],
            )?;
            Ok(())
        })?;
        imported += 1;
    }
    Ok(Json(json!({ "imported": imported, "skipped": skipped })))
}

async fn opml_export(State(state): State<AppState>, user: AuthUser) -> ApiResult<Response> {
    let list: Vec<(String, String)> = state.db.read(|conn| {
        let is_mgr = is_catalog_manager(&user);
        let mut stmt = conn.prepare(
            "SELECT p.title, p.feed_url FROM podcasts p
             WHERE ?1 OR EXISTS (SELECT 1 FROM podcast_user_catalog c WHERE c.user_id = ?2 AND c.podcast_id = p.id)
             ORDER BY p.title ASC",
        )?;
        let rows = stmt
            .query_map(params![is_mgr, user.id], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let xml = render_opml(&list);
    Ok((
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "text/x-opml; charset=utf-8"),
            (
                header::CONTENT_DISPOSITION,
                "attachment; filename=\"wildstring-podcasts.opml\"",
            ),
        ],
        xml,
    )
        .into_response())
}

async fn get_identity_backfill(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let (total, missing): (i64, i64) = state.db.read(|conn| {
        let total: i64 = conn.query_row("SELECT COUNT(*) FROM podcasts", [], |r| r.get(0))?;
        let missing: i64 = conn.query_row(
            "SELECT COUNT(*) FROM podcasts WHERE feed_url_normalized IS NULL OR feed_url_normalized = ''",
            [],
            |r| r.get(0),
        )?;
        Ok((total, missing))
    })?;
    Ok(Json(json!({
        "total": total,
        "missing_normalized": missing,
        "status": "idle",
    })))
}

async fn run_identity_backfill(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let updated = state.db.write(|conn| {
        let mut stmt = conn.prepare("SELECT id, feed_url FROM podcasts")?;
        let rows: Vec<(String, String)> = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        let mut n = 0usize;
        for (id, url) in rows {
            let norm = normalize_feed_url(&url);
            n += conn.execute(
                "UPDATE podcasts SET feed_url_normalized = ?1 WHERE id = ?2",
                params![norm, id],
            )?;
        }
        Ok(n)
    })?;
    Ok(Json(json!({ "updated": updated, "status": "completed" })))
}

async fn list_identity_duplicates(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let groups = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, title, feed_url, feed_url_normalized, itunes_id
             FROM podcasts ORDER BY created_at ASC",
        )?;
        let rows = stmt
            .query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, Option<String>>(4)?,
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let mut by_key: HashMap<String, Vec<Value>> = HashMap::new();
        for (id, title, url, norm, itunes) in rows {
            let key = if let Some(ref iid) = itunes.as_ref().filter(|s| !s.is_empty()) {
                format!("itunes:{iid}")
            } else {
                format!(
                    "url:{}",
                    norm.unwrap_or_else(|| normalize_feed_url(&url))
                )
            };
            by_key.entry(key).or_default().push(json!({
                "id": id,
                "title": title,
                "feed_url": url,
                "itunes_id": itunes,
            }));
        }
        let dups: Vec<Value> = by_key
            .into_iter()
            .filter(|(_, v)| v.len() > 1)
            .map(|(key, items)| json!({ "key": key, "podcasts": items }))
            .collect();
        Ok(dups)
    })?;
    Ok(Json(json!({ "duplicates": groups, "groups": groups })))
}

#[derive(Deserialize)]
struct MergePodcastsBody {
    target_id: String,
    source_id: String,
}

async fn merge_podcasts(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<MergePodcastsBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if body.target_id == body.source_id {
        return Err(ApiError::unprocessable("cannot_merge_same_podcast"));
    }
    let out = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let target_exists: Option<String> = tx
            .query_row(
                "SELECT id FROM podcasts WHERE id = ?1",
                params![body.target_id],
                |r| r.get(0),
            )
            .optional()?;
        let source_exists: Option<String> = tx
            .query_row(
                "SELECT id FROM podcasts WHERE id = ?1",
                params![body.source_id],
                |r| r.get(0),
            )
            .optional()?;
        if target_exists.is_none() || source_exists.is_none() {
            return Err(ApiError::not_found("podcast_not_found"));
        }
        let moved = tx.execute(
            "UPDATE OR IGNORE podcast_episodes SET podcast_id = ?1 WHERE podcast_id = ?2",
            params![body.target_id, body.source_id],
        )?;
        tx.execute(
            "INSERT OR IGNORE INTO podcast_user_catalog (user_id, podcast_id)
             SELECT user_id, ?1 FROM podcast_user_catalog WHERE podcast_id = ?2",
            params![body.target_id, body.source_id],
        )?;
        tx.execute(
            "INSERT OR IGNORE INTO podcast_follows (user_id, podcast_id)
             SELECT user_id, ?1 FROM podcast_follows WHERE podcast_id = ?2",
            params![body.target_id, body.source_id],
        )?;
        tx.execute(
            "DELETE FROM podcasts WHERE id = ?1",
            params![body.source_id],
        )?;
        tx.commit()?;
        Ok(json!({
            "target_id": body.target_id,
            "source_id": body.source_id,
            "moved_episodes": moved,
        }))
    })?;
    Ok(Json(out))
}

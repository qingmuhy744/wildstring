use axum::{
    extract::{Path, Query, State},
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::background::{
    clear_recent_completed, download_tracker, notify_downloads, reconcile_user_podcast,
    run_resource_cleanup, synchronize_resources,
};
use crate::common::{is_catalog_manager, now_epoch, require_episode, require_podcast};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/podcasts/{podcast_id}/download-settings",
            get(get_download_settings).put(update_download_settings),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/download",
            post(download_episode).delete(delete_episode_download),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/download-all",
            post(download_all),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/clean-downloads",
            post(clean_downloads),
        )
        .route("/api/v1/podcasts/downloads/queue", get(download_queue))
        .route("/api/v1/podcasts/downloads/mine", get(my_downloads))
        .route(
            "/api/v1/podcasts/downloads/clear-completed",
            post(clear_completed_downloads),
        )
        .route(
            "/api/v1/podcasts/downloads/retry-failed",
            post(retry_failed_downloads),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/storage",
            get(get_podcast_storage),
        )
        .route("/api/v1/podcasts/resources", get(list_resources))
        .route(
            "/api/v1/podcasts/resources/cleanup",
            post(cleanup_resources),
        )
        .route(
            "/api/v1/podcasts/resources/settings",
            get(get_resource_settings).put(update_resource_settings),
        )
        .route(
            "/api/v1/podcasts/resources/{identity}/protection",
            put(set_resource_protection),
        )
}

async fn get_download_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let row: Option<(String, String, i64)> = conn
            .query_row(
                "SELECT download_policy, retention_policy, version
                 FROM podcast_user_settings WHERE user_id = ?1 AND podcast_id = ?2",
                params![user.id, podcast_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let active: bool = conn
            .query_row(
                "SELECT EXISTS(
                    SELECT 1 FROM podcast_follows f
                    JOIN users u ON u.id = f.user_id
                    WHERE f.user_id = ?1 AND f.podcast_id = ?2 AND u.enabled = 1
                )",
                params![user.id, podcast_id],
                |r| r.get::<_, i64>(0),
            )
            .unwrap_or(0)
            != 0;
        let slow_download: bool = conn
            .query_row(
                "SELECT COALESCE(slow_download, 0) FROM podcasts WHERE id = ?1",
                params![podcast_id],
                |r| r.get::<_, i64>(0),
            )
            .unwrap_or(0)
            != 0;
        let (download_policy, retention_policy, version) =
            row.unwrap_or_else(|| ("none".to_string(), "keep".to_string(), 1));
        Ok(json!({
            "download_policy": download_policy,
            "retention_policy": retention_policy,
            "version": version,
            "active": active,
            "slow_download": slow_download,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct DownloadSettingsUpdate {
    download_policy: Option<String>,
    retention_policy: Option<String>,
    slow_download: Option<bool>,
    version: Option<i64>,
}

async fn update_download_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
    Json(body): Json<DownloadSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    let out = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let dl_check = body.download_policy.as_deref().unwrap_or("none");
        if dl_check != "none" {
            let followed: Option<i64> = conn
                .query_row(
                    "SELECT 1 FROM podcast_follows WHERE user_id = ?1 AND podcast_id = ?2",
                    params![user.id, podcast_id],
                    |r| r.get(0),
                )
                .optional()?;
            if followed.is_none() {
                return Err(ApiError::conflict("podcast_follow_required"));
            }
        }
        let existing: Option<(String, String, i64)> = conn
            .query_row(
                "SELECT download_policy, retention_policy, version
                 FROM podcast_user_settings WHERE user_id = ?1 AND podcast_id = ?2",
                params![user.id, podcast_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (cur_dl, cur_ret, cur_ver) =
            existing.unwrap_or_else(|| ("none".to_string(), "keep".to_string(), 1));
        if let Some(exp) = body.version {
            if exp != cur_ver {
                return Err(ApiError::conflict("podcast_download_settings_conflict"));
            }
        }
        let dl = body.download_policy.unwrap_or(cur_dl);
        let ret = body.retention_policy.unwrap_or(cur_ret);
        let next_ver = if cur_ver == 1 && body.version.is_none() {
            1
        } else {
            cur_ver + 1
        };
        conn.execute(
            "INSERT INTO podcast_user_settings (user_id, podcast_id, download_policy, retention_policy, version)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(user_id, podcast_id) DO UPDATE SET
               download_policy = excluded.download_policy,
               retention_policy = excluded.retention_policy,
               version = podcast_user_settings.version + 1",
            params![user.id, podcast_id, dl, ret, next_ver],
        )?;
        if let Some(slow) = body.slow_download {
            conn.execute(
                "UPDATE podcasts SET slow_download = ?1 WHERE id = ?2",
                params![slow as i64, podcast_id],
            )?;
        }
        let ver: i64 = conn.query_row(
            "SELECT version FROM podcast_user_settings WHERE user_id = ?1 AND podcast_id = ?2",
            params![user.id, podcast_id],
            |r| r.get(0),
        )?;
        let active: bool = conn
            .query_row(
                "SELECT EXISTS(
                    SELECT 1 FROM podcast_follows f
                    JOIN users u ON u.id = f.user_id
                    WHERE f.user_id = ?1 AND f.podcast_id = ?2 AND u.enabled = 1
                )",
                params![user.id, podcast_id],
                |r| r.get::<_, i64>(0),
            )
            .unwrap_or(0)
            != 0;
        let slow_download: bool = conn
            .query_row(
                "SELECT COALESCE(slow_download, 0) FROM podcasts WHERE id = ?1",
                params![podcast_id],
                |r| r.get::<_, i64>(0),
            )
            .unwrap_or(0)
            != 0;
        Ok(json!({
            "download_policy": dl,
            "retention_policy": ret,
            "version": ver,
            "active": active,
            "slow_download": slow_download,
        }))
    })?;
    let _ = reconcile_user_podcast(&state, &user.id, &podcast_id);
    Ok(Json(out))
}

async fn download_episode(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let (podcast_id, reused) = state.db.write(|conn| {
        let podcast_id = require_episode(conn, &user, &episode_id)?;
        let local_path: Option<String> = conn.query_row(
            "SELECT local_path FROM podcast_episodes WHERE id = ?1",
            params![episode_id],
            |r| r.get(0),
        )?;
        let reused = crate::background::cached_audio_path(
            &state.config.podcasts_dir,
            local_path.as_deref(),
        )
        .is_some();
        conn.execute(
            "INSERT INTO podcast_resource_refs (user_id, episode_id, created_at, manual, automatic)
             VALUES (?1, ?2, ?3, 1, 0)
             ON CONFLICT(user_id, episode_id) DO UPDATE SET manual = 1",
            params![user.id, episode_id, now_epoch()],
        )?;
        conn.execute(
            "INSERT INTO podcast_resource_state (episode_id, protected, zero_since, version)
             VALUES (?1, 0, NULL, 1)
             ON CONFLICT(episode_id) DO UPDATE SET zero_since = NULL",
            params![episode_id],
        )?;
        if reused {
            conn.execute(
                "UPDATE podcast_episodes SET download_status = 'downloaded' WHERE id = ?1",
                params![episode_id],
            )?;
        } else {
            conn.execute(
                "UPDATE podcast_episodes SET download_status = 'queued' WHERE id = ?1 AND download_status != 'downloading'",
                params![episode_id],
            )?;
        }
        Ok((podcast_id, reused))
    })?;

    if !reused {
        notify_downloads();
    }

    Ok(Json(json!({
        "id": episode_id,
        "episode_id": episode_id,
        "podcast_id": podcast_id,
        "status": if reused { "reused" } else { "downloading" },
        "saved": true,
        "reused": reused,
    })))
}

async fn delete_episode_download(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let removed_path: Option<String> = state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        conn.execute(
            "DELETE FROM podcast_resource_refs WHERE user_id = ?1 AND episode_id = ?2",
            params![user.id, episode_id],
        )?;
        let remaining_refs: i64 = conn.query_row(
            "SELECT COUNT(*) FROM podcast_resource_refs WHERE episode_id = ?1",
            params![episode_id],
            |r| r.get(0),
        )?;
        let protected: i64 = conn
            .query_row(
                "SELECT protected FROM podcast_resource_state WHERE episode_id = ?1",
                params![episode_id],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or(0);
        if remaining_refs == 0 && protected == 0 && is_catalog_manager(&user) {
            let lp: Option<String> = conn
                .query_row(
                    "SELECT local_path FROM podcast_episodes WHERE id = ?1",
                    params![episode_id],
                    |r| r.get(0),
                )
                .optional()?
                .flatten();
            conn.execute(
                "UPDATE podcast_episodes SET local_path = NULL, download_status = 'none' WHERE id = ?1",
                params![episode_id],
            )?;
            return Ok(lp);
        } else if remaining_refs == 0 && protected == 0 {
            conn.execute(
                "INSERT INTO podcast_resource_state (episode_id, protected, zero_since, version)
                 VALUES (?1, 0, ?2, 1)
                 ON CONFLICT(episode_id) DO UPDATE SET zero_since = excluded.zero_since",
                params![episode_id, now_epoch()],
            )?;
        }
        Ok(None)
    })?;
    if let Some(p) = removed_path {
        let _ = tokio::fs::remove_file(p).await;
    }
    Ok(Json(json!({ "episode_id": episode_id, "deleted": true })))
}

fn format_bytes_human(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = KB * 1024.0;
    const GB: f64 = MB * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}

async fn download_all(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_epoch();
    let count = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        conn.execute(
            "INSERT INTO podcast_resource_refs (user_id, episode_id, created_at, manual, automatic)
             SELECT ?1, id, ?2, 1, 0 FROM podcast_episodes WHERE podcast_id = ?3
             ON CONFLICT(user_id, episode_id) DO UPDATE SET manual = 1",
            params![user.id, now, podcast_id],
        )?;
        let updated = conn.execute(
            "UPDATE podcast_episodes SET download_status = 'queued'
             WHERE podcast_id = ?1 AND download_status IN ('none', 'failed')",
            params![podcast_id],
        )?;
        Ok(updated)
    })?;
    if count > 0 {
        notify_downloads();
    }
    Ok(Json(json!({ "podcast_id": podcast_id, "queued": count })))
}

async fn clean_downloads(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    state
        .db
        .read(|conn| require_podcast(conn, &user, &podcast_id))?;
    let mut report = run_resource_cleanup(&state, false, false, Some(&podcast_id)).await?;
    report["status"] = json!("ok");
    Ok(Json(report))
}

async fn download_queue(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (queued, failed_db) = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT e.id, e.podcast_id, p.title, e.title, e.download_status
             FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE e.download_status IN ('queued', 'failed')
             ORDER BY e.created_at DESC
             LIMIT 200",
        )?;
        let rows = stmt
            .query_map([], |r| {
                Ok((
                    r.get::<_, String>(4)?,
                    json!({
                        "episode_id": r.get::<_, String>(0)?,
                        "podcast_id": r.get::<_, String>(1)?,
                        "podcast_title": r.get::<_, String>(2)?,
                        "episode_title": r.get::<_, String>(3)?,
                        "status": r.get::<_, String>(4)?,
                    }),
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let mut q = Vec::new();
        let mut f = Vec::new();
        for (st, item) in rows {
            if st == "failed" {
                f.push(item);
            } else {
                q.push(item);
            }
        }
        Ok((q, f))
    })?;
    let (downloading, recent_completed, failed_mem) = {
        let tracker = download_tracker().lock();
        (
            tracker.active.values().cloned().collect::<Vec<_>>(),
            tracker.recent_completed.iter().cloned().collect::<Vec<_>>(),
            tracker.failed.values().cloned().collect::<Vec<_>>(),
        )
    };
    let failed = if !failed_mem.is_empty() {
        failed_mem
    } else {
        failed_db
    };
    Ok(Json(json!({
        "active_count": downloading.len(),
        "queued_count": queued.len(),
        "failed_count": failed.len(),
        "total_pending": downloading.len() + queued.len(),
        "downloading": downloading,
        "queued": queued,
        "recent_completed": recent_completed,
        "failed": failed,
    })))
}

async fn my_downloads(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT e.id, e.podcast_id, p.title, e.title, e.download_status, e.local_path, r.manual, r.automatic
             FROM podcast_resource_refs r
             JOIN podcast_episodes e ON e.id = r.episode_id
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE r.user_id = ?1
             ORDER BY r.created_at DESC",
        )?;
        let rows = stmt
            .query_map(params![user.id], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "podcast_id": r.get::<_, String>(1)?,
                    "podcast_title": r.get::<_, String>(2)?,
                    "title": r.get::<_, String>(3)?,
                    "status": r.get::<_, String>(4)?,
                    "local_path": r.get::<_, Option<String>>(5)?,
                    "manual": r.get::<_, i64>(6)? != 0,
                    "automatic": r.get::<_, i64>(7)? != 0,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn clear_completed_downloads(
    State(_state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    clear_recent_completed();
    Ok(Json(json!({ "status": "ok" })))
}

async fn retry_failed_downloads(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let count = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE podcast_episodes SET download_status = 'queued' WHERE download_status = 'failed'",
            [],
        )?;
        Ok(n)
    })?;
    download_tracker().lock().failed.clear();
    if count > 0 {
        notify_downloads();
    }
    Ok(Json(json!({ "status": "ok", "retried_count": count })))
}

async fn get_podcast_storage(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let (podcast_title, total_episodes, downloaded_episodes, paths) = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let title: String = conn.query_row(
            "SELECT title FROM podcasts WHERE id = ?1",
            params![podcast_id],
            |r| r.get(0),
        )?;
        let (total, downloaded): (i64, i64) = conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(CASE WHEN download_status = 'downloaded' THEN 1 ELSE 0 END), 0)
             FROM podcast_episodes WHERE podcast_id = ?1",
            params![podcast_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let mut stmt = conn.prepare(
            "SELECT local_path FROM podcast_episodes
             WHERE podcast_id = ?1 AND local_path IS NOT NULL AND local_path != ''",
        )?;
        let rows = stmt
            .query_map(params![podcast_id], |r| r.get::<_, String>(0))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok((title, total, downloaded, rows))
    })?;
    let mut bytes = 0u64;
    for p in paths {
        if let Ok(meta) = tokio::fs::metadata(&p).await {
            bytes += meta.len();
        }
    }
    let storage_dir = state.config.podcasts_dir.join(&podcast_id);
    Ok(Json(json!({
        "podcast_id": podcast_id,
        "podcast_title": podcast_title,
        "storage_path": storage_dir.to_string_lossy(),
        "relative_path": podcast_id,
        "total_episodes": total_episodes,
        "downloaded_episodes": downloaded_episodes,
        "disk_usage_bytes": bytes,
        "disk_usage_human": format_bytes_human(bytes),
    })))
}

#[derive(Deserialize)]
struct ResourcesQuery {
    offset: Option<usize>,
    limit: Option<usize>,
}

async fn list_resources(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ResourcesQuery>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let offset = query.offset.unwrap_or(0);
    let limit = query.limit.unwrap_or(100).clamp(1, 200);
    let rows = state.db.write(|conn| {
        synchronize_resources(conn)?;
        crate::background::query_resource_rows(conn)
    })?;
    let active_ids: std::collections::HashSet<String> =
        download_tracker().lock().active.keys().cloned().collect();
    let mut total_bytes = 0u64;
    let mut seen = std::collections::HashSet::new();
    let mut items = Vec::with_capacity(rows.len());
    for row in rows {
        let path =
            crate::background::cached_audio_path(&state.config.podcasts_dir, Some(&row.local_path));
        let size = path
            .as_ref()
            .and_then(|p| std::fs::metadata(p).ok())
            .map(|m| m.len())
            .unwrap_or(0);
        if let Some(p) = path {
            if seen.insert(p) {
                total_bytes += size;
            }
        }
        let active = row.leased || active_ids.contains(&row.id);
        items.push(json!({
            "id": row.id,
            "podcast_id": row.podcast_id,
            "title": row.title,
            "download_status": row.download_status,
            "podcast_title": row.podcast_title,
            "protected": row.protected,
            "zero_since": row.zero_since,
            "version": row.version,
            "reference_count": row.reference_count,
            "favorite_count": row.favorite_count,
            "size_bytes": size,
            "active": active,
        }));
    }
    let total = items.len();
    let page: Vec<Value> = items.into_iter().skip(offset).take(limit).collect();
    Ok(Json(json!({
        "items": page,
        "total": total,
        "total_bytes": total_bytes,
        "offset": offset,
        "limit": limit,
    })))
}

#[derive(Deserialize, Default)]
struct CleanupBody {
    #[serde(default = "default_true")]
    dry_run: bool,
    podcast_id: Option<String>,
}

fn default_true() -> bool {
    true
}

async fn cleanup_resources(
    State(state): State<AppState>,
    user: AuthUser,
    body: Option<Json<CleanupBody>>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let Json(input) = body.unwrap_or_default();
    let report =
        run_resource_cleanup(&state, input.dry_run, false, input.podcast_id.as_deref()).await?;
    Ok(Json(report))
}

async fn get_resource_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let out = state.db.read(|conn| {
        let row: Option<(i64, i64, i64)> = conn
            .query_row(
                "SELECT enabled, retention_days, version FROM podcast_resource_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (enabled, retention_days, version) = row.unwrap_or((0, 7, 1));
        Ok(json!({
            "enabled": enabled != 0,
            "retention_days": retention_days,
            "version": version,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct ResourceSettingsUpdate {
    enabled: Option<bool>,
    retention_days: Option<i64>,
    version: Option<i64>,
}

async fn update_resource_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ResourceSettingsUpdate>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let out = state.db.write(|conn| {
        conn.execute(
            "INSERT OR IGNORE INTO podcast_resource_settings (id, enabled, retention_days, version) VALUES (1, 0, 7, 1)",
            [],
        )?;
        let (cur_en, cur_days, cur_ver): (i64, i64, i64) = conn.query_row(
            "SELECT enabled, retention_days, version FROM podcast_resource_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        if let Some(exp) = body.version {
            if exp != cur_ver {
                return Err(ApiError::conflict("podcast_resource_settings_conflict"));
            }
        }
        let enabled = body.enabled.unwrap_or(cur_en != 0);
        let retention_days = body.retention_days.unwrap_or(cur_days).clamp(0, 3650);
        conn.execute(
            "UPDATE podcast_resource_settings SET enabled = ?1, retention_days = ?2, version = version + 1 WHERE id = 1",
            params![enabled as i64, retention_days],
        )?;
        let new_ver: i64 = conn.query_row(
            "SELECT version FROM podcast_resource_settings WHERE id = 1",
            [],
            |r| r.get(0),
        )?;
        Ok(json!({
            "enabled": enabled,
            "retention_days": retention_days,
            "version": new_ver,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct ProtectionBody {
    protected: bool,
    version: Option<i64>,
}

async fn set_resource_protection(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<ProtectionBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let out = state.db.write(|conn| {
        let cur_ver: Option<i64> = conn
            .query_row(
                "SELECT version FROM podcast_resource_state WHERE episode_id = ?1",
                params![identity],
                |r| r.get(0),
            )
            .optional()?;
        if let (Some(exp), Some(actual)) = (body.version, cur_ver) {
            if exp != actual {
                return Err(ApiError::conflict("podcast_resource_state_conflict"));
            }
        }
        conn.execute(
            "INSERT INTO podcast_resource_state (episode_id, protected, zero_since, version)
             VALUES (?1, ?2, NULL, 1)
             ON CONFLICT(episode_id) DO UPDATE SET
               protected = excluded.protected,
               version = podcast_resource_state.version + 1",
            params![identity, body.protected as i64],
        )?;
        let new_ver: i64 = conn.query_row(
            "SELECT version FROM podcast_resource_state WHERE episode_id = ?1",
            params![identity],
            |r| r.get(0),
        )?;
        Ok(json!({
            "identity": identity,
            "protected": body.protected,
            "version": new_ver,
        }))
    })?;
    Ok(Json(out))
}

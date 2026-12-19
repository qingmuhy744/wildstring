use axum::{
    extract::{Path, Query, State},
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{
    is_catalog_manager, now_epoch, now_iso, require_episode, require_podcast,
    resolve_and_validate_url,
};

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

fn podcast_episode_file_path(state: &AppState, podcast_id: &str, episode_id: &str, audio_url: &str) -> std::path::PathBuf {
    let ext = url::Url::parse(audio_url)
        .ok()
        .and_then(|u| {
            let p = u.path();
            p.rsplit('.').next().map(|e| e.to_lowercase())
        })
        .filter(|e| matches!(e.as_str(), "mp3" | "m4a" | "aac" | "ogg" | "opus" | "flac" | "wav"))
        .unwrap_or_else(|| "mp3".to_string());
    state
        .config
        .podcasts_dir
        .join(podcast_id)
        .join(format!("{episode_id}.{ext}"))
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
        let (download_policy, retention_policy, version) =
            row.unwrap_or_else(|| ("none".to_string(), "keep".to_string(), 1));
        Ok(json!({
            "podcast_id": podcast_id,
            "download_policy": download_policy,
            "retention_policy": retention_policy,
            "version": version,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct DownloadSettingsUpdate {
    download_policy: Option<String>,
    retention_policy: Option<String>,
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
        let ver: i64 = conn.query_row(
            "SELECT version FROM podcast_user_settings WHERE user_id = ?1 AND podcast_id = ?2",
            params![user.id, podcast_id],
            |r| r.get(0),
        )?;
        Ok(json!({
            "podcast_id": podcast_id,
            "download_policy": dl,
            "retention_policy": ret,
            "version": ver,
        }))
    })?;
    Ok(Json(out))
}

async fn download_episode(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let (podcast_id, audio_url) = state.db.write(|conn| {
        let podcast_id = require_episode(conn, &user, &episode_id)?;
        let audio_url: String = conn.query_row(
            "SELECT audio_url FROM podcast_episodes WHERE id = ?1",
            params![episode_id],
            |r| r.get(0),
        )?;
        conn.execute(
            "UPDATE podcast_episodes SET download_status = 'queued' WHERE id = ?1 AND download_status != 'completed'",
            params![episode_id],
        )?;
        conn.execute(
            "INSERT INTO podcast_resource_refs (user_id, episode_id, created_at, manual, automatic)
             VALUES (?1, ?2, ?3, 1, 0)
             ON CONFLICT(user_id, episode_id) DO UPDATE SET manual = 1",
            params![user.id, episode_id, now_epoch()],
        )?;
        Ok((podcast_id, audio_url))
    })?;

    // Kick off download in background task if URL is valid
    let st = state.clone();
    let eid = episode_id.clone();
    let pid = podcast_id.clone();
    tokio::spawn(async move {
        let Ok(url) = resolve_and_validate_url(&audio_url, &st.config).await else {
            let _ = st.db.write(|conn| {
                conn.execute(
                    "UPDATE podcast_episodes SET download_status = 'failed' WHERE id = ?1",
                    params![eid],
                )?;
                Ok(())
            });
            return;
        };
        let _ = st.db.write(|conn| {
            conn.execute(
                "UPDATE podcast_episodes SET download_status = 'downloading' WHERE id = ?1",
                params![eid],
            )?;
            Ok(())
        });
        let dest = podcast_episode_file_path(&st, &pid, &eid, &audio_url);
        if let Some(parent) = dest.parent() {
            let _ = tokio::fs::create_dir_all(parent).await;
        }
        match st.http.get(url).send().await {
            Ok(resp) if resp.status().is_success() => {
                if let Ok(bytes) = resp.bytes().await {
                    let tmp = dest.with_extension("part");
                    if tokio::fs::write(&tmp, &bytes).await.is_ok()
                        && tokio::fs::rename(&tmp, &dest).await.is_ok()
                    {
                        let path_str = dest.to_string_lossy().to_string();
                        let _ = st.db.write(|conn| {
                            conn.execute(
                                "UPDATE podcast_episodes SET local_path = ?1, download_status = 'completed' WHERE id = ?2",
                                params![path_str, eid],
                            )?;
                            Ok(())
                        });
                        return;
                    }
                }
            }
            _ => {}
        }
        let _ = st.db.write(|conn| {
            conn.execute(
                "UPDATE podcast_episodes SET download_status = 'failed' WHERE id = ?1",
                params![eid],
            )?;
            Ok(())
        });
    });

    Ok(Json(json!({
        "episode_id": episode_id,
        "podcast_id": podcast_id,
        "status": "queued",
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

async fn download_all(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let count = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let updated = conn.execute(
            "UPDATE podcast_episodes SET download_status = 'queued'
             WHERE podcast_id = ?1 AND download_status IN ('none', 'failed')",
            params![podcast_id],
        )?;
        Ok(updated)
    })?;
    Ok(Json(json!({ "podcast_id": podcast_id, "queued": count })))
}

async fn clean_downloads(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let paths: Vec<String> = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT local_path FROM podcast_episodes
             WHERE podcast_id = ?1 AND local_path IS NOT NULL AND local_path != ''",
        )?;
        let paths: Vec<String> = stmt
            .query_map(params![podcast_id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        conn.execute(
            "UPDATE podcast_episodes SET local_path = NULL, download_status = 'none'
             WHERE podcast_id = ?1",
            params![podcast_id],
        )?;
        Ok(paths)
    })?;
    let mut removed = 0usize;
    for p in paths {
        if tokio::fs::remove_file(&p).await.is_ok() {
            removed += 1;
        }
    }
    Ok(Json(json!({ "podcast_id": podcast_id, "removed": removed })))
}

async fn download_queue(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT e.id, e.podcast_id, p.title, e.title, e.download_status, e.local_path
             FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE e.download_status != 'none'
             ORDER BY e.created_at DESC
             LIMIT 200",
        )?;
        let rows = stmt
            .query_map([], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "podcast_id": r.get::<_, String>(1)?,
                    "podcast_title": r.get::<_, String>(2)?,
                    "title": r.get::<_, String>(3)?,
                    "status": r.get::<_, String>(4)?,
                    "local_path": r.get::<_, Option<String>>(5)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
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
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let count = state.db.read(|conn| {
        let c: i64 = conn.query_row(
            "SELECT COUNT(*) FROM podcast_episodes WHERE download_status = 'completed'",
            [],
            |r| r.get(0),
        )?;
        Ok(c)
    })?;
    Ok(Json(json!({ "cleared": 0, "completed_count": count })))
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
    Ok(Json(json!({ "retried": count })))
}

async fn get_podcast_storage(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let paths: Vec<String> = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT local_path FROM podcast_episodes
             WHERE podcast_id = ?1 AND local_path IS NOT NULL AND local_path != ''",
        )?;
        let rows = stmt
            .query_map(params![podcast_id], |r| r.get(0))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let mut bytes = 0u64;
    let mut files = 0usize;
    for p in paths {
        if let Ok(meta) = tokio::fs::metadata(&p).await {
            bytes += meta.len();
            files += 1;
        }
    }
    Ok(Json(json!({
        "podcast_id": podcast_id,
        "bytes": bytes,
        "file_count": files,
    })))
}

#[derive(Deserialize)]
struct ResourcesQuery {
    limit: Option<usize>,
}

async fn list_resources(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ResourcesQuery>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let limit = query.limit.unwrap_or(200).clamp(1, 1000) as i64;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT e.id, e.podcast_id, p.title, e.title, e.local_path, e.download_status,
                    COALESCE(rs.protected, 0), rs.zero_since, COALESCE(rs.version, 1),
                    (SELECT COUNT(*) FROM podcast_resource_refs r WHERE r.episode_id = e.id) AS ref_count
             FROM podcast_episodes e
             JOIN podcasts p ON p.id = e.podcast_id
             LEFT JOIN podcast_resource_state rs ON rs.episode_id = e.id
             WHERE e.local_path IS NOT NULL AND e.local_path != ''
             ORDER BY e.created_at DESC
             LIMIT ?1",
        )?;
        let rows = stmt
            .query_map(params![limit], |r| {
                let id: String = r.get(0)?;
                let lp: Option<String> = r.get(4)?;
                let size = lp
                    .as_deref()
                    .and_then(|p| std::fs::metadata(p).ok())
                    .map(|m| m.len())
                    .unwrap_or(0);
                Ok(json!({
                    "identity": id,
                    "episode_id": id,
                    "podcast_id": r.get::<_, String>(1)?,
                    "podcast_title": r.get::<_, String>(2)?,
                    "title": r.get::<_, String>(3)?,
                    "local_path": lp,
                    "size_bytes": size,
                    "download_status": r.get::<_, String>(5)?,
                    "protected": r.get::<_, i64>(6)? != 0,
                    "zero_since": r.get::<_, Option<f64>>(7)?,
                    "version": r.get::<_, i64>(8)?,
                    "ref_count": r.get::<_, i64>(9)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn cleanup_resources(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let now = now_epoch();
    let targets: Vec<(String, String)> = state.db.write(|conn| {
        let retention_days: i64 = conn
            .query_row(
                "SELECT retention_days FROM podcast_resource_settings WHERE id = 1",
                [],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or(7);
        let cutoff = now - (retention_days as f64 * 86400.0);
        let mut stmt = conn.prepare(
            "SELECT e.id, e.local_path FROM podcast_episodes e
             LEFT JOIN podcast_resource_state rs ON rs.episode_id = e.id
             WHERE e.local_path IS NOT NULL AND e.local_path != ''
               AND COALESCE(rs.protected, 0) = 0
               AND rs.zero_since IS NOT NULL AND rs.zero_since <= ?1
               AND NOT EXISTS (SELECT 1 FROM podcast_resource_refs r WHERE r.episode_id = e.id)",
        )?;
        let rows = stmt
            .query_map(params![cutoff], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        for (eid, _) in &rows {
            conn.execute(
                "UPDATE podcast_episodes SET local_path = NULL, download_status = 'none' WHERE id = ?1",
                params![eid],
            )?;
            conn.execute(
                "DELETE FROM podcast_resource_state WHERE episode_id = ?1",
                params![eid],
            )?;
        }
        Ok(rows)
    })?;
    let mut removed = 0usize;
    for (_, path) in targets {
        if tokio::fs::remove_file(path).await.is_ok() {
            removed += 1;
        }
    }
    Ok(Json(json!({ "removed": removed, "at": now_iso() })))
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

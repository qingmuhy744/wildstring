use axum::{
    extract::{Path, Query, State},
    routing::{get, patch, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::now_iso;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/compute/workers", get(list_compute_workers))
        .route("/api/v1/compute/batches", get(list_compute_batches))
        .route(
            "/api/v1/compute/batches/{batch_id}",
            get(get_compute_batch),
        )
        .route(
            "/api/v1/compute/batches/{batch_id}/actions",
            post(run_batch_action),
        )
        .route("/api/v1/compute/jobs/{job_id}", get(get_compute_job))
        .route(
            "/api/v1/compute/jobs/{job_id}/cancel",
            post(cancel_compute_job),
        )
        .route(
            "/api/v1/compute/jobs/{job_id}/schedule",
            patch(schedule_compute_job),
        )
}

async fn list_compute_workers(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT w.id, w.name, w.token_prefix, w.capabilities_json, w.protocol_version,
                    w.created_at, w.last_seen_at, w.revoked_at,
                    s.received_at, s.sample
             FROM transcription_workers w
             LEFT JOIN worker_samples s ON s.worker_id = w.id
             ORDER BY w.created_at DESC",
        )?;
        let rows = stmt
            .query_map([], |r| {
                let caps: Value = serde_json::from_str(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!({}));
                let sample: Option<Value> = r
                    .get::<_, Option<String>>(9)?
                    .and_then(|s| serde_json::from_str(&s).ok());
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "token_prefix": r.get::<_, String>(2)?,
                    "capabilities": caps,
                    "protocol_version": r.get::<_, i64>(4)?,
                    "created_at": r.get::<_, String>(5)?,
                    "last_seen_at": r.get::<_, Option<String>>(6)?,
                    "revoked_at": r.get::<_, Option<String>>(7)?,
                    "sample_received_at": r.get::<_, Option<String>>(8)?,
                    "sample": sample,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "workers": items, "items": items })))
}

#[derive(Deserialize)]
struct ListBatchesQuery {
    podcast_id: Option<String>,
    limit: Option<usize>,
}

async fn list_compute_batches(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListBatchesQuery>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let limit = query.limit.unwrap_or(50).clamp(1, 200) as i64;
    let items = state.db.read(|conn| {
        let sql = if query.podcast_id.is_some() {
            "SELECT b.id, b.podcast_id, p.title, b.created_by, b.paused, b.skipped, b.created_at,
                    COUNT(j.id) AS total_jobs,
                    SUM(CASE WHEN j.status = 'completed' THEN 1 ELSE 0 END) AS completed_jobs,
                    SUM(CASE WHEN j.status = 'failed' THEN 1 ELSE 0 END) AS failed_jobs,
                    SUM(CASE WHEN j.status = 'running' THEN 1 ELSE 0 END) AS running_jobs,
                    SUM(CASE WHEN j.status = 'queued' THEN 1 ELSE 0 END) AS queued_jobs
             FROM compute_batches b
             JOIN podcasts p ON p.id = b.podcast_id
             LEFT JOIN compute_jobs j ON j.batch_id = b.id
             WHERE b.podcast_id = ?1
             GROUP BY b.id
             ORDER BY b.created_at DESC
             LIMIT ?2"
        } else {
            "SELECT b.id, b.podcast_id, p.title, b.created_by, b.paused, b.skipped, b.created_at,
                    COUNT(j.id) AS total_jobs,
                    SUM(CASE WHEN j.status = 'completed' THEN 1 ELSE 0 END) AS completed_jobs,
                    SUM(CASE WHEN j.status = 'failed' THEN 1 ELSE 0 END) AS failed_jobs,
                    SUM(CASE WHEN j.status = 'running' THEN 1 ELSE 0 END) AS running_jobs,
                    SUM(CASE WHEN j.status = 'queued' THEN 1 ELSE 0 END) AS queued_jobs
             FROM compute_batches b
             JOIN podcasts p ON p.id = b.podcast_id
             LEFT JOIN compute_jobs j ON j.batch_id = b.id
             GROUP BY b.id
             ORDER BY b.created_at DESC
             LIMIT ?1"
        };
        let mut stmt = conn.prepare(sql)?;
        let map_row = |r: &rusqlite::Row| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "podcast_id": r.get::<_, String>(1)?,
                "podcast_title": r.get::<_, String>(2)?,
                "created_by": r.get::<_, Option<String>>(3)?,
                "paused": r.get::<_, i64>(4)? != 0,
                "skipped": r.get::<_, i64>(5)? != 0,
                "created_at": r.get::<_, String>(6)?,
                "total_jobs": r.get::<_, i64>(7)?,
                "completed_jobs": r.get::<_, i64>(8)?,
                "failed_jobs": r.get::<_, i64>(9)?,
                "running_jobs": r.get::<_, i64>(10)?,
                "queued_jobs": r.get::<_, i64>(11)?,
            }))
        };
        let rows = if let Some(ref pid) = query.podcast_id {
            stmt.query_map(params![pid, limit], map_row)?
                .collect::<Result<Vec<_>, _>>()?
        } else {
            stmt.query_map(params![limit], map_row)?
                .collect::<Result<Vec<_>, _>>()?
        };
        Ok(rows)
    })?;
    Ok(Json(json!({ "batches": items, "items": items })))
}

fn job_row_to_json(r: &rusqlite::Row) -> rusqlite::Result<Value> {
    let metrics: Option<Value> = r
        .get::<_, Option<String>>(16)?
        .and_then(|s| serde_json::from_str(&s).ok());
    Ok(json!({
        "id": r.get::<_, String>(0)?,
        "episode_id": r.get::<_, Option<String>>(1)?,
        "track_id": r.get::<_, Option<String>>(2)?,
        "book_id": r.get::<_, Option<String>>(3)?,
        "chapter_index": r.get::<_, Option<i64>>(4)?,
        "job_type": r.get::<_, String>(5)?,
        "status": r.get::<_, String>(6)?,
        "worker_id": r.get::<_, Option<String>>(7)?,
        "worker_name": r.get::<_, Option<String>>(8)?,
        "stage": r.get::<_, String>(9)?,
        "progress_chunk": r.get::<_, i64>(10)?,
        "total_chunks": r.get::<_, i64>(11)?,
        "elapsed_sec": r.get::<_, f64>(12)?,
        "error_code": r.get::<_, Option<String>>(13)?,
        "error_detail": r.get::<_, Option<String>>(14)?,
        "batch_id": r.get::<_, Option<String>>(15)?,
        "metrics": metrics,
        "target_worker": r.get::<_, Option<String>>(17)?,
        "mode": r.get::<_, String>(18)?,
        "version": r.get::<_, i64>(19)?,
        "created_at": r.get::<_, String>(20)?,
        "updated_at": r.get::<_, String>(21)?,
        "started_at": r.get::<_, Option<String>>(22)?,
        "completed_at": r.get::<_, Option<String>>(23)?,
    }))
}

const JOB_SELECT: &str =
    "SELECT id, episode_id, track_id, book_id, chapter_index, job_type, status,
            worker_id, worker_name, stage, progress_chunk, total_chunks, elapsed_sec,
            error_code, error_detail, batch_id, metrics_json, target_worker, mode,
            version, created_at, updated_at, started_at, completed_at
     FROM compute_jobs";

async fn get_compute_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(batch_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        let batch = conn
            .query_row(
                "SELECT b.id, b.podcast_id, p.title, b.created_by, b.paused, b.skipped, b.created_at
                 FROM compute_batches b
                 JOIN podcasts p ON p.id = b.podcast_id
                 WHERE b.id = ?1",
                params![batch_id],
                |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "podcast_id": r.get::<_, String>(1)?,
                        "podcast_title": r.get::<_, String>(2)?,
                        "created_by": r.get::<_, Option<String>>(3)?,
                        "paused": r.get::<_, i64>(4)? != 0,
                        "skipped": r.get::<_, i64>(5)? != 0,
                        "created_at": r.get::<_, String>(6)?,
                    }))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("batch_not_found"))?;
        let mut stmt = conn.prepare(&format!("{JOB_SELECT} WHERE batch_id = ?1 ORDER BY created_at ASC"))?;
        let jobs = stmt
            .query_map(params![batch_id], job_row_to_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(json!({ "batch": batch, "jobs": jobs }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct BatchActionBody {
    action: String,
}

async fn run_batch_action(
    State(state): State<AppState>,
    user: AuthUser,
    Path(batch_id): Path<String>,
    Json(body): Json<BatchActionBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let now = now_iso();
    let affected = state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM compute_batches WHERE id = ?1",
                params![batch_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("batch_not_found"));
        }
        let n = match body.action.as_str() {
            "pause" => conn.execute(
                "UPDATE compute_batches SET paused = 1 WHERE id = ?1",
                params![batch_id],
            )?,
            "resume" => conn.execute(
                "UPDATE compute_batches SET paused = 0 WHERE id = ?1",
                params![batch_id],
            )?,
            "skip" => conn.execute(
                "UPDATE compute_batches SET skipped = 1, paused = 1 WHERE id = ?1",
                params![batch_id],
            )?,
            "cancel" => conn.execute(
                "UPDATE compute_jobs SET status = 'cancelled', stage = 'cancelled', updated_at = ?1, version = version + 1
                 WHERE batch_id = ?2 AND status IN ('queued', 'running')",
                params![now, batch_id],
            )?,
            "retry_failed" => conn.execute(
                "UPDATE compute_jobs SET status = 'queued', stage = 'queued', error_code = NULL,
                 error_detail = NULL, updated_at = ?1, version = version + 1
                 WHERE batch_id = ?2 AND status = 'failed'",
                params![now, batch_id],
            )?,
            _ => return Err(ApiError::unprocessable("unsupported_batch_action")),
        };
        Ok(n)
    })?;
    Ok(Json(json!({
        "batch_id": batch_id,
        "action": body.action,
        "affected": affected,
    })))
}

async fn get_compute_job(
    State(state): State<AppState>,
    user: AuthUser,
    Path(job_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        conn.query_row(
            &format!("{JOB_SELECT} WHERE id = ?1"),
            params![job_id],
            job_row_to_json,
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("job_not_found"))
    })?;
    Ok(Json(out))
}

async fn cancel_compute_job(
    State(state): State<AppState>,
    user: AuthUser,
    Path(job_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let now = now_iso();
    state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE compute_jobs SET status = 'cancelled', stage = 'cancelled', updated_at = ?1, version = version + 1
             WHERE id = ?2 AND status IN ('queued', 'running')",
            params![now, job_id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("job_not_found_or_finished"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "id": job_id, "status": "cancelled" })))
}

#[derive(Deserialize)]
struct ScheduleJobBody {
    mode: Option<String>,
    target_worker: Option<String>,
    version: Option<i64>,
}

async fn schedule_compute_job(
    State(state): State<AppState>,
    user: AuthUser,
    Path(job_id): Path<String>,
    Json(body): Json<ScheduleJobBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let now = now_iso();
    let out = state.db.write(|conn| {
        let cur_ver: i64 = conn
            .query_row(
                "SELECT version FROM compute_jobs WHERE id = ?1",
                params![job_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("job_not_found"))?;
        if let Some(exp) = body.version {
            if exp != cur_ver {
                return Err(ApiError::conflict("compute_job_version_conflict"));
            }
        }
        conn.execute(
            "UPDATE compute_jobs
             SET mode = COALESCE(?1, mode),
                 target_worker = ?2,
                 updated_at = ?3,
                 version = version + 1
             WHERE id = ?4",
            params![body.mode, body.target_worker, now, job_id],
        )?;
        conn.query_row(
            &format!("{JOB_SELECT} WHERE id = ?1"),
            params![job_id],
            job_row_to_json,
        )
        .map_err(ApiError::from)
    })?;
    Ok(Json(out))
}

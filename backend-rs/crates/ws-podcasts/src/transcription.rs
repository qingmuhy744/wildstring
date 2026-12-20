use std::path::Path;

use axum::{
    extract::{Path as AxumPath, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Redirect, Response},
    routing::{delete, get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{http_cache::stream_file_range, ApiError, ApiResult, AppState, AuthUser};

use crate::common::{
    new_id, now_iso, require_episode, require_podcast, resolve_and_validate_url, sha256_hex,
};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/podcasts/transcription-workers",
            get(list_workers).post(create_worker),
        )
        .route(
            "/api/v1/podcasts/transcription-workers/{worker_id}",
            delete(revoke_worker),
        )
        .route(
            "/api/v1/podcasts/transcription-workers/{worker_id}/libraries",
            put(set_worker_libraries),
        )
        .route(
            "/api/v1/podcasts/transcription-workers/{worker_id}/book-libraries",
            put(set_worker_book_libraries),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/transcribe",
            post(request_transcription).delete(cancel_transcription),
        )
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/transcript",
            get(get_transcript),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/transcription-batch/preview",
            post(preview_transcription_batch),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/transcription-batch",
            post(create_transcription_batch),
        )
        .route("/api/v1/podcasts/transcription-jobs/claim", post(claim_job))
        .route(
            "/api/v1/podcasts/transcription-jobs/{job_id}/audio",
            get(get_job_audio),
        )
        .route(
            "/api/v1/podcasts/transcription-jobs/{job_id}/progress",
            post(report_job_progress),
        )
        .route(
            "/api/v1/podcasts/transcription-jobs/{job_id}/complete",
            post(complete_job),
        )
        .route(
            "/api/v1/podcasts/transcription-jobs/{job_id}/fail",
            post(fail_job),
        )
}

pub struct AuthenticatedWorker {
    pub id: String,
    pub name: String,
    pub owner_user_id: String,
}

fn authenticate_worker(state: &AppState, headers: &HeaderMap) -> ApiResult<AuthenticatedWorker> {
    let auth = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let token = auth
        .strip_prefix("Bearer ")
        .or_else(|| auth.strip_prefix("bearer "))
        .map(str::trim)
        .unwrap_or("");
    if token.is_empty() {
        return Err(ApiError::unauthorized("worker_token_required"));
    }
    let token_hash = sha256_hex(token.as_bytes());
    let now = now_iso();
    state.db.write(|conn| {
        let row: Option<(String, String, String, Option<String>)> = conn
            .query_row(
                "SELECT id, name, owner_user_id, revoked_at
                 FROM transcription_workers WHERE token_hash = ?1",
                params![token_hash],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let Some((id, name, owner_user_id, revoked_at)) = row else {
            return Err(ApiError::unauthorized("invalid_worker_token"));
        };
        if revoked_at.is_some() {
            return Err(ApiError::unauthorized("worker_token_revoked"));
        }
        conn.execute(
            "UPDATE transcription_workers SET last_seen_at = ?1 WHERE id = ?2",
            params![now, id],
        )?;
        Ok(AuthenticatedWorker {
            id,
            name,
            owner_user_id,
        })
    })
}

const WORKER_PROTOCOL_VERSION: i64 = 1;
const WORKER_ONLINE_WINDOW_SECS: i64 = 120;

fn is_worker_online(protocol_version: i64, last_seen_at: Option<&str>) -> bool {
    if protocol_version != WORKER_PROTOCOL_VERSION {
        return false;
    }
    let Some(raw) = last_seen_at else {
        return false;
    };
    let Ok(dt) = chrono::DateTime::parse_from_rfc3339(raw) else {
        return false;
    };
    (chrono::Utc::now() - dt.with_timezone(&chrono::Utc)).num_seconds() <= WORKER_ONLINE_WINDOW_SECS
}

async fn list_workers(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<(axum::http::HeaderMap, Json<Value>)> {
    user.require_owner()?;
    let now_iso_str = now_iso();
    let cutoff =
        (chrono::Utc::now() - chrono::Duration::seconds(WORKER_ONLINE_WINDOW_SECS)).to_rfc3339();
    let payload = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, token_prefix, protocol_version, capabilities_json,
                    created_at, last_seen_at
             FROM transcription_workers
             WHERE revoked_at IS NULL
             ORDER BY created_at DESC",
        )?;
        type RawWorkerRow = (
            String,
            String,
            String,
            i64,
            Value,
            String,
            Option<String>,
        );
        let raw_workers: Vec<RawWorkerRow> = stmt
            .query_map([], |r| {
                let caps_raw: String = r.get(4)?;
                let caps: Value =
                    serde_json::from_str(&caps_raw).unwrap_or_else(|_| json!({}));
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    caps,
                    r.get(5)?,
                    r.get(6)?,
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;

        let libraries: Vec<Value> = conn
            .prepare("SELECT id, name FROM libraries WHERE enabled = 1 ORDER BY name")?
            .query_map([], |r| {
                Ok(json!({ "id": r.get::<_, String>(0)?, "name": r.get::<_, String>(1)? }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let grants: Vec<(String, String)> = conn
            .prepare("SELECT worker_id, library_id FROM worker_libraries")?
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;
        let book_libraries: Vec<Value> = conn
            .prepare("SELECT id, name FROM book_libraries WHERE storage_backend != 'gdrive' ORDER BY name")?
            .query_map([], |r| {
                Ok(json!({ "id": r.get::<_, String>(0)?, "name": r.get::<_, String>(1)? }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let book_grants: Vec<(String, String)> = conn
            .prepare("SELECT worker_id, library_id FROM worker_book_libraries")?
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<Vec<_>, _>>()?;

        let mut samples: std::collections::HashMap<String, (String, String)> =
            std::collections::HashMap::new();
        if let Ok(mut s_stmt) = conn.prepare("SELECT worker_id, received_at, sample FROM worker_samples") {
            let s_rows = s_stmt.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                ))
            })?;
            for row in s_rows.flatten() {
                samples.insert(row.0, (row.1, row.2));
            }
        }

        let mut queue = serde_json::json!({
            "transcribe": 0,
            "audiobook": 0,
            "voiceprint_only": 0,
            "lyrics_align": 0,
            "paused": 0,
            "retry": 0,
            "expired": 0,
            "prefetched": 0,
        });
        if let Ok(mut q_stmt) = conn.prepare(
            "SELECT CASE WHEN COALESCE(b.paused, 0) != 0 THEN 'paused'
                         WHEN j.retry_at IS NOT NULL AND j.retry_at > ?1 THEN 'retry'
                         WHEN j.book_id IS NOT NULL THEN 'audiobook'
                         ELSE j.job_type END AS bucket,
                    COUNT(*)
             FROM compute_jobs j
             LEFT JOIN compute_batches b ON b.id = j.batch_id
             WHERE j.status = 'queued'
             GROUP BY bucket",
        ) {
            if let Ok(q_rows) = q_stmt.query_map(params![now_iso_str], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
            }) {
                for (bucket, n) in q_rows.flatten() {
                    queue[&bucket] = json!(n);
                }
            }
        }

        let workers: Vec<Value> = raw_workers
            .into_iter()
            .map(|(id, name, token_prefix, protocol_version, caps, created_at, last_seen_at)| {
                let online = is_worker_online(protocol_version, last_seen_at.as_deref());
                let lib_ids: Vec<String> = grants
                    .iter()
                    .filter(|(w, _)| w == &id)
                    .map(|(_, l)| l.clone())
                    .collect();
                let book_lib_ids: Vec<String> = book_grants
                    .iter()
                    .filter(|(w, _)| w == &id)
                    .map(|(_, l)| l.clone())
                    .collect();
                let (sampled_at, telemetry) = match samples.get(&id) {
                    Some((ts, raw)) => {
                        let parsed = if online && ts.as_str() >= cutoff.as_str() {
                            serde_json::from_str::<Value>(raw).ok()
                        } else {
                            None
                        };
                        (Some(ts.clone()), parsed)
                    }
                    None => (None, None),
                };
                json!({
                    "id": id,
                    "name": name,
                    "token_prefix": token_prefix,
                    "protocol_version": protocol_version,
                    "capabilities": caps,
                    "online": online,
                    "created_at": created_at,
                    "last_seen_at": last_seen_at,
                    "library_ids": lib_ids,
                    "book_library_ids": book_lib_ids,
                    "sampled_at": sampled_at,
                    "telemetry": telemetry,
                    "jobs": [],
                    "recent": { "count": 0, "speed": Value::Null },
                })
            })
            .collect();

        Ok(json!({
            "workers": workers,
            "libraries": libraries,
            "book_libraries": book_libraries,
            "queue": queue,
        }))
    })?;
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(
        axum::http::header::CACHE_CONTROL,
        axum::http::HeaderValue::from_static("no-store"),
    );
    Ok((headers, Json(payload)))
}

#[derive(Deserialize)]
struct CreateWorkerBody {
    name: String,
    capabilities: Option<Value>,
}

async fn create_worker(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateWorkerBody>,
) -> ApiResult<(axum::http::HeaderMap, Json<Value>)> {
    user.require_owner()?;
    let name = body.name.trim().to_string();
    if name.is_empty() {
        return Err(ApiError::unprocessable("worker_name_required"));
    }
    let id = new_id();
    let raw_token = format!("wsw_{}", new_id().replace('-', ""));
    let token_prefix = raw_token[..12].to_string();
    let token_hash = sha256_hex(raw_token.as_bytes());
    let caps = body.capabilities.unwrap_or_else(|| json!({}));
    let caps_json = serde_json::to_string(&caps)?;
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO transcription_workers
             (id, owner_user_id, name, token_prefix, token_hash, capabilities_json, protocol_version, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 1, ?7)",
            params![id, user.id, name, token_prefix, token_hash, caps_json, now],
        )?;
        Ok(())
    })?;
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(
        axum::http::header::CACHE_CONTROL,
        axum::http::HeaderValue::from_static("no-store"),
    );
    Ok((
        headers,
        Json(json!({
            "worker": {
                "id": id,
                "name": name,
                "token_prefix": token_prefix,
                "protocol_version": WORKER_PROTOCOL_VERSION,
                "capabilities": caps,
                "online": false,
                "created_at": now,
                "last_seen_at": Value::Null,
            },
            "token": raw_token,
        })),
    ))
}

async fn revoke_worker(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(worker_id): AxumPath<String>,
) -> ApiResult<(axum::http::HeaderMap, Json<Value>)> {
    user.require_owner()?;
    let now = now_iso();
    state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE transcription_workers SET revoked_at = ?1 WHERE id = ?2 AND revoked_at IS NULL",
            params![now, worker_id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("worker_not_found"));
        }
        let _ = conn.execute(
            "DELETE FROM worker_samples WHERE worker_id = ?1",
            params![worker_id],
        );
        Ok(())
    })?;
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(
        axum::http::header::CACHE_CONTROL,
        axum::http::HeaderValue::from_static("no-store"),
    );
    Ok((
        headers,
        Json(json!({ "status": "revoked", "id": worker_id })),
    ))
}

#[derive(Deserialize)]
struct WorkerLibrariesBody {
    library_ids: Vec<String>,
}

async fn set_worker_libraries(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(worker_id): AxumPath<String>,
    Json(body): Json<WorkerLibrariesBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM transcription_workers WHERE id = ?1",
                params![worker_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("worker_not_found"));
        }
        conn.execute(
            "DELETE FROM worker_libraries WHERE worker_id = ?1",
            params![worker_id],
        )?;
        for lid in &body.library_ids {
            conn.execute(
                "INSERT OR IGNORE INTO worker_libraries (worker_id, library_id) VALUES (?1, ?2)",
                params![worker_id, lid],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "worker_id": worker_id, "library_ids": body.library_ids }),
    ))
}

async fn set_worker_book_libraries(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(worker_id): AxumPath<String>,
    Json(body): Json<WorkerLibrariesBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM transcription_workers WHERE id = ?1",
                params![worker_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("worker_not_found"));
        }
        conn.execute("DELETE FROM worker_book_libraries WHERE worker_id = ?1", params![worker_id])?;
        for lid in &body.library_ids {
            conn.execute(
                "INSERT OR IGNORE INTO worker_book_libraries (worker_id, library_id) VALUES (?1, ?2)",
                params![worker_id, lid],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "worker_id": worker_id, "library_ids": body.library_ids }),
    ))
}

#[derive(Deserialize)]
struct TranscribeRequest {
    job_type: Option<String>,
    language: Option<String>,
    prompt: Option<String>,
    hotwords: Option<Vec<String>>,
    extract_voiceprints: Option<bool>,
    audio_fetch_mode: Option<String>,
    target_worker: Option<String>,
}

async fn request_transcription(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
    body: Option<Json<TranscribeRequest>>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_editor()?;
    let req = body.map(|b| b.0).unwrap_or(TranscribeRequest {
        job_type: None,
        language: None,
        prompt: None,
        hotwords: None,
        extract_voiceprints: None,
        audio_fetch_mode: None,
        target_worker: None,
    });
    let job_type = match req.job_type.as_deref() {
        Some("voiceprint_only") => "voiceprint_only",
        _ => "transcribe",
    };
    let job_id = new_id();
    let now = now_iso();
    let hotwords_json = serde_json::to_string(&req.hotwords.unwrap_or_default())?;
    let extract_vp = req.extract_voiceprints.unwrap_or(true);
    let fetch_mode = req
        .audio_fetch_mode
        .unwrap_or_else(|| "source_first".to_string());

    state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        conn.execute(
            "INSERT INTO compute_jobs
             (id, episode_id, requested_by_user_id, job_type, status, stage,
              audio_fetch_mode, extract_voiceprints, hotwords_json, prompt, language,
              created_at, updated_at, target_worker)
             VALUES (?1, ?2, ?3, ?4, 'queued', 'queued', ?5, ?6, ?7, ?8, ?9, ?10, ?10, ?11)",
            params![
                job_id,
                episode_id,
                user.id,
                job_type,
                fetch_mode,
                extract_vp as i64,
                hotwords_json,
                req.prompt,
                req.language,
                now,
                req.target_worker,
            ],
        )?;
        conn.execute(
            "INSERT INTO podcast_episode_transcripts (episode_id, job_id, status, updated_at)
             VALUES (?1, ?2, 'queued', ?3)
             ON CONFLICT(episode_id) DO UPDATE SET
               job_id = excluded.job_id,
               status = 'queued',
               updated_at = excluded.updated_at",
            params![episode_id, job_id, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "job_id": job_id,
            "episode_id": episode_id,
            "job_type": job_type,
            "status": "queued",
        })),
    ))
}

async fn cancel_transcription(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let now = now_iso();
    let cancelled = state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        let n = conn.execute(
            "UPDATE compute_jobs SET status = 'cancelled', stage = 'cancelled', updated_at = ?1, version = version + 1
             WHERE episode_id = ?2 AND status IN ('queued', 'claimed', 'running')",
            params![now, episode_id],
        )?;
        conn.execute(
            "UPDATE podcast_episode_transcripts SET status = 'none', updated_at = ?1
             WHERE episode_id = ?2 AND status IN ('queued', 'running')",
            params![now, episode_id],
        )?;
        Ok(n)
    })?;
    Ok(Json(
        json!({ "episode_id": episode_id, "cancelled": cancelled }),
    ))
}

async fn get_transcript(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(episode_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_episode(conn, &user, &episode_id)?;
        let row = conn
            .query_row(
                "SELECT job_id, status, transcription_model, embedding_model, embedding_dim,
                        audio_duration_sec, segment_count, speaker_count, raw_segments_json,
                        polished_segments_json, speaker_map_json, metrics_json, updated_at,
                        transcript_version
                 FROM podcast_episode_transcripts WHERE episode_id = ?1",
                params![episode_id],
                |r| {
                    let raw_segs: Value =
                        serde_json::from_str(&r.get::<_, String>(8)?).unwrap_or_else(|_| json!([]));
                    let pol_segs: Option<Value> = r
                        .get::<_, Option<String>>(9)?
                        .and_then(|s| serde_json::from_str(&s).ok());
                    let speaker_map: Value = serde_json::from_str(&r.get::<_, String>(10)?)
                        .unwrap_or_else(|_| json!({}));
                    let metrics: Value = serde_json::from_str(&r.get::<_, String>(11)?)
                        .unwrap_or_else(|_| json!({}));
                    Ok(json!({
                        "episode_id": episode_id,
                        "job_id": r.get::<_, Option<String>>(0)?,
                        "status": r.get::<_, String>(1)?,
                        "transcription_model": r.get::<_, Option<String>>(2)?,
                        "embedding_model": r.get::<_, Option<String>>(3)?,
                        "embedding_dim": r.get::<_, Option<i64>>(4)?,
                        "audio_duration_sec": r.get::<_, Option<f64>>(5)?,
                        "segment_count": r.get::<_, i64>(6)?,
                        "speaker_count": r.get::<_, i64>(7)?,
                        "segments": pol_segs.as_ref().unwrap_or(&raw_segs),
                        "raw_segments": raw_segs,
                        "polished_segments": pol_segs,
                        "speaker_map": speaker_map,
                        "metrics": metrics,
                        "updated_at": r.get::<_, String>(12)?,
                        "transcript_version": r.get::<_, i64>(13)?,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "episode_id": episode_id,
                "status": "none",
                "segments": [],
                "speaker_map": {},
            })
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct BatchPreviewBody {
    limit: Option<usize>,
    #[allow(dead_code)]
    episode_ids: Option<Vec<String>>,
}

async fn preview_transcription_batch(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    body: Option<Json<BatchPreviewBody>>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let limit = body
        .as_ref()
        .and_then(|b| b.limit)
        .unwrap_or(50)
        .clamp(1, 500) as i64;
    let items = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT e.id, e.title, e.duration_seconds, COALESCE(t.status, 'none')
             FROM podcast_episodes e
             LEFT JOIN podcast_episode_transcripts t ON t.episode_id = e.id
             WHERE e.podcast_id = ?1 AND COALESCE(t.status, 'none') IN ('none', 'failed')
             ORDER BY e.pub_date DESC
             LIMIT ?2",
        )?;
        let rows = stmt
            .query_map(params![podcast_id, limit], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "title": r.get::<_, String>(1)?,
                    "duration_seconds": r.get::<_, i64>(2)?,
                    "status": r.get::<_, String>(3)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({
        "podcast_id": podcast_id,
        "count": items.len(),
        "episodes": items,
    })))
}

#[derive(Deserialize)]
struct CreateBatchBody {
    episode_ids: Option<Vec<String>>,
    limit: Option<usize>,
    target_worker: Option<String>,
}

async fn create_transcription_batch(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(podcast_id): AxumPath<String>,
    body: Option<Json<CreateBatchBody>>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_editor()?;
    let batch_id = new_id();
    let now = now_iso();
    let limit = body
        .as_ref()
        .and_then(|b| b.limit)
        .unwrap_or(50)
        .clamp(1, 500) as i64;
    let requested = body.as_ref().and_then(|b| b.episode_ids.clone());
    let target_worker = body.as_ref().and_then(|b| b.target_worker.clone());

    let job_ids = state.db.write(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let ep_ids: Vec<String> = match requested {
            Some(ids) => ids,
            None => {
                let mut stmt = conn.prepare(
                    "SELECT e.id FROM podcast_episodes e
                     LEFT JOIN podcast_episode_transcripts t ON t.episode_id = e.id
                     WHERE e.podcast_id = ?1 AND COALESCE(t.status, 'none') IN ('none', 'failed')
                     ORDER BY e.pub_date DESC LIMIT ?2",
                )?;
                let rows = stmt
                    .query_map(params![podcast_id, limit], |r| r.get(0))?
                    .collect::<Result<Vec<_>, _>>()?;
                rows
            }
        };
        conn.execute(
            "INSERT INTO compute_batches (id, podcast_id, created_by, paused, skipped, created_at)
             VALUES (?1, ?2, ?3, 0, 0, ?4)",
            params![batch_id, podcast_id, user.id, now],
        )?;
        let mut created = Vec::with_capacity(ep_ids.len());
        for eid in ep_ids {
            let jid = new_id();
            conn.execute(
                "INSERT INTO compute_jobs
                 (id, episode_id, requested_by_user_id, job_type, status, stage,
                  created_at, updated_at, batch_id, target_worker)
                 VALUES (?1, ?2, ?3, 'transcribe', 'queued', 'queued', ?4, ?4, ?5, ?6)",
                params![jid, eid, user.id, now, batch_id, target_worker],
            )?;
            conn.execute(
                "INSERT INTO podcast_episode_transcripts (episode_id, job_id, status, updated_at)
                 VALUES (?1, ?2, 'queued', ?3)
                 ON CONFLICT(episode_id) DO UPDATE SET
                   job_id = excluded.job_id, status = 'queued', updated_at = excluded.updated_at",
                params![eid, jid, now],
            )?;
            created.push(jid);
        }
        Ok(created)
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "batch_id": batch_id,
            "podcast_id": podcast_id,
            "job_ids": job_ids,
            "count": job_ids.len(),
        })),
    ))
}

#[derive(Deserialize)]
struct ClaimBody {
    #[allow(dead_code)]
    capabilities: Option<Value>,
    sample: Option<Value>,
}

async fn claim_job(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Option<Json<ClaimBody>>,
) -> ApiResult<Json<Value>> {
    let worker = authenticate_worker(&state, &headers)?;
    let now = now_iso();
    let sample_opt = body.and_then(|b| b.0.sample);
    let claimed = state.db.write(|conn| {
        if let Some(ref sample) = sample_opt {
            let sample_json = serde_json::to_string(sample)?;
            conn.execute(
                "INSERT INTO worker_samples (worker_id, received_at, hardware_since, sample)
                 VALUES (?1, ?2, ?2, ?3)
                 ON CONFLICT(worker_id) DO UPDATE SET
                   received_at = excluded.received_at,
                   sample = excluded.sample",
                params![worker.id, now, sample_json],
            )?;
        }
        type ClaimJobRow = (
            String,
            Option<String>,
            Option<String>,
            Option<i64>,
            String,
            i64,
            String,
            Option<String>,
            Option<String>,
        );
        let row: Option<ClaimJobRow> = conn
            .query_row(
                "SELECT j.id, j.episode_id, j.book_id, j.chapter_index, j.job_type,
                        j.extract_voiceprints, j.hotwords_json, j.prompt, j.language
                 FROM compute_jobs j
                 LEFT JOIN compute_batches b ON b.id = j.batch_id
                 WHERE j.status = 'queued'
                   AND (b.id IS NULL OR b.paused = 0)
                   AND (j.target_worker IS NULL OR j.target_worker = ?1)
                 ORDER BY j.created_at ASC
                 LIMIT 1",
                params![worker.id],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                        r.get(7)?,
                        r.get(8)?,
                    ))
                },
            )
            .optional()?;
        let Some((id, ep_id, book_id, chapter_idx, job_type, extract_vp, hotwords_raw, prompt, language)) = row else {
            return Ok(None);
        };
        conn.execute(
            "UPDATE compute_jobs
             SET status = 'running', worker_id = ?1, worker_name = ?2, stage = 'claimed',
                 started_at = COALESCE(started_at, ?3), updated_at = ?3,
                 attempt_count = attempt_count + 1, version = version + 1
             WHERE id = ?4",
            params![worker.id, worker.name, now, id],
        )?;
        if let Some(ref eid) = ep_id {
            conn.execute(
                "UPDATE podcast_episode_transcripts SET status = 'running', updated_at = ?1 WHERE episode_id = ?2",
                params![now, eid],
            )?;
        }
        let hotwords: Value = serde_json::from_str(&hotwords_raw).unwrap_or_else(|_| json!([]));
        Ok(Some(json!({
            "id": id,
            "job_id": id,
            "episode_id": ep_id,
            "book_id": book_id,
            "chapter_index": chapter_idx,
            "job_type": job_type,
            "extract_voiceprints": extract_vp != 0,
            "hotwords": hotwords,
            "prompt": prompt,
            "language": language,
            "audio_endpoint": format!("/api/v1/podcasts/transcription-jobs/{}/audio", id),
        })))
    })?;
    Ok(Json(json!({ "job": claimed })))
}

async fn get_job_audio(
    State(state): State<AppState>,
    headers: HeaderMap,
    AxumPath(job_id): AxumPath<String>,
) -> ApiResult<Response> {
    let worker = authenticate_worker(&state, &headers)?;
    let (local_path, audio_url) = state.db.read(|conn| {
        let ep_id: String = conn
            .query_row(
                "SELECT episode_id FROM compute_jobs WHERE id = ?1 AND worker_id = ?2",
                params![job_id, worker.id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("job_not_found"))?;
        conn.query_row(
            "SELECT local_path, audio_url FROM podcast_episodes WHERE id = ?1",
            params![ep_id],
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
            return stream_file_range(path, &ct, &headers, false).await;
        }
    }
    let url = resolve_and_validate_url(&audio_url, &state.config).await?;
    Ok(Redirect::temporary(url.as_str()).into_response())
}

#[derive(Deserialize)]
struct ProgressReport {
    stage: Option<String>,
    progress_chunk: Option<i64>,
    total_chunks: Option<i64>,
    elapsed_sec: Option<f64>,
}

async fn report_job_progress(
    State(state): State<AppState>,
    headers: HeaderMap,
    AxumPath(job_id): AxumPath<String>,
    Json(body): Json<ProgressReport>,
) -> ApiResult<Json<Value>> {
    let worker = authenticate_worker(&state, &headers)?;
    let now = now_iso();
    state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE compute_jobs
             SET stage = COALESCE(?1, stage),
                 progress_chunk = COALESCE(?2, progress_chunk),
                 total_chunks = COALESCE(?3, total_chunks),
                 elapsed_sec = COALESCE(?4, elapsed_sec),
                 updated_at = ?5,
                 chunk_finished_at = ?5
             WHERE id = ?6 AND worker_id = ?7",
            params![
                body.stage,
                body.progress_chunk,
                body.total_chunks,
                body.elapsed_sec,
                now,
                job_id,
                worker.id
            ],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("job_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "job_id": job_id, "ok": true })))
}

#[derive(Deserialize)]
struct CompleteJobBody {
    transcription_model: Option<String>,
    embedding_model: Option<String>,
    embedding_dim: Option<i64>,
    audio_duration_sec: Option<f64>,
    segments: Option<Vec<Value>>,
    speaker_map: Option<Value>,
    metrics: Option<Value>,
    idempotency_key: Option<String>,
}

async fn complete_job(
    State(state): State<AppState>,
    headers: HeaderMap,
    AxumPath(job_id): AxumPath<String>,
    Json(body): Json<CompleteJobBody>,
) -> ApiResult<Json<Value>> {
    let worker = authenticate_worker(&state, &headers)?;
    let now = now_iso();
    let segs = body.segments.unwrap_or_default();
    let seg_count = segs.len() as i64;
    let segs_json = serde_json::to_string(&segs)?;
    let speaker_map_json = serde_json::to_string(&body.speaker_map.unwrap_or_else(|| json!({})))?;
    let metrics_json = serde_json::to_string(&body.metrics.unwrap_or_else(|| json!({})))?;

    let ep_id = state.db.write(|conn| {
        let ep_id: Option<String> = conn
            .query_row(
                "SELECT episode_id FROM compute_jobs WHERE id = ?1 AND worker_id = ?2",
                params![job_id, worker.id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("job_not_found"))?;
        conn.execute(
            "UPDATE compute_jobs
             SET status = 'completed', stage = 'completed', completed_at = ?1, updated_at = ?1,
                 complete_idempotency_key = ?2, metrics_json = ?3, version = version + 1
             WHERE id = ?4",
            params![now, body.idempotency_key, metrics_json, job_id],
        )?;
        if let Some(ref eid) = ep_id {
            conn.execute(
                "INSERT INTO podcast_episode_transcripts
                 (episode_id, job_id, status, transcription_model, embedding_model, embedding_dim,
                  audio_duration_sec, segment_count, raw_segments_json, speaker_map_json,
                  metrics_json, updated_at)
                 VALUES (?1, ?2, 'completed', ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                 ON CONFLICT(episode_id) DO UPDATE SET
                   job_id = excluded.job_id,
                   status = 'completed',
                   transcription_model = excluded.transcription_model,
                   embedding_model = excluded.embedding_model,
                   embedding_dim = excluded.embedding_dim,
                   audio_duration_sec = excluded.audio_duration_sec,
                   segment_count = excluded.segment_count,
                   raw_segments_json = excluded.raw_segments_json,
                   speaker_map_json = excluded.speaker_map_json,
                   metrics_json = excluded.metrics_json,
                   updated_at = excluded.updated_at,
                   transcript_version = podcast_episode_transcripts.transcript_version + 1",
                params![
                    eid,
                    job_id,
                    body.transcription_model,
                    body.embedding_model,
                    body.embedding_dim,
                    body.audio_duration_sec,
                    seg_count,
                    segs_json,
                    speaker_map_json,
                    metrics_json,
                    now,
                ],
            )?;
        }
        Ok(ep_id)
    })?;
    Ok(Json(json!({
        "job_id": job_id,
        "episode_id": ep_id,
        "status": "completed",
        "segment_count": seg_count,
    })))
}

#[derive(Deserialize)]
struct FailJobBody {
    error_code: Option<String>,
    error_detail: Option<String>,
    retryable: Option<bool>,
    idempotency_key: Option<String>,
}

async fn fail_job(
    State(state): State<AppState>,
    headers: HeaderMap,
    AxumPath(job_id): AxumPath<String>,
    Json(body): Json<FailJobBody>,
) -> ApiResult<Json<Value>> {
    let worker = authenticate_worker(&state, &headers)?;
    let now = now_iso();
    let retryable = body.retryable.unwrap_or(true);
    let ep_id = state.db.write(|conn| {
        let ep_id: Option<String> = conn
            .query_row(
                "SELECT episode_id FROM compute_jobs WHERE id = ?1 AND worker_id = ?2",
                params![job_id, worker.id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("job_not_found"))?;
        conn.execute(
            "UPDATE compute_jobs
             SET status = 'failed', stage = 'failed', error_code = ?1, error_detail = ?2,
                 retryable = ?3, fail_idempotency_key = ?4, updated_at = ?5, version = version + 1
             WHERE id = ?6",
            params![
                body.error_code,
                body.error_detail,
                retryable as i64,
                body.idempotency_key,
                now,
                job_id
            ],
        )?;
        if let Some(ref eid) = ep_id {
            conn.execute(
                "UPDATE podcast_episode_transcripts SET status = 'failed', updated_at = ?1 WHERE episode_id = ?2",
                params![now, eid],
            )?;
        }
        Ok(ep_id)
    })?;
    Ok(Json(json!({
        "job_id": job_id,
        "episode_id": ep_id,
        "status": "failed",
    })))
}

use std::collections::HashSet;
use std::path::Path;

use axum::{
    extract::{Path as AxumPath, Query, State},
    http::HeaderMap,
    response::Response,
    Json,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{http_cache::stream_file_range, ApiError, ApiResult, AppState, AuthUser};

use crate::access::{require_admin, require_book_row};

pub async fn get_audiobook(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let ab: Option<Value> = conn
        .query_row(
            "SELECT id, is_multi_file, total_duration_ms, chapter_count, total_bytes, codec_summary, created_at \
             FROM book_audiobooks WHERE book_id = ?",
            params![book_id],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "book_id": book_id,
                    "is_multi_file": r.get::<_, i64>(1)? != 0,
                    "total_duration_ms": r.get::<_, i64>(2)?,
                    "chapter_count": r.get::<_, i64>(3)?,
                    "total_bytes": r.get::<_, i64>(4)?,
                    "codec_summary": r.get::<_, Option<String>>(5)?,
                    "created_at": r.get::<_, f64>(6)?,
                }))
            },
        )
        .optional()?;
    let Some(mut payload) = ab else {
        return Err(ApiError::not_found("audiobook_not_found"));
    };

    let mut f_stmt = conn.prepare(
        "SELECT file_index, relative_name, duration_ms, codec, bitrate, sample_rate, \
                channels, file_size, sha256, start_book_ms, link_mode \
         FROM book_audiobook_files WHERE book_id = ? ORDER BY file_index ASC",
    )?;
    let files: Vec<Value> = f_stmt
        .query_map(params![book_id], |r| {
            Ok(json!({
                "file_index": r.get::<_, i64>(0)?,
                "relative_name": r.get::<_, String>(1)?,
                "duration_ms": r.get::<_, i64>(2)?,
                "codec": r.get::<_, Option<String>>(3)?,
                "bitrate": r.get::<_, Option<i64>>(4)?,
                "sample_rate": r.get::<_, Option<i64>>(5)?,
                "channels": r.get::<_, Option<i64>>(6)?,
                "file_size": r.get::<_, i64>(7)?,
                "sha256": r.get::<_, String>(8)?,
                "start_book_ms": r.get::<_, i64>(9)?,
                "link_mode": r.get::<_, String>(10)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;

    let mut c_stmt = conn.prepare(
        "SELECT chapter_index, file_index, title, start_file_ms, end_file_ms, \
                start_book_ms, duration_ms, section_title, hidden \
         FROM book_audiobook_chapters WHERE book_id = ? ORDER BY chapter_index ASC",
    )?;
    let chapters: Vec<Value> = c_stmt
        .query_map(params![book_id], |r| {
            Ok(json!({
                "chapter_index": r.get::<_, i64>(0)?,
                "file_index": r.get::<_, i64>(1)?,
                "title": r.get::<_, String>(2)?,
                "start_file_ms": r.get::<_, i64>(3)?,
                "end_file_ms": r.get::<_, i64>(4)?,
                "start_book_ms": r.get::<_, i64>(5)?,
                "duration_ms": r.get::<_, i64>(6)?,
                "section_title": r.get::<_, Option<String>>(7)?,
                "hidden": r.get::<_, i64>(8)? != 0,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;

    payload["files"] = Value::Array(files);
    payload["chapters"] = Value::Array(chapters);
    Ok(Json(payload))
}

#[derive(Debug, Deserialize)]
pub struct ChapterPatchInput {
    pub title: Option<String>,
    pub section_title: Option<String>,
    pub hidden: Option<bool>,
}

pub async fn patch_chapter(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, chapter_index)): AxumPath<(String, i64)>,
    Json(body): Json<ChapterPatchInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let updated = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let hidden_int = body.hidden.map(|h| if h { 1i64 } else { 0i64 });
        let n = conn.execute(
            "UPDATE book_audiobook_chapters \
             SET title = COALESCE(?, title), \
                 section_title = CASE WHEN ? IS NOT NULL THEN ? ELSE section_title END, \
                 hidden = COALESCE(?, hidden) \
             WHERE book_id = ? AND chapter_index = ?",
            params![
                body.title,
                body.section_title,
                body.section_title,
                hidden_int,
                book_id,
                chapter_index
            ],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("chapter_not_found"));
        }
        conn.query_row(
            "SELECT chapter_index, file_index, title, start_file_ms, end_file_ms, \
                    start_book_ms, duration_ms, section_title, hidden \
             FROM book_audiobook_chapters WHERE book_id = ? AND chapter_index = ?",
            params![book_id, chapter_index],
            |r| {
                Ok(json!({
                    "chapter_index": r.get::<_, i64>(0)?,
                    "file_index": r.get::<_, i64>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "start_file_ms": r.get::<_, i64>(3)?,
                    "end_file_ms": r.get::<_, i64>(4)?,
                    "start_book_ms": r.get::<_, i64>(5)?,
                    "duration_ms": r.get::<_, i64>(6)?,
                    "section_title": r.get::<_, Option<String>>(7)?,
                    "hidden": r.get::<_, i64>(8)? != 0,
                }))
            },
        )
        .map_err(ApiError::from)
    })?;
    Ok(Json(updated))
}

#[derive(Debug, Deserialize)]
pub struct ChapterBatchItem {
    pub chapter_index: i64,
    pub title: Option<String>,
    pub section_title: Option<String>,
    pub hidden: Option<bool>,
}

#[derive(Debug, Deserialize)]
pub struct ChapterBatchInput {
    pub chapters: Vec<ChapterBatchItem>,
}

pub async fn patch_chapters_batch(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<ChapterBatchInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let updated_count = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let tx = conn.transaction()?;
        let mut count = 0usize;
        for item in &body.chapters {
            let hidden_int = item.hidden.map(|h| if h { 1i64 } else { 0i64 });
            count += tx.execute(
                "UPDATE book_audiobook_chapters \
                 SET title = COALESCE(?, title), \
                     section_title = CASE WHEN ? IS NOT NULL THEN ? ELSE section_title END, \
                     hidden = COALESCE(?, hidden) \
                 WHERE book_id = ? AND chapter_index = ?",
                params![
                    item.title,
                    item.section_title,
                    item.section_title,
                    hidden_int,
                    book_id,
                    item.chapter_index
                ],
            )?;
        }
        tx.commit()?;
        Ok(count)
    })?;
    Ok(Json(json!({ "ok": true, "updated": updated_count })))
}

pub async fn reset_chapters_from_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let count = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let mut stmt = conn.prepare(
            "SELECT file_index, relative_name, duration_ms, start_book_ms \
             FROM book_audiobook_files WHERE book_id = ? ORDER BY file_index ASC",
        )?;
        let files: Vec<(i64, String, i64, i64)> = stmt
            .query_map(params![book_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        drop(stmt);

        if files.is_empty() {
            return Err(ApiError::not_found("audiobook_not_found"));
        }

        let tx = conn.transaction()?;
        tx.execute(
            "DELETE FROM book_audiobook_chapters WHERE book_id = ?",
            params![book_id],
        )?;
        for (idx, (file_index, rel_name, dur_ms, start_book_ms)) in files.iter().enumerate() {
            let title = Path::new(rel_name)
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or(rel_name)
                .to_string();
            tx.execute(
                "INSERT INTO book_audiobook_chapters \
                    (book_id, chapter_index, file_index, title, start_file_ms, end_file_ms, \
                     start_book_ms, duration_ms, section_title, hidden) \
                 VALUES (?, ?, ?, ?, 0, ?, ?, ?, NULL, 0)",
                params![
                    book_id,
                    idx as i64,
                    file_index,
                    title,
                    dur_ms,
                    start_book_ms,
                    dur_ms
                ],
            )?;
        }
        tx.execute(
            "UPDATE book_audiobooks SET chapter_count = ? WHERE book_id = ?",
            params![files.len() as i64, book_id],
        )?;
        tx.commit()?;
        Ok(files.len())
    })?;
    Ok(Json(json!({ "ok": true, "chapter_count": count })))
}

#[derive(Debug, Deserialize)]
pub struct ReorderFilesInput {
    pub file_indices: Vec<i64>,
}

pub async fn reorder_files(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<ReorderFilesInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let mut stmt = conn.prepare(
            "SELECT file_index, managed_path, source_path, link_mode, relative_name, \
                    duration_ms, codec, bitrate, sample_rate, channels, file_size, sha256 \
             FROM book_audiobook_files WHERE book_id = ? ORDER BY file_index ASC",
        )?;
        let rows: Vec<_> = stmt
            .query_map(params![book_id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, i64>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, Option<i64>>(7)?,
                    r.get::<_, Option<i64>>(8)?,
                    r.get::<_, Option<i64>>(9)?,
                    r.get::<_, i64>(10)?,
                    r.get::<_, String>(11)?,
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        drop(stmt);

        if rows.len() != body.file_indices.len() {
            return Err(ApiError::bad_request("file_indices_length_mismatch"));
        }
        let existing: HashSet<i64> = rows.iter().map(|r| r.0).collect();
        let req_set: HashSet<i64> = body.file_indices.iter().copied().collect();
        if existing != req_set {
            return Err(ApiError::bad_request("file_indices_invalid"));
        }

        let tx = conn.transaction()?;
        tx.execute("DELETE FROM book_audiobook_chapters WHERE book_id = ?", params![book_id])?;
        tx.execute("DELETE FROM book_audiobook_files WHERE book_id = ?", params![book_id])?;

        let mut cursor_ms = 0i64;
        for (new_idx, old_idx) in body.file_indices.iter().enumerate() {
            let row = rows.iter().find(|r| r.0 == *old_idx).unwrap();
            let dur = row.5;
            tx.execute(
                "INSERT INTO book_audiobook_files \
                    (book_id, file_index, managed_path, source_path, link_mode, relative_name, \
                     duration_ms, codec, bitrate, sample_rate, channels, file_size, sha256, start_book_ms) \
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                params![
                    book_id, new_idx as i64, row.1, row.2, row.3, row.4,
                    dur, row.6, row.7, row.8, row.9, row.10, row.11, cursor_ms
                ],
            )?;
            let title = Path::new(&row.4)
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or(&row.4)
                .to_string();
            tx.execute(
                "INSERT INTO book_audiobook_chapters \
                    (book_id, chapter_index, file_index, title, start_file_ms, end_file_ms, \
                     start_book_ms, duration_ms, section_title, hidden) \
                 VALUES (?, ?, ?, ?, 0, ?, ?, ?, NULL, 0)",
                params![book_id, new_idx as i64, new_idx as i64, title, dur, cursor_ms, dur],
            )?;
            cursor_ms += dur;
        }
        tx.execute(
            "UPDATE book_audiobooks SET total_duration_ms = ?, chapter_count = ? WHERE book_id = ?",
            params![cursor_ms, body.file_indices.len() as i64, book_id],
        )?;
        tx.commit()?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "file_indices": body.file_indices }),
    ))
}

async fn stream_file_impl(
    state: AppState,
    user: AuthUser,
    book_id: String,
    file_index: i64,
    headers: HeaderMap,
    head_only: bool,
) -> ApiResult<Response> {
    let (managed_path, codec) = {
        let conn = state.db.read_conn()?;
        let _book = require_book_row(&conn, &user, &book_id)?;
        conn.query_row(
            "SELECT managed_path, codec FROM book_audiobook_files WHERE book_id = ? AND file_index = ?",
            params![book_id, file_index],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("audiobook_file_not_found"))?
    };
    let path = Path::new(&managed_path);
    if !path.is_file() {
        return Err(ApiError::not_found("audiobook_file_missing"));
    }
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or_else(|| codec.as_deref().unwrap_or("mp3"));
    let ct = ws_media::fs::content_type_for_audio(ext);
    stream_file_range(path, ct, &headers, head_only).await
}

pub async fn stream_audiobook_file(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, file_index)): AxumPath<(String, i64)>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    stream_file_impl(state, user, book_id, file_index, headers, false).await
}

pub async fn head_audiobook_file(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, file_index)): AxumPath<(String, i64)>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    stream_file_impl(state, user, book_id, file_index, headers, true).await
}

#[derive(Debug, Deserialize)]
pub struct TranscribeInput {
    #[serde(default = "default_content_mode")]
    pub content_mode: String,
    #[serde(default)]
    pub force: bool,
    pub chapters: Vec<i64>,
}

fn default_content_mode() -> String {
    "audiobook".to_string()
}

const CHAPTER_SQL: &str = "SELECT c.chapter_index, c.duration_ms, c.start_file_ms, c.end_file_ms, \
                                  f.sha256, f.managed_path, f.file_size \
                           FROM book_audiobook_chapters c \
                           JOIN book_audiobook_files f USING(book_id, file_index) \
                           WHERE c.book_id = ? AND NOT c.hidden";

#[derive(Debug, Clone)]
struct ChapterSig {
    chapter_index: i64,
    duration_ms: i64,
    start_file_ms: i64,
    end_file_ms: i64,
    sha256: String,
}

impl ChapterSig {
    fn matches_options(&self, extra_options_json: &str) -> bool {
        let Ok(v) = serde_json::from_str::<Value>(extra_options_json) else {
            return false;
        };
        v.get("sha256").and_then(|x| x.as_str()) == Some(self.sha256.as_str())
            && v.get("start_file_ms").and_then(|x| x.as_i64()) == Some(self.start_file_ms)
            && v.get("end_file_ms").and_then(|x| x.as_i64()) == Some(self.end_file_ms)
    }
    fn snapshot_with_mode(&self, content_mode: &str) -> Value {
        json!({
            "sha256": self.sha256,
            "start_file_ms": self.start_file_ms,
            "end_file_ms": self.end_file_ms,
            "content_mode": content_mode,
        })
    }
}

fn load_chapter_sig(
    conn: &rusqlite::Connection,
    book_id: &str,
    chapter_index: i64,
) -> ApiResult<Option<ChapterSig>> {
    conn.query_row(
        &format!("{CHAPTER_SQL} AND c.chapter_index = ?"),
        params![book_id, chapter_index],
        |r| {
            Ok(ChapterSig {
                chapter_index: r.get(0)?,
                duration_ms: r.get(1)?,
                start_file_ms: r.get(2)?,
                end_file_ms: r.get(3)?,
                sha256: r.get(4)?,
            })
        },
    )
    .optional()
    .map_err(ApiError::from)
}

fn book_storage_backend(conn: &rusqlite::Connection, library_id: &str) -> String {
    conn.query_row(
        "SELECT storage_backend FROM book_libraries WHERE id = ?",
        params![library_id],
        |r| r.get::<_, String>(0),
    )
    .unwrap_or_else(|_| "local".to_string())
}

fn transcriber_available(
    conn: &rusqlite::Connection,
    storage_backend: &str,
    library_id: &str,
) -> bool {
    if storage_backend == "gdrive" {
        return false;
    }
    conn.query_row(
        "SELECT 1 FROM worker_book_libraries g \
         JOIN transcription_workers w ON w.id = g.worker_id \
         WHERE g.library_id = ? AND w.revoked_at IS NULL \
           AND EXISTS (SELECT 1 FROM json_each(w.capabilities_json, '$.job_types') \
                       WHERE value = 'audiobook') \
         LIMIT 1",
        params![library_id],
        |_| Ok(1i64),
    )
    .optional()
    .ok()
    .flatten()
    .is_some()
}

fn completed_segments_raw(
    conn: &rusqlite::Connection,
    book_id: &str,
    chapter: &ChapterSig,
) -> Option<Value> {
    let row: Option<(String, String)> = conn
        .query_row(
            "SELECT result_json, extra_options_json FROM compute_jobs \
             WHERE book_id = ? AND chapter_index = ? AND status = 'completed' \
             ORDER BY rowid DESC LIMIT 1",
            params![book_id, chapter.chapter_index],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .ok()
        .flatten();
    let (result_json, extra_json) = row?;
    if !chapter.matches_options(&extra_json) {
        return None;
    }
    let parsed: Value = serde_json::from_str(&result_json).ok()?;
    if let Some(polished) = parsed.get("polished").filter(|v| !v.is_null()) {
        Some(polished.clone())
    } else {
        parsed.get("raw").cloned()
    }
}

pub async fn transcribe_audiobook(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<TranscribeInput>,
) -> ApiResult<Json<Value>> {
    crate::access::require_client(&headers)?;
    crate::access::require_scope(&user, "books:write")?;
    if !matches!(
        body.content_mode.as_str(),
        "podcast" | "audiobook" | "pingshu"
    ) {
        return Err(ApiError::unprocessable("invalid_content_mode"));
    }
    if body.chapters.is_empty() || body.chapters.len() > 500 || body.chapters.iter().any(|&c| c < 0)
    {
        return Err(ApiError::unprocessable("invalid_chapters"));
    }

    let mut ids: Vec<i64> = Vec::new();
    let mut seen = HashSet::new();
    for c in body.chapters {
        if seen.insert(c) {
            ids.push(c);
        }
    }

    let (queued, skipped) = state.db.write(|conn| {
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let book = require_book_row(&tx, &user, &book_id)?;
        let backend = book_storage_backend(&tx, &book.library_id);
        if !transcriber_available(&tx, &backend, &book.library_id) {
            return Err(ApiError::conflict("book_worker_unavailable"));
        }

        let mut chapter_map = std::collections::HashMap::new();
        for &idx in &ids {
            if let Some(ch) = load_chapter_sig(&tx, &book_id, idx)? {
                chapter_map.insert(idx, ch);
            }
        }
        if chapter_map.len() != ids.len() {
            return Err(ApiError::not_found("book_chapter_not_found"));
        }

        let now = chrono::Utc::now().to_rfc3339();
        let mut queued = 0usize;
        for &idx in &ids {
            let ch = &chapter_map[&idx];
            let current: Option<(String, String)> = tx
                .query_row(
                    "SELECT status, extra_options_json FROM compute_jobs \
                     WHERE book_id = ? AND chapter_index = ? \
                       AND status IN ('queued', 'running', 'completed') \
                     ORDER BY rowid DESC LIMIT 1",
                    params![book_id, idx],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            if let Some((status, extra_json)) = current {
                if status == "queued"
                    || status == "running"
                    || (!body.force && ch.matches_options(&extra_json))
                {
                    continue;
                }
            }
            let job_id = uuid::Uuid::new_v4().simple().to_string();
            let extra = serde_json::to_string(&ch.snapshot_with_mode(&body.content_mode))?;
            tx.execute(
                "INSERT INTO compute_jobs \
                    (id, book_id, chapter_index, requested_by_user_id, job_type, \
                     audio_fetch_mode, extract_voiceprints, extra_options_json, created_at, updated_at) \
                 VALUES (?, ?, ?, ?, 'transcribe', 'nas_only', 0, ?, ?, ?)",
                params![job_id, book_id, idx, user.id, extra, now, now],
            )?;
            queued += 1;
        }
        tx.commit()?;
        Ok((queued, ids.len() - queued))
    })?;

    Ok(Json(json!({
        "queued": queued,
        "skipped": skipped,
    })))
}

pub async fn get_transcript(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, chapter_index)): AxumPath<(String, i64)>,
) -> ApiResult<Json<Value>> {
    crate::access::require_scope(&user, "books:read")?;
    let conn = state.db.read_conn()?;
    let book = require_book_row(&conn, &user, &book_id)?;
    let Some(ch) = load_chapter_sig(&conn, &book_id, chapter_index)? else {
        return Err(ApiError::not_found("book_chapter_not_found"));
    };
    let backend = book_storage_backend(&conn, &book.library_id);
    let mut response = json!({
        "can_transcribe": crate::access::has_scope(&user, "books:write"),
        "configured": transcriber_available(&conn, &backend, &book.library_id),
        "remote": backend == "gdrive",
        "job": Value::Null,
        "segments": Value::Null,
    });

    let job: Option<(String, String, String, i64, i64, i64, String)> = conn
        .query_row(
            "SELECT id, status, stage, progress_chunk, total_chunks, version, extra_options_json \
             FROM compute_jobs WHERE book_id = ? AND chapter_index = ? \
             ORDER BY rowid DESC LIMIT 1",
            params![book_id, chapter_index],
            |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                ))
            },
        )
        .optional()?;
    if let Some((id, status, stage, progress_chunk, total_chunks, version, extra_json)) = job {
        if ch.matches_options(&extra_json) {
            if let Ok(extra_val) = serde_json::from_str::<Value>(&extra_json) {
                if let Some(cm) = extra_val.get("content_mode") {
                    response["content_mode"] = cm.clone();
                }
            }
            response["job"] = json!({
                "id": id,
                "status": status,
                "stage": stage,
                "progress_chunk": progress_chunk,
                "total_chunks": total_chunks,
                "version": version,
            });
            response["segments"] =
                completed_segments_raw(&conn, &book_id, &ch).unwrap_or(Value::Null);
        }
    }
    Ok(Json(response))
}

#[derive(Debug, Deserialize)]
pub struct ReferenceQuery {
    pub reference_book_id: Option<String>,
    pub reference_spine: Option<usize>,
}

pub async fn get_transcript_reference(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, chapter_index)): AxumPath<(String, i64)>,
    Query(query): Query<ReferenceQuery>,
) -> ApiResult<Json<Value>> {
    crate::access::require_scope(&user, "books:read")?;

    let (target_id, ref_title, ebook, revision, chapters_meta, segments) = {
        let conn = state.db.read_conn()?;
        let _book = require_book_row(&conn, &user, &book_id)?;
        let Some(ch) = load_chapter_sig(&conn, &book_id, chapter_index)? else {
            return Err(ApiError::not_found("book_chapter_not_found"));
        };
        let segs_val = completed_segments_raw(&conn, &book_id, &ch);
        let segs: Vec<crate::references::TranscriptSegment> = segs_val
            .and_then(|v| v.as_array().cloned())
            .map(|arr| {
                arr.iter()
                    .filter_map(|s| {
                        Some(crate::references::TranscriptSegment {
                            start: s.get("start")?.as_f64()?,
                            end: s.get("end")?.as_f64()?,
                            text: s.get("text")?.as_str().unwrap_or("").to_string(),
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        if segs.is_empty() {
            return Ok(Json(json!({
                "status": "no_transcript",
                "chapters": [],
                "aligned_spine": Value::Null,
                "paragraph_anchors": [],
            })));
        }

        let target_id = query
            .reference_book_id
            .clone()
            .unwrap_or_else(|| book_id.clone());
        let ref_book = require_book_row(&conn, &user, &target_id)?;
        let (ebook, revision) = match crate::references::edition(&conn, &user, &target_id, None) {
            Ok(pair) => pair,
            Err(e) if e.detail() == "ebook_not_found" && query.reference_book_id.is_none() => {
                return Ok(Json(json!({
                    "status": "no_reference",
                    "chapters": [],
                    "aligned_spine": Value::Null,
                    "paragraph_anchors": [],
                })));
            }
            Err(e) => return Err(e),
        };
        if ebook.format == "pdf" {
            return Ok(Json(json!({
                "reference_book_id": target_id,
                "reference_book_title": ref_book.title,
                "reference_revision": revision,
                "status": "unsupported",
                "chapters": [],
                "aligned_spine": Value::Null,
                "paragraph_anchors": [],
            })));
        }
        let mut stmt = conn.prepare(
            "SELECT spine_index, title FROM book_ebook_chapters \
             WHERE book_id = ? ORDER BY spine_index",
        )?;
        let chapters_meta: Vec<Value> = stmt
            .query_map(params![target_id], |r| {
                Ok(json!({
                    "spine_index": r.get::<_, i64>(0)?,
                    "title": r.get::<_, String>(1)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        (
            target_id,
            ref_book.title,
            ebook,
            revision,
            chapters_meta,
            segs,
        )
    };

    let state_bg = state.clone();
    let ref_title_bg = ref_title.clone();
    let ebook_bg = ebook.clone();
    let requested_spine = query.reference_spine;
    let (matched, aligned_spine, paragraph_anchors) =
        tokio::task::spawn_blocking(move || -> ApiResult<(Value, Option<usize>, Vec<Value>)> {
            let chapters =
                crate::references::load_all_chapters_blocks(&state_bg, &ebook_bg, &ref_title_bg)?;
            let matched = crate::references::locate(&segments, &chapters);
            let target_spine = requested_spine.or_else(|| {
                matched
                    .get("range")
                    .and_then(|r| r.as_array())
                    .and_then(|a| a.first())
                    .and_then(|v| v.as_u64())
                    .map(|u| u as usize)
            });
            let (final_spine, p_anchors) = match target_spine {
                Some(sp) if sp < ebook_bg.spine_count => {
                    let blocks = chapters
                        .iter()
                        .find(|(s, _)| *s == sp)
                        .map(|(_, b)| b.as_slice())
                        .unwrap_or(&[]);
                    (
                        Some(sp),
                        crate::references::align_chapter_blocks(&segments, blocks),
                    )
                }
                _ => (None, Vec::new()),
            };
            Ok((matched, final_spine, p_anchors))
        })
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;

    let mut out = json!({
        "reference_book_id": target_id,
        "reference_book_title": ref_title,
        "reference_revision": revision,
        "chapters": chapters_meta,
        "aligned_spine": aligned_spine,
        "paragraph_anchors": paragraph_anchors,
    });
    if let (Some(dst), Some(src)) = (out.as_object_mut(), matched.as_object()) {
        for (k, v) in src {
            dst.insert(k.clone(), v.clone());
        }
    }
    Ok(Json(out))
}

fn default_locale() -> String {
    "zh".to_string()
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct RecapInput {
    pub chapter_index: i64,
    pub position_ms: i64,
    pub connection_id: String,
    #[serde(default)]
    pub question: String,
    #[serde(default = "default_locale")]
    pub locale: String,
}

fn collect_listening_evidence(
    conn: &rusqlite::Connection,
    book_id: &str,
    chapter_index: i64,
    position_ms: i64,
) -> ApiResult<Vec<Value>> {
    if chapter_index < 0 || position_ms < 0 {
        return Err(ApiError::unprocessable("reader_invalid_position"));
    }
    let mut stmt = conn.prepare(&format!(
        "{CHAPTER_SQL} AND c.chapter_index <= ? ORDER BY c.chapter_index DESC LIMIT 2"
    ))?;
    let chapters: Vec<ChapterSig> = stmt
        .query_map(params![book_id, chapter_index], |r| {
            Ok(ChapterSig {
                chapter_index: r.get(0)?,
                duration_ms: r.get(1)?,
                start_file_ms: r.get(2)?,
                end_file_ms: r.get(3)?,
                sha256: r.get(4)?,
            })
        })?
        .collect::<Result<Vec<_>, _>>()?;
    if chapters.is_empty() || chapters[0].chapter_index != chapter_index {
        return Err(ApiError::not_found("book_chapter_not_found"));
    }
    if position_ms > chapters[0].duration_ms {
        return Err(ApiError::unprocessable("reader_invalid_position"));
    }

    let mut remaining_ms: i64 = 300_000;
    let mut remaining_chars: usize = 3200;
    let mut passages = Vec::new();
    for ch in &chapters {
        let cutoff = if ch.chapter_index == chapter_index {
            position_ms
        } else {
            ch.duration_ms
        };
        let lines = completed_segments_raw(conn, book_id, ch)
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        for line in lines.iter().rev() {
            let Some(start) = line.get("start").and_then(|v| v.as_f64()) else {
                continue;
            };
            let Some(end) = line.get("end").and_then(|v| v.as_f64()) else {
                continue;
            };
            let raw_text = line.get("text").and_then(|v| v.as_str()).unwrap_or("");
            if start * 1000.0 < (cutoff - remaining_ms).max(0) as f64 {
                break;
            }
            if !(start < end && end <= (cutoff as f64) / 1000.0) {
                continue;
            }
            let text: String = raw_text.chars().take(240).collect();
            let text_len = text.chars().count();
            if text_len > remaining_chars || passages.len() == 60 {
                passages.reverse();
                return Ok(passages);
            }
            passages.push(json!({
                "chapter_index": ch.chapter_index,
                "start_ms": (start * 1000.0) as i64,
                "text": text,
            }));
            remaining_chars -= text_len;
        }
        remaining_ms -= cutoff;
        if remaining_ms <= 0 {
            break;
        }
    }
    passages.reverse();
    Ok(passages)
}

pub async fn audiobook_recap(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<RecapInput>,
) -> ApiResult<Json<Value>> {
    crate::access::require_client(&headers)?;
    crate::access::require_scope(&user, "books:read")?;
    if body.connection_id.is_empty() || body.connection_id.chars().count() > 128 {
        return Err(ApiError::unprocessable("invalid_connection_id"));
    }
    if body.question.chars().count() > 500 {
        return Err(ApiError::unprocessable("question_too_long"));
    }
    if !matches!(body.locale.as_str(), "zh" | "en") {
        return Err(ApiError::unprocessable("invalid_locale"));
    }

    let (passages, cfg) = {
        let conn = state.db.read_conn()?;
        let _book = require_book_row(&conn, &user, &book_id)?;
        let passages =
            collect_listening_evidence(&conn, &book_id, body.chapter_index, body.position_ms)?;
        let cfg = crate::recap::load_connection_for(&conn, &user, &body.connection_id)?;
        (passages, cfg)
    };

    if passages.is_empty() {
        return Ok(Json(json!({
            "passages": [],
            "summary": Value::Null,
        })));
    }

    let question = body.question.trim();
    let mut instruction = format!(
        "{}{}",
        crate::recap::GUARD,
        crate::recap::LISTENING_RECAP_SUFFIX
    );
    if !question.is_empty() {
        instruction.push_str("直接回答听众的问题。无法从片段确认时不要猜测。");
    } else {
        instruction.push_str(
            "先用一两句说清楚刚才谁做了什么、目前发生了什么变化。如有助理解，再另起一段简述关键人物与当前事件的关系。不要罗列无关对话。",
        );
    }
    if body.locale == "en" {
        instruction.push_str(" Reply in English.");
    }
    let evidence: Vec<Value> = passages
        .iter()
        .enumerate()
        .map(|(i, p)| {
            json!({
                "id": i + 1,
                "chapter": p.get("chapter_index").and_then(|v| v.as_i64()).unwrap_or(0) + 1,
                "text": p.get("text").cloned().unwrap_or(Value::Null),
            })
        })
        .collect();
    let user_content = serde_json::to_string(&json!({
        "question": question,
        "evidence": evidence,
    }))?;
    let messages = vec![
        json!({ "role": "system", "content": instruction }),
        json!({ "role": "user", "content": user_content }),
    ];

    let content = crate::recap::call_model(&state, &cfg, &messages).await?;
    Ok(Json(crate::recap::listening_answer(&content, &passages)))
}

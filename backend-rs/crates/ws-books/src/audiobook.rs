use std::collections::HashSet;
use std::path::Path;

use axum::{
    extract::{Path as AxumPath, State},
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
        tx.execute("DELETE FROM book_audiobook_chapters WHERE book_id = ?", params![book_id])?;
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
                params![book_id, idx as i64, file_index, title, dur_ms, start_book_ms, dur_ms],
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
    Ok(Json(json!({ "ok": true, "file_indices": body.file_indices })))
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
    pub chapter_index: Option<i64>,
    pub language: Option<String>,
}

pub async fn transcribe_audiobook(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    body: Option<Json<TranscribeInput>>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let chapter_index = body.as_ref().and_then(|b| b.chapter_index);
    Ok(Json(json!({
        "ok": false,
        "book_id": book_id,
        "chapter_index": chapter_index,
        "status": "unavailable",
        "detail": "transcription_worker_not_configured",
    })))
}

pub async fn get_transcript(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, chapter_index)): AxumPath<(String, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    Ok(Json(json!({
        "book_id": book_id,
        "chapter_index": chapter_index,
        "status": "missing",
        "segments": [],
    })))
}

pub async fn get_transcript_reference(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, chapter_index)): AxumPath<(String, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    Ok(Json(json!({
        "book_id": book_id,
        "chapter_index": chapter_index,
        "matched": false,
        "spine_index": Value::Null,
        "text": "",
    })))
}

#[derive(Debug, Deserialize)]
pub struct RecapInput {
    pub chapter_index: Option<i64>,
    pub position_ms: Option<i64>,
}

pub async fn audiobook_recap(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    body: Option<Json<RecapInput>>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let book = require_book_row(&conn, &user, &book_id)?;
    let chapter_index = body.as_ref().and_then(|b| b.chapter_index).unwrap_or(0);
    let chapter_title: Option<String> = conn
        .query_row(
            "SELECT title FROM book_audiobook_chapters WHERE book_id = ? AND chapter_index = ?",
            params![book_id, chapter_index],
            |r| r.get(0),
        )
        .optional()?;
    Ok(Json(json!({
        "book_id": book_id,
        "title": book.title,
        "chapter_index": chapter_index,
        "chapter_title": chapter_title,
        "summary": "",
        "status": "llm_not_configured",
    })))
}

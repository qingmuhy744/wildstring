use axum::{
    extract::{Path as AxumPath, Query, State},
    Json,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{new_id, now_f64, require_book_row, validate_annotation_color};

pub async fn get_reading_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let row = conn
        .query_row(
            "SELECT spine_index, block_index, char_offset, chapter_title, overall_ratio, \
                    reading_mode, completed, version, session_id, device_id, sequence, updated_at \
             FROM book_reading_progress WHERE user_id = ? AND book_id = ?",
            params![user.id, book_id],
            |r| {
                Ok(json!({
                    "book_id": book_id,
                    "spine_index": r.get::<_, i64>(0)?,
                    "block_index": r.get::<_, i64>(1)?,
                    "char_offset": r.get::<_, i64>(2)?,
                    "chapter_title": r.get::<_, Option<String>>(3)?,
                    "overall_ratio": r.get::<_, f64>(4)?,
                    "reading_mode": r.get::<_, String>(5)?,
                    "completed": r.get::<_, i64>(6)? != 0,
                    "version": r.get::<_, i64>(7)?,
                    "session_id": r.get::<_, String>(8)?,
                    "device_id": r.get::<_, String>(9)?,
                    "sequence": r.get::<_, i64>(10)?,
                    "updated_at": r.get::<_, f64>(11)?,
                }))
            },
        )
        .optional()?;
    Ok(Json(row.unwrap_or(Value::Null)))
}

#[derive(Debug, Deserialize)]
pub struct ReadingProgressInput {
    #[serde(default)]
    pub spine_index: i64,
    #[serde(default)]
    pub block_index: i64,
    #[serde(default)]
    pub char_offset: i64,
    pub chapter_title: Option<String>,
    #[serde(default)]
    pub overall_ratio: f64,
    pub reading_mode: Option<String>,
    #[serde(default)]
    pub completed: bool,
    pub version: Option<i64>,
    pub session_id: Option<String>,
    pub device_id: Option<String>,
    #[serde(default)]
    pub sequence: i64,
    pub chapter_fraction: Option<f64>,
    pub chapter_completed: Option<bool>,
}

pub async fn put_reading_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<ReadingProgressInput>,
) -> ApiResult<Json<Value>> {
    let mode = body.reading_mode.as_deref().unwrap_or("scroll");
    if !matches!(mode, "scroll" | "paginated") {
        return Err(ApiError::unprocessable("invalid_reading_mode"));
    }
    let ratio = body.overall_ratio.clamp(0.0, 1.0);
    let now = now_f64();
    let session_id = body.session_id.unwrap_or_default();
    let device_id = body.device_id.unwrap_or_default();

    let result = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let cur: Option<(i64, String, i64)> = conn
            .query_row(
                "SELECT version, session_id, sequence FROM book_reading_progress \
                 WHERE user_id = ? AND book_id = ?",
                params![user.id, book_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;

        if let Some((cur_ver, ref cur_sid, cur_seq)) = cur {
            if !session_id.is_empty() && session_id == *cur_sid && body.sequence < cur_seq {
                // Stale update from same session; return current row
                return Ok((cur_ver, false));
            }
            if let Some(expected) = body.version {
                if expected < cur_ver {
                    return Err(ApiError::conflict("progress_version_conflict"));
                }
            }
        }
        let next_ver = cur.map(|(v, _, _)| v).unwrap_or(0) + 1;
        let completed_int = if body.completed { 1i64 } else { 0i64 };
        conn.execute(
            "INSERT INTO book_reading_progress \
                (user_id, book_id, spine_index, block_index, char_offset, chapter_title, \
                 overall_ratio, reading_mode, completed, version, session_id, device_id, sequence, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) \
             ON CONFLICT(user_id, book_id) DO UPDATE SET \
                spine_index = excluded.spine_index, block_index = excluded.block_index, \
                char_offset = excluded.char_offset, chapter_title = excluded.chapter_title, \
                overall_ratio = excluded.overall_ratio, reading_mode = excluded.reading_mode, \
                completed = excluded.completed, version = excluded.version, \
                session_id = excluded.session_id, device_id = excluded.device_id, \
                sequence = excluded.sequence, updated_at = excluded.updated_at",
            params![
                user.id,
                book_id,
                body.spine_index,
                body.block_index,
                body.char_offset,
                body.chapter_title,
                ratio,
                mode,
                completed_int,
                next_ver,
                session_id,
                device_id,
                body.sequence,
                now
            ],
        )?;

        let cache_key: String = conn
            .query_row(
                "SELECT COALESCE(cache_key, '') FROM book_ebooks WHERE book_id = ?",
                params![book_id],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or_default();
        let ch_frac = body.chapter_fraction.unwrap_or(ratio).clamp(0.0, 1.0);
        let ch_done = if body.chapter_completed.unwrap_or(body.completed || ch_frac >= 0.999) {
            1i64
        } else {
            0i64
        };
        conn.execute(
            "INSERT INTO book_reading_history \
                (user_id, book_id, spine_index, cache_key, block_index, char_offset, fraction, completed, legacy) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0) \
             ON CONFLICT(user_id, book_id, spine_index) DO UPDATE SET \
                cache_key = excluded.cache_key, block_index = excluded.block_index, \
                char_offset = excluded.char_offset, \
                fraction = MAX(book_reading_history.fraction, excluded.fraction), \
                completed = MAX(book_reading_history.completed, excluded.completed), \
                legacy = 0",
            params![
                user.id,
                book_id,
                body.spine_index,
                cache_key,
                body.block_index,
                body.char_offset,
                ch_frac,
                ch_done
            ],
        )?;
        Ok((next_ver, true))
    })?;

    Ok(Json(json!({
        "book_id": book_id,
        "spine_index": body.spine_index,
        "block_index": body.block_index,
        "char_offset": body.char_offset,
        "chapter_title": body.chapter_title,
        "overall_ratio": ratio,
        "reading_mode": mode,
        "completed": body.completed,
        "version": result.0,
        "applied": result.1,
        "updated_at": now,
    })))
}

pub async fn get_listening_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let row = conn
        .query_row(
            "SELECT chapter_index, chapter_position_ms, book_position_ms, playback_rate, \
                    completed, version, session_id, device_id, sequence, updated_at \
             FROM book_listening_progress WHERE user_id = ? AND book_id = ?",
            params![user.id, book_id],
            |r| {
                Ok(json!({
                    "book_id": book_id,
                    "chapter_index": r.get::<_, i64>(0)?,
                    "chapter_position_ms": r.get::<_, i64>(1)?,
                    "book_position_ms": r.get::<_, i64>(2)?,
                    "playback_rate": r.get::<_, f64>(3)?,
                    "completed": r.get::<_, i64>(4)? != 0,
                    "version": r.get::<_, i64>(5)?,
                    "session_id": r.get::<_, String>(6)?,
                    "device_id": r.get::<_, String>(7)?,
                    "sequence": r.get::<_, i64>(8)?,
                    "updated_at": r.get::<_, f64>(9)?,
                }))
            },
        )
        .optional()?;
    Ok(Json(row.unwrap_or(Value::Null)))
}

#[derive(Debug, Deserialize)]
pub struct ListeningProgressInput {
    #[serde(default)]
    pub chapter_index: i64,
    #[serde(default)]
    pub chapter_position_ms: i64,
    #[serde(default)]
    pub book_position_ms: i64,
    pub playback_rate: Option<f64>,
    #[serde(default)]
    pub completed: bool,
    pub version: Option<i64>,
    pub session_id: Option<String>,
    pub device_id: Option<String>,
    #[serde(default)]
    pub sequence: i64,
}

pub async fn put_listening_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<ListeningProgressInput>,
) -> ApiResult<Json<Value>> {
    let rate = body.playback_rate.unwrap_or(1.0).clamp(0.5, 4.0);
    let now = now_f64();
    let session_id = body.session_id.unwrap_or_default();
    let device_id = body.device_id.unwrap_or_default();

    let next_ver = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let cur_ver: Option<i64> = conn
            .query_row(
                "SELECT version FROM book_listening_progress WHERE user_id = ? AND book_id = ?",
                params![user.id, book_id],
                |r| r.get(0),
            )
            .optional()?;
        if let (Some(expected), Some(actual)) = (body.version, cur_ver) {
            if expected < actual {
                return Err(ApiError::conflict("progress_version_conflict"));
            }
        }
        let next = cur_ver.unwrap_or(0) + 1;
        let done = if body.completed { 1i64 } else { 0i64 };
        conn.execute(
            "INSERT INTO book_listening_progress \
                (user_id, book_id, chapter_index, chapter_position_ms, book_position_ms, \
                 playback_rate, completed, version, session_id, device_id, sequence, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) \
             ON CONFLICT(user_id, book_id) DO UPDATE SET \
                chapter_index = excluded.chapter_index, \
                chapter_position_ms = excluded.chapter_position_ms, \
                book_position_ms = excluded.book_position_ms, \
                playback_rate = excluded.playback_rate, \
                completed = excluded.completed, \
                version = excluded.version, \
                session_id = excluded.session_id, \
                device_id = excluded.device_id, \
                sequence = excluded.sequence, \
                updated_at = excluded.updated_at",
            params![
                user.id,
                book_id,
                body.chapter_index,
                body.chapter_position_ms.max(0),
                body.book_position_ms.max(0),
                rate,
                done,
                next,
                session_id,
                device_id,
                body.sequence,
                now
            ],
        )?;

        // Record chapter history if audiobook chapter exists
        let ch_info: Option<(String, String, i64, i64)> = conn
            .query_row(
                "SELECT f.sha256, f.relative_name, c.start_file_ms, c.end_file_ms \
                 FROM book_audiobook_chapters c \
                 JOIN book_audiobook_files f ON f.book_id = c.book_id AND f.file_index = c.file_index \
                 WHERE c.book_id = ? AND c.chapter_index = ?",
                params![book_id, body.chapter_index],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        if let Some((sha, rel, start_ms, end_ms)) = ch_info {
            let dur = (end_ms - start_ms).max(1);
            let ch_done = if body.completed || body.chapter_position_ms >= dur - 2000 {
                1i64
            } else {
                0i64
            };
            conn.execute(
                "INSERT INTO book_listening_history \
                    (user_id, book_id, sha256, relative_name, start_file_ms, end_file_ms, position_ms, completed, legacy) \
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0) \
                 ON CONFLICT(user_id, book_id, sha256, relative_name, start_file_ms, end_file_ms) \
                 DO UPDATE SET position_ms = excluded.position_ms, \
                    completed = MAX(book_listening_history.completed, excluded.completed), legacy = 0",
                params![
                    user.id,
                    book_id,
                    sha,
                    rel,
                    start_ms,
                    end_ms,
                    body.chapter_position_ms.max(0),
                    ch_done
                ],
            )?;
        }
        Ok(next)
    })?;

    Ok(Json(json!({
        "book_id": book_id,
        "chapter_index": body.chapter_index,
        "chapter_position_ms": body.chapter_position_ms.max(0),
        "book_position_ms": body.book_position_ms.max(0),
        "playback_rate": rate,
        "completed": body.completed,
        "version": next_ver,
        "updated_at": now,
    })))
}

#[derive(Debug, Deserialize)]
pub struct ProgressKindQuery {
    pub kind: Option<String>,
}

pub async fn delete_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Query(query): Query<ProgressKindQuery>,
) -> ApiResult<Json<Value>> {
    let kind = query.kind.as_deref().unwrap_or("all");
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        if matches!(kind, "all" | "ebook" | "reading") {
            conn.execute(
                "DELETE FROM book_reading_progress WHERE user_id = ? AND book_id = ?",
                params![user.id, book_id],
            )?;
        }
        if matches!(kind, "all" | "audio" | "audiobook" | "listening") {
            conn.execute(
                "DELETE FROM book_listening_progress WHERE user_id = ? AND book_id = ?",
                params![user.id, book_id],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "book_id": book_id, "kind": kind }),
    ))
}

#[derive(Debug, Deserialize)]
pub struct CompleteProgressInput {
    pub kind: Option<String>,
    #[serde(default = "default_true")]
    pub completed: bool,
}

fn default_true() -> bool {
    true
}

pub async fn complete_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    body: Option<Json<CompleteProgressInput>>,
) -> ApiResult<Json<Value>> {
    let payload = body.map(|Json(v)| v).unwrap_or(CompleteProgressInput {
        kind: None,
        completed: true,
    });
    let kind = payload.kind.as_deref().unwrap_or("all");
    let done_int = if payload.completed { 1i64 } else { 0i64 };
    let now = now_f64();

    state.db.write(|conn| {
        let book = require_book_row(conn, &user, &book_id)?;
        if matches!(kind, "all" | "ebook" | "reading") && book.has_ebook {
            conn.execute(
                "INSERT INTO book_reading_progress \
                    (user_id, book_id, spine_index, block_index, char_offset, overall_ratio, \
                     reading_mode, completed, version, session_id, device_id, sequence, updated_at) \
                 VALUES (?, ?, 0, 0, 0, ?, 'scroll', ?, 1, '', '', 0, ?) \
                 ON CONFLICT(user_id, book_id) DO UPDATE SET \
                    completed = excluded.completed, \
                    overall_ratio = CASE WHEN excluded.completed = 1 THEN 1.0 ELSE overall_ratio END, \
                    version = version + 1, updated_at = excluded.updated_at",
                params![user.id, book_id, if payload.completed { 1.0 } else { 0.0 }, done_int, now],
            )?;
        }
        if matches!(kind, "all" | "audio" | "audiobook" | "listening") && book.has_audiobook {
            let total_ms: i64 = conn
                .query_row(
                    "SELECT COALESCE(total_duration_ms, 0) FROM book_audiobooks WHERE book_id = ?",
                    params![book_id],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(0);
            conn.execute(
                "INSERT INTO book_listening_progress \
                    (user_id, book_id, chapter_index, chapter_position_ms, book_position_ms, \
                     playback_rate, completed, version, session_id, device_id, sequence, updated_at) \
                 VALUES (?, ?, 0, 0, ?, 1.0, ?, 1, '', '', 0, ?) \
                 ON CONFLICT(user_id, book_id) DO UPDATE SET \
                    completed = excluded.completed, \
                    book_position_ms = CASE WHEN excluded.completed = 1 THEN ? ELSE book_position_ms END, \
                    version = version + 1, updated_at = excluded.updated_at",
                params![user.id, book_id, if payload.completed { total_ms } else { 0 }, done_int, now, total_ms],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(json!({
        "ok": true,
        "book_id": book_id,
        "kind": kind,
        "completed": payload.completed,
    })))
}

pub async fn get_chapter_progress(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;

    let mut r_stmt = conn.prepare(
        "SELECT spine_index, block_index, char_offset, fraction, completed, legacy \
         FROM book_reading_history WHERE user_id = ? AND book_id = ? ORDER BY spine_index ASC",
    )?;
    let reading: Vec<Value> = r_stmt
        .query_map(params![user.id, book_id], |r| {
            Ok(json!({
                "spine_index": r.get::<_, i64>(0)?,
                "block_index": r.get::<_, i64>(1)?,
                "char_offset": r.get::<_, i64>(2)?,
                "fraction": r.get::<_, f64>(3)?,
                "completed": r.get::<_, i64>(4)? != 0,
                "legacy": r.get::<_, i64>(5)? != 0,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;

    let mut l_stmt = conn.prepare(
        "SELECT sha256, relative_name, start_file_ms, end_file_ms, position_ms, completed, legacy \
         FROM book_listening_history WHERE user_id = ? AND book_id = ?",
    )?;
    let listening: Vec<Value> = l_stmt
        .query_map(params![user.id, book_id], |r| {
            Ok(json!({
                "sha256": r.get::<_, String>(0)?,
                "relative_name": r.get::<_, String>(1)?,
                "start_file_ms": r.get::<_, i64>(2)?,
                "end_file_ms": r.get::<_, i64>(3)?,
                "position_ms": r.get::<_, i64>(4)?,
                "completed": r.get::<_, i64>(5)? != 0,
                "legacy": r.get::<_, i64>(6)? != 0,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;

    Ok(Json(json!({
        "book_id": book_id,
        "reading": reading,
        "listening": listening,
    })))
}

// --- Bookmarks CRUD ---

pub async fn list_bookmarks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let mut stmt = conn.prepare(
        "SELECT id, kind, spine_index, block_index, char_offset, chapter_index, position_ms, \
                excerpt, note, created_at, updated_at \
         FROM book_bookmarks WHERE user_id = ? AND book_id = ? ORDER BY created_at DESC",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![user.id, book_id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "book_id": book_id,
                "kind": r.get::<_, String>(1)?,
                "spine_index": r.get::<_, Option<i64>>(2)?,
                "block_index": r.get::<_, Option<i64>>(3)?,
                "char_offset": r.get::<_, Option<i64>>(4)?,
                "chapter_index": r.get::<_, Option<i64>>(5)?,
                "position_ms": r.get::<_, Option<i64>>(6)?,
                "excerpt": r.get::<_, Option<String>>(7)?,
                "note": r.get::<_, Option<String>>(8)?,
                "created_at": r.get::<_, f64>(9)?,
                "updated_at": r.get::<_, f64>(10)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct BookmarkCreateInput {
    pub kind: String,
    pub spine_index: Option<i64>,
    pub block_index: Option<i64>,
    pub char_offset: Option<i64>,
    pub chapter_index: Option<i64>,
    pub position_ms: Option<i64>,
    pub excerpt: Option<String>,
    pub note: Option<String>,
}

pub async fn create_bookmark(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<BookmarkCreateInput>,
) -> ApiResult<Json<Value>> {
    if !matches!(body.kind.as_str(), "ebook" | "audio") {
        return Err(ApiError::unprocessable("invalid_bookmark_kind"));
    }
    let id = new_id();
    let now = now_f64();
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        conn.execute(
            "INSERT INTO book_bookmarks \
                (id, user_id, book_id, kind, spine_index, block_index, char_offset, \
                 chapter_index, position_ms, excerpt, note, created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            params![
                id,
                user.id,
                book_id,
                body.kind,
                body.spine_index,
                body.block_index,
                body.char_offset,
                body.chapter_index,
                body.position_ms,
                body.excerpt,
                body.note,
                now,
                now
            ],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "id": id,
        "book_id": book_id,
        "kind": body.kind,
        "spine_index": body.spine_index,
        "block_index": body.block_index,
        "char_offset": body.char_offset,
        "chapter_index": body.chapter_index,
        "position_ms": body.position_ms,
        "excerpt": body.excerpt,
        "note": body.note,
        "created_at": now,
        "updated_at": now,
    })))
}

#[derive(Debug, Deserialize)]
pub struct BookmarkUpdateInput {
    pub note: Option<String>,
    pub excerpt: Option<String>,
}

pub async fn update_bookmark(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, identity)): AxumPath<(String, String)>,
    Json(body): Json<BookmarkUpdateInput>,
) -> ApiResult<Json<Value>> {
    let now = now_f64();
    let updated = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let n = conn.execute(
            "UPDATE book_bookmarks SET note = COALESCE(?, note), excerpt = COALESCE(?, excerpt), updated_at = ? \
             WHERE id = ? AND book_id = ? AND user_id = ?",
            params![body.note, body.excerpt, now, identity, book_id, user.id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("bookmark_not_found"));
        }
        conn.query_row(
            "SELECT id, kind, spine_index, block_index, char_offset, chapter_index, position_ms, \
                    excerpt, note, created_at, updated_at \
             FROM book_bookmarks WHERE id = ?",
            params![identity],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "book_id": book_id,
                    "kind": r.get::<_, String>(1)?,
                    "spine_index": r.get::<_, Option<i64>>(2)?,
                    "block_index": r.get::<_, Option<i64>>(3)?,
                    "char_offset": r.get::<_, Option<i64>>(4)?,
                    "chapter_index": r.get::<_, Option<i64>>(5)?,
                    "position_ms": r.get::<_, Option<i64>>(6)?,
                    "excerpt": r.get::<_, Option<String>>(7)?,
                    "note": r.get::<_, Option<String>>(8)?,
                    "created_at": r.get::<_, f64>(9)?,
                    "updated_at": r.get::<_, f64>(10)?,
                }))
            },
        )
        .map_err(ApiError::from)
    })?;
    Ok(Json(updated))
}

pub async fn delete_bookmark(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, identity)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let n = conn.execute(
            "DELETE FROM book_bookmarks WHERE id = ? AND book_id = ? AND user_id = ?",
            params![identity, book_id, user.id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("bookmark_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": identity })))
}

// --- Annotations CRUD ---

pub async fn list_annotations(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let mut stmt = conn.prepare(
        "SELECT id, spine_index, start_block_index, start_char_offset, end_block_index, \
                end_char_offset, selected_text, note, color, created_at, updated_at \
         FROM book_annotations WHERE user_id = ? AND book_id = ? \
         ORDER BY spine_index ASC, start_block_index ASC, start_char_offset ASC",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![user.id, book_id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "book_id": book_id,
                "spine_index": r.get::<_, i64>(1)?,
                "start_block_index": r.get::<_, i64>(2)?,
                "start_char_offset": r.get::<_, i64>(3)?,
                "end_block_index": r.get::<_, i64>(4)?,
                "end_char_offset": r.get::<_, i64>(5)?,
                "selected_text": r.get::<_, String>(6)?,
                "note": r.get::<_, Option<String>>(7)?,
                "color": r.get::<_, String>(8)?,
                "created_at": r.get::<_, f64>(9)?,
                "updated_at": r.get::<_, f64>(10)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct AnnotationCreateInput {
    pub spine_index: i64,
    pub start_block_index: i64,
    pub start_char_offset: i64,
    pub end_block_index: i64,
    pub end_char_offset: i64,
    pub selected_text: String,
    pub note: Option<String>,
    pub color: Option<String>,
}

pub async fn create_annotation(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<AnnotationCreateInput>,
) -> ApiResult<Json<Value>> {
    let color = body.color.unwrap_or_else(|| "amber".to_string());
    if !validate_annotation_color(&color) {
        return Err(ApiError::unprocessable("invalid_annotation_color"));
    }
    let id = new_id();
    let now = now_f64();
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        conn.execute(
            "INSERT INTO book_annotations \
                (id, user_id, book_id, spine_index, start_block_index, start_char_offset, \
                 end_block_index, end_char_offset, selected_text, note, color, created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            params![
                id,
                user.id,
                book_id,
                body.spine_index,
                body.start_block_index,
                body.start_char_offset,
                body.end_block_index,
                body.end_char_offset,
                body.selected_text,
                body.note,
                color,
                now,
                now
            ],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "id": id,
        "book_id": book_id,
        "spine_index": body.spine_index,
        "start_block_index": body.start_block_index,
        "start_char_offset": body.start_char_offset,
        "end_block_index": body.end_block_index,
        "end_char_offset": body.end_char_offset,
        "selected_text": body.selected_text,
        "note": body.note,
        "color": color,
        "created_at": now,
        "updated_at": now,
    })))
}

#[derive(Debug, Deserialize)]
pub struct AnnotationUpdateInput {
    pub note: Option<String>,
    pub color: Option<String>,
}

pub async fn update_annotation(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, identity)): AxumPath<(String, String)>,
    Json(body): Json<AnnotationUpdateInput>,
) -> ApiResult<Json<Value>> {
    if let Some(ref c) = body.color {
        if !validate_annotation_color(c) {
            return Err(ApiError::unprocessable("invalid_annotation_color"));
        }
    }
    let now = now_f64();
    let updated = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let n = conn.execute(
            "UPDATE book_annotations \
             SET note = COALESCE(?, note), color = COALESCE(?, color), updated_at = ? \
             WHERE id = ? AND book_id = ? AND user_id = ?",
            params![body.note, body.color, now, identity, book_id, user.id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("annotation_not_found"));
        }
        conn.query_row(
            "SELECT id, spine_index, start_block_index, start_char_offset, end_block_index, \
                    end_char_offset, selected_text, note, color, created_at, updated_at \
             FROM book_annotations WHERE id = ?",
            params![identity],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "book_id": book_id,
                    "spine_index": r.get::<_, i64>(1)?,
                    "start_block_index": r.get::<_, i64>(2)?,
                    "start_char_offset": r.get::<_, i64>(3)?,
                    "end_block_index": r.get::<_, i64>(4)?,
                    "end_char_offset": r.get::<_, i64>(5)?,
                    "selected_text": r.get::<_, String>(6)?,
                    "note": r.get::<_, Option<String>>(7)?,
                    "color": r.get::<_, String>(8)?,
                    "created_at": r.get::<_, f64>(9)?,
                    "updated_at": r.get::<_, f64>(10)?,
                }))
            },
        )
        .map_err(ApiError::from)
    })?;
    Ok(Json(updated))
}

pub async fn delete_annotation(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, identity)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let n = conn.execute(
            "DELETE FROM book_annotations WHERE id = ? AND book_id = ? AND user_id = ?",
            params![identity, book_id, user.id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("annotation_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": identity })))
}

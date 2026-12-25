//! Cross-book personal note search and user note privacy settings.
//! Matches Python `wildstring/books/notes.py`.

use axum::{
    extract::{Query, State},
    http::HeaderMap,
    Json,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{now_f64, require_client, require_scope, visible_profile, VISIBLE_SQL};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NoteSettings {
    pub sync_recognized_notes: bool,
    pub allow_worker_note_processing: bool,
}

pub fn get_note_settings(conn: &Connection, user_id: &str) -> ApiResult<NoteSettings> {
    let row: Option<(i64, i64)> = conn
        .query_row(
            "SELECT sync_recognized_notes, allow_worker_note_processing \
             FROM user_note_settings WHERE user_id = ?",
            params![user_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    Ok(match row {
        Some((sync, worker)) => NoteSettings {
            sync_recognized_notes: sync != 0,
            allow_worker_note_processing: worker != 0,
        },
        None => NoteSettings {
            sync_recognized_notes: false,
            allow_worker_note_processing: false,
        },
    })
}

fn excerpt_chars(text: &str, needle: &str, radius: usize) -> String {
    let lower = text.to_lowercase();
    if let Some(byte_pos) = lower.find(needle) {
        let prefix_chars = lower[..byte_pos].chars().count();
        let needle_chars = needle.chars().count();
        let chars: Vec<char> = text.chars().collect();
        let start = prefix_chars.saturating_sub(radius);
        let end = (prefix_chars + needle_chars + radius * 2).min(chars.len());
        chars[start..end].iter().collect()
    } else {
        let max_len = radius * 2 + needle.chars().count();
        text.chars().take(max_len).collect()
    }
}

fn escape_like(term: &str) -> String {
    let escaped = term
        .to_lowercase()
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_");
    format!("%{escaped}%")
}

pub async fn get_note_settings_handler(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<NoteSettings>> {
    require_scope(&user, "personal:read")?;
    let conn = state.db.read_conn()?;
    Ok(Json(get_note_settings(&conn, &user.id)?))
}

pub async fn put_note_settings_handler(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Json(body): Json<NoteSettings>,
) -> ApiResult<Json<NoteSettings>> {
    require_client(&headers)?;
    require_scope(&user, "personal:write")?;
    let now = now_f64();
    let sync = if body.sync_recognized_notes {
        1i64
    } else {
        0i64
    };
    let worker = if body.allow_worker_note_processing {
        1i64
    } else {
        0i64
    };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO user_note_settings \
                (user_id, sync_recognized_notes, allow_worker_note_processing, updated_at) \
             VALUES (?, ?, ?, ?) \
             ON CONFLICT(user_id) DO UPDATE SET \
                sync_recognized_notes = excluded.sync_recognized_notes, \
                allow_worker_note_processing = excluded.allow_worker_note_processing, \
                updated_at = excluded.updated_at",
            params![user.id, sync, worker, now],
        )?;
        Ok(())
    })?;
    Ok(Json(body))
}

#[derive(Debug, Deserialize)]
pub struct NoteSearchQuery {
    pub q: String,
    pub library_id: Option<String>,
    pub mode: Option<String>,
    pub limit: Option<usize>,
    pub offset: Option<usize>,
}

fn kind_order(kind: &str) -> u8 {
    match kind {
        "pdf_ink" | "annotation_note" => 0,
        "bookmark" => 1,
        "highlight" => 2,
        _ => 3,
    }
}

pub async fn search_notes(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<NoteSearchQuery>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "books:read")?;
    require_scope(&user, "personal:read")?;

    if query.q.is_empty() || query.q.chars().count() > 200 {
        return Err(ApiError::unprocessable("invalid_query"));
    }
    if let Some(ref mode) = query.mode {
        if !matches!(mode.as_str(), "hybrid" | "keyword") {
            return Err(ApiError::unprocessable("invalid_search_mode"));
        }
    }
    let limit = query.limit.unwrap_or(50);
    if !(1..=100).contains(&limit) {
        return Err(ApiError::unprocessable("invalid_limit"));
    }
    let offset = query.offset.unwrap_or(0);

    let term = query.q.trim();
    if term.is_empty() {
        return Ok(Json(json!({
            "items": [],
            "total": 0,
            "has_more": false,
            "semantic_available": false,
        })));
    }

    let needle = term.to_lowercase();
    let like = escape_like(term);
    let profile = visible_profile(&user);

    let conn = state.db.read_conn()?;
    if let Some(ref lib_id) = query.library_id {
        let visible: Option<i64> = conn
            .query_row(
                &format!("SELECT 1 FROM book_libraries l WHERE l.id = ? AND {VISIBLE_SQL}"),
                params![lib_id, profile, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if visible.is_none() {
            return Err(ApiError::not_found("book_library_not_found"));
        }
    }

    let mut ranked: Vec<(u8, f64, Value)> = Vec::new();

    // 1. Text annotations (notes and highlights)
    {
        let mut stmt = conn.prepare(&format!(
            "SELECT a.id, a.book_id, a.spine_index, a.start_block_index, a.start_char_offset, \
                    a.selected_text, a.note, a.color, a.updated_at, \
                    b.title, b.library_id, e.format, c.title \
             FROM book_annotations a \
             JOIN books b ON b.id = a.book_id \
             JOIN book_libraries l ON l.id = b.library_id \
             LEFT JOIN book_ebooks e ON e.book_id = b.id \
             LEFT JOIN book_ebook_chapters c ON c.book_id = b.id AND c.spine_index = a.spine_index \
             WHERE a.user_id = ? AND {VISIBLE_SQL} AND (? IS NULL OR l.id = ?) \
               AND (LOWER(COALESCE(a.note, '')) LIKE ? ESCAPE '\\' \
                    OR LOWER(COALESCE(a.selected_text, '')) LIKE ? ESCAPE '\\') \
             ORDER BY a.updated_at DESC"
        ))?;
        let rows = stmt.query_map(
            params![
                user.id,
                profile,
                user.id,
                query.library_id,
                query.library_id,
                like,
                like
            ],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<i64>>(2)?,
                    r.get::<_, Option<i64>>(3)?,
                    r.get::<_, Option<i64>>(4)?,
                    r.get::<_, Option<String>>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, Option<String>>(7)?,
                    r.get::<_, f64>(8)?,
                    r.get::<_, String>(9)?,
                    r.get::<_, String>(10)?,
                    r.get::<_, Option<String>>(11)?,
                    r.get::<_, Option<String>>(12)?,
                ))
            },
        )?;
        for row in rows {
            let (
                id,
                book_id,
                spine_index,
                block_index,
                char_offset,
                selected,
                note,
                color,
                updated_at,
                book_title,
                library_id,
                book_format,
                chapter_title,
            ) = row?;
            let note_text = note.unwrap_or_default();
            let selected_text = selected.unwrap_or_default();
            let in_note = note_text.to_lowercase().contains(&needle);
            let source_text = if in_note { &note_text } else { &selected_text };
            let kind = if in_note {
                "annotation_note"
            } else {
                "highlight"
            };
            let val = json!({
                "id": format!("ann:{id}"),
                "kind": kind,
                "match_kind": "exact",
                "book_id": book_id,
                "book_title": book_title,
                "library_id": library_id,
                "book_format": book_format,
                "spine_index": spine_index,
                "block_index": block_index,
                "char_offset": char_offset,
                "chapter_title": chapter_title,
                "page": Value::Null,
                "sha256": Value::Null,
                "ink_version": Value::Null,
                "edited": false,
                "bboxes": Value::Null,
                "color": color,
                "excerpt": excerpt_chars(source_text, &needle, 40),
                "updated_at": updated_at,
            });
            ranked.push((kind_order(kind), updated_at, val));
        }
    }

    // 2. Bookmarks (note / excerpt)
    {
        let mut stmt = conn.prepare(&format!(
            "SELECT m.id, m.book_id, m.spine_index, m.block_index, m.char_offset, \
                    m.excerpt, m.note, m.updated_at, \
                    b.title, b.library_id, e.format, c.title \
             FROM book_bookmarks m \
             JOIN books b ON b.id = m.book_id \
             JOIN book_libraries l ON l.id = b.library_id \
             LEFT JOIN book_ebooks e ON e.book_id = b.id \
             LEFT JOIN book_ebook_chapters c ON c.book_id = b.id AND c.spine_index = m.spine_index \
             WHERE m.user_id = ? AND {VISIBLE_SQL} AND (? IS NULL OR l.id = ?) \
               AND (LOWER(COALESCE(m.note, '')) LIKE ? ESCAPE '\\' \
                    OR LOWER(COALESCE(m.excerpt, '')) LIKE ? ESCAPE '\\') \
             ORDER BY m.updated_at DESC"
        ))?;
        let rows = stmt.query_map(
            params![
                user.id,
                profile,
                user.id,
                query.library_id,
                query.library_id,
                like,
                like
            ],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<i64>>(2)?,
                    r.get::<_, Option<i64>>(3)?,
                    r.get::<_, Option<i64>>(4)?,
                    r.get::<_, Option<String>>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, f64>(7)?,
                    r.get::<_, String>(8)?,
                    r.get::<_, String>(9)?,
                    r.get::<_, Option<String>>(10)?,
                    r.get::<_, Option<String>>(11)?,
                ))
            },
        )?;
        for row in rows {
            let (
                id,
                book_id,
                spine_index,
                block_index,
                char_offset,
                excerpt,
                note,
                updated_at,
                book_title,
                library_id,
                book_format,
                chapter_title,
            ) = row?;
            let note_text = note.unwrap_or_default();
            let excerpt_text = excerpt.unwrap_or_default();
            let source_text = if note_text.to_lowercase().contains(&needle) {
                &note_text
            } else {
                &excerpt_text
            };
            let page = if book_format.as_deref() == Some("pdf") {
                spine_index
            } else {
                None
            };
            let val = json!({
                "id": format!("mark:{id}"),
                "kind": "bookmark",
                "match_kind": "exact",
                "book_id": book_id,
                "book_title": book_title,
                "library_id": library_id,
                "book_format": book_format,
                "spine_index": spine_index,
                "block_index": block_index,
                "char_offset": char_offset,
                "chapter_title": chapter_title,
                "page": page,
                "sha256": Value::Null,
                "ink_version": Value::Null,
                "edited": false,
                "bboxes": Value::Null,
                "color": Value::Null,
                "excerpt": excerpt_chars(source_text, &needle, 40),
                "updated_at": updated_at,
            });
            ranked.push((kind_order("bookmark"), updated_at, val));
        }
    }

    // 3. Synced PDF handwriting notes bound to current edition sha256 and non-empty ink
    {
        let mut stmt = conn.prepare(&format!(
            "SELECT n.book_id, n.sha256, n.page, n.ink_version, \
                    n.recognized_text, n.manual_text, n.bboxes_json, n.updated_at, \
                    b.title, b.library_id \
             FROM book_pdf_ink_notes n \
             JOIN books b ON b.id = n.book_id \
             JOIN book_libraries l ON l.id = b.library_id \
             JOIN book_ebooks e ON e.book_id = n.book_id AND e.format = 'pdf' AND e.sha256 = n.sha256 \
             JOIN book_pdf_ink i ON i.book_id = n.book_id AND i.user_id = n.user_id \
                 AND i.sha256 = n.sha256 AND i.page = n.page AND i.strokes_json != '[]' \
             WHERE n.user_id = ? AND {VISIBLE_SQL} AND (? IS NULL OR l.id = ?) \
               AND LOWER(COALESCE(n.manual_text, n.recognized_text)) LIKE ? ESCAPE '\\' \
             ORDER BY n.updated_at DESC"
        ))?;
        let rows = stmt.query_map(
            params![
                user.id,
                profile,
                user.id,
                query.library_id,
                query.library_id,
                like
            ],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, i64>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, Option<String>>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, f64>(7)?,
                    r.get::<_, String>(8)?,
                    r.get::<_, String>(9)?,
                ))
            },
        )?;
        for row in rows {
            let (
                book_id,
                sha256,
                page,
                ink_version,
                recognized_text,
                manual_text,
                bboxes_json,
                updated_at,
                book_title,
                library_id,
            ) = row?;
            let edited = manual_text.is_some();
            let effective = manual_text.as_deref().unwrap_or(&recognized_text);
            let bboxes: Value = bboxes_json
                .as_deref()
                .and_then(|s| serde_json::from_str::<Value>(s).ok())
                .unwrap_or(Value::Null);
            let val = json!({
                "id": format!("ink:{book_id}:{sha256}:{page}"),
                "kind": "pdf_ink",
                "match_kind": "exact",
                "book_id": book_id,
                "book_title": book_title,
                "library_id": library_id,
                "book_format": "pdf",
                "spine_index": page,
                "block_index": 0,
                "char_offset": 0,
                "chapter_title": Value::Null,
                "page": page,
                "sha256": sha256,
                "ink_version": ink_version,
                "edited": edited,
                "bboxes": bboxes,
                "color": Value::Null,
                "excerpt": excerpt_chars(effective, &needle, 40),
                "updated_at": updated_at,
            });
            ranked.push((kind_order("pdf_ink"), updated_at, val));
        }
    }

    ranked.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal))
    });
    let total = ranked.len();
    let page_items: Vec<Value> = ranked
        .into_iter()
        .skip(offset)
        .take(limit)
        .map(|(_, _, v)| v)
        .collect();
    let has_more = offset + page_items.len() < total;

    Ok(Json(json!({
        "items": page_items,
        "total": total,
        "has_more": has_more,
        "semantic_available": false,
    })))
}

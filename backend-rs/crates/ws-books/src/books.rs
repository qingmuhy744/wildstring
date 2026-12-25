use std::path::{Path, PathBuf};

use axum::{
    body::Body,
    extract::{Multipart, Path as AxumPath, Query, State},
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::{Html, Response},
    Json,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{http_cache::stream_file_range, ApiError, ApiResult, AppState, AuthUser};

use crate::access::{
    new_id, now_f64, public_book_json, require_admin, require_book_row, require_library_access,
    sha256_hex, slugify_segment, visible_profile, VISIBLE_SQL,
};
use crate::epub::{parse_epub_file, read_epub_asset};
use crate::pdf::pdf_metadata_and_page_count;
use crate::txt::parse_txt_bytes;

#[derive(Debug, Deserialize)]
pub struct ListBooksQuery {
    pub library_id: Option<String>,
    pub q: Option<String>,
    pub series: Option<String>,
    pub carrier: Option<String>, // "ebook" | "audiobook" | "both"
    pub progress_status: Option<String>,
    pub limit: Option<i64>,
    pub offset: Option<i64>,
}

pub async fn list_books(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListBooksQuery>,
) -> ApiResult<Json<Value>> {
    let limit = query.limit.unwrap_or(100).clamp(1, 500);
    let offset = query.offset.unwrap_or(0).max(0);
    let conn = state.db.read_conn()?;
    let mut stmt = conn.prepare(&format!(
        "SELECT b.id FROM books b JOIN book_libraries l ON l.id = b.library_id \
         WHERE {VISIBLE_SQL} \
           AND (? IS NULL OR b.library_id = ?) \
           AND (? IS NULL OR b.series_name = ?) \
           AND (? IS NULL OR b.title LIKE '%' || ? || '%' OR b.authors_json LIKE '%' || ? || '%') \
           AND (? IS NULL OR (? = 'ebook' AND b.has_ebook = 1) \
                OR (? = 'audiobook' AND b.has_audiobook = 1) \
                OR (? = 'both' AND b.has_ebook = 1 AND b.has_audiobook = 1)) \
         ORDER BY b.updated_at DESC LIMIT ? OFFSET ?"
    ))?;
    let q_opt = query.q.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let carrier_opt = query
        .carrier
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let ids: Vec<String> = stmt
        .query_map(
            params![
                visible_profile(&user),
                user.id,
                query.library_id,
                query.library_id,
                query.series,
                query.series,
                q_opt,
                q_opt,
                q_opt,
                carrier_opt,
                carrier_opt,
                carrier_opt,
                carrier_opt,
                limit,
                offset,
            ],
            |r| r.get(0),
        )?
        .collect::<Result<Vec<_>, _>>()?;

    let total: i64 = conn.query_row(
        &format!(
            "SELECT COUNT(*) FROM books b JOIN book_libraries l ON l.id = b.library_id \
             WHERE {VISIBLE_SQL} \
               AND (? IS NULL OR b.library_id = ?) \
               AND (? IS NULL OR b.series_name = ?) \
               AND (? IS NULL OR b.title LIKE '%' || ? || '%' OR b.authors_json LIKE '%' || ? || '%') \
               AND (? IS NULL OR (? = 'ebook' AND b.has_ebook = 1) \
                    OR (? = 'audiobook' AND b.has_audiobook = 1) \
                    OR (? = 'both' AND b.has_ebook = 1 AND b.has_audiobook = 1))"
        ),
        params![
            visible_profile(&user),
            user.id,
            query.library_id,
            query.library_id,
            query.series,
            query.series,
            q_opt,
            q_opt,
            q_opt,
            carrier_opt,
            carrier_opt,
            carrier_opt,
            carrier_opt,
        ],
        |r| r.get(0),
    )?;
    let mut items = Vec::with_capacity(ids.len());
    for id in ids {
        if let Ok(item) = public_book_json(&conn, &user, &id) {
            if let Some(ref want_status) = query.progress_status {
                if item.get("progress_status").and_then(|v| v.as_str())
                    != Some(want_status.as_str())
                {
                    continue;
                }
            }
            items.push(item);
        }
    }
    let has_more = (offset + items.len() as i64) < total;
    Ok(Json(json!({
        "items": items,
        "total": total,
        "has_more": has_more,
        "limit": limit,
        "offset": offset,
    })))
}

pub async fn get_book(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let book = public_book_json(&conn, &user, &book_id)?;
    Ok(Json(book))
}

pub async fn delete_book(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        conn.execute("DELETE FROM books WHERE id = ?", params![book_id])?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": book_id })))
}

pub async fn delete_carrier(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, carrier)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        match carrier.as_str() {
            "ebook" => {
                conn.execute(
                    "DELETE FROM book_ebooks WHERE book_id = ?",
                    params![book_id],
                )?;
                conn.execute(
                    "UPDATE books SET has_ebook = 0, updated_at = ? WHERE id = ?",
                    params![now_f64(), book_id],
                )?;
            }
            "audiobook" => {
                conn.execute(
                    "DELETE FROM book_audiobooks WHERE book_id = ?",
                    params![book_id],
                )?;
                conn.execute(
                    "UPDATE books SET has_audiobook = 0, updated_at = ? WHERE id = ?",
                    params![now_f64(), book_id],
                )?;
            }
            _ => return Err(ApiError::bad_request("invalid_carrier")),
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "book_id": book_id, "carrier": carrier }),
    ))
}

#[derive(Debug, Deserialize)]
pub struct BatchBooksInput {
    pub action: String, // "delete" | "set_series" | "clear_series" | "add_tags"
    pub book_ids: Vec<String>,
    pub series_name: Option<String>,
    pub tags: Option<Vec<String>>,
}

pub async fn batch_books(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<BatchBooksInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    let count = state.db.write(|conn| {
        let mut affected = 0usize;
        for id in &body.book_ids {
            if require_book_row(conn, &user, id).is_err() {
                continue;
            }
            match body.action.as_str() {
                "delete" => {
                    affected += conn.execute("DELETE FROM books WHERE id = ?", params![id])?;
                }
                "set_series" => {
                    affected += conn.execute(
                        "UPDATE books SET series_name = ?, series_origin = 'manual', metadata_version = metadata_version + 1, updated_at = ? WHERE id = ?",
                        params![body.series_name, now, id],
                    )?;
                }
                "clear_series" => {
                    affected += conn.execute(
                        "UPDATE books SET series_name = NULL, series_index = NULL, metadata_version = metadata_version + 1, updated_at = ? WHERE id = ?",
                        params![now, id],
                    )?;
                }
                _ => return Err(ApiError::unprocessable("invalid_batch_action")),
            }
        }
        Ok(affected)
    })?;
    Ok(Json(
        json!({ "ok": true, "action": body.action, "affected": count }),
    ))
}

pub async fn list_series(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListBooksQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let mut stmt = conn.prepare(&format!(
        "SELECT b.series_name, COUNT(*), \
                SUM(CASE WHEN b.has_ebook = 1 THEN 1 ELSE 0 END), \
                SUM(CASE WHEN b.has_audiobook = 1 THEN 1 ELSE 0 END), \
                MIN(b.id) \
         FROM books b JOIN book_libraries l ON l.id = b.library_id \
         WHERE {VISIBLE_SQL} AND b.series_name IS NOT NULL AND TRIM(b.series_name) != '' \
           AND (? IS NULL OR b.library_id = ?) \
         GROUP BY b.series_name ORDER BY b.series_name ASC"
    ))?;
    let items: Vec<Value> = stmt
        .query_map(
            params![
                visible_profile(&user),
                user.id,
                query.library_id,
                query.library_id
            ],
            |r| {
                Ok(json!({
                    "entry_kind": "series",
                    "series_name": r.get::<_, String>(0)?,
                    "book_count": r.get::<_, i64>(1)?,
                    "has_ebook": r.get::<_, i64>(2)? > 0,
                    "has_audiobook": r.get::<_, i64>(3)? > 0,
                    "cover_book_id": r.get::<_, Option<String>>(4)?,
                }))
            },
        )?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

pub async fn upload_book(
    State(state): State<AppState>,
    user: AuthUser,
    mut multipart: Multipart,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let mut library_id: Option<String> = None;
    let mut file_name: Option<String> = None;
    let mut file_bytes: Option<Vec<u8>> = None;

    while let Some(field) = multipart
        .next_field()
        .await
        .map_err(|e| ApiError::bad_request(format!("multipart_error: {e}")))?
    {
        match field.name() {
            Some("library_id") => {
                library_id = Some(
                    field
                        .text()
                        .await
                        .map_err(|e| ApiError::bad_request(format!("multipart_text: {e}")))?,
                );
            }
            Some("file") => {
                file_name = field.file_name().map(str::to_string);
                let data = field
                    .bytes()
                    .await
                    .map_err(|e| ApiError::bad_request(format!("multipart_bytes: {e}")))?;
                file_bytes = Some(data.to_vec());
            }
            _ => {}
        }
    }

    let lib_id = library_id.ok_or_else(|| ApiError::unprocessable("missing_library_id"))?;
    let raw_name = file_name.ok_or_else(|| ApiError::unprocessable("missing_file"))?;
    let bytes = file_bytes.ok_or_else(|| ApiError::unprocessable("missing_file_bytes"))?;

    let ext = Path::new(&raw_name)
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default();
    if !matches!(ext.as_str(), "epub" | "txt" | "pdf") {
        return Err(ApiError::unprocessable("unsupported_ebook_format"));
    }

    let managed_root = {
        let conn = state.db.read_conn()?;
        let lib = require_library_access(&conn, &user, &lib_id)?;
        lib["managed_root"].as_str().unwrap_or("").to_string()
    };

    let stem = Path::new(&raw_name)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Untitled")
        .to_string();
    let book_id = new_id();
    let managed_dir = format!("{}-{}", slugify_segment(&stem), &book_id[..8]);
    let dst_dir = PathBuf::from(&managed_root).join(&managed_dir);
    let safe_name = slugify_segment(&raw_name);
    let dst_file = dst_dir.join(&safe_name);
    ws_media::fs::atomic_write(&dst_file, &bytes)?;

    let sha = sha256_hex(&bytes);
    let file_size = bytes.len() as i64;
    let now = now_f64();

    type ChapterMetaRow = (i64, Option<String>, String, i64, i64, i64, i64);
    let (title, authors, chapters_meta, spine_count, total_chars, encoding) = match ext.as_str() {
        "txt" => {
            let parsed = parse_txt_bytes(&bytes, &stem);
            let meta: Vec<ChapterMetaRow> = parsed
                .chapters
                .iter()
                .map(|c| {
                    (
                        c.spine_index as i64,
                        None,
                        c.title.clone(),
                        c.level,
                        c.block_count as i64,
                        c.char_count as i64,
                        c.start_global_char as i64,
                    )
                })
                .collect();
            (
                stem.clone(),
                Vec::new(),
                meta,
                parsed.chapters.len() as i64,
                parsed.total_chars as i64,
                Some(parsed.encoding),
            )
        }
        "epub" => match parse_epub_file(&dst_file, &stem) {
            Ok(parsed) => {
                let meta: Vec<ChapterMetaRow> = parsed
                    .chapters
                    .iter()
                    .map(|c| {
                        (
                            c.spine_index as i64,
                            Some(c.href.clone()),
                            c.title.clone(),
                            c.level,
                            c.block_count as i64,
                            c.char_count as i64,
                            c.start_global_char as i64,
                        )
                    })
                    .collect();
                (
                    parsed.metadata.title.unwrap_or_else(|| stem.clone()),
                    parsed.metadata.authors,
                    meta,
                    parsed.chapters.len() as i64,
                    parsed.total_chars as i64,
                    Some("utf-8".to_string()),
                )
            }
            Err(_) => (stem.clone(), Vec::new(), Vec::new(), 0, 0, None),
        },
        "pdf" => {
            let (pages, p_title, p_author) =
                pdf_metadata_and_page_count(&dst_file).unwrap_or((0, None, None));
            let authors = p_author.into_iter().collect();
            (
                p_title.unwrap_or_else(|| stem.clone()),
                authors,
                Vec::new(),
                pages as i64,
                0,
                None,
            )
        }
        _ => unreachable!(),
    };

    state.db.write(|conn| {
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO books \
                (id, library_id, managed_dir, title, sort_title, authors_json, \
                 has_ebook, has_audiobook, created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, 1, 0, ?, ?)",
            params![
                book_id, lib_id, managed_dir, title, title.to_lowercase(),
                serde_json::to_string(&authors)?, now, now
            ],
        )?;
        let cache_key = format!("{}-{}", &sha[..16], file_size);
        tx.execute(
            "INSERT INTO book_ebooks \
                (id, book_id, format, managed_path, source_path, link_mode, file_size, \
                 sha256, encoding, spine_count, total_chars, cache_key, parsed_at) \
             VALUES (?, ?, ?, ?, NULL, 'managed_only', ?, ?, ?, ?, ?, ?, ?)",
            params![
                new_id(), book_id, ext, dst_file.to_string_lossy().into_owned(),
                file_size, sha, encoding, spine_count, total_chars, cache_key, now
            ],
        )?;
        for (si, href, ch_title, level, bc, cc, start_g) in &chapters_meta {
            tx.execute(
                "INSERT INTO book_ebook_chapters \
                    (book_id, spine_index, href, title, level, block_count, char_count, start_global_char) \
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                params![book_id, si, href, ch_title, level, bc, cc, start_g],
            )?;
        }
        tx.commit()?;
        Ok(())
    })?;

    let conn = state.db.read_conn()?;
    Ok(Json(public_book_json(&conn, &user, &book_id)?))
}

pub async fn attach_ebook(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    mut multipart: Multipart,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let mut file_name: Option<String> = None;
    let mut file_bytes: Option<Vec<u8>> = None;
    while let Some(field) = multipart
        .next_field()
        .await
        .map_err(|e| ApiError::bad_request(format!("multipart_error: {e}")))?
    {
        if field.name() == Some("file") {
            file_name = field.file_name().map(str::to_string);
            let data = field
                .bytes()
                .await
                .map_err(|e| ApiError::bad_request(format!("multipart_bytes: {e}")))?;
            file_bytes = Some(data.to_vec());
        }
    }
    let raw_name = file_name.ok_or_else(|| ApiError::unprocessable("missing_file"))?;
    let bytes = file_bytes.ok_or_else(|| ApiError::unprocessable("missing_file_bytes"))?;
    let ext = Path::new(&raw_name)
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default();
    if !matches!(ext.as_str(), "epub" | "txt" | "pdf") {
        return Err(ApiError::unprocessable("unsupported_ebook_format"));
    }

    let book = {
        let conn = state.db.read_conn()?;
        require_book_row(&conn, &user, &book_id)?
    };
    let dst_file = PathBuf::from(&book.managed_root)
        .join(&book.managed_dir)
        .join(slugify_segment(&raw_name));
    ws_media::fs::atomic_write(&dst_file, &bytes)?;
    let sha = sha256_hex(&bytes);
    let file_size = bytes.len() as i64;
    let cache_key = format!("{}-{}", &sha[..16], file_size);
    let now = now_f64();

    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO book_ebooks \
                (id, book_id, format, managed_path, source_path, link_mode, file_size, \
                 sha256, encoding, spine_count, total_chars, cache_key, parsed_at) \
             VALUES (?, ?, ?, ?, NULL, 'managed_only', ?, ?, NULL, 0, 0, ?, ?) \
             ON CONFLICT(book_id) DO UPDATE SET \
                format = excluded.format, managed_path = excluded.managed_path, \
                file_size = excluded.file_size, sha256 = excluded.sha256, \
                cache_key = excluded.cache_key, parsed_at = excluded.parsed_at",
            params![
                new_id(),
                book_id,
                ext,
                dst_file.to_string_lossy().into_owned(),
                file_size,
                sha,
                cache_key,
                now
            ],
        )?;
        conn.execute(
            "UPDATE books SET has_ebook = 1, updated_at = ? WHERE id = ?",
            params![now, book_id],
        )?;
        Ok(())
    })?;
    let conn = state.db.read_conn()?;
    Ok(Json(public_book_json(&conn, &user, &book_id)?))
}

pub async fn rescan_book(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let book = public_book_json(&conn, &user, &book_id)?;
    Ok(Json(book))
}

#[derive(Debug, Deserialize)]
pub struct PairInput {
    pub target_book_id: String,
}

pub async fn pair_books(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<PairInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    state.db.write(|conn| {
        let primary = require_book_row(conn, &user, &book_id)?;
        let secondary = require_book_row(conn, &user, &body.target_book_id)?;
        if primary.id == secondary.id {
            return Err(ApiError::bad_request("cannot_pair_self"));
        }
        let tx = conn.transaction()?;
        if !primary.has_ebook && secondary.has_ebook {
            tx.execute(
                "UPDATE book_ebooks SET book_id = ? WHERE book_id = ?",
                params![primary.id, secondary.id],
            )?;
            tx.execute(
                "UPDATE books SET has_ebook = 1, updated_at = ? WHERE id = ?",
                params![now, primary.id],
            )?;
        }
        if !primary.has_audiobook && secondary.has_audiobook {
            tx.execute(
                "UPDATE book_audiobooks SET book_id = ? WHERE book_id = ?",
                params![primary.id, secondary.id],
            )?;
            tx.execute(
                "UPDATE books SET has_audiobook = 1, updated_at = ? WHERE id = ?",
                params![now, primary.id],
            )?;
        }
        tx.execute("DELETE FROM books WHERE id = ?", params![secondary.id])?;
        tx.commit()?;
        Ok(())
    })?;
    let conn = state.db.read_conn()?;
    Ok(Json(public_book_json(&conn, &user, &book_id)?))
}

pub async fn split_book(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    let new_book_id = new_id();
    state.db.write(|conn| {
        let book = require_book_row(conn, &user, &book_id)?;
        if !(book.has_ebook && book.has_audiobook) {
            return Err(ApiError::bad_request("book_not_paired"));
        }
        let tx = conn.transaction()?;
        let new_dir = format!("{}-audio", book.managed_dir);
        tx.execute(
            "INSERT INTO books \
                (id, library_id, managed_dir, title, sort_title, authors_json, \
                 has_ebook, has_audiobook, created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, '[]', 0, 1, ?, ?)",
            params![
                new_book_id,
                book.library_id,
                new_dir,
                book.title,
                book.title.to_lowercase(),
                now,
                now
            ],
        )?;
        tx.execute(
            "UPDATE book_audiobooks SET book_id = ? WHERE book_id = ?",
            params![new_book_id, book_id],
        )?;
        tx.execute(
            "UPDATE books SET has_audiobook = 0, updated_at = ? WHERE id = ?",
            params![now, book_id],
        )?;
        tx.commit()?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "ebook_book_id": book_id, "audiobook_book_id": new_book_id }),
    ))
}

// --- Cover ---

pub async fn get_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Response> {
    let cover_path = {
        let conn = state.db.read_conn()?;
        let book = require_book_row(&conn, &user, &book_id)?;
        book.cover_path
            .ok_or_else(|| ApiError::not_found("cover_not_found"))?
    };
    let path = Path::new(&cover_path);
    if !path.is_file() {
        return Err(ApiError::not_found("cover_file_missing"));
    }
    let bytes = tokio::fs::read(path).await?;
    let mime = mime_guess::from_path(path)
        .first_or_octet_stream()
        .to_string();
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, mime)
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

pub async fn upload_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    mut multipart: Multipart,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let mut bytes: Option<Vec<u8>> = None;
    let mut ext = "jpg".to_string();
    while let Some(field) = multipart
        .next_field()
        .await
        .map_err(|e| ApiError::bad_request(format!("multipart_error: {e}")))?
    {
        if field.name() == Some("file") {
            if let Some(fnm) = field.file_name() {
                if let Some(e) = Path::new(fnm).extension().and_then(|s| s.to_str()) {
                    ext = e.to_ascii_lowercase();
                }
            }
            let data = field
                .bytes()
                .await
                .map_err(|e| ApiError::bad_request(format!("multipart_bytes: {e}")))?;
            bytes = Some(data.to_vec());
        }
    }
    let data = bytes.ok_or_else(|| ApiError::unprocessable("missing_cover_file"))?;
    let hash = sha256_hex(&data);
    let book = {
        let conn = state.db.read_conn()?;
        require_book_row(&conn, &user, &book_id)?
    };
    let dst = PathBuf::from(&book.managed_root)
        .join(&book.managed_dir)
        .join(format!("cover.{ext}"));
    ws_media::fs::atomic_write(&dst, &data)?;
    state.db.write(|conn| {
        conn.execute(
            "UPDATE books SET cover_path = ?, cover_hash = ?, updated_at = ? WHERE id = ?",
            params![dst.to_string_lossy().into_owned(), hash, now_f64(), book_id],
        )?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "book_id": book_id, "cover_hash": hash }),
    ))
}

// --- Metadata ---

pub async fn get_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    Ok(Json(public_book_json(&conn, &user, &book_id)?))
}

#[derive(Debug, Deserialize)]
pub struct MetadataPatchInput {
    pub title: Option<String>,
    pub subtitle: Option<String>,
    pub authors: Option<Vec<String>>,
    pub narrators: Option<Vec<String>>,
    pub series_name: Option<String>,
    pub series_index: Option<f64>,
    pub publisher: Option<String>,
    pub published_year: Option<i64>,
    pub language: Option<String>,
    pub isbn10: Option<String>,
    pub isbn13: Option<String>,
    pub description: Option<String>,
    pub tags: Option<Vec<String>>,
    pub locked_fields: Option<Vec<String>>,
}

pub async fn patch_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Json(body): Json<MetadataPatchInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let authors_j = body
            .authors
            .as_ref()
            .map(serde_json::to_string)
            .transpose()?;
        let narrators_j = body
            .narrators
            .as_ref()
            .map(serde_json::to_string)
            .transpose()?;
        let tags_j = body.tags.as_ref().map(serde_json::to_string).transpose()?;
        let locked_j = body
            .locked_fields
            .as_ref()
            .map(serde_json::to_string)
            .transpose()?;
        conn.execute(
            "UPDATE books SET \
                title = COALESCE(?, title), \
                sort_title = COALESCE(?, sort_title), \
                subtitle = COALESCE(?, subtitle), \
                authors_json = COALESCE(?, authors_json), \
                narrators_json = COALESCE(?, narrators_json), \
                series_name = COALESCE(?, series_name), \
                series_index = COALESCE(?, series_index), \
                publisher = COALESCE(?, publisher), \
                published_year = COALESCE(?, published_year), \
                language = COALESCE(?, language), \
                isbn10 = COALESCE(?, isbn10), \
                isbn13 = COALESCE(?, isbn13), \
                description = COALESCE(?, description), \
                tags_json = COALESCE(?, tags_json), \
                locked_fields_json = COALESCE(?, locked_fields_json), \
                metadata_version = metadata_version + 1, updated_at = ? \
             WHERE id = ?",
            params![
                body.title,
                body.title.as_deref().map(str::to_lowercase),
                body.subtitle,
                authors_j,
                narrators_j,
                body.series_name,
                body.series_index,
                body.publisher,
                body.published_year,
                body.language,
                body.isbn10,
                body.isbn13,
                body.description,
                tags_j,
                locked_j,
                now,
                book_id
            ],
        )?;
        Ok(())
    })?;
    let conn = state.db.read_conn()?;
    Ok(Json(public_book_json(&conn, &user, &book_id)?))
}

fn format_book_metadata_sources(itunes: bool, openlibrary: bool, google_books: bool) -> Value {
    let entries = [
        ("itunes", "Apple Books", itunes),
        ("openlibrary", "Open Library", openlibrary),
        ("google_books", "Google Books", google_books),
    ];
    let mut all_sources = Vec::with_capacity(3);
    let mut items = Vec::with_capacity(3);
    for (id, name, enabled) in entries {
        let item = json!({
            "id": id,
            "name": name,
            "kind": "builtin",
            "enabled": enabled,
        });
        if enabled {
            items.push(item.clone());
        }
        all_sources.push(item);
    }
    json!({
        "items": items,
        "all_sources": all_sources,
        "itunes": itunes,
        "openlibrary": openlibrary,
        "google_books": google_books,
    })
}

pub async fn get_metadata_sources(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let row: Option<(i64, i64, i64)> = conn
        .query_row(
            "SELECT itunes, openlibrary, google_books FROM book_metadata_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let (itunes, openlibrary, google_books) = row.unwrap_or((1, 1, 0));
    Ok(Json(format_book_metadata_sources(
        itunes != 0,
        openlibrary != 0,
        google_books != 0,
    )))
}

#[derive(Debug, Deserialize)]
pub struct MetadataSourcesInput {
    pub itunes: Option<bool>,
    pub openlibrary: Option<bool>,
    pub google_books: Option<bool>,
}

pub async fn put_metadata_sources(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<MetadataSourcesInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let (i, o, g) = state.db.write(|conn| {
        let cur: (i64, i64, i64) = conn
            .query_row(
                "SELECT itunes, openlibrary, google_books FROM book_metadata_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?
            .unwrap_or((1, 1, 0));
        let ni = body.itunes.map(|v| if v { 1 } else { 0 }).unwrap_or(cur.0);
        let no = body.openlibrary.map(|v| if v { 1 } else { 0 }).unwrap_or(cur.1);
        let ng = body.google_books.map(|v| if v { 1 } else { 0 }).unwrap_or(cur.2);
        conn.execute(
            "INSERT INTO book_metadata_settings (id, itunes, openlibrary, google_books) \
             VALUES (1, ?, ?, ?) \
             ON CONFLICT(id) DO UPDATE SET itunes = excluded.itunes, openlibrary = excluded.openlibrary, google_books = excluded.google_books",
            params![ni, no, ng],
        )?;
        Ok((ni != 0, no != 0, ng != 0))
    })?;
    Ok(Json(format_book_metadata_sources(i, o, g)))
}

pub async fn search_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let book = require_book_row(&conn, &user, &book_id)?;
    Ok(Json(json!({
        "book_id": book_id,
        "query": book.title,
        "results": [],
    })))
}

// --- Ebook Content Routes ---

pub async fn get_ebook_manifest(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let eb: Option<Value> = conn
        .query_row(
            "SELECT format, file_size, sha256, encoding, spine_count, total_chars, cache_key, parsed_at \
             FROM book_ebooks WHERE book_id = ?",
            params![book_id],
            |r| {
                Ok(json!({
                    "book_id": book_id,
                    "format": r.get::<_, String>(0)?,
                    "file_size": r.get::<_, i64>(1)?,
                    "sha256": r.get::<_, String>(2)?,
                    "encoding": r.get::<_, Option<String>>(3)?,
                    "spine_count": r.get::<_, i64>(4)?,
                    "total_chars": r.get::<_, i64>(5)?,
                    "cache_key": r.get::<_, Option<String>>(6)?,
                    "parsed_at": r.get::<_, Option<f64>>(7)?,
                }))
            },
        )
        .optional()?;
    let Some(mut manifest) = eb else {
        return Err(ApiError::not_found("ebook_not_found"));
    };
    let mut stmt = conn.prepare(
        "SELECT spine_index, href, title, level, block_count, char_count, start_global_char \
         FROM book_ebook_chapters WHERE book_id = ? ORDER BY spine_index ASC",
    )?;
    let chapters: Vec<Value> = stmt
        .query_map(params![book_id], |r| {
            Ok(json!({
                "spine_index": r.get::<_, i64>(0)?,
                "href": r.get::<_, Option<String>>(1)?,
                "title": r.get::<_, String>(2)?,
                "level": r.get::<_, i64>(3)?,
                "block_count": r.get::<_, i64>(4)?,
                "char_count": r.get::<_, i64>(5)?,
                "start_global_char": r.get::<_, i64>(6)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    manifest["chapters"] = Value::Array(chapters);
    Ok(Json(manifest))
}

pub async fn get_ebook_chapter(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, spine_index)): AxumPath<(String, usize)>,
) -> ApiResult<Json<Value>> {
    let (fmt, managed_path, title) = {
        let conn = state.db.read_conn()?;
        let book = require_book_row(&conn, &user, &book_id)?;
        let row: Option<(String, String)> = conn
            .query_row(
                "SELECT format, managed_path FROM book_ebooks WHERE book_id = ?",
                params![book_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((f, p)) = row else {
            return Err(ApiError::not_found("ebook_not_found"));
        };
        (f, p, book.title)
    };
    let path = PathBuf::from(managed_path);
    match fmt.as_str() {
        "txt" => {
            let bytes = tokio::fs::read(&path).await?;
            let parsed = parse_txt_bytes(&bytes, &title);
            let ch = parsed
                .chapters
                .into_iter()
                .find(|c| c.spine_index == spine_index)
                .ok_or_else(|| ApiError::not_found("chapter_not_found"))?;
            Ok(Json(serde_json::to_value(ch)?))
        }
        "epub" => {
            let ch = tokio::task::spawn_blocking(move || {
                let parsed = parse_epub_file(&path, &title)?;
                parsed
                    .chapters
                    .into_iter()
                    .find(|c| c.spine_index == spine_index)
                    .ok_or_else(|| ApiError::not_found("chapter_not_found"))
            })
            .await
            .map_err(|e| ApiError::internal(e.to_string()))??;
            Ok(Json(serde_json::to_value(ch)?))
        }
        _ => Err(ApiError::bad_request("format_does_not_support_chapters")),
    }
}

pub async fn get_ebook_asset(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, asset_path)): AxumPath<(String, String)>,
) -> ApiResult<Response> {
    let (fmt, managed_path) = {
        let conn = state.db.read_conn()?;
        let _book = require_book_row(&conn, &user, &book_id)?;
        conn.query_row(
            "SELECT format, managed_path FROM book_ebooks WHERE book_id = ?",
            params![book_id],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("ebook_not_found"))?
    };
    if fmt != "epub" {
        return Err(ApiError::bad_request("assets_only_supported_for_epub"));
    }
    let path = PathBuf::from(managed_path);
    let (bytes, mime) = tokio::task::spawn_blocking(move || read_epub_asset(&path, &asset_path))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, mime)
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

async fn download_ebook_impl(
    state: AppState,
    user: AuthUser,
    book_id: String,
    headers: HeaderMap,
    head_only: bool,
) -> ApiResult<Response> {
    let (fmt, managed_path, title) = {
        let conn = state.db.read_conn()?;
        let book = require_book_row(&conn, &user, &book_id)?;
        let (f, p): (String, String) = conn
            .query_row(
                "SELECT format, managed_path FROM book_ebooks WHERE book_id = ?",
                params![book_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("ebook_not_found"))?;
        (f, p, book.title)
    };
    let path = Path::new(&managed_path);
    if !path.is_file() {
        return Err(ApiError::not_found("ebook_file_missing"));
    }
    let ct = match fmt.as_str() {
        "epub" => "application/epub+zip",
        "pdf" => "application/pdf",
        "txt" => "text/plain; charset=utf-8",
        _ => "application/octet-stream",
    };
    let mut resp = stream_file_range(path, ct, &headers, head_only).await?;
    let safe_name = format!("{}.{}", slugify_segment(&title), fmt);
    if let Ok(hv) = HeaderValue::from_str(&format!("attachment; filename=\"{safe_name}\"")) {
        resp.headers_mut().insert(header::CONTENT_DISPOSITION, hv);
    }
    Ok(resp)
}

pub async fn download_ebook(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    download_ebook_impl(state, user, book_id, headers, false).await
}

pub async fn head_ebook_download(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    download_ebook_impl(state, user, book_id, headers, true).await
}

#[derive(Debug, Deserialize)]
pub struct EbookSearchQuery {
    pub q: String,
    pub limit: Option<usize>,
}

pub async fn search_ebook(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(book_id): AxumPath<String>,
    Query(query): Query<EbookSearchQuery>,
) -> ApiResult<Json<Value>> {
    let needle = query.q.trim().to_lowercase();
    if needle.is_empty() {
        return Ok(Json(
            json!({ "book_id": book_id, "query": query.q, "results": [] }),
        ));
    }
    let limit = query.limit.unwrap_or(50).clamp(1, 200);
    let (fmt, managed_path, title) = {
        let conn = state.db.read_conn()?;
        let book = require_book_row(&conn, &user, &book_id)?;
        let (f, p): (String, String) = conn
            .query_row(
                "SELECT format, managed_path FROM book_ebooks WHERE book_id = ?",
                params![book_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("ebook_not_found"))?;
        (f, p, book.title)
    };
    let path = PathBuf::from(managed_path);
    let results = tokio::task::spawn_blocking(move || -> ApiResult<Vec<Value>> {
        let mut hits = Vec::new();
        match fmt.as_str() {
            "txt" => {
                let bytes = std::fs::read(&path)?;
                let parsed = parse_txt_bytes(&bytes, &title);
                for ch in parsed.chapters {
                    for b in ch.blocks {
                        if b.text.to_lowercase().contains(&needle) {
                            hits.push(json!({
                                "spine_index": ch.spine_index,
                                "chapter_title": ch.title,
                                "block_index": b.index,
                                "excerpt": b.text.chars().take(240).collect::<String>(),
                            }));
                            if hits.len() >= limit {
                                return Ok(hits);
                            }
                        }
                    }
                }
            }
            "epub" => {
                let parsed = parse_epub_file(&path, &title)?;
                for ch in parsed.chapters {
                    for b in ch.blocks {
                        if b.text.to_lowercase().contains(&needle) {
                            hits.push(json!({
                                "spine_index": ch.spine_index,
                                "chapter_title": ch.title,
                                "block_index": b.index,
                                "excerpt": b.text.chars().take(240).collect::<String>(),
                            }));
                            if hits.len() >= limit {
                                return Ok(hits);
                            }
                        }
                    }
                }
            }
            _ => {}
        }
        Ok(hits)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))??;

    Ok(Json(json!({
        "book_id": book_id,
        "query": query.q,
        "results": results,
    })))
}

pub async fn read_book_page(AxumPath(book_id): AxumPath<String>) -> Html<String> {
    Html(format!(
        "<!doctype html><html><head><meta charset=\"utf-8\"><title>WildString Reader</title></head>\
         <body><div id=\"root\" data-book-id=\"{}\"></div></body></html>",
        book_id.replace('"', "")
    ))
}

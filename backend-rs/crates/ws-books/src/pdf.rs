use std::path::{Path, PathBuf};
use std::process::Command;

use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, StatusCode},
    response::Response,
    Json,
};
use lopdf::Document as PdfDocument;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{require_book_row, validate_sha256_segment};

/// Verify a PDF path is safe to pass to poppler CLI tools (no option injection, exists, regular file).
pub fn safe_pdf_path(path: &Path) -> ApiResult<PathBuf> {
    if !path.is_file() {
        return Err(ApiError::not_found("pdf_file_not_found"));
    }
    let canon = std::fs::canonicalize(path)?;
    let s = canon
        .to_str()
        .ok_or_else(|| ApiError::bad_request("invalid_pdf_path_utf8"))?;
    if s.contains('\0') {
        return Err(ApiError::bad_request("invalid_pdf_path"));
    }
    // Note: poppler commands also receive absolute canonical paths (starting with '/')
    // so they can never be parsed as CLI flags starting with '-'.
    if !s.starts_with('/') {
        return Err(ApiError::bad_request("pdf_path_must_be_absolute"));
    }
    Ok(canon)
}

pub fn pdf_page_count(path: &Path) -> ApiResult<u32> {
    if let Ok(safe) = safe_pdf_path(path) {
        if let Ok(out) = Command::new("pdfinfo").arg(&safe).output() {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                for line in text.lines() {
                    if let Some(rest) = line.strip_prefix("Pages:") {
                        if let Ok(n) = rest.trim().parse::<u32>() {
                            return Ok(n);
                        }
                    }
                }
            }
        }
    }
    // Fallback to lopdf
    let doc = PdfDocument::load(path)
        .map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    Ok(doc.get_pages().len() as u32)
}

pub fn pdf_metadata_and_page_count(path: &Path) -> ApiResult<(u32, Option<String>, Option<String>)> {
    let mut pages = 0u32;
    let mut title = None;
    let mut author = None;

    if let Ok(safe) = safe_pdf_path(path) {
        if let Ok(out) = Command::new("pdfinfo").arg(&safe).output() {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                for line in text.lines() {
                    if let Some(rest) = line.strip_prefix("Pages:") {
                        pages = rest.trim().parse::<u32>().unwrap_or(0);
                    } else if let Some(rest) = line.strip_prefix("Title:") {
                        let t = rest.trim();
                        if !t.is_empty() {
                            title = Some(t.to_string());
                        }
                    } else if let Some(rest) = line.strip_prefix("Author:") {
                        let a = rest.trim();
                        if !a.is_empty() {
                            author = Some(a.to_string());
                        }
                    }
                }
                if pages > 0 {
                    return Ok((pages, title, author));
                }
            }
        }
    }

    let doc = PdfDocument::load(path)
        .map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    pages = doc.get_pages().len() as u32;
    if let Ok(info_ref) = doc.trailer.get(b"Info") {
        if let Ok(info_id) = info_ref.as_reference() {
            if let Ok(info_dict) = doc.get_dictionary(info_id) {
                if let Ok(obj) = info_dict.get(b"Title") {
                    if let Ok(bytes) = obj.as_str() {
                        let s = String::from_utf8_lossy(bytes).trim().to_string();
                        if !s.is_empty() {
                            title = Some(s);
                        }
                    }
                }
                if let Ok(obj) = info_dict.get(b"Author") {
                    if let Ok(bytes) = obj.as_str() {
                        let s = String::from_utf8_lossy(bytes).trim().to_string();
                        if !s.is_empty() {
                            author = Some(s);
                        }
                    }
                }
            }
        }
    }
    Ok((pages, title, author))
}

fn pdf_extract_page_text(path: &Path, page: u32) -> ApiResult<String> {
    if let Ok(safe) = safe_pdf_path(path) {
        let p_str = page.to_string();
        if let Ok(out) = Command::new("pdftotext")
            .args(["-f", &p_str, "-l", &p_str, "-layout"])
            .arg(&safe)
            .arg("-")
            .output()
        {
            if out.status.success() {
                return Ok(String::from_utf8_lossy(&out.stdout).into_owned());
            }
        }
    }
    // Fallback to lopdf
    let doc = PdfDocument::load(path)
        .map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    let text = doc.extract_text(&[page]).unwrap_or_default();
    Ok(text)
}

fn pdf_cache_dir(state: &AppState, sha256: &str) -> PathBuf {
    state.config.cache_dir().join("books_pdf").join(sha256)
}

fn resolve_book_pdf(state: &AppState, user: &AuthUser, book_id: &str, sha256: &str) -> ApiResult<(PathBuf, String)> {
    let sha = validate_sha256_segment(sha256)?;
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, user, book_id)?;
    let row: Option<(String, String, String)> = conn
        .query_row(
            "SELECT format, managed_path, sha256 FROM book_ebooks WHERE book_id = ?",
            params![book_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((fmt, managed_path, db_sha)) = row else {
        return Err(ApiError::not_found("ebook_not_found"));
    };
    if fmt != "pdf" {
        return Err(ApiError::bad_request("ebook_is_not_pdf"));
    }
    if db_sha.to_ascii_lowercase() != sha {
        return Err(ApiError::not_found("pdf_version_mismatch"));
    }
    let path = safe_pdf_path(Path::new(&managed_path))?;
    Ok((path, sha))
}

fn render_pdf_page(
    state: &AppState,
    pdf_path: &Path,
    sha: &str,
    page: u32,
    is_detail: bool,
) -> ApiResult<(Vec<u8>, &'static str)> {
    if page == 0 {
        return Err(ApiError::bad_request("invalid_page_number"));
    }
    let cache_dir = pdf_cache_dir(state, sha);
    std::fs::create_dir_all(&cache_dir)?;

    let (ext, fmt_flag, dpi, content_type) = if is_detail {
        ("png", "-png", "220", "image/png")
    } else {
        ("jpg", "-jpeg", "150", "image/jpeg")
    };
    let cached_file = cache_dir.join(format!("page-{page}-{dpi}.{ext}"));
    if cached_file.is_file() {
        let bytes = std::fs::read(&cached_file)?;
        return Ok((bytes, content_type));
    }

    let safe = safe_pdf_path(pdf_path)?;
    let prefix = cache_dir.join(format!("tmp-{page}-{}-{}", dpi, uuid::Uuid::new_v4()));
    let p_str = page.to_string();
    let status = Command::new("pdftoppm")
        .args([fmt_flag, "-r", dpi, "-f", &p_str, "-l", &p_str, "-singlefile"])
        .arg(&safe)
        .arg(&prefix)
        .status()
        .map_err(|_| ApiError::service_unavailable("pdftoppm_unavailable"))?;
    if !status.success() {
        return Err(ApiError::internal("pdf_render_failed"));
    }
    let rendered = PathBuf::from(format!("{}.{}", prefix.display(), ext));
    if !rendered.is_file() {
        return Err(ApiError::not_found("pdf_page_not_found"));
    }
    std::fs::rename(&rendered, &cached_file)?;
    let bytes = std::fs::read(&cached_file)?;
    Ok((bytes, content_type))
}

pub async fn get_pdf_page_jpg(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, u32)>,
) -> ApiResult<Response> {
    let (pdf_path, sha) = resolve_book_pdf(&state, &user, &book_id, &sha256)?;
    let (bytes, ct) = tokio::task::spawn_blocking(move || render_pdf_page(&state, &pdf_path, &sha, page, false))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, ct)
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

pub async fn get_pdf_detail_png(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, u32)>,
) -> ApiResult<Response> {
    let (pdf_path, sha) = resolve_book_pdf(&state, &user, &book_id, &sha256)?;
    let (bytes, ct) = tokio::task::spawn_blocking(move || render_pdf_page(&state, &pdf_path, &sha, page, true))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, ct)
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

pub async fn get_pdf_page_lines(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, u32)>,
) -> ApiResult<Json<Value>> {
    if page == 0 {
        return Err(ApiError::bad_request("invalid_page_number"));
    }
    let (pdf_path, sha) = resolve_book_pdf(&state, &user, &book_id, &sha256)?;
    let text = tokio::task::spawn_blocking(move || pdf_extract_page_text(&pdf_path, page))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    let lines: Vec<Value> = text
        .lines()
        .enumerate()
        .map(|(idx, line)| {
            json!({
                "index": idx,
                "text": line,
            })
        })
        .collect();
    Ok(Json(json!({
        "book_id": book_id,
        "sha256": sha,
        "page": page,
        "lines": lines,
    })))
}

pub async fn get_pdf_outline(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    let (pdf_path, sha) = resolve_book_pdf(&state, &user, &book_id, &sha256)?;
    let page_count = tokio::task::spawn_blocking(move || pdf_page_count(&pdf_path))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    Ok(Json(json!({
        "book_id": book_id,
        "sha256": sha,
        "page_count": page_count,
        "items": [],
    })))
}

#[derive(Debug, Deserialize)]
pub struct PdfSearchQuery {
    pub q: String,
    pub limit: Option<usize>,
}

pub async fn search_pdf(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
    Query(query): Query<PdfSearchQuery>,
) -> ApiResult<Json<Value>> {
    let needle = query.q.trim().to_lowercase();
    if needle.is_empty() {
        return Ok(Json(json!({ "query": query.q, "results": [] })));
    }
    let limit = query.limit.unwrap_or(50).clamp(1, 200);
    let (pdf_path, sha) = resolve_book_pdf(&state, &user, &book_id, &sha256)?;
    let results = tokio::task::spawn_blocking(move || -> ApiResult<Vec<Value>> {
        let total = pdf_page_count(&pdf_path)?.min(500);
        let mut hits = Vec::new();
        for p in 1..=total {
            if hits.len() >= limit {
                break;
            }
            let text = pdf_extract_page_text(&pdf_path, p).unwrap_or_default();
            for (line_idx, line) in text.lines().enumerate() {
                if line.to_lowercase().contains(&needle) {
                    hits.push(json!({
                        "page": p,
                        "line": line_idx,
                        "excerpt": line.trim().chars().take(240).collect::<String>(),
                    }));
                    if hits.len() >= limit {
                        break;
                    }
                }
            }
        }
        Ok(hits)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))??;
    Ok(Json(json!({
        "book_id": book_id,
        "sha256": sha,
        "query": query.q,
        "results": results,
    })))
}

pub async fn get_pdf_ink(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
) -> ApiResult<Json<Value>> {
    let sha = validate_sha256_segment(&sha256)?;
    if page <= 0 {
        return Err(ApiError::bad_request("invalid_page_number"));
    }
    let conn = state.db.read_conn()?;
    let _book = require_book_row(&conn, &user, &book_id)?;
    let row: Option<(String, i64)> = conn
        .query_row(
            "SELECT strokes_json, version FROM book_pdf_ink \
             WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
            params![book_id, user.id, sha, page],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let (strokes, version) = match row {
        Some((s, v)) => (serde_json::from_str::<Value>(&s).unwrap_or_else(|_| json!([])), v),
        None => (json!([]), 0),
    };
    Ok(Json(json!({
        "book_id": book_id,
        "sha256": sha,
        "page": page,
        "strokes": strokes,
        "version": version,
    })))
}

#[derive(Debug, Deserialize)]
pub struct PdfInkInput {
    pub strokes: Value,
    pub version: Option<i64>,
}

pub async fn put_pdf_ink(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
    Json(body): Json<PdfInkInput>,
) -> ApiResult<Json<Value>> {
    let sha = validate_sha256_segment(&sha256)?;
    if page <= 0 {
        return Err(ApiError::bad_request("invalid_page_number"));
    }
    let strokes_json = serde_json::to_string(&body.strokes)?;
    if strokes_json.len() > 2 * 1024 * 1024 {
        return Err(ApiError::PayloadTooLarge("ink_payload_too_large".to_string()));
    }
    let new_ver = state.db.write(|conn| {
        let _book = require_book_row(conn, &user, &book_id)?;
        let cur_ver: Option<i64> = conn
            .query_row(
                "SELECT version FROM book_pdf_ink \
                 WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                params![book_id, user.id, sha, page],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(expected) = body.version {
            if let Some(actual) = cur_ver {
                if expected != actual {
                    return Err(ApiError::conflict("ink_version_conflict"));
                }
            }
        }
        let next = cur_ver.unwrap_or(0) + 1;
        conn.execute(
            "INSERT INTO book_pdf_ink (book_id, user_id, sha256, page, strokes_json, version) \
             VALUES (?, ?, ?, ?, ?, ?) \
             ON CONFLICT(book_id, user_id, sha256, page) \
             DO UPDATE SET strokes_json = excluded.strokes_json, version = excluded.version",
            params![book_id, user.id, sha, page, strokes_json, next],
        )?;
        Ok(next)
    })?;
    Ok(Json(json!({
        "book_id": book_id,
        "sha256": sha,
        "page": page,
        "strokes": body.strokes,
        "version": new_ver,
    })))
}

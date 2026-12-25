//! Fixed-layout PDF pages, outline, search, text lines, and Google Ink annotations/notes.
//! Matches Python `wildstring/books/pdf.py` and `wildstring/books/pdf_render.py`.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::process::Command;

use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::Response,
    Json,
};
use lopdf::{Dictionary, Document as PdfDocument, Object, ObjectId};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{
    now_f64, require_book_row, require_client, require_scope, validate_sha256_segment,
};
use crate::ink_storage::decode_input_batch;
use crate::notes::get_note_settings;

const MAX_OUTLINE_ENTRIES: usize = 5000;
const MAX_STROKES_PER_PAGE: usize = 512;
const MAX_POINTS_PER_PAGE: usize = 64_000;
const MAX_SEARCH_PAGES: usize = 50;
const MAX_SEARCH_HITS: usize = 100;
const MAX_SEARCH_RECTS: usize = 32;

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
    let doc =
        PdfDocument::load(path).map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    Ok(doc.get_pages().len() as u32)
}

pub fn pdf_metadata_and_page_count(
    path: &Path,
) -> ApiResult<(u32, Option<String>, Option<String>)> {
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

    let doc =
        PdfDocument::load(path).map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    pages = doc.get_pages().len() as u32;
    if let Ok(info_ref) = doc.trailer.get(b"Info") {
        if let Ok(info_id) = info_ref.as_reference() {
            if let Ok(info_dict) = doc.get_dictionary(info_id) {
                if let Ok(obj) = info_dict.get(b"Title") {
                    if let Ok(bytes) = obj.as_str() {
                        let s = decode_pdf_string(bytes).trim().to_string();
                        if !s.is_empty() {
                            title = Some(s);
                        }
                    }
                }
                if let Ok(obj) = info_dict.get(b"Author") {
                    if let Ok(bytes) = obj.as_str() {
                        let s = decode_pdf_string(bytes).trim().to_string();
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

fn decode_pdf_string(bytes: &[u8]) -> String {
    if bytes.len() >= 2 && bytes[0] == 0xfe && bytes[1] == 0xff {
        let u16s: Vec<u16> = bytes[2..]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|c| u16::from_be_bytes([c[0], c[1]]))
            .collect();
        return String::from_utf16_lossy(&u16s);
    }
    if bytes.len() >= 3 && bytes[0] == 0xef && bytes[1] == 0xbb && bytes[2] == 0xbf {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if let Ok(s) = std::str::from_utf8(bytes) {
        return s.to_string();
    }
    // PDFDocEncoding fallback (Latin-1 compatible for printable range).
    bytes.iter().map(|&b| b as char).collect()
}

fn pdf_page_size_pts(path: &Path, page_1based: u32) -> Option<(f64, f64)> {
    let safe = safe_pdf_path(path).ok()?;
    let p_str = page_1based.to_string();
    let out = Command::new("pdfinfo")
        .args(["-f", &p_str, "-l", &p_str])
        .arg(&safe)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        if let Some(rest) = line
            .strip_prefix("Page size:")
            .or_else(|| line.split("size:").nth(1))
        {
            let parts: Vec<&str> = rest.split_whitespace().collect();
            if parts.len() >= 3 && parts[1] == "x" {
                let w = parts[0].parse::<f64>().ok()?;
                let h = parts[2].parse::<f64>().ok()?;
                if w > 0.0 && h > 0.0 {
                    return Some((w, h));
                }
            }
        }
    }
    None
}

fn pdf_extract_page_text(path: &Path, page_1based: u32) -> ApiResult<String> {
    if let Ok(safe) = safe_pdf_path(path) {
        let p_str = page_1based.to_string();
        if let Ok(out) = Command::new("pdftotext")
            .args(["-f", &p_str, "-l", &p_str])
            .arg(&safe)
            .arg("-")
            .output()
        {
            if out.status.success() {
                return Ok(String::from_utf8_lossy(&out.stdout).into_owned());
            }
        }
    }
    let doc =
        PdfDocument::load(path).map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    Ok(doc.extract_text(&[page_1based]).unwrap_or_default())
}

fn pdf_extract_all_pages_text(path: &Path, page_count: u32) -> ApiResult<Vec<String>> {
    if let Ok(safe) = safe_pdf_path(path) {
        if let Ok(out) = Command::new("pdftotext").arg(&safe).arg("-").output() {
            if out.status.success() {
                let full = String::from_utf8_lossy(&out.stdout);
                let mut pages: Vec<String> = full.split('\x0c').map(str::to_string).collect();
                if pages.last().is_some_and(|s| s.is_empty()) && pages.len() > page_count as usize {
                    pages.pop();
                }
                while pages.len() < page_count as usize {
                    pages.push(String::new());
                }
                pages.truncate(page_count as usize);
                return Ok(pages);
            }
        }
    }
    let doc =
        PdfDocument::load(path).map_err(|e| ApiError::bad_request(format!("invalid_pdf: {e}")))?;
    let mut pages = Vec::with_capacity(page_count as usize);
    for p in 1..=page_count {
        pages.push(doc.extract_text(&[p]).unwrap_or_default());
    }
    Ok(pages)
}

fn pdf_cache_dir(state: &AppState, sha256: &str) -> PathBuf {
    state.config.cache_dir().join("books_pdf").join(sha256)
}

fn pdf_text_cache_path(state: &AppState, sha256: &str) -> PathBuf {
    state
        .config
        .data_dir
        .join("book_cache")
        .join("pdf-text")
        .join(format!("{sha256}.json"))
}

/// Verify book visibility and that the PDF edition (`format='pdf'`, `sha256`, `0 <= page < spine_count`) matches.
fn require_pdf_document(
    conn: &Connection,
    user: &AuthUser,
    book_id: &str,
    sha256: &str,
    page: i64,
) -> ApiResult<(String, String, i64)> {
    let sha = validate_sha256_segment(sha256)?;
    let _book = require_book_row(conn, user, book_id)?;
    let row: Option<(String, i64)> = conn
        .query_row(
            "SELECT managed_path, spine_count FROM book_ebooks \
             WHERE book_id = ? AND format = 'pdf' AND sha256 = ? AND ? BETWEEN 0 AND spine_count - 1",
            params![book_id, sha, page],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((managed_path, spine_count)) = row else {
        return Err(ApiError::not_found("book_chapter_not_found"));
    };
    Ok((managed_path, sha, spine_count))
}

fn resolve_book_pdf(
    state: &AppState,
    user: &AuthUser,
    book_id: &str,
    sha256: &str,
    page: i64,
) -> ApiResult<(PathBuf, String, i64)> {
    let conn = state.db.read_conn()?;
    let (managed_path, sha, spine_count) =
        require_pdf_document(&conn, user, book_id, sha256, page)?;
    let path = safe_pdf_path(Path::new(&managed_path))?;
    Ok((path, sha, spine_count))
}

fn render_pdf_preview(
    state: &AppState,
    pdf_path: &Path,
    sha: &str,
    page_0based: u32,
) -> ApiResult<Vec<u8>> {
    let cache_dir = pdf_cache_dir(state, sha);
    std::fs::create_dir_all(&cache_dir)?;
    let cached_file = cache_dir.join(format!("page-{page_0based}.jpg"));
    if cached_file.is_file() {
        return Ok(std::fs::read(&cached_file)?);
    }
    let page_1based = page_0based + 1;
    let safe = safe_pdf_path(pdf_path)?;
    let prefix = cache_dir.join(format!("tmp-{page_0based}-{}", uuid::Uuid::new_v4()));
    let p_str = page_1based.to_string();
    let status = Command::new("pdftoppm")
        .args([
            "-jpeg",
            "-scale-to",
            "2304",
            "-f",
            &p_str,
            "-l",
            &p_str,
            "-singlefile",
        ])
        .arg(&safe)
        .arg(&prefix)
        .status()
        .map_err(|_| ApiError::service_unavailable("pdftoppm_unavailable"))?;
    if !status.success() {
        return Err(ApiError::unprocessable("ebook_invalid"));
    }
    let rendered = PathBuf::from(format!("{}.jpg", prefix.display()));
    if !rendered.is_file() {
        return Err(ApiError::not_found("book_chapter_not_found"));
    }
    std::fs::rename(&rendered, &cached_file)?;
    Ok(std::fs::read(&cached_file)?)
}

fn render_pdf_detail_cropped(
    pdf_path: &Path,
    page_0based: u32,
    edge: u32,
    left: f64,
    top: f64,
    right: f64,
    bottom: f64,
) -> ApiResult<Vec<u8>> {
    if !(1..=24576).contains(&edge)
        || !(0.0..=1.0).contains(&left)
        || !(0.0..=1.0).contains(&top)
        || !(0.0..=1.0).contains(&right)
        || !(0.0..=1.0).contains(&bottom)
        || right <= left
        || bottom <= top
    {
        return Err(ApiError::unprocessable("invalid_crop_region"));
    }
    let page_1based = page_0based + 1;
    let (pw, ph) = pdf_page_size_pts(pdf_path, page_1based).unwrap_or((612.0, 792.0));
    let scale = edge as f64 / pw.max(ph);
    let dpi = (scale * 72.0).max(1.0);
    let full_w = pw * scale;
    let full_h = ph * scale;
    let crop_x = (left * full_w).floor().max(0.0) as u32;
    let crop_y = (top * full_h).floor().max(0.0) as u32;
    let crop_w = ((right - left) * full_w).ceil().max(1.0) as u32;
    let crop_h = ((bottom - top) * full_h).ceil().max(1.0) as u32;
    if crop_w > 4096 || crop_h > 4096 || (crop_w as u64) * (crop_h as u64) > 12_000_000 {
        return Err(ApiError::unprocessable("crop_region_too_large"));
    }

    let safe = safe_pdf_path(pdf_path)?;
    let tmp_dir = tempfile::tempdir()?;
    let prefix = tmp_dir.path().join("detail");
    let p_str = page_1based.to_string();
    let dpi_str = format!("{dpi:.3}");
    let status = Command::new("pdftoppm")
        .args([
            "-png",
            "-r",
            &dpi_str,
            "-f",
            &p_str,
            "-l",
            &p_str,
            "-x",
            &crop_x.to_string(),
            "-y",
            &crop_y.to_string(),
            "-W",
            &crop_w.to_string(),
            "-H",
            &crop_h.to_string(),
            "-singlefile",
        ])
        .arg(&safe)
        .arg(&prefix)
        .status()
        .map_err(|_| ApiError::service_unavailable("pdftoppm_unavailable"))?;
    if !status.success() {
        return Err(ApiError::unprocessable("ebook_invalid"));
    }
    let rendered = PathBuf::from(format!("{}.png", prefix.display()));
    Ok(std::fs::read(&rendered)?)
}

pub async fn get_pdf_page_jpg(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
) -> ApiResult<Response> {
    require_scope(&user, "books:read")?;
    let (pdf_path, sha, _) = resolve_book_pdf(&state, &user, &book_id, &sha256, page)?;
    let bytes = tokio::task::spawn_blocking(move || {
        render_pdf_preview(&state, &pdf_path, &sha, page as u32)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))??;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "image/jpeg")
        .header(header::CACHE_CONTROL, "private, no-store")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

#[derive(Debug, Deserialize)]
pub struct DetailQuery {
    pub edge: Option<u32>,
    pub left: Option<f64>,
    pub top: Option<f64>,
    pub right: Option<f64>,
    pub bottom: Option<f64>,
}

pub async fn get_pdf_detail_png(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
    Query(query): Query<DetailQuery>,
) -> ApiResult<Response> {
    require_scope(&user, "books:read")?;
    let (pdf_path, _, _) = resolve_book_pdf(&state, &user, &book_id, &sha256, page)?;
    let edge = query.edge.unwrap_or(2048);
    let left = query.left.unwrap_or(0.0);
    let top = query.top.unwrap_or(0.0);
    let right = query.right.unwrap_or(1.0);
    let bottom = query.bottom.unwrap_or(1.0);
    let bytes = tokio::task::spawn_blocking(move || {
        render_pdf_detail_cropped(&pdf_path, page as u32, edge, left, top, right, bottom)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))??;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "image/png")
        .header(header::CACHE_CONTROL, "private, no-store")
        .body(Body::from(bytes))
        .map_err(|e| ApiError::internal(e.to_string()))
}

/// Extract normalized `[x0, y0, x1, y1]` text line rectangles using `pdftotext -bbox-layout`.
/// Never returns text, matching Python `pdf_render.text_lines`.
fn extract_page_line_rects(pdf_path: &Path, page_0based: u32) -> Vec<[f64; 4]> {
    let Ok(safe) = safe_pdf_path(pdf_path) else {
        return Vec::new();
    };
    let p_str = (page_0based + 1).to_string();
    let Ok(out) = Command::new("pdftotext")
        .args(["-f", &p_str, "-l", &p_str, "-bbox-layout"])
        .arg(&safe)
        .arg("-")
        .output()
    else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let xml = String::from_utf8_lossy(&out.stdout);
    let Ok(doc) = roxmltree::Document::parse(&xml) else {
        return Vec::new();
    };
    let mut bounds: Vec<[f64; 4]> = Vec::new();
    for page_node in doc.descendants().filter(|n| n.has_tag_name("page")) {
        let pw = page_node
            .attribute("width")
            .and_then(|v| v.parse::<f64>().ok())
            .unwrap_or(0.0);
        let ph = page_node
            .attribute("height")
            .and_then(|v| v.parse::<f64>().ok())
            .unwrap_or(0.0);
        if pw <= 0.0 || ph <= 0.0 {
            continue;
        }
        for line in page_node.descendants().filter(|n| n.has_tag_name("line")) {
            if bounds.len() >= 4096 {
                break;
            }
            let (Some(x0), Some(y0), Some(x1), Some(y1)) = (
                line.attribute("xMin").and_then(|v| v.parse::<f64>().ok()),
                line.attribute("yMin").and_then(|v| v.parse::<f64>().ok()),
                line.attribute("xMax").and_then(|v| v.parse::<f64>().ok()),
                line.attribute("yMax").and_then(|v| v.parse::<f64>().ok()),
            ) else {
                continue;
            };
            let nx0 = (x0 / pw).clamp(0.0, 1.0);
            let ny0 = (y0 / ph).clamp(0.0, 1.0);
            let nx1 = (x1 / pw).clamp(0.0, 1.0);
            let ny1 = (y1 / ph).clamp(0.0, 1.0);
            if !(nx0 < nx1 && ny0 < ny1) {
                continue;
            }
            if let Some(last) = bounds.last_mut() {
                let overlap = last[3].min(ny1) - last[1].max(ny0);
                let gap = (last[0] - nx1).max(nx0 - last[2]) * pw;
                let line_h = (ny1 - ny0).min(last[3] - last[1]);
                if overlap >= 0.5 * line_h && gap < 0.8 * (last[3] - last[1]) * ph {
                    last[0] = last[0].min(nx0);
                    last[1] = last[1].min(ny0);
                    last[2] = last[2].max(nx1);
                    last[3] = last[3].max(ny1);
                    continue;
                }
            }
            bounds.push([nx0, ny0, nx1, ny1]);
        }
    }
    bounds
}

pub async fn get_pdf_page_lines(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
) -> ApiResult<Response> {
    require_scope(&user, "books:read")?;
    let (pdf_path, _, _) = resolve_book_pdf(&state, &user, &book_id, &sha256, page)?;
    let bounds =
        tokio::task::spawn_blocking(move || extract_page_line_rects(&pdf_path, page as u32))
            .await
            .map_err(|e| ApiError::internal(e.to_string()))?;
    let body = serde_json::to_vec(&bounds)?;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "private, no-store")
        .body(Body::from(body))
        .map_err(|e| ApiError::internal(e.to_string()))
}

// --- Real PDF Outline Extraction via lopdf ---

fn resolve_named_dest_map(doc: &PdfDocument) -> HashMap<Vec<u8>, Object> {
    let mut map = HashMap::new();
    let Ok(catalog) = doc.catalog() else {
        return map;
    };
    // /Dests dictionary in catalog (PDF 1.1)
    if let Ok(dests_obj) = catalog.get(b"Dests") {
        if let Ok(dict) = deref_dict(doc, dests_obj) {
            for (k, v) in dict.iter() {
                map.insert(k.clone(), v.clone());
            }
        }
    }
    // /Names -> /Dests name tree (PDF 1.2+)
    if let Ok(names_obj) = catalog.get(b"Names") {
        if let Ok(names_dict) = deref_dict(doc, names_obj) {
            if let Ok(dests_tree) = names_dict.get(b"Dests") {
                collect_name_tree(doc, dests_tree, &mut map, &mut HashSet::new());
            }
        }
    }
    map
}

fn collect_name_tree(
    doc: &PdfDocument,
    node_obj: &Object,
    out: &mut HashMap<Vec<u8>, Object>,
    visited: &mut HashSet<ObjectId>,
) {
    if let Ok(id) = node_obj.as_reference() {
        if !visited.insert(id) {
            return;
        }
    }
    let Ok(dict) = deref_dict(doc, node_obj) else {
        return;
    };
    if let Some(names_arr) = dict
        .get(b"Names")
        .ok()
        .and_then(|o| deref_array(doc, o).ok())
    {
        for pair in names_arr.as_chunks::<2>().0 {
            if let Ok(key) = pair[0].as_str() {
                out.insert(key.to_vec(), pair[1].clone());
            }
        }
    }
    if let Some(kids) = dict
        .get(b"Kids")
        .ok()
        .and_then(|o| deref_array(doc, o).ok())
    {
        for kid in kids {
            collect_name_tree(doc, kid, out, visited);
        }
    }
}

fn deref_dict<'a>(doc: &'a PdfDocument, obj: &'a Object) -> Result<&'a Dictionary, ()> {
    match obj {
        Object::Dictionary(d) => Ok(d),
        Object::Reference(id) => doc.get_dictionary(*id).map_err(|_| ()),
        _ => Err(()),
    }
}

fn deref_array<'a>(doc: &'a PdfDocument, obj: &'a Object) -> Result<&'a Vec<Object>, ()> {
    match obj {
        Object::Array(a) => Ok(a),
        Object::Reference(id) => doc
            .get_object(*id)
            .ok()
            .and_then(|o| o.as_array().ok())
            .ok_or(()),
        _ => Err(()),
    }
}

fn resolve_dest_page_index(
    doc: &PdfDocument,
    dest_obj: &Object,
    page_id_to_index: &HashMap<ObjectId, usize>,
    named_dests: &HashMap<Vec<u8>, Object>,
    depth: u8,
) -> Option<usize> {
    if depth > 4 {
        return None;
    }
    let resolved = match dest_obj {
        Object::Reference(id) => doc.get_object(*id).ok()?,
        other => other,
    };
    match resolved {
        Object::Array(arr) => {
            let first = arr.first()?;
            if let Ok(page_id) = first.as_reference() {
                return page_id_to_index.get(&page_id).copied();
            }
            None
        }
        Object::Dictionary(dict) => {
            let d = dict.get(b"D").ok()?;
            resolve_dest_page_index(doc, d, page_id_to_index, named_dests, depth + 1)
        }
        Object::String(bytes, _) | Object::Name(bytes) => {
            let target = named_dests.get(bytes)?;
            resolve_dest_page_index(doc, target, page_id_to_index, named_dests, depth + 1)
        }
        _ => None,
    }
}

fn walk_outline_node(
    doc: &PdfDocument,
    first_id: ObjectId,
    level: usize,
    page_id_to_index: &HashMap<ObjectId, usize>,
    named_dests: &HashMap<Vec<u8>, Object>,
    visited: &mut HashSet<ObjectId>,
    entries: &mut Vec<Value>,
) {
    let mut cur = Some(first_id);
    while let Some(id) = cur {
        if entries.len() >= MAX_OUTLINE_ENTRIES || !visited.insert(id) {
            break;
        }
        let Ok(dict) = doc.get_dictionary(id) else {
            break;
        };
        let raw_title = dict
            .get(b"Title")
            .ok()
            .and_then(|o| match o {
                Object::String(b, _) => Some(decode_pdf_string(b)),
                Object::Reference(r) => doc
                    .get_object(*r)
                    .ok()
                    .and_then(|ro| ro.as_str().ok())
                    .map(decode_pdf_string),
                _ => None,
            })
            .unwrap_or_default();
        let title = raw_title.split_whitespace().collect::<Vec<_>>().join(" ");

        let mut spine_index: Option<usize> = None;
        if let Ok(dest) = dict.get(b"Dest") {
            spine_index = resolve_dest_page_index(doc, dest, page_id_to_index, named_dests, 0);
        } else if let Ok(action) = dict.get(b"A") {
            if let Ok(action_dict) = deref_dict(doc, action) {
                let action_type = action_dict
                    .get(b"S")
                    .ok()
                    .and_then(|s| s.as_name().ok())
                    .unwrap_or(b"");
                // Only allow internal GoTo actions; never execute external actions (URI/Launch/etc.).
                if action_type == b"GoTo" {
                    if let Ok(d) = action_dict.get(b"D") {
                        spine_index =
                            resolve_dest_page_index(doc, d, page_id_to_index, named_dests, 0);
                    }
                }
            }
        }

        if !title.is_empty() {
            if let Some(idx) = spine_index {
                entries.push(json!({
                    "title": title,
                    "level": level,
                    "spine_index": idx,
                }));
            }
        }

        if let Ok(child_ref) = dict.get(b"First").and_then(|o| o.as_reference()) {
            walk_outline_node(
                doc,
                child_ref,
                level + 1,
                page_id_to_index,
                named_dests,
                visited,
                entries,
            );
        }

        cur = dict.get(b"Next").ok().and_then(|o| o.as_reference().ok());
    }
}

pub fn extract_pdf_outline(path: &Path) -> ApiResult<Vec<Value>> {
    let doc = PdfDocument::load(path)
        .map_err(|e| ApiError::unprocessable(format!("ebook_invalid: {e}")))?;
    let pages = doc.get_pages();
    let page_id_to_index: HashMap<ObjectId, usize> = pages
        .into_iter()
        .enumerate()
        .map(|(idx, (_, obj_id))| (obj_id, idx))
        .collect();
    let Ok(catalog) = doc.catalog() else {
        return Ok(Vec::new());
    };
    let Ok(outlines_ref) = catalog.get(b"Outlines").and_then(|o| o.as_reference()) else {
        return Ok(Vec::new());
    };
    let Ok(outlines_dict) = doc.get_dictionary(outlines_ref) else {
        return Ok(Vec::new());
    };
    let Ok(first_ref) = outlines_dict.get(b"First").and_then(|o| o.as_reference()) else {
        return Ok(Vec::new());
    };
    let named_dests = resolve_named_dest_map(&doc);
    let mut visited = HashSet::new();
    let mut entries = Vec::new();
    walk_outline_node(
        &doc,
        first_ref,
        0,
        &page_id_to_index,
        &named_dests,
        &mut visited,
        &mut entries,
    );
    Ok(entries)
}

pub async fn get_pdf_outline(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
) -> ApiResult<Response> {
    require_scope(&user, "books:read")?;
    let (pdf_path, _, _) = resolve_book_pdf(&state, &user, &book_id, &sha256, 0)?;
    let entries = tokio::task::spawn_blocking(move || extract_pdf_outline(&pdf_path))
        .await
        .map_err(|e| ApiError::internal(e.to_string()))??;
    let body = serde_json::to_vec(&entries)?;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "private, no-store")
        .body(Body::from(body))
        .map_err(|e| ApiError::internal(e.to_string()))
}

// --- Real PDF Search with disk text cache & bbox rects ---

fn load_or_extract_pdf_text(
    state: &AppState,
    pdf_path: &Path,
    sha: &str,
    spine_count: u32,
) -> ApiResult<Vec<String>> {
    let cache_path = pdf_text_cache_path(state, sha);
    if cache_path.is_file() {
        if let Ok(content) = std::fs::read_to_string(&cache_path) {
            if let Ok(cached) = serde_json::from_str::<Vec<String>>(&content) {
                return Ok(cached);
            }
        }
    }
    let pages = pdf_extract_all_pages_text(pdf_path, spine_count)?;
    if let Some(parent) = cache_path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp = cache_path.with_extension("tmp");
    if let Ok(serialized) = serde_json::to_string(&pages) {
        if std::fs::write(&tmp, serialized).is_ok() {
            let _ = std::fs::rename(&tmp, &cache_path);
        }
    }
    Ok(pages)
}

fn find_word_rects_on_page(
    pdf_path: &Path,
    page_0based: usize,
    needle_lower: &str,
) -> Vec<[f64; 4]> {
    let Ok(safe) = safe_pdf_path(pdf_path) else {
        return Vec::new();
    };
    let p_str = (page_0based + 1).to_string();
    let Ok(out) = Command::new("pdftotext")
        .args(["-f", &p_str, "-l", &p_str, "-bbox"])
        .arg(&safe)
        .arg("-")
        .output()
    else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let xml = String::from_utf8_lossy(&out.stdout);
    let Ok(doc) = roxmltree::Document::parse(&xml) else {
        return Vec::new();
    };
    let tokens: Vec<&str> = needle_lower.split_whitespace().collect();
    if tokens.is_empty() {
        return Vec::new();
    }
    let mut rects = Vec::new();
    for page_node in doc.descendants().filter(|n| n.has_tag_name("page")) {
        let pw = page_node
            .attribute("width")
            .and_then(|v| v.parse::<f64>().ok())
            .unwrap_or(0.0);
        let ph = page_node
            .attribute("height")
            .and_then(|v| v.parse::<f64>().ok())
            .unwrap_or(0.0);
        if pw <= 0.0 || ph <= 0.0 {
            continue;
        }
        let words: Vec<(String, [f64; 4])> = page_node
            .descendants()
            .filter(|n| n.has_tag_name("word"))
            .filter_map(|w| {
                let text = w.text()?.to_lowercase();
                let x0 = (w.attribute("xMin")?.parse::<f64>().ok()? / pw).clamp(0.0, 1.0);
                let y0 = (w.attribute("yMin")?.parse::<f64>().ok()? / ph).clamp(0.0, 1.0);
                let x1 = (w.attribute("xMax")?.parse::<f64>().ok()? / pw).clamp(0.0, 1.0);
                let y1 = (w.attribute("yMax")?.parse::<f64>().ok()? / ph).clamp(0.0, 1.0);
                let r = [
                    (x0 * 100000.0).round() / 100000.0,
                    (y0 * 100000.0).round() / 100000.0,
                    (x1 * 100000.0).round() / 100000.0,
                    (y1 * 100000.0).round() / 100000.0,
                ];
                Some((text, r))
            })
            .collect();
        for (i, (wt, wr)) in words.iter().enumerate() {
            if rects.len() >= MAX_SEARCH_RECTS {
                break;
            }
            if tokens.len() == 1 {
                if wt.contains(tokens[0]) {
                    rects.push(*wr);
                }
            } else if i + tokens.len() <= words.len() {
                let matched = tokens
                    .iter()
                    .enumerate()
                    .all(|(k, tok)| words[i + k].0.contains(tok));
                if matched {
                    for k in 0..tokens.len() {
                        if rects.len() >= MAX_SEARCH_RECTS {
                            break;
                        }
                        rects.push(words[i + k].1);
                    }
                }
            }
        }
    }
    rects
}

#[derive(Debug, Deserialize)]
pub struct PdfSearchQuery {
    pub q: String,
}

pub async fn search_pdf(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
    Query(query): Query<PdfSearchQuery>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "books:read")?;
    if query.q.is_empty() || query.q.chars().count() > 200 {
        return Err(ApiError::unprocessable("invalid_query"));
    }
    let term = query.q.trim().to_string();
    let (pdf_path, sha, spine_count) = resolve_book_pdf(&state, &user, &book_id, &sha256, 0)?;
    if term.is_empty() {
        return Ok(Json(json!({ "items": [] })));
    }
    let needle = term.to_lowercase();
    let hits = tokio::task::spawn_blocking(move || -> ApiResult<Vec<Value>> {
        let pages = load_or_extract_pdf_text(&state, &pdf_path, &sha, spine_count as u32)?;
        let matching_pages: Vec<usize> = pages
            .iter()
            .enumerate()
            .filter(|(_, text)| !text.is_empty() && text.to_lowercase().contains(&needle))
            .map(|(i, _)| i)
            .take(MAX_SEARCH_PAGES)
            .collect();
        let mut results = Vec::new();
        for page_idx in matching_pages {
            if results.len() >= MAX_SEARCH_HITS {
                break;
            }
            let text = &pages[page_idx];
            let lower = text.to_lowercase();
            let rects = find_word_rects_on_page(&pdf_path, page_idx, &needle);
            let mut search_from = 0usize;
            while results.len() < MAX_SEARCH_HITS {
                let Some(rel) = lower[search_from..].find(&needle) else {
                    break;
                };
                let byte_pos = search_from + rel;
                let char_pos = lower[..byte_pos].chars().count();
                let needle_chars = needle.chars().count();
                let chars: Vec<char> = text.chars().collect();
                let ctx_start = char_pos.saturating_sub(35);
                let ctx_end = (char_pos + needle_chars + 55).min(chars.len());
                let raw_excerpt: String = chars[ctx_start..ctx_end].iter().collect();
                let excerpt = raw_excerpt.split_whitespace().collect::<Vec<_>>().join(" ");
                results.push(json!({
                    "page": page_idx,
                    "excerpt": excerpt,
                    "rects": rects,
                }));
                search_from = byte_pos + needle.len().max(1);
                if search_from >= lower.len() {
                    break;
                }
            }
        }
        Ok(results)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))??;

    Ok(Json(json!({ "items": hits })))
}

// --- Google Ink Storage, Ink Pages & Ink Notes ---

fn serialize_note_row(
    page: i64,
    language: String,
    ink_version: i64,
    recognized_text: String,
    manual_text: Option<String>,
    bboxes_json: Option<String>,
    updated_at: f64,
) -> Value {
    let edited = manual_text.is_some();
    let effective = manual_text
        .as_deref()
        .unwrap_or(&recognized_text)
        .to_string();
    let bboxes: Value = bboxes_json
        .as_deref()
        .and_then(|s| serde_json::from_str::<Value>(s).ok())
        .unwrap_or(Value::Null);
    json!({
        "page": page,
        "language": language,
        "ink_version": ink_version,
        "recognized_text": recognized_text,
        "manual_text": manual_text,
        "effective_text": effective,
        "edited": edited,
        "bboxes": bboxes,
        "updated_at": updated_at,
    })
}

pub async fn get_ink_pages(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
) -> ApiResult<Json<Vec<Value>>> {
    require_scope(&user, "personal:read")?;
    let conn = state.db.read_conn()?;
    let (_, sha, _) = require_pdf_document(&conn, &user, &book_id, &sha256, 0)?;
    let mut stmt = conn.prepare(
        "SELECT page, version, json_array_length(strokes_json) AS count \
         FROM book_pdf_ink \
         WHERE book_id = ? AND user_id = ? AND sha256 = ? AND strokes_json != '[]' \
         ORDER BY page",
    )?;
    let rows = stmt
        .query_map(params![book_id, user.id, sha], |r| {
            Ok(json!({
                "page": r.get::<_, i64>(0)?,
                "version": r.get::<_, i64>(1)?,
                "count": r.get::<_, i64>(2)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(rows))
}

pub async fn get_ink_notes(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "personal:read")?;
    let conn = state.db.read_conn()?;
    let (_, sha, _) = require_pdf_document(&conn, &user, &book_id, &sha256, 0)?;
    let mut stmt = conn.prepare(
        "SELECT n.page, n.language, n.ink_version, n.recognized_text, n.manual_text, \
                n.bboxes_json, n.updated_at \
         FROM book_pdf_ink_notes n \
         JOIN book_pdf_ink i ON i.book_id = n.book_id AND i.user_id = n.user_id \
             AND i.sha256 = n.sha256 AND i.page = n.page AND i.strokes_json != '[]' \
         WHERE n.book_id = ? AND n.user_id = ? AND n.sha256 = ? \
         ORDER BY n.page",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![book_id, user.id, sha], |r| {
            Ok(serialize_note_row(
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
            ))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct InkQuery {
    #[serde(default)]
    pub include_geometry: bool,
}

pub async fn get_pdf_ink(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
    Query(query): Query<InkQuery>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "personal:read")?;
    let conn = state.db.read_conn()?;
    let (_, sha, _) = require_pdf_document(&conn, &user, &book_id, &sha256, page)?;
    let row: Option<(String, i64, String)> = conn
        .query_row(
            "SELECT strokes_json, version, format FROM book_pdf_ink \
             WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
            params![book_id, user.id, sha, page],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let (mut strokes, version, format) = match row {
        Some((s, v, f)) => (
            serde_json::from_str::<Vec<Value>>(&s).unwrap_or_default(),
            v,
            f,
        ),
        None => (Vec::new(), 0, "google_ink_v1".to_string()),
    };
    if query.include_geometry && !strokes.is_empty() {
        for stroke in &mut strokes {
            if let Some(inputs) = stroke.get("inputs").and_then(|v| v.as_str()) {
                if let Ok(decoded) = decode_input_batch(inputs) {
                    let pts: Vec<Value> = decoded.iter().map(|(x, y, _)| json!([x, y])).collect();
                    let prs: Vec<f64> = decoded.iter().map(|(_, _, p)| *p).collect();
                    if let Some(obj) = stroke.as_object_mut() {
                        obj.insert("points".to_string(), Value::Array(pts));
                        obj.insert("pressures".to_string(), json!(prs));
                    }
                }
            }
        }
    }
    Ok(Json(json!({
        "format": format,
        "strokes": strokes,
        "version": version,
    })))
}

fn default_ink_format() -> String {
    "google_ink_v1".to_string()
}

fn default_epsilon() -> f64 {
    0.05
}

fn default_opacity() -> f64 {
    1.0
}

#[derive(Debug, Deserialize, serde::Serialize)]
pub struct StrokeInput {
    pub tool: String,
    pub family: String,
    pub color: i64,
    pub size: f64,
    #[serde(default = "default_epsilon")]
    pub epsilon: f64,
    #[serde(default = "default_opacity")]
    pub opacity: f64,
    pub inputs: String,
}

#[derive(Debug, Deserialize)]
pub struct PdfInkInput {
    pub version: i64,
    #[serde(default = "default_ink_format")]
    pub format: String,
    pub strokes: Vec<StrokeInput>,
}

pub async fn put_pdf_ink(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
    Json(body): Json<PdfInkInput>,
) -> ApiResult<Json<Value>> {
    require_client(&headers)?;
    require_scope(&user, "personal:write")?;
    if body.version < 0 {
        return Err(ApiError::unprocessable("invalid_ink_version"));
    }
    if body.format != "google_ink_v1" {
        return Err(ApiError::unprocessable("unsupported_ink_format"));
    }
    if body.strokes.len() > MAX_STROKES_PER_PAGE {
        return Err(ApiError::unprocessable("too_many_strokes"));
    }

    let mut total_points = 0usize;
    for stroke in &body.strokes {
        if !matches!(stroke.tool.as_str(), "pen" | "marker") {
            return Err(ApiError::unprocessable("invalid_stroke_tool"));
        }
        if !matches!(
            stroke.family.as_str(),
            "pressure_pen" | "marker" | "highlighter" | "dashed_line"
        ) {
            return Err(ApiError::unprocessable("invalid_stroke_family"));
        }
        if !(0..=0xFFFFFF).contains(&stroke.color) {
            return Err(ApiError::unprocessable("invalid_stroke_color"));
        }
        if !stroke.size.is_finite() || !(0.5..=40.0).contains(&stroke.size) {
            return Err(ApiError::unprocessable("invalid_stroke_size"));
        }
        if !stroke.epsilon.is_finite() || !(0.001..=2.0).contains(&stroke.epsilon) {
            return Err(ApiError::unprocessable("invalid_stroke_epsilon"));
        }
        if !stroke.opacity.is_finite() || !(0.0..=1.0).contains(&stroke.opacity) {
            return Err(ApiError::unprocessable("invalid_stroke_opacity"));
        }
        if stroke.inputs.is_empty() || stroke.inputs.len() > 90_000 {
            return Err(ApiError::unprocessable("invalid_stroke_inputs"));
        }
        let decoded = decode_input_batch(&stroke.inputs).map_err(ApiError::unprocessable)?;
        total_points += decoded.len();
        if total_points > MAX_POINTS_PER_PAGE {
            return Err(ApiError::unprocessable("too_many_points_on_page"));
        }
    }

    let strokes_json = serde_json::to_string(&body.strokes)?;
    let new_ver = body.version + 1;
    let is_empty = body.strokes.is_empty();
    let format = body.format;

    state.db.write(|conn| {
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let (_, sha, _) = require_pdf_document(&tx, &user, &book_id, &sha256, page)?;
        let current: Option<i64> = tx
            .query_row(
                "SELECT version FROM book_pdf_ink \
                 WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                params![book_id, user.id, sha, page],
                |r| r.get(0),
            )
            .optional()?;
        if body.version != current.unwrap_or(0) {
            return Err(ApiError::conflict("book_pdf_ink_conflict"));
        }
        tx.execute(
            "INSERT INTO book_pdf_ink (book_id, user_id, sha256, page, strokes_json, version, format) \
             VALUES (?, ?, ?, ?, ?, ?, ?) \
             ON CONFLICT(book_id, user_id, sha256, page) \
             DO UPDATE SET strokes_json = excluded.strokes_json, \
                           version = excluded.version, \
                           format = excluded.format",
            params![book_id, user.id, sha, page, strokes_json, new_ver, format],
        )?;
        if is_empty {
            tx.execute(
                "DELETE FROM book_pdf_ink_notes \
                 WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                params![book_id, user.id, sha, page],
            )?;
        }
        tx.commit()?;
        Ok(())
    })?;

    Ok(Json(json!({ "version": new_ver })))
}

fn default_note_language() -> String {
    "zh-Hans".to_string()
}

#[derive(Debug, Deserialize)]
pub struct InkNoteUpdateInput {
    pub ink_version: i64,
    #[serde(default = "default_note_language")]
    pub language: String,
    pub mode: String,
    #[serde(default)]
    pub text: String,
    #[serde(default)]
    pub clear_manual: bool,
    pub bboxes: Option<Vec<[f64; 4]>>,
}

pub async fn put_ink_note(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
    Json(body): Json<InkNoteUpdateInput>,
) -> ApiResult<Json<Value>> {
    require_client(&headers)?;
    require_scope(&user, "personal:write")?;
    if body.ink_version < 1 {
        return Err(ApiError::unprocessable("ink_note_version_invalid"));
    }
    if !matches!(body.language.as_str(), "zh-Hans" | "en-US") {
        return Err(ApiError::unprocessable("invalid_note_language"));
    }
    if !matches!(body.mode.as_str(), "auto" | "manual") {
        return Err(ApiError::unprocessable("invalid_note_mode"));
    }
    if body.text.chars().count() > 16_000 {
        return Err(ApiError::unprocessable("note_text_too_long"));
    }
    if let Some(ref boxes) = body.bboxes {
        if boxes.len() > 256 {
            return Err(ApiError::unprocessable("too_many_bboxes"));
        }
        for b in boxes {
            if !b.iter().all(|v| v.is_finite() && (0.0..=1.0).contains(v)) {
                return Err(ApiError::unprocessable("invalid_bbox"));
            }
        }
    }

    let bboxes_json = body
        .bboxes
        .as_ref()
        .map(serde_json::to_string)
        .transpose()?;
    let now = now_f64();

    let saved = state.db.write(|conn| {
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let (_, sha, _) = require_pdf_document(&tx, &user, &book_id, &sha256, page)?;
        let ink_row: Option<(i64, String)> = tx
            .query_row(
                "SELECT version, strokes_json FROM book_pdf_ink \
                 WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                params![book_id, user.id, sha, page],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((ink_ver, strokes_json)) = ink_row else {
            return Err(ApiError::not_found("book_pdf_ink_not_found"));
        };
        if strokes_json == "[]" {
            return Err(ApiError::not_found("book_pdf_ink_not_found"));
        }
        if body.ink_version > ink_ver {
            return Err(ApiError::unprocessable("ink_note_version_invalid"));
        }

        let existing_ver: Option<i64> = tx
            .query_row(
                "SELECT ink_version FROM book_pdf_ink_notes \
                 WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                params![book_id, user.id, sha, page],
                |r| r.get(0),
            )
            .optional()?;

        if body.mode == "auto" {
            if !get_note_settings(&tx, &user.id)?.sync_recognized_notes {
                return Err(ApiError::forbidden("ink_note_sync_disabled"));
            }
            if let Some(ev) = existing_ver {
                if ev > body.ink_version {
                    return Err(ApiError::conflict("ink_note_stale_version"));
                }
                tx.execute(
                    "UPDATE book_pdf_ink_notes \
                     SET language = ?, ink_version = ?, recognized_text = ?, \
                         bboxes_json = COALESCE(?, bboxes_json), updated_at = ? \
                     WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                    params![
                        body.language,
                        body.ink_version,
                        body.text,
                        bboxes_json,
                        now,
                        book_id,
                        user.id,
                        sha,
                        page
                    ],
                )?;
            } else {
                tx.execute(
                    "INSERT INTO book_pdf_ink_notes \
                        (book_id, user_id, sha256, page, language, ink_version, \
                         recognized_text, manual_text, bboxes_json, updated_at) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)",
                    params![
                        book_id,
                        user.id,
                        sha,
                        page,
                        body.language,
                        body.ink_version,
                        body.text,
                        bboxes_json,
                        now
                    ],
                )?;
            }
        } else {
            let manual_value: Option<String> = if body.clear_manual {
                None
            } else {
                Some(body.text.clone())
            };
            if existing_ver.is_none() {
                tx.execute(
                    "INSERT INTO book_pdf_ink_notes \
                        (book_id, user_id, sha256, page, language, ink_version, \
                         recognized_text, manual_text, bboxes_json, updated_at) \
                     VALUES (?, ?, ?, ?, ?, ?, '', ?, ?, ?)",
                    params![
                        book_id,
                        user.id,
                        sha,
                        page,
                        body.language,
                        body.ink_version,
                        manual_value,
                        bboxes_json,
                        now
                    ],
                )?;
            } else {
                tx.execute(
                    "UPDATE book_pdf_ink_notes \
                     SET manual_text = ?, language = ?, \
                         ink_version = MAX(ink_version, ?), \
                         bboxes_json = COALESCE(?, bboxes_json), updated_at = ? \
                     WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
                    params![
                        manual_value,
                        body.language,
                        body.ink_version,
                        bboxes_json,
                        now,
                        book_id,
                        user.id,
                        sha,
                        page
                    ],
                )?;
            }
        }

        let note = tx.query_row(
            "SELECT page, language, ink_version, recognized_text, manual_text, bboxes_json, updated_at \
             FROM book_pdf_ink_notes \
             WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
            params![book_id, user.id, sha, page],
            |r| {
                Ok(serialize_note_row(
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                ))
            },
        )?;
        tx.commit()?;
        Ok(note)
    })?;

    Ok(Json(saved))
}

pub async fn delete_ink_note(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath((book_id, sha256, page)): AxumPath<(String, String, i64)>,
) -> ApiResult<StatusCode> {
    require_client(&headers)?;
    require_scope(&user, "personal:write")?;
    state.db.write(|conn| {
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let (_, sha, _) = require_pdf_document(&tx, &user, &book_id, &sha256, page)?;
        tx.execute(
            "DELETE FROM book_pdf_ink_notes \
             WHERE book_id = ? AND user_id = ? AND sha256 = ? AND page = ?",
            params![book_id, user.id, sha, page],
        )?;
        tx.commit()?;
        Ok(())
    })?;
    Ok(StatusCode::NO_CONTENT)
}

#[allow(dead_code)]
fn _unused_pdf_text_helper(p: &Path, page_1based: u32) -> ApiResult<String> {
    pdf_extract_page_text(p, page_1based)
}

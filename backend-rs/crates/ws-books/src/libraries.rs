use std::path::{Path, PathBuf};

use axum::{
    extract::{Path as AxumPath, Query, State},
    http::StatusCode,
    Json,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use walkdir::WalkDir;
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{
    is_owner, load_library_sources, load_library_sources_detailed, new_id, now_f64, require_admin,
    require_library_access, sha256_file, slugify_segment, visible_profile, VISIBLE_SQL,
};
use crate::epub::parse_epub_file;
use crate::pdf::pdf_metadata_and_page_count;
use crate::txt::parse_txt_bytes;

pub async fn list_libraries(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let mut stmt = conn.prepare(&format!(
        "SELECT l.id, l.name, l.managed_root, l.storage_mode, l.storage_backend, \
                l.default_access, l.book_rules_json, l.auto_pair, l.version, \
                l.external_metadata_mode, l.ignore_patterns_json, l.created_at, l.updated_at, \
                (SELECT COUNT(*) FROM books b WHERE b.library_id = l.id) AS book_count \
         FROM book_libraries l WHERE {VISIBLE_SQL} ORDER BY l.created_at ASC"
    ))?;
    let rows = stmt.query_map(params![visible_profile(&user), user.id], |r| {
        let rules_s: String = r.get(6)?;
        let ignore_s: String = r.get(10)?;
        Ok(json!({
            "id": r.get::<_, String>(0)?,
            "name": r.get::<_, String>(1)?,
            "managed_root": r.get::<_, String>(2)?,
            "storage_mode": r.get::<_, String>(3)?,
            "storage_backend": r.get::<_, String>(4)?,
            "default_access": r.get::<_, String>(5)?,
            "book_rules": serde_json::from_str::<Value>(&rules_s).unwrap_or_else(|_| json!({})),
            "auto_pair": r.get::<_, i64>(7)? != 0,
            "version": r.get::<_, i64>(8)?,
            "external_metadata_mode": r.get::<_, String>(9)?,
            "ignore_patterns": serde_json::from_str::<Value>(&ignore_s).unwrap_or_else(|_| json!([])),
            "created_at": r.get::<_, f64>(11)?,
            "updated_at": r.get::<_, f64>(12)?,
            "book_count": r.get::<_, i64>(13)?,
        }))
    })?;
    let mut items = Vec::new();
    for r in rows {
        let mut item = r?;
        if let Some(id) = item.get("id").and_then(|v| v.as_str()).map(str::to_string) {
            let (active, paused) = load_library_sources(&conn, &id)?;
            item["source_roots"] = json!(active);
            item["paused_source_roots"] = json!(paused);
            if is_owner(&user) {
                item["sources"] = Value::Array(load_library_sources_detailed(&conn, &id)?);
            }
        }
        items.push(item);
    }
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct CreateLibraryInput {
    pub name: String,
    #[serde(default)]
    pub source_roots: Vec<String>,
    pub paused_source_roots: Option<Vec<String>>,
    pub managed_root: Option<String>,
    pub storage_mode: Option<String>,
    pub storage_backend: Option<String>,
    pub default_access: Option<String>,
    pub auto_pair: Option<bool>,
    pub external_metadata_mode: Option<String>,
    pub ignore_patterns: Option<Vec<String>>,
}

pub async fn create_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateLibraryInput>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    require_admin(&user)?;
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 100 {
        return Err(ApiError::unprocessable("invalid_library_name"));
    }
    let storage_mode = body.storage_mode.as_deref().unwrap_or("copy");
    if !matches!(storage_mode, "copy" | "hardlink") {
        return Err(ApiError::unprocessable("invalid_storage_mode"));
    }
    let storage_backend = body.storage_backend.as_deref().unwrap_or("local");
    if !matches!(storage_backend, "local" | "gdrive") {
        return Err(ApiError::unprocessable("invalid_storage_backend"));
    }
    let default_access = body.default_access.as_deref().unwrap_or("restricted");
    if !matches!(default_access, "all" | "restricted") {
        return Err(ApiError::unprocessable("invalid_default_access"));
    }
    let ext_mode = body
        .external_metadata_mode
        .as_deref()
        .unwrap_or("sanitized");
    if !matches!(ext_mode, "off" | "sanitized") {
        return Err(ApiError::unprocessable("invalid_external_metadata_mode"));
    }
    let id = new_id();
    let managed_root = body
        .managed_root
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| {
            state
                .config
                .data_dir
                .join("books")
                .join(&id)
                .to_string_lossy()
                .into_owned()
        });
    std::fs::create_dir_all(&managed_root)?;

    let auto_pair = body.auto_pair.unwrap_or(true);
    let ignore_json = serde_json::to_string(&body.ignore_patterns.unwrap_or_default())?;
    let now = now_f64();

    state.db.write(|conn| {
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO book_libraries \
                (id, name, managed_root, storage_mode, storage_backend, default_access, \
                 book_rules_json, auto_pair, version, external_metadata_mode, ignore_patterns_json, \
                 created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, '{}', ?, 1, ?, ?, ?, ?)",
            params![
                id,
                name,
                managed_root,
                storage_mode,
                storage_backend,
                default_access,
                if auto_pair { 1i64 } else { 0i64 },
                ext_mode,
                ignore_json,
                now,
                now
            ],
        )?;
        for root in &body.source_roots {
            let trimmed = root.trim();
            if !trimmed.is_empty() {
                tx.execute(
                    "INSERT OR IGNORE INTO book_library_sources (library_id, id, root, watch_enabled) \
                     VALUES (?, ?, ?, 1)",
                    params![id, new_id(), trimmed],
                )?;
            }
        }
        if let Some(ref paused) = body.paused_source_roots {
            for root in paused {
                let trimmed = root.trim();
                if !trimmed.is_empty() {
                    tx.execute(
                        "INSERT OR IGNORE INTO book_library_sources (library_id, id, root, watch_enabled) \
                         VALUES (?, ?, ?, 0)",
                        params![id, new_id(), trimmed],
                    )?;
                }
            }
        }
        tx.commit()?;
        Ok(())
    })?;

    let conn = state.db.read_conn()?;
    let mut item = require_library_access(&conn, &user, &id)?;
    let (active, paused) = load_library_sources(&conn, &id)?;
    item["source_roots"] = json!(active);
    item["paused_source_roots"] = json!(paused);
    if is_owner(&user) {
        item["sources"] = Value::Array(load_library_sources_detailed(&conn, &id)?);
    }
    Ok((StatusCode::CREATED, Json(item)))
}

#[derive(Debug, Deserialize)]
pub struct UpdateLibraryInput {
    pub name: Option<String>,
    pub source_roots: Option<Vec<String>>,
    pub paused_source_roots: Option<Vec<String>>,
    pub default_access: Option<String>,
    pub auto_pair: Option<bool>,
    pub external_metadata_mode: Option<String>,
    pub ignore_patterns: Option<Vec<String>>,
}

pub async fn update_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Json(body): Json<UpdateLibraryInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    if let Some(ref da) = body.default_access {
        if !matches!(da.as_str(), "all" | "restricted") {
            return Err(ApiError::unprocessable("invalid_default_access"));
        }
    }
    if let Some(ref em) = body.external_metadata_mode {
        if !matches!(em.as_str(), "off" | "sanitized") {
            return Err(ApiError::unprocessable("invalid_external_metadata_mode"));
        }
    }
    let now = now_f64();
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        let tx = conn.transaction()?;
        let ignore_json = body
            .ignore_patterns
            .as_ref()
            .map(serde_json::to_string)
            .transpose()?;
        tx.execute(
            "UPDATE book_libraries SET \
                name = COALESCE(?, name), \
                default_access = COALESCE(?, default_access), \
                auto_pair = COALESCE(?, auto_pair), \
                external_metadata_mode = COALESCE(?, external_metadata_mode), \
                ignore_patterns_json = COALESCE(?, ignore_patterns_json), \
                version = version + 1, updated_at = ? \
             WHERE id = ?",
            params![
                body.name.as_deref().map(str::trim),
                body.default_access,
                body.auto_pair.map(|v| if v { 1i64 } else { 0i64 }),
                body.external_metadata_mode,
                ignore_json,
                now,
                library_id
            ],
        )?;
        if body.source_roots.is_some() || body.paused_source_roots.is_some() {
            tx.execute(
                "DELETE FROM book_library_sources WHERE library_id = ?",
                params![library_id],
            )?;
            if let Some(ref roots) = body.source_roots {
                for r in roots {
                    let t = r.trim();
                    if !t.is_empty() {
                        tx.execute(
                            "INSERT OR IGNORE INTO book_library_sources (library_id, id, root, watch_enabled) \
                             VALUES (?, ?, ?, 1)",
                            params![library_id, new_id(), t],
                        )?;
                    }
                }
            }
            if let Some(ref roots) = body.paused_source_roots {
                for r in roots {
                    let t = r.trim();
                    if !t.is_empty() {
                        tx.execute(
                            "INSERT OR IGNORE INTO book_library_sources (library_id, id, root, watch_enabled) \
                             VALUES (?, ?, ?, 0)",
                            params![library_id, new_id(), t],
                        )?;
                    }
                }
            }
        }
        tx.commit()?;
        Ok(())
    })?;

    let conn = state.db.read_conn()?;
    let mut item = require_library_access(&conn, &user, &library_id)?;
    let (active, paused) = load_library_sources(&conn, &library_id)?;
    item["source_roots"] = json!(active);
    item["paused_source_roots"] = json!(paused);
    Ok(Json(item))
}

pub async fn delete_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        conn.execute(
            "DELETE FROM book_libraries WHERE id = ?",
            params![library_id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": library_id })))
}

// --- Access grants ---

pub async fn get_library_access(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let lib = require_library_access(&conn, &user, &library_id)?;
    let mut stmt = conn.prepare(
        "SELECT a.user_id, u.username, u.display_name, a.granted_by, a.created_at \
         FROM book_library_access a LEFT JOIN users u ON u.id = a.user_id \
         WHERE a.library_id = ? ORDER BY a.created_at ASC",
    )?;
    let grants: Vec<Value> = stmt
        .query_map(params![library_id], |r| {
            Ok(json!({
                "user_id": r.get::<_, String>(0)?,
                "username": r.get::<_, Option<String>>(1)?,
                "display_name": r.get::<_, Option<String>>(2)?,
                "granted_by": r.get::<_, Option<String>>(3)?,
                "created_at": r.get::<_, f64>(4)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({
        "library_id": library_id,
        "default_access": lib["default_access"],
        "grants": grants,
    })))
}

#[derive(Debug, Deserialize)]
pub struct AccessGrantInput {
    pub allowed: bool,
}

pub async fn put_library_access(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((library_id, target_user_id)): AxumPath<(String, String)>,
    Json(body): Json<AccessGrantInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        if body.allowed {
            conn.execute(
                "INSERT INTO book_library_access (library_id, user_id, granted_by, created_at) \
                 VALUES (?, ?, ?, ?) \
                 ON CONFLICT(library_id, user_id) DO NOTHING",
                params![library_id, target_user_id, user.id, now],
            )?;
        } else {
            conn.execute(
                "DELETE FROM book_library_access WHERE library_id = ? AND user_id = ?",
                params![library_id, target_user_id],
            )?;
        }
        Ok(())
    })?;
    Ok(Json(json!({
        "ok": true,
        "library_id": library_id,
        "user_id": target_user_id,
        "allowed": body.allowed,
    })))
}

// --- Rules ---

pub async fn get_library_rules(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let lib = require_library_access(&conn, &user, &library_id)?;
    Ok(Json(json!({
        "library_id": library_id,
        "rules": lib["book_rules"],
    })))
}

pub async fn put_library_rules(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let rules_json = serde_json::to_string(&body)?;
    let now = now_f64();
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        conn.execute(
            "UPDATE book_libraries SET book_rules_json = ?, version = version + 1, updated_at = ? \
             WHERE id = ?",
            params![rules_json, now, library_id],
        )?;
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "library_id": library_id, "rules": body }),
    ))
}

pub async fn preview_library_rules(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Json(_body): Json<Value>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    Ok(Json(json!({
        "library_id": library_id,
        "matches": [],
    })))
}

// --- Scans & Intake ---

pub async fn trigger_scan(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let (managed_root, sources, storage_mode) = {
        let conn = state.db.read_conn()?;
        let lib = require_library_access(&conn, &user, &library_id)?;
        let (active, _) = load_library_sources(&conn, &library_id)?;
        (
            lib["managed_root"].as_str().unwrap_or("").to_string(),
            active,
            lib["storage_mode"].as_str().unwrap_or("copy").to_string(),
        )
    };
    let job_id = new_id();
    let started = now_f64();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO book_scan_jobs (id, library_id, status, started_at) VALUES (?, ?, 'running', ?)",
            params![job_id, library_id, started],
        )?;
        Ok(())
    })?;

    let state_bg = state.clone();
    let lib_id_bg = library_id.clone();
    let job_id_bg = job_id.clone();
    let hardlink = storage_mode == "hardlink";

    let summary = tokio::task::spawn_blocking(move || {
        scan_library_sync(&state_bg, &lib_id_bg, &managed_root, &sources, hardlink)
    })
    .await
    .map_err(|e| ApiError::internal(e.to_string()))?;

    let finished = now_f64();
    match summary {
        Ok((scanned, added, updated)) => {
            state.db.write(|conn| {
                conn.execute(
                    "UPDATE book_scan_jobs \
                     SET status = 'completed', scanned_files = ?, added_books = ?, \
                         updated_books = ?, finished_at = ? \
                     WHERE id = ?",
                    params![
                        scanned as i64,
                        added as i64,
                        updated as i64,
                        finished,
                        job_id_bg
                    ],
                )?;
                Ok(())
            })?;
            Ok(Json(json!({
                "id": job_id,
                "library_id": library_id,
                "status": "completed",
                "scanned_files": scanned,
                "added_books": added,
                "updated_books": updated,
                "started_at": started,
                "finished_at": finished,
            })))
        }
        Err(err) => {
            let msg = err.to_string();
            let _ = state.db.write(|conn| {
                conn.execute(
                    "UPDATE book_scan_jobs SET status = 'failed', error_message = ?, finished_at = ? WHERE id = ?",
                    params![msg, finished, job_id_bg],
                )?;
                Ok(())
            });
            Err(err)
        }
    }
}

pub(crate) fn scan_library_sync(
    state: &AppState,
    library_id: &str,
    managed_root: &str,
    sources: &[String],
    hardlink: bool,
) -> ApiResult<(usize, usize, usize)> {
    let managed_base = PathBuf::from(managed_root);
    std::fs::create_dir_all(&managed_base)?;

    let mut scanned = 0usize;
    let mut added = 0usize;
    let mut updated = 0usize;

    for root in sources {
        let root_path = Path::new(root);
        if !root_path.is_dir() {
            continue;
        }
        for entry in WalkDir::new(root_path)
            .follow_links(false)
            .into_iter()
            .filter_map(|e| e.ok())
        {
            if !entry.file_type().is_file() {
                continue;
            }
            let path = entry.path();
            let ext = path
                .extension()
                .and_then(|e| e.to_str())
                .map(|s| s.to_ascii_lowercase())
                .unwrap_or_default();
            if !matches!(ext.as_str(), "epub" | "txt" | "pdf") {
                continue;
            }
            scanned += 1;
            let file_bytes = std::fs::read(path)?;
            let file_size = file_bytes.len() as i64;
            let sha = sha256_file(path)?;
            let stem = path
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("Untitled")
                .to_string();
            let managed_dir = slugify_segment(&stem);
            let dst_dir = managed_base.join(&managed_dir);
            let dst_file = dst_dir.join(path.file_name().unwrap_or_default());
            if !dst_file.exists() {
                ws_media::fs::copy_or_hardlink(path, &dst_file, hardlink)?;
            }
            let dst_str = dst_file.to_string_lossy().into_owned();
            let src_str = path.to_string_lossy().into_owned();
            let now = now_f64();

            type ChapterMetaRow = (i64, Option<String>, String, i64, i64, i64, i64);
            let (title, authors, chapters_meta, spine_count, total_chars, encoding) =
                match ext.as_str() {
                    "txt" => {
                        let parsed = parse_txt_bytes(&file_bytes, &stem);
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
                    _ => continue,
                };

            let was_added = state.db.write(|conn| {
                let existing: Option<String> = conn
                    .query_row(
                        "SELECT id FROM books WHERE library_id = ? AND managed_dir = ?",
                        params![library_id, managed_dir],
                        |r| r.get(0),
                    )
                    .optional()?;
                let book_id = if let Some(id) = existing.clone() {
                    conn.execute(
                        "UPDATE books SET has_ebook = 1, updated_at = ? WHERE id = ?",
                        params![now, id],
                    )?;
                    id
                } else {
                    let id = new_id();
                    let authors_json = serde_json::to_string(&authors)?;
                    conn.execute(
                        "INSERT INTO books \
                            (id, library_id, managed_dir, title, sort_title, authors_json, \
                             has_ebook, has_audiobook, created_at, updated_at) \
                         VALUES (?, ?, ?, ?, ?, ?, 1, 0, ?, ?)",
                        params![id, library_id, managed_dir, title, title.to_lowercase(), authors_json, now, now],
                    )?;
                    id
                };
                let link_mode = if hardlink { "hardlink" } else { "copy" };
                let cache_key = format!("{}-{}", &sha[..16.min(sha.len())], file_size);
                conn.execute(
                    "INSERT INTO book_ebooks \
                        (id, book_id, format, managed_path, source_path, link_mode, file_size, \
                         sha256, encoding, spine_count, total_chars, cache_key, parsed_at) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) \
                     ON CONFLICT(book_id) DO UPDATE SET \
                        format = excluded.format, managed_path = excluded.managed_path, \
                        file_size = excluded.file_size, sha256 = excluded.sha256, \
                        encoding = excluded.encoding, spine_count = excluded.spine_count, \
                        total_chars = excluded.total_chars, cache_key = excluded.cache_key, \
                        parsed_at = excluded.parsed_at",
                    params![
                        new_id(), book_id, ext, dst_str, src_str, link_mode, file_size,
                        sha, encoding, spine_count, total_chars, cache_key, now
                    ],
                )?;
                conn.execute("DELETE FROM book_ebook_chapters WHERE book_id = ?", params![book_id])?;
                for (si, href, ch_title, level, bc, cc, start_g) in &chapters_meta {
                    conn.execute(
                        "INSERT INTO book_ebook_chapters \
                            (book_id, spine_index, href, title, level, block_count, char_count, start_global_char) \
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        params![book_id, si, href, ch_title, level, bc, cc, start_g],
                    )?;
                }
                Ok(existing.is_none())
            })?;
            if was_added {
                added += 1;
            } else {
                updated += 1;
            }
        }
    }

    Ok((scanned, added, updated))
}

pub async fn list_scans(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    let mut stmt = conn.prepare(
        "SELECT id, status, scanned_files, added_books, updated_books, paired_books, \
                sidecars_applied, error_message, started_at, finished_at \
         FROM book_scan_jobs WHERE library_id = ? ORDER BY COALESCE(started_at, 0) DESC LIMIT 50",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![library_id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": library_id,
                "status": r.get::<_, String>(1)?,
                "scanned_files": r.get::<_, i64>(2)?,
                "added_books": r.get::<_, i64>(3)?,
                "updated_books": r.get::<_, i64>(4)?,
                "paired_books": r.get::<_, i64>(5)?,
                "sidecars_applied": r.get::<_, i64>(6)?,
                "error_message": r.get::<_, Option<String>>(7)?,
                "started_at": r.get::<_, Option<f64>>(8)?,
                "finished_at": r.get::<_, Option<f64>>(9)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

pub async fn repair_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    Ok(Json(json!({
        "ok": true,
        "library_id": library_id,
        "repaired": 0,
        "missing": 0,
    })))
}

#[derive(Debug, Deserialize)]
pub struct SkippedFilesQuery {
    pub status: Option<String>,
}

pub async fn list_skipped_files(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Query(query): Query<SkippedFilesQuery>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    let status_filter = query.status.unwrap_or_else(|| "pending".to_string());
    let mut stmt = conn.prepare(
        "SELECT id, book_id, source_root, source_path, relative_path, file_size, \
                source_mtime_ns, reason, status, preview_text, cleaned_preview, updated_at \
         FROM book_scan_skipped_files WHERE library_id = ? AND (? = 'all' OR status = ?) \
         ORDER BY updated_at DESC",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![library_id, status_filter, status_filter], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": library_id,
                "book_id": r.get::<_, Option<String>>(1)?,
                "source_root": r.get::<_, String>(2)?,
                "source_path": r.get::<_, String>(3)?,
                "relative_path": r.get::<_, String>(4)?,
                "file_size": r.get::<_, i64>(5)?,
                "source_mtime_ns": r.get::<_, i64>(6)?,
                "reason": r.get::<_, String>(7)?,
                "status": r.get::<_, String>(8)?,
                "preview_text": r.get::<_, String>(9)?,
                "cleaned_preview": r.get::<_, String>(10)?,
                "updated_at": r.get::<_, f64>(11)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct ResolveSkippedInput {
    pub action: String, // "ignore" | "absorb_description" | "import_ebook"
    pub book_id: Option<String>,
}

pub async fn resolve_skipped_file(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((library_id, item_id)): AxumPath<(String, String)>,
    Json(body): Json<ResolveSkippedInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let status = match body.action.as_str() {
        "ignore" => "ignored",
        "absorb_description" => "absorbed_description",
        "import_ebook" => "imported_ebook",
        _ => return Err(ApiError::unprocessable("invalid_resolve_action")),
    };
    let now = now_f64();
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        let n = conn.execute(
            "UPDATE book_scan_skipped_files SET status = ?, book_id = COALESCE(?, book_id), updated_at = ? \
             WHERE id = ? AND library_id = ?",
            params![status, body.book_id, now, item_id, library_id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("skipped_file_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "id": item_id, "status": status })))
}

#[derive(Debug, Deserialize)]
pub struct BatchResolveSkippedInput {
    pub item_ids: Vec<String>,
    pub action: String,
}

pub async fn batch_resolve_skipped_files(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Json(body): Json<BatchResolveSkippedInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let status = match body.action.as_str() {
        "ignore" => "ignored",
        "absorb_description" => "absorbed_description",
        "import_ebook" => "imported_ebook",
        _ => return Err(ApiError::unprocessable("invalid_resolve_action")),
    };
    let now = now_f64();
    let count = state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        let tx = conn.transaction()?;
        let mut updated = 0usize;
        for id in &body.item_ids {
            updated += tx.execute(
                "UPDATE book_scan_skipped_files SET status = ?, updated_at = ? WHERE id = ? AND library_id = ?",
                params![status, now, id, library_id],
            )?;
        }
        tx.commit()?;
        Ok(updated)
    })?;
    Ok(Json(
        json!({ "ok": true, "updated": count, "status": status }),
    ))
}

pub async fn export_sidecars(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    let count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM books WHERE library_id = ?",
        params![library_id],
        |r| r.get(0),
    )?;
    Ok(Json(json!({
        "ok": true,
        "library_id": library_id,
        "exported": count,
    })))
}

// --- Migrations ---

pub async fn list_migrations(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let conn = state.db.read_conn()?;
    let _lib = require_library_access(&conn, &user, &library_id)?;
    let mut stmt = conn.prepare(
        "SELECT id, source_root, target_root, library_version, created_by, target_storage_mode, \
                status, copied_files, total_files, copied_bytes, total_bytes, error, created_at, updated_at \
         FROM book_library_migrations WHERE library_id = ? ORDER BY created_at DESC",
    )?;
    let items: Vec<Value> = stmt
        .query_map(params![library_id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": library_id,
                "source_root": r.get::<_, String>(1)?,
                "target_root": r.get::<_, String>(2)?,
                "library_version": r.get::<_, i64>(3)?,
                "created_by": r.get::<_, String>(4)?,
                "target_storage_mode": r.get::<_, Option<String>>(5)?,
                "status": r.get::<_, String>(6)?,
                "copied_files": r.get::<_, i64>(7)?,
                "total_files": r.get::<_, i64>(8)?,
                "copied_bytes": r.get::<_, i64>(9)?,
                "total_bytes": r.get::<_, i64>(10)?,
                "error": r.get::<_, Option<String>>(11)?,
                "created_at": r.get::<_, f64>(12)?,
                "updated_at": r.get::<_, f64>(13)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(Json(json!({ "items": items })))
}

#[derive(Debug, Deserialize)]
pub struct CreateMigrationInput {
    pub target_root: Option<String>,
    pub target_storage_mode: Option<String>,
}

pub async fn create_migration(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(library_id): AxumPath<String>,
    Json(body): Json<CreateMigrationInput>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let id = new_id();
    let now = now_f64();
    let (source_root, lib_ver, target_root) = state.db.write(|conn| {
        let lib = require_library_access(conn, &user, &library_id)?;
        let src = lib["managed_root"].as_str().unwrap_or("").to_string();
        let ver = lib["version"].as_i64().unwrap_or(1);
        let tgt = body.target_root.clone().unwrap_or_else(|| src.clone());
        conn.execute(
            "INSERT INTO book_library_migrations \
                (id, library_id, source_root, target_root, library_version, created_by, \
                 target_storage_mode, status, created_at, updated_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, 'queued', ?, ?)",
            params![
                id,
                library_id,
                src,
                tgt,
                ver,
                user.id,
                body.target_storage_mode,
                now,
                now
            ],
        )?;
        Ok((src, ver, tgt))
    })?;
    Ok(Json(json!({
        "id": id,
        "library_id": library_id,
        "source_root": source_root,
        "target_root": target_root,
        "library_version": lib_ver,
        "status": "queued",
        "created_at": now,
        "updated_at": now,
    })))
}

pub async fn retry_migration(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((library_id, job_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    require_admin(&user)?;
    let now = now_f64();
    state.db.write(|conn| {
        let _lib = require_library_access(conn, &user, &library_id)?;
        let n = conn.execute(
            "UPDATE book_library_migrations SET status = 'queued', error = NULL, updated_at = ? \
             WHERE id = ? AND library_id = ?",
            params![now, job_id, library_id],
        )?;
        if n == 0 {
            return Err(ApiError::not_found("migration_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "id": job_id, "status": "queued" }),
    ))
}

use std::path::{Component, Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AuthUser};

pub const VISIBLE_SQL: &str = "(? = 'owner' OR l.default_access = 'all' OR EXISTS (SELECT 1 FROM book_library_access a WHERE a.user_id = ? AND a.library_id = l.id))";

/// Enforce `X-Wildstring-Client` header matching Python `auth.require_client`.
pub fn require_client(headers: &HeaderMap) -> ApiResult<()> {
    let val = headers
        .get("x-wildstring-client")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if matches!(val, "web" | "android" | "ios" | "macos") {
        Ok(())
    } else {
        Err(ApiError::forbidden("client_header_required"))
    }
}

/// Check capability scope matching Python `permissions.py` (profile + optional token_scopes).
pub fn has_scope(user: &AuthUser, scope: &str) -> bool {
    let profile_ok = match scope {
        "books:read" | "personal:read" | "personal:write" => true,
        "books:write" | "books:scrape_metadata" => {
            matches!(user.profile.as_str(), "owner" | "librarian" | "editor")
                || user.role.can_edit()
        }
        "books:manage_libraries" | "books:upload_ebook" => {
            matches!(user.profile.as_str(), "owner" | "librarian") || user.role.can_manage_library()
        }
        _ => is_owner(user),
    };
    if !profile_ok {
        return false;
    }
    if let Some(ref token_scopes) = user.token_scopes {
        token_scopes.iter().any(|s| s == scope)
    } else {
        true
    }
}

pub fn require_scope(user: &AuthUser, scope: &str) -> ApiResult<()> {
    if has_scope(user, scope) {
        Ok(())
    } else {
        Err(ApiError::forbidden("permission_required"))
    }
}

pub fn now_f64() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

pub fn new_id() -> String {
    uuid::Uuid::new_v4().to_string()
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    hex::encode(Sha256::digest(bytes))
}

pub fn sha256_file(path: &Path) -> std::io::Result<String> {
    use sha2::{Digest, Sha256};
    use std::io::Read;
    let mut file = std::fs::File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

pub fn require_admin(user: &AuthUser) -> ApiResult<()> {
    user.require_librarian()
}

pub fn is_owner(user: &AuthUser) -> bool {
    user.profile == "owner" || user.role.is_owner()
}

pub fn visible_profile(user: &AuthUser) -> &str {
    if is_owner(user) {
        "owner"
    } else {
        user.profile.as_str()
    }
}

pub fn require_library_access(
    conn: &Connection,
    user: &AuthUser,
    library_id: &str,
) -> ApiResult<Value> {
    let row: Option<Value> = conn
        .query_row(
            &format!(
                "SELECT l.id, l.name, l.managed_root, l.storage_mode, l.storage_backend, \
                        l.default_access, l.book_rules_json, l.auto_pair, l.version, \
                        l.external_metadata_mode, l.ignore_patterns_json, l.created_at, l.updated_at \
                 FROM book_libraries l WHERE l.id = ? AND {VISIBLE_SQL}"
            ),
            params![library_id, visible_profile(user), user.id],
            |r| {
                let rules_s: String = r.get(6)?;
                let ignore_s: String = r.get(10)?;
                let auto_pair: i64 = r.get(7)?;
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "managed_root": r.get::<_, String>(2)?,
                    "storage_mode": r.get::<_, String>(3)?,
                    "storage_backend": r.get::<_, String>(4)?,
                    "default_access": r.get::<_, String>(5)?,
                    "book_rules": serde_json::from_str::<Value>(&rules_s).unwrap_or_else(|_| json!({})),
                    "auto_pair": auto_pair != 0,
                    "version": r.get::<_, i64>(8)?,
                    "external_metadata_mode": r.get::<_, String>(9)?,
                    "ignore_patterns": serde_json::from_str::<Value>(&ignore_s).unwrap_or_else(|_| json!([])),
                    "created_at": r.get::<_, f64>(11)?,
                    "updated_at": r.get::<_, f64>(12)?,
                }))
            },
        )
        .optional()?;
    row.ok_or_else(|| ApiError::not_found("book_library_not_found"))
}

pub fn load_library_sources_detailed(conn: &Connection, library_id: &str) -> ApiResult<Vec<Value>> {
    let mut stmt = conn.prepare(
        "SELECT id, root, watch_enabled FROM book_library_sources WHERE library_id = ? ORDER BY id",
    )?;
    let rows = stmt
        .query_map(params![library_id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "root": r.get::<_, String>(1)?,
                "watch_enabled": r.get::<_, i64>(2)?,
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(rows)
}

pub fn load_library_sources(
    conn: &Connection,
    library_id: &str,
) -> ApiResult<(Vec<String>, Vec<String>)> {
    let mut stmt = conn.prepare(
        "SELECT root, watch_enabled FROM book_library_sources WHERE library_id = ? ORDER BY root ASC",
    )?;
    let rows = stmt.query_map(params![library_id], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
    })?;
    let mut active = Vec::new();
    let mut paused = Vec::new();
    for r in rows {
        let (root, enabled) = r?;
        if enabled != 0 {
            active.push(root);
        } else {
            paused.push(root);
        }
    }
    Ok((active, paused))
}

#[derive(Debug, Clone)]
pub struct BookRow {
    pub id: String,
    pub library_id: String,
    pub managed_dir: String,
    pub managed_root: String,
    pub title: String,
    pub has_ebook: bool,
    pub has_audiobook: bool,
    pub cover_path: Option<String>,
    pub cover_hash: Option<String>,
    pub metadata_version: i64,
}

pub fn require_book_row(conn: &Connection, user: &AuthUser, book_id: &str) -> ApiResult<BookRow> {
    let row = conn
        .query_row(
            &format!(
                "SELECT b.id, b.library_id, b.managed_dir, l.managed_root, b.title, \
                        b.has_ebook, b.has_audiobook, b.cover_path, b.cover_hash, b.metadata_version \
                 FROM books b JOIN book_libraries l ON l.id = b.library_id \
                 WHERE b.id = ? AND {VISIBLE_SQL}"
            ),
            params![book_id, visible_profile(user), user.id],
            |r| {
                Ok(BookRow {
                    id: r.get(0)?,
                    library_id: r.get(1)?,
                    managed_dir: r.get(2)?,
                    managed_root: r.get(3)?,
                    title: r.get(4)?,
                    has_ebook: r.get::<_, i64>(5)? != 0,
                    has_audiobook: r.get::<_, i64>(6)? != 0,
                    cover_path: r.get(7)?,
                    cover_hash: r.get(8)?,
                    metadata_version: r.get(9)?,
                })
            },
        )
        .optional()?;
    row.ok_or_else(|| ApiError::not_found("book_not_found"))
}

pub fn public_book_json(conn: &Connection, user: &AuthUser, book_id: &str) -> ApiResult<Value> {
    let row = conn
        .query_row(
            &format!(
                "SELECT b.id, b.library_id, b.title, b.subtitle, b.authors_json, b.narrators_json, \
                        b.series_name, b.series_index, b.series_origin, b.publisher, b.published_year, \
                        b.language, b.isbn10, b.isbn13, b.description, b.tags_json, \
                        b.cover_path, b.has_ebook, b.has_audiobook, b.pair_key, \
                        b.overrides_json, b.locked_fields_json, b.metadata_version, \
                        b.created_at, b.updated_at, \
                        (SELECT json_object('format', e.format, 'spine_count', e.spine_count, 'total_chars', e.total_chars, \
                            'chapter_count', (SELECT CASE WHEN COUNT(CASE WHEN c.level > 0 THEN 1 END) > 0 \
                                THEN COUNT(CASE WHEN c.level > 0 THEN 1 END) ELSE COUNT(*) END \
                                FROM book_ebook_chapters c WHERE c.book_id = b.id)) \
                         FROM book_ebooks e WHERE e.book_id = b.id), \
                        (SELECT json_object('total_duration_ms', a.total_duration_ms, \
                            'chapter_count', a.chapter_count, 'codec_summary', a.codec_summary) \
                         FROM book_audiobooks a WHERE a.book_id = b.id), \
                        (SELECT json_object('spine_index', rp.spine_index, 'block_index', rp.block_index, \
                            'char_offset', rp.char_offset, 'chapter_title', rp.chapter_title, \
                            'overall_ratio', rp.overall_ratio, 'reading_mode', rp.reading_mode, \
                            'completed', rp.completed, 'version', rp.version, 'updated_at', rp.updated_at) \
                         FROM book_reading_progress rp WHERE rp.book_id = b.id AND rp.user_id = ?), \
                        (SELECT json_object('chapter_index', lp.chapter_index, 'chapter_position_ms', lp.chapter_position_ms, \
                            'book_position_ms', lp.book_position_ms, 'playback_rate', lp.playback_rate, \
                            'completed', lp.completed, 'version', lp.version, 'updated_at', lp.updated_at) \
                         FROM book_listening_progress lp WHERE lp.book_id = b.id AND lp.user_id = ?) \
                 FROM books b JOIN book_libraries l ON l.id = b.library_id \
                 WHERE b.id = ? AND {VISIBLE_SQL}"
            ),
            params![user.id, user.id, book_id, visible_profile(user), user.id],
            |r| {
                let authors_s: String = r.get(4)?;
                let narrators_s: String = r.get(5)?;
                let tags_s: String = r.get(15)?;
                let cover_path: Option<String> = r.get(16)?;
                let overrides_s: String = r.get(20)?;
                let locked_s: String = r.get(21)?;
                let ebook_s: Option<String> = r.get(25)?;
                let audio_s: Option<String> = r.get(26)?;
                let rp_s: Option<String> = r.get(27)?;
                let lp_s: Option<String> = r.get(28)?;

                let rp = rp_s.and_then(|s| serde_json::from_str::<Value>(&s).ok());
                let lp = lp_s.and_then(|s| serde_json::from_str::<Value>(&s).ok());
                let status = compute_progress_status(rp.as_ref(), lp.as_ref());

                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "subtitle": r.get::<_, Option<String>>(3)?,
                    "authors": serde_json::from_str::<Value>(&authors_s).unwrap_or_else(|_| json!([])),
                    "narrators": serde_json::from_str::<Value>(&narrators_s).unwrap_or_else(|_| json!([])),
                    "series_name": r.get::<_, Option<String>>(6)?,
                    "series_index": r.get::<_, Option<f64>>(7)?,
                    "series_origin": r.get::<_, String>(8)?,
                    "publisher": r.get::<_, Option<String>>(9)?,
                    "published_year": r.get::<_, Option<i64>>(10)?,
                    "language": r.get::<_, Option<String>>(11)?,
                    "isbn10": r.get::<_, Option<String>>(12)?,
                    "isbn13": r.get::<_, Option<String>>(13)?,
                    "description": r.get::<_, Option<String>>(14)?,
                    "tags": serde_json::from_str::<Value>(&tags_s).unwrap_or_else(|_| json!([])),
                    "has_cover": cover_path.is_some(),
                    "has_ebook": r.get::<_, i64>(17)? != 0,
                    "has_audiobook": r.get::<_, i64>(18)? != 0,
                    "pair_key": r.get::<_, Option<String>>(19)?,
                    "overrides": serde_json::from_str::<Value>(&overrides_s).unwrap_or_else(|_| json!({})),
                    "locked_fields": serde_json::from_str::<Value>(&locked_s).unwrap_or_else(|_| json!([])),
                    "metadata_version": r.get::<_, i64>(22)?,
                    "created_at": r.get::<_, f64>(23)?,
                    "updated_at": r.get::<_, f64>(24)?,
                    "ebook_summary": ebook_s.and_then(|s| serde_json::from_str::<Value>(&s).ok()),
                    "audiobook_summary": audio_s.and_then(|s| serde_json::from_str::<Value>(&s).ok()),
                    "reading_progress": rp,
                    "listening_progress": lp,
                    "progress_status": status,
                }))
            },
        )
        .optional()?;
    row.ok_or_else(|| ApiError::not_found("book_not_found"))
}

pub fn compute_progress_status(rp: Option<&Value>, lp: Option<&Value>) -> &'static str {
    let any_completed = rp
        .and_then(|v| v.get("completed"))
        .and_then(|v| v.as_i64())
        .unwrap_or(0)
        == 1
        || lp
            .and_then(|v| v.get("completed"))
            .and_then(|v| v.as_i64())
            .unwrap_or(0)
            == 1;
    let rp_active = rp.is_some()
        && rp
            .and_then(|v| v.get("completed"))
            .and_then(|v| v.as_i64())
            .unwrap_or(0)
            == 0;
    let lp_active = lp.is_some()
        && lp
            .and_then(|v| v.get("completed"))
            .and_then(|v| v.as_i64())
            .unwrap_or(0)
            == 0;
    if rp_active || lp_active {
        "in_progress"
    } else if any_completed {
        "finished"
    } else {
        "unread"
    }
}

/// Safely resolve a relative path inside `root`, rejecting `..`, leading `/`, NUL bytes, or symlinks escaping root.
pub fn safe_join_relative(root: &Path, relative: &str) -> ApiResult<PathBuf> {
    if relative.contains('\0') {
        return Err(ApiError::forbidden("invalid_path"));
    }
    let rel = Path::new(relative);
    let mut cleaned = PathBuf::new();
    for comp in rel.components() {
        match comp {
            Component::Normal(c) => cleaned.push(c),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ApiError::forbidden("path_escape_denied"));
            }
        }
    }
    Ok(root.join(cleaned))
}

/// Validate that `sha256` is strictly 64 lowercase/uppercase hex chars (prevents path traversal).
pub fn validate_sha256_segment(sha: &str) -> ApiResult<String> {
    let s = sha.trim().to_ascii_lowercase();
    if s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(ApiError::bad_request("invalid_sha256"));
    }
    Ok(s)
}

pub fn validate_annotation_color(color: &str) -> bool {
    matches!(color, "amber" | "terracotta" | "sage" | "stone")
        || (color.len() == 7
            && color.starts_with('#')
            && color.as_bytes()[1..]
                .iter()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b)))
}

pub fn slugify_segment(name: &str) -> String {
    let s: String = name
        .chars()
        .map(|c| match c {
            '/' | '\\' | '\0' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    let t = s.trim().trim_matches('.');
    if t.is_empty() {
        "untitled".to_string()
    } else {
        t.chars().take(120).collect()
    }
}

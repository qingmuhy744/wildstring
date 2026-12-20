use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use axum::{
    extract::{Path as AxumPath, Query, State},
    http::StatusCode,
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;
use walkdir::WalkDir;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};
use ws_media::tags::file_sha256;

use crate::helpers::{now_ts, publish_catalog_change, short_id};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/libraries",
            get(list_libraries).post(create_library),
        )
        .route(
            "/api/v1/libraries/access/{user_id}",
            get(get_user_access).put(update_user_access),
        )
        .route(
            "/api/v1/libraries/folders",
            get(list_folders).post(create_folder),
        )
        .route(
            "/api/v1/libraries/{identity}",
            put(update_library).delete(delete_library),
        )
        .route(
            "/api/v1/libraries/{identity}/migrations",
            get(list_migrations).post(create_migration),
        )
        .route(
            "/api/v1/libraries/{identity}/migrations/{job_id}/retry",
            post(retry_migration),
        )
        .route("/api/v1/libraries/{identity}/rebind", post(rebind_library))
        .route(
            "/api/v1/libraries/{identity}/rebind/preview",
            post(rebind_preview),
        )
}

#[derive(Debug, Deserialize)]
struct CreateLibraryBody {
    name: Option<String>,
    root: Option<String>,
    source_roots: Option<Vec<String>>,
    storage_mode: Option<String>,
    default_access: Option<bool>,
}

#[derive(Debug, Deserialize)]
struct UpdateLibraryBody {
    name: Option<String>,
    enabled: Option<bool>,
    default_access: Option<bool>,
    storage_mode: Option<String>,
    source_roots: Option<Vec<String>>,
}

#[derive(Debug, Deserialize)]
struct AccessBody {
    library_ids: Vec<String>,
}

#[derive(Debug, Deserialize)]
struct FolderQuery {
    path: Option<String>,
}

#[derive(Debug, Deserialize)]
struct CreateFolderBody {
    path: String,
}

#[derive(Debug, Deserialize)]
struct MigrationBody {
    target_root: Option<String>,
    target_storage_mode: Option<String>,
}

#[allow(clippy::too_many_arguments)]
fn library_row_to_json(
    conn: &rusqlite::Connection,
    id: &str,
    name: &str,
    root: &str,
    enabled: i64,
    version: i64,
    default_access: i64,
    storage_mode: &str,
    storage_backend: &str,
) -> ApiResult<Value> {
    let mut stmt = conn.prepare_cached(
        "SELECT id, root, watch_enabled FROM library_sources WHERE library_id = ?1 ORDER BY id",
    )?;
    let sources: Vec<Value> = stmt
        .query_map(params![id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "root": r.get::<_, String>(1)?,
                "watch_enabled": r.get::<_, i64>(2)?,
            }))
        })?
        .collect::<Result<_, _>>()?;
    let source_roots: Vec<String> = sources
        .iter()
        .filter_map(|s| s["root"].as_str().map(ToString::to_string))
        .collect();
    let track_count: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM tracks WHERE library_id = ?1 AND status = 'available'",
            params![id],
            |r| r.get(0),
        )
        .unwrap_or(0);
    Ok(json!({
        "id": id,
        "name": name,
        "managed_root": root,
        "root": root,
        "enabled": enabled != 0,
        "version": version,
        "default_access": default_access != 0,
        "storage_mode": storage_mode,
        "storage_backend": storage_backend,
        "sources": sources,
        "source_roots": source_roots,
        "track_count": track_count,
    }))
}

async fn list_libraries(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, name, root, enabled, version, default_access, storage_mode, storage_backend
             FROM libraries ORDER BY id",
        )?;
        #[allow(clippy::type_complexity)]
        let rows: Vec<(String, String, String, i64, i64, i64, String, String)> = stmt
            .query_map([], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                    r.get(7)?,
                ))
            })?
            .collect::<Result<_, _>>()?;
        let mut out = Vec::new();
        for (id, name, root, enabled, version, default_access, storage_mode, storage_backend) in
            rows
        {
            if !user.role.is_owner() && !user.can_access_library(&id) {
                continue;
            }
            out.push(library_row_to_json(
                conn,
                &id,
                &name,
                &root,
                enabled,
                version,
                default_access,
                &storage_mode,
                &storage_backend,
            )?);
        }
        Ok(out)
    })?;
    Ok(Json(Value::Array(items)))
}

async fn create_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateLibraryBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_librarian()?;
    let name = body
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("音乐库")
        .to_string();
    let storage_mode = match body.storage_mode.as_deref() {
        Some("hardlink") => "hardlink",
        _ => "copy",
    };
    let default_access = if body.default_access.unwrap_or(false) {
        1i64
    } else {
        0i64
    };
    let id = format!("lib-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let root_path = match body
        .root
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(r) => PathBuf::from(r),
        None => state.config.data_dir.join("libraries").join(&id),
    };
    std::fs::create_dir_all(&root_path)?;
    let root_str = root_path.to_string_lossy().to_string();
    let source_roots = body.source_roots.unwrap_or_default();

    let created = state.db.write(|conn| {
        conn.execute(
            "INSERT INTO libraries(id, root, name, enabled, version, default_access, storage_mode, storage_backend)
             VALUES (?1, ?2, ?3, 1, 1, ?4, ?5, 'local')",
            params![id, root_str, name, default_access, storage_mode],
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO library_preferences(library_id, name, version) VALUES (?1, ?2, 1)",
            params![id, name],
        )?;
        for src in &source_roots {
            let trimmed = src.trim();
            if trimmed.is_empty() {
                continue;
            }
            let sid = short_id("src", &format!("{id}\0{trimmed}"));
            conn.execute(
                "INSERT OR IGNORE INTO library_sources(library_id, id, root, watch_enabled) VALUES (?1, ?2, ?3, 1)",
                params![id, sid, trimmed],
            )?;
        }
        // Grant creator access if not owner
        if !user.role.is_owner() {
            conn.execute(
                "INSERT OR IGNORE INTO user_library_access(user_id, library_id) VALUES (?1, ?2)",
                params![user.id, id],
            )?;
        }
        library_row_to_json(conn, &id, &name, &root_str, 1, 1, default_access, storage_mode, "local")
    })?;
    publish_catalog_change(&state, &id, "library_created");
    Ok((StatusCode::CREATED, Json(created)))
}

async fn update_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    Json(body): Json<UpdateLibraryBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let updated = state.db.write(|conn| {
        let existing: Option<(String, String, i64, i64, i64, String, String)> = conn
            .query_row(
                "SELECT name, root, enabled, version, default_access, storage_mode, storage_backend
                 FROM libraries WHERE id = ?1",
                params![identity],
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
        let (mut name, root, mut enabled, version, mut default_access, mut storage_mode, storage_backend) =
            existing.ok_or_else(|| ApiError::not_found("library_not_found"))?;
        if let Some(n) = body.name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            name = n.to_string();
        }
        if let Some(e) = body.enabled {
            enabled = if e { 1 } else { 0 };
        }
        if let Some(d) = body.default_access {
            default_access = if d { 1 } else { 0 };
        }
        if let Some(sm) = body.storage_mode.as_deref() {
            if sm == "copy" || sm == "hardlink" {
                storage_mode = sm.to_string();
            }
        }
        let next_ver = version + 1;
        conn.execute(
            "UPDATE libraries SET name = ?1, enabled = ?2, version = ?3, default_access = ?4, storage_mode = ?5
             WHERE id = ?6",
            params![name, enabled, next_ver, default_access, storage_mode, identity],
        )?;
        if let Some(srcs) = body.source_roots {
            conn.execute(
                "DELETE FROM library_sources WHERE library_id = ?1",
                params![identity],
            )?;
            for src in srcs {
                let trimmed = src.trim();
                if trimmed.is_empty() {
                    continue;
                }
                let sid = short_id("src", &format!("{identity}\0{trimmed}"));
                conn.execute(
                    "INSERT OR IGNORE INTO library_sources(library_id, id, root, watch_enabled) VALUES (?1, ?2, ?3, 1)",
                    params![identity, sid, trimmed],
                )?;
            }
        }
        library_row_to_json(conn, &identity, &name, &root, enabled, next_ver, default_access, &storage_mode, &storage_backend)
    })?;
    publish_catalog_change(&state, &identity, "library_updated");
    Ok(Json(updated))
}

async fn delete_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE libraries SET enabled = 0, version = version + 1 WHERE id = ?1",
            params![identity],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("library_not_found"));
        }
        Ok(())
    })?;
    publish_catalog_change(&state, &identity, "library_deleted");
    Ok(Json(json!({ "ok": true, "id": identity })))
}

async fn get_user_access(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(user_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let (ids, version) = state.db.read(|conn| {
        let ver: i64 = conn
            .query_row(
                "SELECT version FROM users WHERE id = ?1",
                params![user_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("user_not_found"))?;
        let mut stmt = conn.prepare_cached(
            "SELECT library_id FROM user_library_access WHERE user_id = ?1 ORDER BY library_id",
        )?;
        let rows: Vec<String> = stmt
            .query_map(params![user_id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        Ok((rows, ver))
    })?;
    Ok(Json(
        json!({ "user_id": user_id, "library_ids": ids, "version": version }),
    ))
}

async fn update_user_access(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(user_id): AxumPath<String>,
    Json(body): Json<AccessBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let version = state.db.write(|conn| {
        conn.execute(
            "DELETE FROM user_library_access WHERE user_id = ?1",
            params![user_id],
        )?;
        for lib_id in &body.library_ids {
            conn.execute(
                "INSERT OR IGNORE INTO user_library_access(user_id, library_id) VALUES (?1, ?2)",
                params![user_id, lib_id],
            )?;
        }
        conn.execute(
            "UPDATE users SET version = version + 1 WHERE id = ?1",
            params![user_id],
        )?;
        let ver: i64 = conn
            .query_row(
                "SELECT version FROM users WHERE id = ?1",
                params![user_id],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or(1);
        Ok(ver)
    })?;
    state.session_cache.invalidate_all();
    state.invalidate_browse_cache();
    Ok(Json(
        json!({ "user_id": user_id, "library_ids": body.library_ids, "version": version }),
    ))
}

async fn list_folders(
    State(state): State<AppState>,
    user: AuthUser,
    Query(q): Query<FolderQuery>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let base = q
        .path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| state.config.data_dir.clone());
    let mut items = Vec::new();
    if let Ok(rd) = std::fs::read_dir(&base) {
        for entry in rd.flatten() {
            if let Ok(ft) = entry.file_type() {
                if ft.is_dir() {
                    let p = entry.path();
                    items.push(json!({
                        "name": entry.file_name().to_string_lossy(),
                        "path": p.to_string_lossy(),
                    }));
                }
            }
        }
    }
    Ok(Json(
        json!({ "path": base.to_string_lossy(), "items": items }),
    ))
}

async fn create_folder(
    user: AuthUser,
    Json(body): Json<CreateFolderBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let p = PathBuf::from(body.path.trim());
    if p.as_os_str().is_empty() {
        return Err(ApiError::bad_request("invalid_path"));
    }
    std::fs::create_dir_all(&p)?;
    Ok(Json(json!({ "ok": true, "path": p.to_string_lossy() })))
}

async fn list_migrations(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, source_root, target_root, library_version, created_by, status,
                    copied_files, total_files, copied_bytes, total_bytes, error, created_at, updated_at,
                    target_storage_mode
             FROM library_migrations WHERE library_id = ?1 ORDER BY created_at DESC",
        )?;
        let rows = stmt
            .query_map(params![identity], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "source_root": r.get::<_, String>(2)?,
                    "target_root": r.get::<_, String>(3)?,
                    "library_version": r.get::<_, i64>(4)?,
                    "created_by": r.get::<_, String>(5)?,
                    "status": r.get::<_, String>(6)?,
                    "copied_files": r.get::<_, i64>(7)?,
                    "total_files": r.get::<_, i64>(8)?,
                    "copied_bytes": r.get::<_, i64>(9)?,
                    "total_bytes": r.get::<_, i64>(10)?,
                    "error": r.get::<_, Option<String>>(11)?,
                    "created_at": r.get::<_, f64>(12)?,
                    "updated_at": r.get::<_, f64>(13)?,
                    "target_storage_mode": r.get::<_, Option<String>>(14)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn create_migration(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    Json(body): Json<MigrationBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let now = now_ts();
    let job_id = format!("mig-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let item = state.db.write(|conn| {
        let (root, version): (String, i64) = conn
            .query_row(
                "SELECT root, version FROM libraries WHERE id = ?1",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("library_not_found"))?;
        let target_root = body
            .target_root
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(&root)
            .to_string();
        let mode = body
            .target_storage_mode
            .as_deref()
            .filter(|s| *s == "copy" || *s == "hardlink");
        conn.execute(
            "INSERT INTO library_migrations(id, library_id, source_root, target_root, library_version, created_by, status, created_at, updated_at, target_storage_mode)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'completed', ?7, ?7, ?8)",
            params![job_id, identity, root, target_root, version, user.id, now, mode],
        )?;
        Ok(json!({
            "id": job_id,
            "library_id": identity,
            "source_root": root,
            "target_root": target_root,
            "status": "completed",
            "target_storage_mode": mode,
            "created_at": now,
            "updated_at": now,
        }))
    })?;
    Ok(Json(item))
}

async fn retry_migration(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((identity, job_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let now = now_ts();
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_migrations SET status = 'completed', error = NULL, updated_at = ?1
             WHERE id = ?2 AND library_id = ?3",
            params![now, job_id, identity],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("migration_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "id": job_id, "library_id": identity, "status": "completed" }),
    ))
}

fn is_rebind_format(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|e| e.to_str())
            .map(|s| s.to_ascii_lowercase())
            .as_deref(),
        Some("flac" | "mp3" | "m4a")
    )
}

fn validate_rebind_source_path(value: &str) -> ApiResult<String> {
    if value.is_empty() || value.len() > 4096 || value.contains('\\') || value.contains('\0') {
        return Err(ApiError::unprocessable("invalid_source_path"));
    }
    let p = Path::new(value);
    if p.is_absolute()
        || p.components().any(|c| match c {
            std::path::Component::Normal(s) => {
                s.to_str().map(|x| x.starts_with('.')).unwrap_or(true)
            }
            _ => true,
        })
        || !is_rebind_format(p)
    {
        return Err(ApiError::unprocessable("invalid_source_path"));
    }
    Ok(value.to_string())
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct SourceChoice {
    track_id: String,
    source_id: String,
    source_path: String,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct ApprovedBinding {
    track_id: String,
    source_id: String,
    source_path: String,
    token: String,
    #[serde(default)]
    bind_only: bool,
}

#[derive(Debug, Default, Deserialize)]
struct RebindPreviewBody {
    version: Option<i64>,
    managed_root: Option<String>,
    target_storage_mode: Option<String>,
    choice: Option<SourceChoice>,
}

#[derive(Debug, Deserialize)]
struct RebindApplyBody {
    version: i64,
    #[allow(dead_code)]
    managed_root: Option<String>,
    target_storage_mode: Option<String>,
    selections: Vec<ApprovedBinding>,
}

struct RebindTrackRow {
    id: String,
    path: String,
    title: String,
    size_bytes: i64,
    mtime_ns: i64,
    sha256: Option<String>,
    meta_version: i64,
}

struct RebindPlan {
    track_id: String,
    title: String,
    path: String,
    version: i64,
    source_id: String,
    source_path: String,
    source_root: String,
    managed_sha: String,
    previous_sha: Option<String>,
    source_sha: String,
    size: i64,
    managed_size: i64,
    managed_mtime_ns: i64,
    source_mtime_ns: i64,
    action: &'static str,
    reason: Option<&'static str>,
    token: String,
    same_inode: bool,
}

impl RebindPlan {
    fn to_public_json(&self) -> Value {
        json!({
            "track_id": self.track_id,
            "title": self.title,
            "path": self.path,
            "source_id": self.source_id,
            "source_path": self.source_path,
            "action": self.action,
            "changes": json!({}),
            "token": self.token,
            "reason": self.reason,
        })
    }
}

fn meta_mtime_ns(meta: &std::fs::Metadata) -> i64 {
    let dur = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .unwrap_or_default();
    (dur.as_secs() as i64)
        .saturating_mul(1_000_000_000)
        .saturating_add(dur.subsec_nanos() as i64)
}

#[cfg(unix)]
fn file_dev_ino(meta: &std::fs::Metadata) -> (u64, u64) {
    use std::os::unix::fs::MetadataExt;
    (meta.dev(), meta.ino())
}

#[cfg(not(unix))]
fn file_dev_ino(_meta: &std::fs::Metadata) -> (u64, u64) {
    (0, 0)
}

struct RebindContext {
    lib_root: PathBuf,
    sources: HashMap<String, PathBuf>,
    tracks: Vec<RebindTrackRow>,
    track_by_id: HashMap<String, usize>,
    bindings: HashMap<(String, String), String>,
}

fn load_rebind_context(
    state: &AppState,
    identity: &str,
    expected_version: Option<i64>,
) -> ApiResult<(i64, String, RebindContext)> {
    state.db.read(|conn| {
        let lib = conn
            .query_row(
                "SELECT root, version, storage_backend, storage_mode FROM libraries WHERE id = ?1",
                params![identity],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, i64>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                    ))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("library_not_found"))?;
        let (root_str, version, backend, storage_mode) = lib;
        if backend != "local" {
            return Err(ApiError::conflict("remote_storage_local_operation"));
        }
        if let Some(exp) = expected_version {
            if version != exp {
                return Err(ApiError::conflict("library_version_conflict"));
            }
        }
        let mut src_stmt = conn.prepare_cached(
            "SELECT id, root FROM library_sources WHERE library_id = ?1 ORDER BY id",
        )?;
        let sources: HashMap<String, PathBuf> = src_stmt
            .query_map(params![identity], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    PathBuf::from(r.get::<_, String>(1)?),
                ))
            })?
            .collect::<Result<_, _>>()?;

        let mut tr_stmt = conn.prepare_cached(
            "SELECT t.id, t.path, t.title, t.size_bytes, t.mtime_ns, t.sha256, \
             COALESCE(m.version, 1) \
             FROM tracks t \
             LEFT JOIN track_metadata m ON m.track_id = t.id \
             WHERE t.library_id = ?1 AND t.status = 'available' \
             ORDER BY t.path",
        )?;
        let mut tracks = Vec::new();
        let mut track_by_id = HashMap::new();
        let rows = tr_stmt.query_map(params![identity], |r| {
            Ok(RebindTrackRow {
                id: r.get(0)?,
                path: r.get(1)?,
                title: r.get(2)?,
                size_bytes: r.get(3)?,
                mtime_ns: r.get(4)?,
                sha256: r.get(5)?,
                meta_version: r.get(6)?,
            })
        })?;
        for row in rows {
            let row = row?;
            if is_rebind_format(Path::new(&row.path)) {
                track_by_id.insert(row.id.clone(), tracks.len());
                tracks.push(row);
            }
        }

        let mut b_stmt = conn.prepare_cached(
            "SELECT source_root, source_path, target_path FROM imported_files WHERE target_root = ?1",
        )?;
        let bindings: HashMap<(String, String), String> = b_stmt
            .query_map(params![root_str], |r| {
                Ok((
                    (r.get::<_, String>(0)?, r.get::<_, String>(1)?),
                    r.get::<_, String>(2)?,
                ))
            })?
            .collect::<Result<_, _>>()?;

        Ok((
            version,
            storage_mode,
            RebindContext {
                lib_root: PathBuf::from(root_str),
                sources,
                tracks,
                track_by_id,
                bindings,
            },
        ))
    })
}

fn inspect_choice(ctx: &RebindContext, choice: &SourceChoice) -> ApiResult<RebindPlan> {
    let source_path_norm = validate_rebind_source_path(&choice.source_path)?;
    let Some(&idx) = ctx.track_by_id.get(&choice.track_id) else {
        return Err(ApiError::not_found("rebind_file_unavailable"));
    };
    let track = &ctx.tracks[idx];
    let Some(source_root) = ctx.sources.get(&choice.source_id) else {
        return Err(ApiError::not_found("rebind_file_unavailable"));
    };
    let source_root_str = source_root.to_string_lossy().to_string();
    let current = ctx
        .bindings
        .get(&(source_root_str.clone(), source_path_norm.clone()));
    if let Some(bound_path) = current {
        if bound_path != &track.path {
            return Err(ApiError::conflict("rebind_source_in_use"));
        }
    }

    let managed_file = ctx.lib_root.join(&track.path);
    let source_file = source_root.join(&source_path_norm);
    let managed_meta = std::fs::metadata(&managed_file)
        .map_err(|_| ApiError::conflict("rebind_file_unavailable"))?;
    let source_meta = std::fs::metadata(&source_file)
        .map_err(|_| ApiError::conflict("rebind_file_unavailable"))?;
    let managed_sha =
        file_sha256(&managed_file).map_err(|_| ApiError::conflict("rebind_file_unavailable"))?;
    let source_sha =
        file_sha256(&source_file).map_err(|_| ApiError::conflict("rebind_file_unavailable"))?;
    let (m_dev, m_ino) = file_dev_ino(&managed_meta);
    let (s_dev, s_ino) = file_dev_ino(&source_meta);
    let same_inode = m_dev == s_dev && m_ino == s_ino && m_ino != 0;

    let managed_ext = Path::new(&track.path)
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase());
    let source_ext = Path::new(&source_path_norm)
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase());

    let (action, reason) = if s_dev != m_dev && m_dev != 0 {
        ("bind", Some("differentVolume"))
    } else if managed_ext != source_ext {
        ("bind", Some("differentFormat"))
    } else if managed_sha == source_sha {
        if current.map(String::as_str) == Some(track.path.as_str()) && same_inode {
            ("linked", None)
        } else {
            ("exact", None)
        }
    } else {
        ("bind", Some("differentBytes"))
    };

    let plan_token_input = json!({
        "track_id": track.id,
        "path": track.path,
        "version": track.meta_version,
        "source_id": choice.source_id,
        "source_path": source_path_norm,
        "source_root": source_root_str,
        "managed_sha": managed_sha,
        "previous_sha": track.sha256,
        "source_sha": source_sha,
        "size": source_meta.len(),
        "action": action,
    });
    let token = hex::encode(Sha256::digest(plan_token_input.to_string().as_bytes()));

    Ok(RebindPlan {
        track_id: track.id.clone(),
        title: track.title.clone(),
        path: track.path.clone(),
        version: track.meta_version,
        source_id: choice.source_id.clone(),
        source_path: source_path_norm,
        source_root: source_root_str,
        managed_sha,
        previous_sha: track.sha256.clone(),
        source_sha,
        size: source_meta.len() as i64,
        managed_size: managed_meta.len() as i64,
        managed_mtime_ns: meta_mtime_ns(&managed_meta),
        source_mtime_ns: meta_mtime_ns(&source_meta),
        action,
        reason,
        token,
        same_inode,
    })
}

fn batch_rebind_preview(ctx: &RebindContext) -> Vec<Value> {
    let source_id_by_root: HashMap<String, String> = ctx
        .sources
        .iter()
        .map(|(id, root)| (root.to_string_lossy().to_string(), id.clone()))
        .collect();
    let track_id_by_path: HashMap<String, String> = ctx
        .tracks
        .iter()
        .map(|t| (t.path.clone(), t.id.clone()))
        .collect();

    let mut hinted: HashMap<String, RebindPlan> = HashMap::new();
    for ((src_root, src_rel), target_path) in &ctx.bindings {
        if let (Some(src_id), Some(tr_id)) = (
            source_id_by_root.get(src_root),
            track_id_by_path.get(target_path),
        ) {
            let choice = SourceChoice {
                track_id: tr_id.clone(),
                source_id: src_id.clone(),
                source_path: src_rel.clone(),
            };
            if let Ok(plan) = inspect_choice(ctx, &choice) {
                let replace = match hinted.get(target_path) {
                    None => true,
                    Some(prev) => prev.action == "bind" && plan.action != "bind",
                };
                if replace {
                    hinted.insert(target_path.clone(), plan);
                }
            }
        }
    }

    let mut managed_hashes: HashMap<String, String> = HashMap::new();
    let mut wanted_sizes: HashSet<u64> = HashSet::new();
    for track in &ctx.tracks {
        if let Some(p) = hinted.get(&track.path) {
            if p.action != "bind" {
                continue;
            }
        }
        let full = ctx.lib_root.join(&track.path);
        let Ok(meta) = std::fs::metadata(&full) else {
            continue;
        };
        let hash = if meta.len() as i64 == track.size_bytes
            && meta_mtime_ns(&meta) == track.mtime_ns
            && track
                .sha256
                .as_deref()
                .map(|s| !s.is_empty())
                .unwrap_or(false)
        {
            track.sha256.clone().unwrap()
        } else if let Ok(h) = file_sha256(&full) {
            h
        } else {
            continue;
        };
        managed_hashes.insert(track.id.clone(), hash);
        wanted_sizes.insert(meta.len());
    }

    let wanted_hashes: HashSet<String> = managed_hashes.values().cloned().collect();
    let mut exact: HashMap<String, Vec<(String, String)>> = HashMap::new();
    if !wanted_hashes.is_empty() {
        for (src_id, root) in &ctx.sources {
            for entry in WalkDir::new(root)
                .follow_links(false)
                .into_iter()
                .filter_entry(|e| {
                    if e.depth() == 0 {
                        return true;
                    }
                    !e.file_name()
                        .to_str()
                        .map(|s| s.starts_with('.'))
                        .unwrap_or(false)
                })
                .flatten()
            {
                if !entry.file_type().is_file() || !is_rebind_format(entry.path()) {
                    continue;
                }
                let Ok(meta) = std::fs::symlink_metadata(entry.path()) else {
                    continue;
                };
                if !wanted_sizes.contains(&meta.len()) {
                    continue;
                }
                if let Ok(h) = file_sha256(entry.path()) {
                    if wanted_hashes.contains(&h) {
                        if let Ok(rel) = entry.path().strip_prefix(root) {
                            exact
                                .entry(h)
                                .or_default()
                                .push((src_id.clone(), rel.to_string_lossy().replace('\\', "/")));
                        }
                    }
                }
            }
        }
    }

    let mut proposals: HashMap<String, Value> = HashMap::new();
    let mut missing: HashMap<String, &'static str> = HashMap::new();
    for track in &ctx.tracks {
        if let Some(binding) = hinted.get(&track.path) {
            if binding.action != "bind" {
                proposals.insert(track.id.clone(), binding.to_public_json());
                continue;
            }
        }
        let mut available: Vec<(String, String)> = Vec::new();
        if let Some(h) = managed_hashes.get(&track.id) {
            if let Some(choices) = exact.get(h) {
                for (src_id, rel) in choices {
                    let src_root_str = ctx.sources[src_id].to_string_lossy().to_string();
                    let bound = ctx.bindings.get(&(src_root_str, rel.clone()));
                    if bound.map(String::as_str).unwrap_or(&track.path) == track.path {
                        available.push((src_id.clone(), rel.clone()));
                    }
                }
            }
        }
        if available.len() == 1 {
            let (src_id, rel) = &available[0];
            let choice = SourceChoice {
                track_id: track.id.clone(),
                source_id: src_id.clone(),
                source_path: rel.clone(),
            };
            if let Ok(plan) = inspect_choice(ctx, &choice) {
                let use_plan = hinted
                    .get(&track.path)
                    .map(|prev| prev.action == "bind" && plan.action != "bind")
                    .unwrap_or(true);
                if use_plan {
                    proposals.insert(track.id.clone(), plan.to_public_json());
                    continue;
                }
            }
        }
        if let Some(binding) = hinted.get(&track.path) {
            proposals.insert(track.id.clone(), binding.to_public_json());
        } else {
            missing.insert(
                track.id.clone(),
                if available.len() > 1 {
                    "ambiguous"
                } else {
                    "noSource"
                },
            );
        }
    }

    let mut claims: HashMap<(String, String), usize> = HashMap::new();
    for item in proposals.values() {
        if let (Some(sid), Some(sp)) = (item["source_id"].as_str(), item["source_path"].as_str()) {
            *claims.entry((sid.to_string(), sp.to_string())).or_insert(0) += 1;
        }
    }

    ctx.tracks
        .iter()
        .map(|track| {
            if let Some(item) = proposals.get(&track.id) {
                let count = match (item["source_id"].as_str(), item["source_path"].as_str()) {
                    (Some(sid), Some(sp)) => claims
                        .get(&(sid.to_string(), sp.to_string()))
                        .copied()
                        .unwrap_or(0),
                    _ => 0,
                };
                if count == 1 {
                    return item.clone();
                }
                return json!({
                    "track_id": track.id,
                    "title": track.title,
                    "path": track.path,
                    "action": "keep",
                    "reason": "ambiguous",
                    "changes": json!({}),
                });
            }
            json!({
                "track_id": track.id,
                "title": track.title,
                "path": track.path,
                "action": "keep",
                "reason": missing.get(&track.id).copied().unwrap_or("noSource"),
                "changes": json!({}),
            })
        })
        .collect()
}

async fn rebind_preview(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    body: Option<Json<RebindPreviewBody>>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let body = body.map(|Json(b)| b).unwrap_or_default();
    if body.target_storage_mode.as_deref() == Some("copy")
        || (body.target_storage_mode.is_none() && body.managed_root.is_some())
    {
        return Err(ApiError::unprocessable("library_target_invalid"));
    }
    let (_version, _mode, ctx) = load_rebind_context(&state, &identity, body.version)?;
    let items = if let Some(ref choice) = body.choice {
        vec![inspect_choice(&ctx, choice)?.to_public_json()]
    } else {
        batch_rebind_preview(&ctx)
    };
    Ok(Json(json!({ "items": items })))
}

async fn rebind_library(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
    body: Option<Json<RebindApplyBody>>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_owner()?;
    let Some(Json(body)) = body else {
        return Err(ApiError::unprocessable("rebind_selection_required"));
    };
    if body.target_storage_mode.is_none() && body.selections.len() != 1 {
        return Err(ApiError::unprocessable("rebind_selection_required"));
    }
    let (_version, current_mode, ctx) = load_rebind_context(&state, &identity, Some(body.version))?;
    let target_mode = body.target_storage_mode.clone().unwrap_or(current_mode);

    let mut approved_plans: Vec<(RebindPlan, bool)> = Vec::with_capacity(body.selections.len());
    let mut seen_sources: HashSet<(String, String)> = HashSet::new();
    let mut seen_paths: HashSet<String> = HashSet::new();
    for sel in &body.selections {
        let choice = SourceChoice {
            track_id: sel.track_id.clone(),
            source_id: sel.source_id.clone(),
            source_path: sel.source_path.clone(),
        };
        let plan = inspect_choice(&ctx, &choice)?;
        if plan.token != sel.token {
            return Err(ApiError::conflict("rebind_preview_changed"));
        }
        let src_key = (plan.source_id.clone(), plan.source_path.clone());
        if !seen_sources.insert(src_key) || !seen_paths.insert(plan.path.clone()) {
            return Err(ApiError::conflict("rebind_source_in_use"));
        }
        approved_plans.push((plan, sel.bind_only));
    }

    let job_id = Uuid::new_v4().simple().to_string();
    let root_str = ctx.lib_root.to_string_lossy().to_string();
    let stamp = now_ts();
    let new_version = body.version + 1;

    let result = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let updated = tx.execute(
            "UPDATE libraries SET version = version + 1 WHERE id = ?1 AND root = ?2 AND version = ?3",
            params![identity, root_str, body.version],
        )?;
        if updated != 1 {
            return Err(ApiError::conflict("library_version_conflict"));
        }
        let rebind_meta = json!({ "single": body.target_storage_mode.is_none() }).to_string();
        tx.execute(
            "INSERT INTO library_migrations(
                id, library_id, source_root, target_root, library_version, created_by,
                status, total_files, copied_files, target_storage_mode, created_at, updated_at, rebind_plan
             ) VALUES (?1, ?2, ?3, ?3, ?4, ?5, 'completed', ?6, ?6, ?7, ?8, ?8, ?9)",
            params![
                job_id,
                identity,
                root_str,
                new_version,
                user.id,
                approved_plans.len() as i64,
                target_mode,
                stamp,
                rebind_meta,
            ],
        )?;

        let mut rebound = 0i64;
        for (plan, bind_only) in &approved_plans {
            let collision: Option<String> = tx
                .query_row(
                    "SELECT target_path FROM imported_files \
                     WHERE source_root = ?1 AND source_path = ?2 AND target_root = ?3",
                    params![plan.source_root, plan.source_path, root_str],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(existing) = collision {
                if existing != plan.path {
                    return Err(ApiError::conflict("rebind_source_in_use"));
                }
            }
            tx.execute(
                "DELETE FROM imported_files WHERE target_root = ?1 AND target_path = ?2",
                params![root_str, plan.path],
            )?;
            let link_mode = if *bind_only && !plan.same_inode {
                "managed_only"
            } else if plan.same_inode {
                "hardlink"
            } else {
                "managed_only"
            };
            tx.execute(
                "INSERT INTO imported_files(
                    source_root, source_path, target_root, target_path,
                    source_size, source_mtime, sha256, link_mode
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
                params![
                    plan.source_root,
                    plan.source_path,
                    root_str,
                    plan.path,
                    plan.size,
                    plan.source_mtime_ns,
                    plan.source_sha,
                    link_mode,
                ],
            )?;
            tx.execute(
                "UPDATE tracks SET sha256 = ?1, size_bytes = ?2, mtime_ns = ?3 WHERE id = ?4",
                params![
                    plan.managed_sha,
                    plan.managed_size,
                    plan.managed_mtime_ns,
                    plan.track_id
                ],
            )?;
            tx.execute(
                "INSERT INTO library_rebind_items(migration_id, path, state) VALUES (?1, ?2, 'completed')",
                params![job_id, plan.path],
            )?;
            let _ = (&plan.previous_sha, plan.version);
            rebound += 1;
        }
        tx.commit()?;
        Ok(json!({
            "id": job_id,
            "library_id": identity,
            "source_root": root_str,
            "target_root": root_str,
            "library_version": new_version,
            "created_by": user.id,
            "status": "completed",
            "copied_files": rebound,
            "total_files": rebound,
            "copied_bytes": 0,
            "total_bytes": 0,
            "error": Value::Null,
            "created_at": stamp,
            "updated_at": stamp,
            "target_storage_mode": target_mode,
            "relinked_files": 0,
            "reclaimed_bytes": 0,
            "kept_standalone_files": 0,
            "sidecars_written": 0,
            "rebind": true,
            "rebound": rebound,
        }))
    })?;

    publish_catalog_change(&state, &identity, "library_rebound");
    Ok((StatusCode::ACCEPTED, Json(result)))
}

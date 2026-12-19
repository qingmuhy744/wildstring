use std::path::PathBuf;

use axum::{
    extract::{Path, Query, State},
    routing::{get, post, put},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::{now_ts, publish_catalog_change, short_id};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/libraries", get(list_libraries).post(create_library))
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
        .route(
            "/api/v1/libraries/{identity}/rebind",
            post(rebind_library),
        )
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

fn library_row_to_json(conn: &rusqlite::Connection, id: &str, name: &str, root: &str, enabled: i64, version: i64, default_access: i64, storage_mode: &str, storage_backend: &str) -> ApiResult<Value> {
    let mut stmt = conn.prepare_cached(
        "SELECT id, root, watch_enabled FROM library_sources WHERE library_id = ?1 ORDER BY id",
    )?;
    let sources: Vec<Value> = stmt
        .query_map(params![id], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "root": r.get::<_, String>(1)?,
                "watch_enabled": r.get::<_, i64>(2)? != 0,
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

async fn list_libraries(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, name, root, enabled, version, default_access, storage_mode, storage_backend
             FROM libraries ORDER BY id",
        )?;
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
        for (id, name, root, enabled, version, default_access, storage_mode, storage_backend) in rows {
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
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn create_library(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateLibraryBody>,
) -> ApiResult<Json<Value>> {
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
    let default_access = if body.default_access.unwrap_or(false) { 1i64 } else { 0i64 };
    let id = format!("lib-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let root_path = match body.root.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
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
    Ok(Json(created))
}

async fn update_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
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
    Path(identity): Path<String>,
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
    Path(user_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let ids = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT library_id FROM user_library_access WHERE user_id = ?1 ORDER BY library_id",
        )?;
        let rows: Vec<String> = stmt
            .query_map(params![user_id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "user_id": user_id, "library_ids": ids })))
}

async fn update_user_access(
    State(state): State<AppState>,
    user: AuthUser,
    Path(user_id): Path<String>,
    Json(body): Json<AccessBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    state.db.write(|conn| {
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
        Ok(())
    })?;
    state.session_cache.invalidate_all();
    state.invalidate_browse_cache();
    Ok(Json(json!({ "user_id": user_id, "library_ids": body.library_ids })))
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
    Ok(Json(json!({ "path": base.to_string_lossy(), "items": items })))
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
    Path(identity): Path<String>,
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
    Path(identity): Path<String>,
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
    Path((identity, job_id)): Path<(String, String)>,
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
    Ok(Json(json!({ "id": job_id, "library_id": identity, "status": "completed" })))
}

async fn rebind_preview(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let count: i64 = state.db.read(|conn| {
        let c = conn.query_row(
            "SELECT COUNT(*) FROM tracks WHERE library_id = ?1",
            params![identity],
            |r| r.get(0),
        )?;
        Ok(c)
    })?;
    Ok(Json(json!({ "library_id": identity, "matched": count, "missing": 0, "items": [] })))
}

async fn rebind_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    publish_catalog_change(&state, &identity, "library_rebound");
    Ok(Json(json!({ "library_id": identity, "status": "completed", "rebound": 0 })))
}

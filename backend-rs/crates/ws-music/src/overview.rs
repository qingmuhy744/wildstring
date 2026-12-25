use std::path::Path;

use axum::{
    extract::{Path as AxumPath, Query, State},
    http::HeaderMap,
    routing::get,
    Json, Router,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};

use ws_core::{
    auth::{build_info, AuthUser, Role},
    error::{ApiError, ApiResult},
    state::AppState,
    APP_VERSION,
};

use crate::helpers::params::{QueryParams, RouteResult};
use crate::helpers::resolve_library_id;
use crate::transcoding::require_client;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/manage/overview", get(manage_overview))
        .route(
            "/api/v1/manage/preferences",
            get(get_preferences).put(put_preferences),
        )
        .route("/api/v1/imports", get(list_imports))
        .route("/api/v1/scans", get(list_scans))
        .route("/api/v1/scans/{run_id}", get(get_scan))
}

/// Scope check matching Python `auth.require_permission(...)`.
/// Returns 403 `permission_required` when the caller lacks the requested scope.
pub fn require_scope(user: &AuthUser, scope: &str) -> ApiResult<()> {
    let allowed_by_role = match scope {
        "library:inspect" | "metadata:write" | "lyrics:write" => {
            matches!(user.role, Role::Owner | Role::Librarian | Role::Editor)
        }
        "library:import" | "library:delete" | "tasks:control" => {
            matches!(user.role, Role::Owner | Role::Librarian)
        }
        "owner" | "system:admin" => user.role.is_owner(),
        _ => user.role.is_owner(),
    };
    if !allowed_by_role {
        return Err(ApiError::forbidden("permission_required"));
    }
    if let Some(ref scopes) = user.token_scopes {
        if !scopes.iter().any(|s| s == scope || s == "*") {
            return Err(ApiError::forbidden("permission_required"));
        }
    }
    Ok(())
}

fn directory_info(path: &Path) -> Value {
    let path_str = path.to_string_lossy().to_string();
    let readable = std::fs::read_dir(path)
        .map(|mut entries| {
            let _ = entries.next();
            true
        })
        .unwrap_or(false);
    if !readable {
        return json!({
            "path": path_str,
            "available": false,
            "free_bytes": Value::Null,
            "total_bytes": Value::Null,
        });
    }
    let (free_bytes, total_bytes) = disk_usage_bytes(path);
    json!({
        "path": path_str,
        "available": true,
        "free_bytes": free_bytes,
        "total_bytes": total_bytes,
    })
}

fn disk_usage_bytes(path: &Path) -> (Option<u64>, Option<u64>) {
    let Ok(output) = std::process::Command::new("stat")
        .arg("-f")
        .arg("-c")
        .arg("%a %b %S")
        .arg(path)
        .output()
    else {
        return (None, None);
    };
    if !output.status.success() {
        return (None, None);
    }
    let text = String::from_utf8_lossy(&output.stdout);
    let mut parts = text.split_whitespace();
    let (Some(avail), Some(blocks), Some(frsize)) = (
        parts.next().and_then(|s| s.parse::<u64>().ok()),
        parts.next().and_then(|s| s.parse::<u64>().ok()),
        parts.next().and_then(|s| s.parse::<u64>().ok()),
    ) else {
        return (None, None);
    };
    (avail.checked_mul(frsize), blocks.checked_mul(frsize))
}

fn read_connection_policy(conn: &Connection) -> String {
    conn.query_row(
        "SELECT connection_policy FROM server_settings WHERE id = 1",
        [],
        |r| r.get::<_, Option<String>>(0),
    )
    .optional()
    .ok()
    .flatten()
    .flatten()
    .unwrap_or_else(|| "legacy".to_string())
}

fn read_preferences(conn: &Connection, library_id: Option<&str>) -> ApiResult<Value> {
    let Some(lib_id) = library_id else {
        return Ok(json!({ "name": "我的曲库", "version": 1 }));
    };
    let row = conn
        .query_row(
            "SELECT COALESCE(p.name, l.name) AS name, COALESCE(p.version, 1) AS version \
             FROM libraries l \
             LEFT JOIN library_preferences p ON p.library_id = l.id \
             WHERE l.id = ?1",
            params![lib_id],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)),
        )
        .optional()?;
    Ok(match row {
        Some((name, version)) => json!({ "name": name, "version": version }),
        None => json!({ "name": "我的曲库", "version": 1 }),
    })
}

fn read_scan_report(conn: &Connection, library_id: &str, run_id: &str) -> ApiResult<Option<Value>> {
    let row = conn
        .query_row(
            "SELECT id, status, started_at, finished_at, counts \
             FROM scan_runs WHERE id = ?1 AND library_id = ?2",
            params![run_id, library_id],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, String>(4)?,
                ))
            },
        )
        .optional()?;
    let Some((id, status, started_at, finished_at, counts_raw)) = row else {
        return Ok(None);
    };
    let mut err_stmt = conn.prepare_cached(
        "SELECT path, code FROM scan_errors WHERE run_id = ?1 ORDER BY id LIMIT 100",
    )?;
    let errors: Vec<Value> = err_stmt
        .query_map(params![run_id], |r| {
            Ok(json!({
                "path": r.get::<_, String>(0)?,
                "code": r.get::<_, String>(1)?,
            }))
        })?
        .collect::<Result<_, _>>()?;
    let counts: Value = serde_json::from_str(&counts_raw).unwrap_or_else(|_| json!({}));
    Ok(Some(json!({
        "id": id,
        "status": status,
        "started_at": started_at,
        "finished_at": finished_at,
        "counts": counts,
        "errors": errors,
    })))
}

fn read_scans(conn: &Connection, library_id: &str, limit: i64) -> ApiResult<Vec<Value>> {
    let mut stmt = conn.prepare_cached(
        "SELECT id FROM scan_runs WHERE library_id = ?1 ORDER BY started_at DESC LIMIT ?2",
    )?;
    let ids: Vec<String> = stmt
        .query_map(params![library_id, limit], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    let mut out = Vec::with_capacity(ids.len());
    for id in ids {
        if let Some(report) = read_scan_report(conn, library_id, &id)? {
            out.push(report);
        }
    }
    Ok(out)
}

fn try_active_library_id(conn: &Connection, user: &AuthUser) -> Option<String> {
    resolve_library_id(conn, user).ok()
}

async fn manage_overview(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let owner = user.role.is_owner();
    let cfg = &state.config;

    let payload = state.db.read(|conn| {
        let schema_version: i64 = conn
            .query_row("PRAGMA user_version", [], |r| r.get(0))
            .unwrap_or(0);
        let connection_policy = read_connection_policy(conn);
        let deployment = json!({
            "host": cfg.host,
            "port": cfg.port,
            "cookie_secure": cfg.cookie_secure,
            "connection_policy": connection_policy,
            "source_readonly": true,
            "metadata_writeback": false,
        });

        let Some(library_id) = try_active_library_id(conn, &user) else {
            let unavailable = json!({
                "path": "",
                "available": false,
                "free_bytes": Value::Null,
                "total_bytes": Value::Null,
            });
            return Ok(json!({
                "library_configured": false,
                "active_job": Value::Null,
                "version": APP_VERSION,
                "build": build_info(),
                "schema_version": schema_version,
                "preferences": { "name": "", "version": 1 },
                "counts": { "tracks": 0, "size_bytes": 0, "unavailable": 0 },
                "albums": 0,
                "artists": 0,
                "storage_backend": "local",
                "source": unavailable,
                "library": unavailable,
                "data": directory_info(&cfg.data_dir),
                "last_scan": Value::Null,
                "deployment": deployment,
            }));
        };

        let (tracks, size_bytes, unavailable_count): (i64, i64, i64) = conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(size_bytes), 0), \
             COALESCE(SUM(CASE WHEN status != 'available' THEN 1 ELSE 0 END), 0) \
             FROM tracks WHERE library_id = ?1",
            params![library_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;

        let albums: i64 = conn
            .query_row(
                "SELECT COUNT(DISTINCT album_id) FROM tracks \
                 WHERE library_id = ?1 AND status = 'available' AND album_id IS NOT NULL",
                params![library_id],
                |r| r.get(0),
            )
            .unwrap_or(0);

        let artists: i64 = conn
            .query_row(
                "SELECT COUNT(DISTINCT j.value) FROM tracks t, json_each(t.artists) j \
                 WHERE t.library_id = ?1 AND t.status = 'available' AND TRIM(j.value) != ''",
                params![library_id],
                |r| r.get(0),
            )
            .unwrap_or(0);

        let active_job: Option<String> = conn
            .query_row(
                "SELECT id FROM admin_jobs WHERE library_id = ?1 AND status IN ('queued', 'running') LIMIT 1",
                params![library_id],
                |r| r.get(0),
            )
            .optional()?;

        let lib_root: Option<String> = conn
            .query_row(
                "SELECT root FROM libraries WHERE id = ?1",
                params![library_id],
                |r| r.get(0),
            )
            .optional()?;

        let source_root: Option<String> = conn
            .query_row(
                "SELECT root FROM library_sources WHERE library_id = ?1 ORDER BY id LIMIT 1",
                params![library_id],
                |r| r.get(0),
            )
            .optional()?;

        let remote_row: Option<(String, String, Option<String>, i64, i64)> = conn
            .query_row(
                "SELECT root_folder_id, root_folder_name, last_synced_at, cache_max_mb, version \
                 FROM library_remote_storage WHERE collection = 'music' AND library_id = ?1",
                params![library_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()?;

        let preferences = read_preferences(conn, Some(&library_id))?;
        let last_scan = read_scans(conn, &library_id, 1)?.into_iter().next();

        let src_dir = source_root
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| cfg.music_dir.clone());
        let lib_dir = lib_root
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| cfg.library_dir());

        let mut obj = json!({
            "library_configured": true,
            "active_job": active_job,
            "version": APP_VERSION,
            "build": build_info(),
            "schema_version": schema_version,
            "preferences": preferences,
            "counts": {
                "tracks": tracks,
                "size_bytes": size_bytes,
                "unavailable": unavailable_count,
            },
            "albums": albums,
            "artists": artists,
            "storage_backend": if remote_row.is_some() { "gdrive" } else { "local" },
            "source": directory_info(&src_dir),
            "library": directory_info(&lib_dir),
            "data": directory_info(&cfg.data_dir),
            "last_scan": last_scan,
            "deployment": deployment,
        });
        if let Some((folder_id, folder_name, last_synced_at, cache_max_mb, version)) = remote_row {
            if owner {
                obj["remote"] = json!({
                    "root_folder_id": folder_id,
                    "root_folder_name": folder_name,
                    "last_synced_at": last_synced_at,
                    "cache_max_mb": cache_max_mb,
                    "version": version,
                });
            }
        }
        Ok(obj)
    })?;

    Ok(Json(payload))
}

async fn get_preferences(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let prefs = state.db.read(|conn| {
        let lib_id = try_active_library_id(conn, &user);
        read_preferences(conn, lib_id.as_deref())
    })?;
    Ok(Json(prefs))
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct PreferencesUpdateBody {
    name: String,
    version: i64,
}

async fn put_preferences(
    State(state): State<AppState>,
    headers: HeaderMap,
    user: AuthUser,
    body: Result<Json<PreferencesUpdateBody>, axum::extract::rejection::JsonRejection>,
) -> ApiResult<Json<Value>> {
    require_client(&headers)?;
    user.require_owner()?;

    let Json(body) = body.map_err(|e| ApiError::unprocessable(e.body_text()))?;
    let name = body.name.trim().to_string();
    let name_len = name.chars().count();
    if name_len == 0 || name_len > 100 {
        return Err(ApiError::unprocessable("invalid_name"));
    }
    if body.version < 1 {
        return Err(ApiError::unprocessable("invalid_version"));
    }

    let prefs = state.db.write(|conn| {
        let Some(library_id) = try_active_library_id(conn, &user) else {
            return Err(ApiError::conflict("music_library_required"));
        };
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT OR IGNORE INTO library_preferences(library_id) VALUES (?1)",
            params![library_id],
        )?;
        let changed = tx.execute(
            "UPDATE library_preferences SET name = ?1, version = version + 1 \
             WHERE library_id = ?2 AND version = ?3",
            params![name, library_id, body.version],
        )?;
        if changed != 1 {
            return Err(ApiError::conflict("settings_version_conflict"));
        }
        tx.execute(
            "UPDATE libraries SET name = ?1, version = version + 1 WHERE id = ?2",
            params![name, library_id],
        )?;
        tx.commit()?;
        read_preferences(conn, Some(&library_id))
    })?;

    Ok(Json(prefs))
}

async fn list_imports(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let mut qp = QueryParams::new(raw);
    let limit = qp.int("limit", 20, Some(1), Some(100));
    qp.finish()?;

    let owner = user.role.is_owner();
    let items = state.db.read(|conn| {
        let rows: Vec<Value> = if owner {
            let mut stmt = conn.prepare_cached(
                "SELECT id, status, started_at, finished_at, counts, errors \
                 FROM import_runs ORDER BY started_at DESC LIMIT ?1",
            )?;
            let mapped = stmt.query_map(params![limit], map_import_row)?;
            mapped.collect::<Result<_, _>>()?
        } else {
            let lib_id = resolve_library_id(conn, &user)?;
            let mut stmt = conn.prepare_cached(
                "SELECT r.id, r.status, r.started_at, r.finished_at, r.counts, r.errors \
                 FROM import_runs r \
                 WHERE EXISTS( \
                     SELECT 1 FROM admin_jobs j \
                     WHERE j.import_id = r.id AND j.library_id = ?1 \
                 ) \
                 ORDER BY r.started_at DESC LIMIT ?2",
            )?;
            let mapped = stmt.query_map(params![lib_id, limit], map_import_row)?;
            mapped.collect::<Result<_, _>>()?
        };
        Ok(rows)
    })?;

    Ok(Json(Value::Array(items)))
}

fn map_import_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let counts_raw: String = r.get(4)?;
    let errors_raw: String = r.get(5)?;
    let counts: Value = serde_json::from_str(&counts_raw).unwrap_or_else(|_| json!({}));
    let errors: Value = serde_json::from_str(&errors_raw).unwrap_or_else(|_| json!([]));
    Ok(json!({
        "id": r.get::<_, String>(0)?,
        "status": r.get::<_, String>(1)?,
        "started_at": r.get::<_, String>(2)?,
        "finished_at": r.get::<_, Option<String>>(3)?,
        "counts": counts,
        "errors": errors,
    }))
}

async fn list_scans(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let mut qp = QueryParams::new(raw);
    let limit = qp.int("limit", 20, Some(1), Some(100));
    qp.finish()?;

    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        read_scans(conn, &lib_id, limit)
    })?;

    Ok(Json(Value::Array(items)))
}

async fn get_scan(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(run_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let report = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        read_scan_report(conn, &lib_id, &run_id)
    })?;
    match report {
        Some(r) => Ok(Json(r)),
        None => Err(ApiError::not_found("scan_not_found")),
    }
}

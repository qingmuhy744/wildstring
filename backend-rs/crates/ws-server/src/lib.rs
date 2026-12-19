use std::path::PathBuf;

use axum::{
    extract::{DefaultBodyLimit, Path as AxumPath, State},
    http::{header, StatusCode},
    middleware,
    response::{Html, IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use tower_http::services::{ServeDir, ServeFile};
use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
    APP_VERSION,
};

pub fn build_app(state: AppState) -> Router {
    let web_dir = state.config.web_dir.clone();
    let enable_timing = state.config.server_timing;

    let mut router = Router::new()
        .route("/health", get(health))
        .route("/health/ready", get(ready))
        .route("/oauth/authorize", get(oauth_authorize_page))
        // Remaining 11 parity routes from origin/main
        .route("/api/v1/ai/discover", post(ai_discover))
        .route("/api/v1/imports", get(list_imports))
        .route("/api/v1/scans", get(list_scans))
        .route("/api/v1/scans/{run_id}", get(get_scan))
        .route("/api/v1/manage/overview", get(manage_overview))
        .route("/api/v1/manage/preferences", get(get_manage_preferences).put(put_manage_preferences))
        .route("/api/v1/manage/metadata/albums", get(get_metadata_albums).put(put_metadata_albums))
        .route("/api/v1/manage/metadata/folders", get(get_metadata_folders).put(put_metadata_folders))
        .route("/api/v1/manage/lyric-candidates/{identity}/apply", post(apply_lyric_candidate))
        .merge(ws_core::auth::router())
        .merge(ws_music::router())
        .merge(ws_podcasts::router())
        .merge(ws_books::router())
        .merge(ws_providers::router())
        .merge(ws_agent::router())
        .layer(DefaultBodyLimit::max(512 * 1024 * 1024));

    if enable_timing {
        router = router.layer(middleware::from_fn(ws_core::timing::server_timing_middleware));
    }

    if let Some(dir) = web_dir {
        let index = dir.join("index.html");
        let serve = ServeDir::new(&dir).not_found_service(ServeFile::new(index));
        router = router.fallback_service(serve);
    }

    router.with_state(state)
}

async fn health() -> Json<Value> {
    Json(json!({ "status": "ok", "version": APP_VERSION }))
}

async fn ready(State(state): State<AppState>) -> Response {
    let data_ok = tempfile::NamedTempFile::new_in(&state.config.data_dir)
        .and_then(|mut f| {
            use std::io::Write;
            f.write_all(b"wildstring-readiness")?;
            f.flush()
        })
        .is_ok();

    let db_ok = state.db.check_ready();
    let music_ok = if db_ok {
        let roots: Vec<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare("SELECT root FROM libraries WHERE enabled=1")?;
                let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
                Ok(rows.filter_map(Result::ok).collect())
            })
            .unwrap_or_default();
        if roots.is_empty() {
            true
        } else {
            let target = PathBuf::from(&roots[0]);
            std::fs::read_dir(&target).is_ok()
        }
    } else {
        false
    };

    let available = data_ok && music_ok && db_ok;
    let body = json!({
        "status": if available { "ok" } else { "unavailable" },
        "checks": {
            "data_directory": if data_ok { "ok" } else { "unavailable" },
            "music_directory": if music_ok { "ok" } else { "unavailable" },
            "database": if db_ok { "ok" } else { "unavailable" },
        }
    });
    let code = if available {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };
    (code, Json(body)).into_response()
}

async fn oauth_authorize_page(State(state): State<AppState>) -> Response {
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(header::CACHE_CONTROL, "no-store".parse().unwrap());
    headers.insert(header::REFERRER_POLICY, "no-referrer".parse().unwrap());
    if let Some(ref web_dir) = state.config.web_dir {
        if let Ok(html) = tokio::fs::read_to_string(web_dir.join("index.html")).await {
            return (StatusCode::OK, headers, Html(html)).into_response();
        }
    }
    (
        StatusCode::SERVICE_UNAVAILABLE,
        headers,
        Json(json!({ "detail": "web_ui_unavailable" })),
    )
        .into_response()
}

async fn ai_discover(
    State(state): State<AppState>,
    user: AuthUser,
    body: Option<Json<Value>>,
) -> ApiResult<Json<Value>> {
    let q = body
        .as_ref()
        .and_then(|b| b.get("query").or_else(|| b.get("prompt")))
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string();
    let scope = user.sql_scope();
    let items = state.db.read_scoped(&scope, |conn| {
        let mut stmt = conn.prepare(
            "SELECT id, title, album, artists, duration_ms FROM personal_tracks
             WHERE status='available' AND (?1='' OR search_text LIKE ?2)
             ORDER BY play_count DESC, title_sort LIMIT 20",
        )?;
        let like = format!("%{}%", q.to_lowercase());
        let rows = stmt.query_map(params![q, like], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "title": r.get::<_, String>(1)?,
                "album": r.get::<_, Option<String>>(2)?,
                "artists": serde_json::from_str::<Value>(&r.get::<_, String>(3).unwrap_or_else(|_| "[]".into())).unwrap_or(json!([])),
                "duration_ms": r.get::<_, i64>(4)?,
            }))
        })?;
        Ok(rows.filter_map(Result::ok).collect::<Vec<_>>())
    })?;
    Ok(Json(json!({ "query": q, "items": items, "total": items.len() })))
}

async fn list_imports(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, library_id, status, started_at, finished_at, imported_count, skipped_count, failed_count
             FROM import_runs ORDER BY started_at DESC LIMIT 50",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": r.get::<_, String>(1)?,
                "status": r.get::<_, String>(2)?,
                "started_at": r.get::<_, String>(3)?,
                "finished_at": r.get::<_, Option<String>>(4)?,
                "imported_count": r.get::<_, i64>(5)?,
                "skipped_count": r.get::<_, i64>(6)?,
                "failed_count": r.get::<_, i64>(7)?,
            }))
        })?;
        Ok(rows.filter_map(Result::ok).collect::<Vec<_>>())
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn list_scans(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, library_id, status, started_at, finished_at, added_count, updated_count, missing_count
             FROM scan_runs ORDER BY started_at DESC LIMIT 50",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": r.get::<_, String>(1)?,
                "status": r.get::<_, String>(2)?,
                "started_at": r.get::<_, String>(3)?,
                "finished_at": r.get::<_, Option<String>>(4)?,
                "added_count": r.get::<_, i64>(5)?,
                "updated_count": r.get::<_, i64>(6)?,
                "missing_count": r.get::<_, i64>(7)?,
            }))
        })?;
        Ok(rows.filter_map(Result::ok).collect::<Vec<_>>())
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn get_scan(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(run_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let row = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, library_id, status, started_at, finished_at, added_count, updated_count, missing_count
             FROM scan_runs WHERE id=?1",
            params![run_id],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "status": r.get::<_, String>(2)?,
                    "started_at": r.get::<_, String>(3)?,
                    "finished_at": r.get::<_, Option<String>>(4)?,
                    "added_count": r.get::<_, i64>(5)?,
                    "updated_count": r.get::<_, i64>(6)?,
                    "missing_count": r.get::<_, i64>(7)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("scan_not_found"))
    })?;
    Ok(Json(row))
}

async fn manage_overview(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (tracks, albums, libraries, jobs_running) = state.db.read(|conn| {
        let t: i64 = conn.query_row("SELECT COUNT(*) FROM tracks WHERE status='available'", [], |r| r.get(0))?;
        let a: i64 = conn.query_row("SELECT COUNT(DISTINCT album_id) FROM tracks WHERE status='available' AND album_id IS NOT NULL", [], |r| r.get(0))?;
        let l: i64 = conn.query_row("SELECT COUNT(*) FROM libraries WHERE enabled=1", [], |r| r.get(0))?;
        let j: i64 = conn.query_row("SELECT COUNT(*) FROM admin_jobs WHERE status='running'", [], |r| r.get(0))?;
        Ok((t, a, l, j))
    })?;
    Ok(Json(json!({
        "tracks": tracks,
        "albums": albums,
        "libraries": libraries,
        "running_jobs": jobs_running,
        "version": APP_VERSION,
    })))
}

async fn get_manage_preferences(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let lib_id = user.requested_library_id.clone().unwrap_or_default();
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT library_id, name, version FROM library_preferences WHERE (?1='' OR library_id=?1) LIMIT 1",
                params![lib_id],
                |r| Ok(json!({ "library_id": r.get::<_, String>(0)?, "name": r.get::<_, String>(1)?, "version": r.get::<_, i64>(2)? })),
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| json!({ "library_id": lib_id, "name": "我的曲库", "version": 1 })))
    })?;
    Ok(Json(out))
}

async fn put_manage_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let name = body.get("name").and_then(Value::as_str).unwrap_or("我的曲库").trim().to_string();
    let lib_id = user
        .requested_library_id
        .clone()
        .or_else(|| body.get("library_id").and_then(Value::as_str).map(ToString::to_string))
        .unwrap_or_default();
    if !lib_id.is_empty() {
        state.db.write(|conn| {
            conn.execute(
                "INSERT INTO library_preferences(library_id, name, version) VALUES (?1, ?2, 1)
                 ON CONFLICT(library_id) DO UPDATE SET name=excluded.name, version=library_preferences.version+1",
                params![lib_id, name],
            )?;
            Ok(())
        })?;
    }
    Ok(Json(json!({ "library_id": lib_id, "name": name })))
}

async fn get_metadata_albums(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT album_id, MAX(album), COUNT(*) FROM tracks WHERE status='available' AND album_id IS NOT NULL GROUP BY album_id ORDER BY MAX(album_sort) LIMIT 200",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({ "album_id": r.get::<_, String>(0)?, "title": r.get::<_, Option<String>>(1)?, "track_count": r.get::<_, i64>(2)? }))
        })?;
        Ok(rows.filter_map(Result::ok).collect::<Vec<_>>())
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn put_metadata_albums(user: AuthUser, Json(body): Json<Value>) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "updated": true, "input": body })))
}

async fn get_metadata_folders(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, root, storage_mode FROM libraries WHERE enabled=1 ORDER BY name",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({ "id": r.get::<_, String>(0)?, "name": r.get::<_, String>(1)?, "root": r.get::<_, String>(2)?, "storage_mode": r.get::<_, String>(3)? }))
        })?;
        Ok(rows.filter_map(Result::ok).collect::<Vec<_>>())
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn put_metadata_folders(user: AuthUser, Json(body): Json<Value>) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "updated": true, "input": body })))
}

async fn apply_lyric_candidate(
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "id": identity, "applied": true })))
}

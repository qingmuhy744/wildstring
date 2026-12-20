use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::UNIX_EPOCH;

use axum::{
    extract::{Multipart, Path as AxumPath, Query, State},
    http::StatusCode,
    routing::{delete, get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use tokio::sync::Semaphore;
use uuid::Uuid;
use walkdir::WalkDir;

use ws_core::{
    auth::AuthUser,
    browse_keys::{album_label, track_browse_keys},
    error::{ApiError, ApiResult},
    state::AppState,
};
use ws_media::{
    fs::{copy_or_hardlink, safe_join, sanitize_segment},
    tags::{file_sha256, read_audio_metadata},
};

use crate::helpers::{
    build_search_text, ensure_default_scan_run, finish_scan_run, make_album_id, make_track_id,
    now_iso, now_ts, publish_catalog_change, resolve_library_id,
};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/manage/library/sources", get(list_sources))
        .route("/api/v1/manage/library/folders", get(list_library_folders))
        .route("/api/v1/manage/library/import", post(trigger_import))
        .route(
            "/api/v1/manage/library/import/preview",
            post(preview_import),
        )
        .route("/api/v1/manage/library/scan", post(trigger_scan))
        .route("/api/v1/manage/library/upload", post(upload_tracks))
        .route("/api/v1/manage/library/trash", get(list_trash))
        .route(
            "/api/v1/manage/library/trash/{identity}",
            delete(purge_trash_item),
        )
        .route(
            "/api/v1/manage/library/trash/{identity}/restore",
            post(restore_trash_item),
        )
        .route("/api/v1/manage/jobs", get(list_jobs).post(create_job))
        .route("/api/v1/manage/jobs/{job_id}", get(get_job))
        .route("/api/v1/manage/export-sidecars", post(export_sidecars))
        .route("/api/v1/manage/intake/items", get(list_intake_items))
        .route(
            "/api/v1/manage/intake/items/{item_id}/approve",
            post(approve_intake_item),
        )
        .route(
            "/api/v1/manage/intake/items/{item_id}/ignore",
            post(ignore_intake_item),
        )
        .route(
            "/api/v1/manage/intake/items/{item_id}/retry",
            post(retry_intake_item),
        )
        .route(
            "/api/v1/manage/intake/settings",
            get(get_intake_settings).put(update_intake_settings),
        )
}

fn is_audio_file(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|e| e.to_str())
            .map(|s| s.to_ascii_lowercase())
            .as_deref(),
        Some("mp3" | "flac" | "m4a" | "mp4" | "aac" | "ogg" | "opus" | "wav" | "aiff" | "aif")
    )
}

struct PreparedTrack {
    source_rel: String,
    target_rel: String,
    source_size: i64,
    source_mtime: i64,
    managed_size: i64,
    mtime_ns: i64,
    sha256: String,
    link_mode: &'static str,
    title: String,
    title_source: String,
    artists: Vec<String>,
    album: Option<String>,
    album_artists: Vec<String>,
    track_number: Option<i64>,
    disc_number: Option<i64>,
    duration_ms: i64,
    format: String,
    sample_rate: Option<i64>,
    channels: Option<i64>,
    has_cover: bool,
    lyrics: Option<String>,
    extra: Value,
    title_group: &'static str,
    title_sort: String,
    album_group: &'static str,
    album_sort: String,
    album_artist_sort: Option<String>,
    track_artist_sort: String,
    album_id: String,
    search_text: String,
    observed: Value,
}

fn process_one_file(
    library_id: &str,
    source_root: &Path,
    target_root: &Path,
    src_path: &Path,
    hardlink: bool,
) -> anyhow::Result<PreparedTrack> {
    let source_rel = src_path
        .strip_prefix(source_root)
        .unwrap_or(src_path)
        .to_string_lossy()
        .replace('\\', "/");
    let src_meta = std::fs::metadata(src_path)?;
    let source_size = src_meta.len() as i64;
    let source_mtime_dur = src_meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .unwrap_or_default();
    let source_mtime = source_mtime_dur.as_secs() as i64;

    let (audio, _) = read_audio_metadata(src_path, false)?;
    let sha = file_sha256(src_path)?;

    // Sidecar .lrc lyrics if embedded lyrics absent
    let sidecar_lrc = src_path.with_extension("lrc");
    let lyrics = if audio.lyrics.is_some() {
        audio.lyrics.clone()
    } else if sidecar_lrc.is_file() {
        std::fs::read_to_string(&sidecar_lrc).ok()
    } else {
        None
    };

    // Organize managed target path cleanly: Artist/Album/Filename
    let primary_artist = audio
        .album_artists
        .first()
        .or_else(|| audio.artists.first())
        .map(String::as_str)
        .unwrap_or("Unknown Artist");
    let album_name = album_label(audio.album.as_deref());
    let ext = src_path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("bin")
        .to_ascii_lowercase();
    let short_hash = &sha[..8];
    let file_stem = src_path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("track");
    let dst_file = format!("{}-{}.{}", sanitize_segment(file_stem), short_hash, ext);
    let target_rel = format!(
        "{}/{}/{}",
        sanitize_segment(primary_artist),
        sanitize_segment(album_name),
        dst_file
    );
    let dst_path = target_root.join(&target_rel);

    let link_mode = if dst_path.exists() {
        if hardlink {
            "hardlink"
        } else {
            "copy"
        }
    } else {
        copy_or_hardlink(src_path, &dst_path, hardlink)?;
        if hardlink {
            "hardlink"
        } else {
            "copy"
        }
    };

    // Stat the managed destination file so tracks.size_bytes / tracks.mtime_ns match
    // what streaming (transcoding.rs) verifies on disk.
    let dst_meta = std::fs::metadata(&dst_path)?;
    let managed_size = dst_meta.len() as i64;
    let dst_mtime_dur = dst_meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .unwrap_or_default();
    let mtime_ns = (dst_mtime_dur.as_secs() as i64)
        .saturating_mul(1_000_000_000)
        .saturating_add(dst_mtime_dur.subsec_nanos() as i64);

    let bk = track_browse_keys(
        &audio.title,
        audio.album.as_deref(),
        &audio.artists,
        &audio.album_artists,
    );
    let album_artist_key = if !audio.album_artists.is_empty() {
        audio.album_artists.as_slice()
    } else {
        audio.artists.as_slice()
    };
    let album_id = make_album_id(library_id, album_name, album_artist_key);
    let search_text = build_search_text(
        &audio.title,
        &audio.artists,
        audio.album.as_deref(),
        &audio.album_artists,
    );

    let observed = json!({
        "title": audio.title,
        "artists": audio.artists,
        "album": audio.album,
        "album_artists": audio.album_artists,
        "track_number": audio.track_number,
        "disc_number": audio.disc_number,
        "year": audio.year,
        "genre": audio.genre,
    });

    Ok(PreparedTrack {
        source_rel,
        target_rel,
        source_size,
        source_mtime,
        managed_size,
        mtime_ns,
        sha256: sha,
        link_mode,
        title: audio.title,
        title_source: audio.title_source,
        artists: audio.artists,
        album: audio.album,
        album_artists: audio.album_artists,
        track_number: audio.track_number,
        disc_number: audio.disc_number,
        duration_ms: audio.duration_ms,
        format: audio.format,
        sample_rate: audio.sample_rate,
        channels: audio.channels,
        has_cover: audio.has_cover,
        lyrics,
        extra: audio.extra,
        title_group: bk.title_group,
        title_sort: bk.title_sort,
        album_group: bk.album_group,
        album_sort: bk.album_sort,
        album_artist_sort: bk.album_artist_sort,
        track_artist_sort: bk.track_artist_sort,
        album_id,
        search_text,
        observed,
    })
}

fn collect_audio_files(root: &Path) -> Vec<PathBuf> {
    if !root.exists() {
        return Vec::new();
    }
    let mut files = Vec::new();
    for entry in WalkDir::new(root).follow_links(false).into_iter().flatten() {
        if entry.file_type().is_file() && is_audio_file(entry.path()) {
            files.push(entry.into_path());
        }
    }
    files.sort();
    files
}

fn commit_prepared_tracks(
    state: &AppState,
    library_id: &str,
    source_root: &str,
    target_root: &str,
    prepared: Vec<PreparedTrack>,
    errors: Vec<Value>,
) -> ApiResult<(String, String, Value)> {
    let import_id = format!("imp-{}", Uuid::new_v4().simple());
    let now = now_iso();
    let imported_count = prepared.len();
    let error_count = errors.len();
    let counts = json!({
        "imported": imported_count,
        "skipped": 0,
        "errors": error_count,
    });

    let scan_id = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let scan_id = ensure_default_scan_run(&tx, library_id)?;
        tx.execute(
            "INSERT INTO import_runs(id, status, started_at, counts, errors)
             VALUES (?1, 'running', ?2, '{}', '[]')",
            params![import_id, now],
        )?;

        {
            let mut track_stmt = tx.prepare_cached(
                "INSERT INTO tracks(
                    id, library_id, path, title, title_source, artists, album, album_artists,
                    track_number, disc_number, duration_ms, format, sample_rate, channels,
                    has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id,
                    added_at, extra, title_sort, title_group, album_sort, album_group,
                    album_artist_sort, track_artist_sort, sha256
                ) VALUES (
                    ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8,
                    ?9, ?10, ?11, ?12, ?13, ?14,
                    ?15, ?16, ?17, 'available', ?18, ?19, ?20,
                    ?21, ?22, ?23, ?24, ?25, ?26,
                    ?27, ?28, ?29
                )
                ON CONFLICT(library_id, path) DO UPDATE SET
                    title = excluded.title,
                    title_source = excluded.title_source,
                    artists = excluded.artists,
                    album = excluded.album,
                    album_artists = excluded.album_artists,
                    track_number = excluded.track_number,
                    disc_number = excluded.disc_number,
                    duration_ms = excluded.duration_ms,
                    format = excluded.format,
                    sample_rate = excluded.sample_rate,
                    channels = excluded.channels,
                    has_cover = excluded.has_cover,
                    size_bytes = excluded.size_bytes,
                    mtime_ns = excluded.mtime_ns,
                    status = 'available',
                    seen_run = excluded.seen_run,
                    search_text = excluded.search_text,
                    album_id = excluded.album_id,
                    extra = excluded.extra,
                    title_sort = excluded.title_sort,
                    title_group = excluded.title_group,
                    album_sort = excluded.album_sort,
                    album_group = excluded.album_group,
                    album_artist_sort = excluded.album_artist_sort,
                    track_artist_sort = excluded.track_artist_sort,
                    sha256 = excluded.sha256",
            )?;
            let mut imp_stmt = tx.prepare_cached(
                "INSERT OR REPLACE INTO imported_files(
                    source_root, source_path, target_root, target_path,
                    source_size, source_mtime, sha256, link_mode
                ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
            )?;
            let mut meta_stmt = tx.prepare_cached(
                "INSERT INTO track_metadata(track_id, observed, overrides, version)
                 VALUES (?1, ?2, '{}', 1)
                 ON CONFLICT(track_id) DO UPDATE SET observed = excluded.observed",
            )?;
            let mut lyric_stmt = tx.prepare_cached(
                "INSERT OR IGNORE INTO track_lyrics(track_id, text, version) VALUES (?1, ?2, 1)",
            )?;

            for p in &prepared {
                let tid = make_track_id(library_id, &p.target_rel);
                let artists_json =
                    serde_json::to_string(&p.artists).unwrap_or_else(|_| "[]".into());
                let aa_json =
                    serde_json::to_string(&p.album_artists).unwrap_or_else(|_| "[]".into());
                let extra_json = serde_json::to_string(&p.extra).unwrap_or_else(|_| "{}".into());
                track_stmt.execute(params![
                    tid,
                    library_id,
                    p.target_rel,
                    p.title,
                    p.title_source,
                    artists_json,
                    p.album,
                    aa_json,
                    p.track_number,
                    p.disc_number,
                    p.duration_ms,
                    p.format,
                    p.sample_rate,
                    p.channels,
                    if p.has_cover { 1i64 } else { 0i64 },
                    p.managed_size,
                    p.mtime_ns,
                    scan_id,
                    p.search_text,
                    p.album_id,
                    now,
                    extra_json,
                    p.title_sort,
                    p.title_group,
                    p.album_sort,
                    p.album_group,
                    p.album_artist_sort,
                    p.track_artist_sort,
                    p.sha256,
                ])?;
                imp_stmt.execute(params![
                    source_root,
                    p.source_rel,
                    target_root,
                    p.target_rel,
                    p.source_size,
                    p.source_mtime,
                    p.sha256,
                    p.link_mode,
                ])?;
                let obs_json = serde_json::to_string(&p.observed).unwrap_or_else(|_| "{}".into());
                meta_stmt.execute(params![tid, obs_json])?;
                if let Some(ref lyr) = p.lyrics {
                    lyric_stmt.execute(params![tid, lyr])?;
                }
                crate::helpers::sync_track_credits(&tx, &tid)?;
            }
        }

        let finished = now_iso();
        tx.execute(
            "UPDATE import_runs SET status = 'completed', finished_at = ?1, counts = ?2, errors = ?3
             WHERE id = ?4",
            params![
                finished,
                serde_json::to_string(&counts).unwrap_or_else(|_| "{}".into()),
                serde_json::to_string(&errors).unwrap_or_else(|_| "[]".into()),
                import_id,
            ],
        )?;
        finish_scan_run(&tx, &scan_id, "completed", &counts)?;
        tx.commit()?;
        Ok(scan_id)
    })?;

    publish_catalog_change(state, library_id, "import_completed");
    Ok((import_id, scan_id, counts))
}

/// Public synchronous import entry point (also usable by CLI).
pub fn import_directory(
    state: &AppState,
    library_id: &str,
    source_path: &Path,
) -> ApiResult<Value> {
    let (target_root, storage_mode): (String, String) = state.db.read(|conn| {
        conn.query_row(
            "SELECT root, storage_mode FROM libraries WHERE id = ?1",
            params![library_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("library_not_found"))
    })?;
    let hardlink = storage_mode == "hardlink";
    let target_buf = PathBuf::from(&target_root);
    std::fs::create_dir_all(&target_buf)?;

    let files = collect_audio_files(source_path);
    let mut prepared = Vec::with_capacity(files.len());
    let mut errors = Vec::new();
    for f in files {
        match process_one_file(library_id, source_path, &target_buf, &f, hardlink) {
            Ok(p) => prepared.push(p),
            Err(e) => errors.push(json!({ "path": f.to_string_lossy(), "error": e.to_string() })),
        }
    }
    let src_str = source_path.to_string_lossy().to_string();
    let (import_id, scan_id, counts) =
        commit_prepared_tracks(state, library_id, &src_str, &target_root, prepared, errors)?;
    Ok(json!({
        "import_id": import_id,
        "scan_id": scan_id,
        "counts": counts,
    }))
}

async fn run_import_async(
    state: AppState,
    library_id: String,
    source_root: PathBuf,
    scope_path: String,
) -> ApiResult<(String, String, Value)> {
    let (target_root, storage_mode): (String, String) = state.db.read(|conn| {
        conn.query_row(
            "SELECT root, storage_mode FROM libraries WHERE id = ?1",
            params![library_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("library_not_found"))
    })?;
    let hardlink = storage_mode == "hardlink";
    let target_buf = PathBuf::from(&target_root);
    std::fs::create_dir_all(&target_buf)?;

    let walk_root = if scope_path.is_empty() || scope_path == "." {
        source_root.clone()
    } else {
        safe_join(&source_root, &scope_path)?
    };
    let files = tokio::task::spawn_blocking(move || collect_audio_files(&walk_root))
        .await
        .map_err(|e| ApiError::internal(format!("walk_join: {e}")))?;

    let parallelism = std::thread::available_parallelism()
        .map(|n| n.get().clamp(2, 8))
        .unwrap_or(4);
    let sem = Arc::new(Semaphore::new(parallelism));
    let mut handles = Vec::with_capacity(files.len());
    for file in files {
        let sem = sem.clone();
        let lib_id = library_id.clone();
        let sr = source_root.clone();
        let tr = target_buf.clone();
        handles.push(tokio::spawn(async move {
            let _permit = sem.acquire_owned().await.ok()?;
            Some(
                tokio::task::spawn_blocking(move || {
                    process_one_file(&lib_id, &sr, &tr, &file, hardlink)
                })
                .await
                .map_err(|e| anyhow::anyhow!("join: {e}"))
                .and_then(|r| r),
            )
        }));
    }

    let mut prepared = Vec::with_capacity(handles.len());
    let mut errors = Vec::new();
    for h in handles {
        match h.await {
            Ok(Some(Ok(p))) => prepared.push(p),
            Ok(Some(Err(e))) => errors.push(json!({ "error": e.to_string() })),
            Ok(None) => {}
            Err(e) => errors.push(json!({ "error": e.to_string() })),
        }
    }

    let src_str = source_root.to_string_lossy().to_string();
    commit_prepared_tracks(
        &state,
        &library_id,
        &src_str,
        &target_root,
        prepared,
        errors,
    )
}

async fn run_scan_async(state: AppState, library_id: String) -> ApiResult<(String, Value)> {
    let target_root: String = state.db.read(|conn| {
        conn.query_row(
            "SELECT root FROM libraries WHERE id = ?1",
            params![library_id],
            |r| r.get(0),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("library_not_found"))
    })?;
    let target_buf = PathBuf::from(&target_root);
    let files = tokio::task::spawn_blocking(move || collect_audio_files(&target_buf))
        .await
        .map_err(|e| ApiError::internal(format!("scan_walk: {e}")))?;
    let total = files.len();
    let scan_id = state.db.write(|conn| {
        let scan_id = ensure_default_scan_run(conn, &library_id)?;
        let counts = json!({ "scanned": total, "errors": 0 });
        finish_scan_run(conn, &scan_id, "completed", &counts)?;
        Ok(scan_id)
    })?;
    publish_catalog_change(&state, &library_id, "scan_completed");
    Ok((scan_id, json!({ "scanned": total, "errors": 0 })))
}

#[derive(Debug, Deserialize)]
struct CreateJobBody {
    kind: String,
    source_id: Option<String>,
    path: Option<String>,
    full: Option<bool>,
}

fn job_row_to_json(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let id: String = row.get(0)?;
    let library_id: String = row.get(1)?;
    let kind: String = row.get(2)?;
    let full: bool = row.get::<_, i64>(3)? != 0;
    let status: String = row.get(4)?;
    let created_at: String = row.get(5)?;
    let started_at: Option<String> = row.get(6)?;
    let finished_at: Option<String> = row.get(7)?;
    let import_id: Option<String> = row.get(8)?;
    let result_raw: Option<String> = row.get(9)?;
    let error: Option<String> = row.get(10)?;
    let scope_path: String = row.get(11)?;
    let source_id: String = row.get(12)?;
    let scan_id: Option<String> = row.get(13)?;
    let created_by: Option<String> = row.get(14)?;

    let raw_counts: Value = result_raw
        .as_deref()
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or(Value::Null);
    let result_obj = if raw_counts.is_object() {
        let imported = raw_counts
            .get("imported")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let skipped = raw_counts
            .get("skipped")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let errors_n = raw_counts
            .get("errors")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let counts = json!({
            "copied": imported,
            "skipped": skipped,
            "unchanged": skipped,
            "duplicates": 0,
            "conflicts": 0,
            "converted": 0,
            "assets_copied": 0,
            "review": 0,
            "waiting": 0,
            "errors": errors_n,
        });
        json!({
            "status": status,
            "counts": counts,
            "errors": [],
        })
    } else {
        Value::Null
    };
    let import_obj = if kind == "import" && !result_obj.is_null() {
        result_obj.clone()
    } else {
        Value::Null
    };
    let scan_obj = if !result_obj.is_null() {
        json!({
            "id": scan_id.clone().unwrap_or_else(|| id.clone()),
            "status": status,
            "counts": result_obj["counts"],
        })
    } else {
        Value::Null
    };
    Ok(json!({
        "id": id,
        "library_id": library_id,
        "kind": kind,
        "full": full,
        "status": status,
        "automatic": 0,
        "created_by": created_by.unwrap_or_else(|| "admin".to_string()),
        "created_at": created_at,
        "started_at": started_at,
        "finished_at": finished_at,
        "import_id": import_id,
        "scan_id": scan_id,
        "result": result_obj,
        "import": import_obj,
        "scan": scan_obj,
        "error": error,
        "scope_path": scope_path,
        "source_id": source_id,
    }))
}

async fn list_sources(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let is_owner = user.role.is_owner();
    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let mut stmt = conn.prepare_cached(
            "SELECT id, root, watch_enabled FROM library_sources WHERE library_id = ?1 ORDER BY id",
        )?;
        let rows = stmt
            .query_map(params![lib_id], |r| {
                let id: String = r.get(0)?;
                let root: String = r.get(1)?;
                let name = Path::new(&root)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or(&id)
                    .to_string();
                let path_val = if is_owner { json!(root) } else { Value::Null };
                Ok(json!({
                    "id": id,
                    "name": name,
                    "path": path_val,
                    "read_only": true,
                    "root": root,
                    "watch_enabled": r.get::<_, i64>(2)? != 0,
                    "library_id": lib_id,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn list_library_folders(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let root: String = conn.query_row(
            "SELECT root FROM libraries WHERE id = ?1",
            params![lib_id],
            |r| r.get(0),
        )?;
        Ok(vec![json!({ "library_id": lib_id, "root": root })])
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn create_job(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateJobBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    user.require_librarian()?;
    let kind = body.kind.as_str();
    if kind != "import" && kind != "scan" {
        return Err(ApiError::bad_request("invalid_job_kind"));
    }
    let scope_path = body.path.unwrap_or_else(|| ".".to_string());
    let full = if body.full.unwrap_or(false) {
        1i64
    } else {
        0i64
    };
    let job_id = format!("job-{}", Uuid::new_v4().simple());
    let now = now_iso();

    let (library_id, source_id, source_root) = state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let (sid, sroot) = if let Some(ref req_sid) = body.source_id {
            let root: String = conn
                .query_row(
                    "SELECT root FROM library_sources WHERE library_id = ?1 AND id = ?2",
                    params![lib_id, req_sid],
                    |r| r.get(0),
                )
                .optional()?
                .ok_or_else(|| ApiError::not_found("source_not_found"))?;
            (req_sid.clone(), root)
        } else {
            let row: Option<(String, String)> = conn
                .query_row(
                    "SELECT id, root FROM library_sources WHERE library_id = ?1 ORDER BY id LIMIT 1",
                    params![lib_id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            match row {
                Some(pair) => pair,
                None => {
                    let lib_root: String = conn.query_row(
                        "SELECT root FROM libraries WHERE id = ?1",
                        params![lib_id],
                        |r| r.get(0),
                    )?;
                    ("library".to_string(), lib_root)
                }
            }
        };
        conn.execute(
            "INSERT INTO admin_jobs(id, library_id, kind, full, status, created_at, started_at, scope_path, created_by, source_id)
             VALUES (?1, ?2, ?3, ?4, 'running', ?5, ?5, ?6, ?7, ?8)",
            params![job_id, lib_id, kind, full, now, scope_path, user.id, sid],
        )?;
        Ok((lib_id, sid, sroot))
    })?;

    // Spawn background import/scan job
    let st = state.clone();
    let jid = job_id.clone();
    let lid = library_id.clone();
    let kind_owned = kind.to_string();
    let scope_owned = scope_path.clone();
    tokio::spawn(async move {
        let outcome = if kind_owned == "import" {
            run_import_async(st.clone(), lid, PathBuf::from(source_root), scope_owned)
                .await
                .map(|(imp, scan, counts)| (Some(imp), Some(scan), counts))
        } else {
            run_scan_async(st.clone(), lid)
                .await
                .map(|(scan, counts)| (None, Some(scan), counts))
        };
        let finished = now_iso();
        let _ = st.db.write(|conn| {
            match outcome {
                Ok((imp_id, scan_id, counts)) => {
                    conn.execute(
                        "UPDATE admin_jobs SET status = 'completed', finished_at = ?1, import_id = ?2, scan_id = ?3, result = ?4
                         WHERE id = ?5",
                        params![finished, imp_id, scan_id, serde_json::to_string(&counts).unwrap_or_else(|_| "{}".into()), jid],
                    )?;
                }
                Err(err) => {
                    conn.execute(
                        "UPDATE admin_jobs SET status = 'failed', finished_at = ?1, error = ?2 WHERE id = ?3",
                        params![finished, err.detail(), jid],
                    )?;
                }
            }
            Ok(())
        });
    });

    Ok((
        StatusCode::ACCEPTED,
        Json(json!({
            "id": job_id,
            "library_id": library_id,
            "kind": kind,
            "full": full != 0,
            "status": "queued",
            "automatic": 0,
            "created_by": user.id,
            "created_at": now,
            "started_at": Value::Null,
            "finished_at": Value::Null,
            "import_id": Value::Null,
            "scan_id": Value::Null,
            "import": Value::Null,
            "scan": Value::Null,
            "result": Value::Null,
            "error": Value::Null,
            "source_id": source_id,
            "scope_path": scope_path,
        })),
    ))
}

async fn list_jobs(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, kind, full, status, created_at, started_at, finished_at,
                    import_id, result, error, scope_path, source_id, scan_id, created_by
             FROM admin_jobs WHERE library_id = ?1 ORDER BY created_at DESC LIMIT 50",
        )?;
        let rows = stmt
            .query_map(params![lib_id], job_row_to_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn get_job(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(job_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let job = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, library_id, kind, full, status, created_at, started_at, finished_at,
                    import_id, result, error, scope_path, source_id, scan_id, created_by
             FROM admin_jobs WHERE id = ?1",
            params![job_id],
            job_row_to_json,
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("job_not_found"))
    })?;
    Ok(Json(job))
}

async fn trigger_import(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<(StatusCode, Json<Value>)> {
    create_job(
        State(state),
        user,
        Json(CreateJobBody {
            kind: "import".to_string(),
            source_id: None,
            path: Some(".".to_string()),
            full: Some(false),
        }),
    )
    .await
}

#[derive(Debug, Default, Deserialize)]
struct ImportPreviewBody {
    source_id: Option<String>,
    path: Option<String>,
}

fn validate_preview_folder(value: &str) -> ApiResult<String> {
    if value.is_empty() || value == "." {
        return Ok(".".to_string());
    }
    if value.starts_with('/') || value.contains('\\') || value.contains('\0') {
        return Err(ApiError::unprocessable("invalid_folder"));
    }
    let p = Path::new(value);
    if p.components().any(|c| {
        matches!(
            c,
            std::path::Component::ParentDir | std::path::Component::RootDir
        )
    }) {
        return Err(ApiError::unprocessable("invalid_folder"));
    }
    Ok(value.to_string())
}

fn is_pending_download(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".part")
        || lower.ends_with(".tmp")
        || lower.ends_with(".crdownload")
        || lower.ends_with(".download")
        || lower.ends_with(".partial")
        || lower.ends_with(".aria2")
}

async fn preview_import(
    State(state): State<AppState>,
    user: AuthUser,
    body: Option<Json<ImportPreviewBody>>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let body = body.map(|Json(b)| b).unwrap_or_default();
    let req_source_id = body.source_id.unwrap_or_else(|| "import".to_string());
    let req_path = body.path.unwrap_or_else(|| ".".to_string());
    let folder = validate_preview_folder(&req_path)?;

    let (resolved_source_id, source_root): (String, String) = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let exact = conn
            .query_row(
                "SELECT id, root FROM library_sources WHERE library_id = ?1 AND id = ?2",
                params![lib_id, req_source_id],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )
            .optional()?;
        if let Some(pair) = exact {
            return Ok(pair);
        }
        if req_source_id == "import" {
            if let Some(first) = conn
                .query_row(
                    "SELECT id, root FROM library_sources WHERE library_id = ?1 ORDER BY id LIMIT 1",
                    params![lib_id],
                    |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
                )
                .optional()?
            {
                return Ok(first);
            }
        }
        Err(ApiError::not_found("source_folder_not_found"))
    })?;

    let root_path = Path::new(&source_root)
        .canonicalize()
        .map_err(|_| ApiError::not_found("source_folder_not_found"))?;
    let target_dir = if folder == "." {
        root_path.clone()
    } else {
        let joined = root_path
            .join(&folder)
            .canonicalize()
            .map_err(|_| ApiError::not_found("source_folder_not_found"))?;
        if !joined.starts_with(&root_path) || !joined.is_dir() {
            return Err(ApiError::not_found("source_folder_not_found"));
        }
        joined
    };
    if !target_dir.is_dir() {
        return Err(ApiError::not_found("source_folder_not_found"));
    }

    let mut files: Vec<String> = Vec::new();
    for entry in WalkDir::new(&target_dir)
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
        if !entry.file_type().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy();
        if is_pending_download(&name) || !is_audio_file(entry.path()) {
            continue;
        }
        if let Ok(rel) = entry.path().strip_prefix(&root_path) {
            files.push(rel.to_string_lossy().replace('\\', "/"));
        }
    }
    files.sort();

    let mut pending_markers: Vec<String> = Vec::new();
    if let Ok(entries) = std::fs::read_dir(&target_dir) {
        for entry in entries.flatten() {
            let Ok(ft) = entry.file_type() else { continue };
            if ft.is_symlink() || !ft.is_file() {
                continue;
            }
            let name = entry.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            if is_pending_download(&name) {
                if let Ok(rel) = entry.path().strip_prefix(&root_path) {
                    pending_markers.push(rel.to_string_lossy().replace('\\', "/"));
                }
            }
        }
    }
    pending_markers.sort();

    let count = files.len();
    Ok(Json(json!({
        "source_id": resolved_source_id,
        "path": req_path,
        "files": files,
        "count": count,
        "pending_markers": pending_markers,
    })))
}

async fn trigger_scan(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<(StatusCode, Json<Value>)> {
    create_job(
        State(state),
        user,
        Json(CreateJobBody {
            kind: "scan".to_string(),
            source_id: None,
            path: Some(".".to_string()),
            full: Some(true),
        }),
    )
    .await
}

async fn upload_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    mut multipart: Multipart,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (lib_id, lib_root): (String, String) = state.db.read(|conn| {
        let id = resolve_library_id(conn, &user)?;
        let root: String = conn.query_row(
            "SELECT root FROM libraries WHERE id = ?1",
            params![id],
            |r| r.get(0),
        )?;
        Ok((id, root))
    })?;
    let staging = PathBuf::from(&lib_root)
        .join(".uploads")
        .join(Uuid::new_v4().to_string());
    std::fs::create_dir_all(&staging)?;
    let mut saved = 0usize;
    while let Some(field) = multipart
        .next_field()
        .await
        .map_err(|e| ApiError::bad_request(format!("multipart_error: {e}")))?
    {
        let fname = field
            .file_name()
            .map(sanitize_segment)
            .unwrap_or_else(|| format!("upload-{saved}.bin"));
        let data = field
            .bytes()
            .await
            .map_err(|e| ApiError::bad_request(format!("upload_read_error: {e}")))?;
        std::fs::write(staging.join(fname), &data)?;
        saved += 1;
    }
    let result = import_directory(&state, &lib_id, &staging)?;
    let _ = std::fs::remove_dir_all(&staging);
    Ok(Json(json!({ "uploaded": saved, "result": result })))
}

async fn list_trash(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, album_id, entries, created_at, created_by, status
             FROM library_trash WHERE library_id = ?1 AND status = 'trashed' ORDER BY created_at DESC",
        )?;
        let rows = stmt
            .query_map(params![lib_id], |r| {
                let entries: Value = serde_json::from_str(&r.get::<_, String>(3)?).unwrap_or(json!([]));
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "album_id": r.get::<_, String>(2)?,
                    "entries": entries,
                    "created_at": r.get::<_, String>(4)?,
                    "created_by": r.get::<_, String>(5)?,
                    "status": r.get::<_, String>(6)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn restore_trash_item(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let lib_id = state.db.write(|conn| {
        let (lib_id, album_id): (String, String) = conn
            .query_row(
                "SELECT library_id, album_id FROM library_trash WHERE id = ?1 AND status = 'trashed'",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("trash_item_not_found"))?;
        conn.execute(
            "UPDATE tracks SET status = 'available' WHERE library_id = ?1 AND album_id = ?2",
            params![lib_id, album_id],
        )?;
        conn.execute(
            "UPDATE library_trash SET status = 'restored' WHERE id = ?1",
            params![identity],
        )?;
        Ok(lib_id)
    })?;
    publish_catalog_change(&state, &lib_id, "trash_restored");
    Ok(Json(
        json!({ "ok": true, "id": identity, "status": "restored" }),
    ))
}

async fn purge_trash_item(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(identity): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE library_trash SET status = 'purged' WHERE id = ?1",
            params![identity],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("trash_item_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(
        json!({ "ok": true, "id": identity, "status": "purged" }),
    ))
}

async fn export_sidecars(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let lib_id = state.db.read(|conn| resolve_library_id(conn, &user))?;
    Ok(Json(
        json!({ "ok": true, "library_id": lib_id, "exported": 0 }),
    ))
}

#[derive(Debug, Deserialize)]
struct IntakeQuery {
    #[allow(dead_code)]
    state: Option<String>,
}

async fn list_intake_items(
    State(state): State<AppState>,
    user: AuthUser,
    Query(_q): Query<IntakeQuery>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let items = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, source_root, source_path, state, metadata, issues, version, updated_at
             FROM intake_items WHERE library_id = ?1 ORDER BY updated_at DESC LIMIT 200",
        )?;
        let rows = stmt
            .query_map(params![lib_id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "source_root": r.get::<_, String>(2)?,
                    "source_path": r.get::<_, String>(3)?,
                    "state": r.get::<_, String>(4)?,
                    "metadata": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or(json!({})),
                    "issues": serde_json::from_str::<Value>(&r.get::<_, String>(6)?).unwrap_or(json!([])),
                    "version": r.get::<_, i64>(7)?,
                    "updated_at": r.get::<_, f64>(8)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn approve_intake_item(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(item_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_ts();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE intake_items SET state = 'approved', updated_at = ?1, version = version + 1 WHERE id = ?2",
            params![now, item_id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "id": item_id, "state": "approved" })))
}

async fn ignore_intake_item(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(item_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_ts();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE intake_items SET state = 'ignored', updated_at = ?1, version = version + 1 WHERE id = ?2",
            params![now, item_id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "id": item_id, "state": "ignored" })))
}

async fn retry_intake_item(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(item_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_ts();
    state.db.write(|conn| {
        conn.execute(
            "UPDATE intake_items SET state = 'pending', updated_at = ?1, version = version + 1 WHERE id = ?2",
            params![now, item_id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "id": item_id, "state": "pending" })))
}

async fn get_intake_settings(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let out = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let row = conn
            .query_row(
                "SELECT enabled, interval_seconds, stable_seconds, version, download_policy
                 FROM intake_settings WHERE library_id = ?1",
                params![lib_id],
                |r| {
                    Ok(json!({
                        "library_id": lib_id,
                        "enabled": r.get::<_, i64>(0)? != 0,
                        "interval_seconds": r.get::<_, i64>(1)?,
                        "stable_seconds": r.get::<_, i64>(2)?,
                        "version": r.get::<_, i64>(3)?,
                        "download_policy": serde_json::from_str::<Value>(&r.get::<_, String>(4)?).unwrap_or(json!({})),
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| {
            json!({
                "library_id": lib_id,
                "enabled": false,
                "interval_seconds": 60,
                "stable_seconds": 120,
                "version": 1,
                "download_policy": {},
            })
        }))
    })?;
    Ok(Json(out))
}

#[derive(Debug, Deserialize)]
struct IntakeSettingsBody {
    enabled: Option<bool>,
    interval_seconds: Option<i64>,
    stable_seconds: Option<i64>,
    download_policy: Option<Value>,
}

async fn update_intake_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<IntakeSettingsBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let out = state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let enabled = if body.enabled.unwrap_or(false) { 1i64 } else { 0i64 };
        let interval = body.interval_seconds.unwrap_or(60).clamp(10, 86400);
        let stable = body.stable_seconds.unwrap_or(120).clamp(5, 3600);
        let policy = serde_json::to_string(&body.download_policy.unwrap_or(json!({})))?;
        conn.execute(
            "INSERT INTO intake_settings(library_id, enabled, interval_seconds, stable_seconds, version, download_policy)
             VALUES (?1, ?2, ?3, ?4, 1, ?5)
             ON CONFLICT(library_id) DO UPDATE SET
                enabled = excluded.enabled,
                interval_seconds = excluded.interval_seconds,
                stable_seconds = excluded.stable_seconds,
                version = intake_settings.version + 1,
                download_policy = excluded.download_policy",
            params![lib_id, enabled, interval, stable, policy],
        )?;
        Ok(json!({
            "library_id": lib_id,
            "enabled": enabled != 0,
            "interval_seconds": interval,
            "stable_seconds": stable,
        }))
    })?;
    Ok(Json(out))
}

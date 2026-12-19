use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::{Path, PathBuf};

use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::Response,
    routing::get,
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};

use ws_core::{
    auth::AuthUser,
    browse_keys::{album_label, name_order, BROWSE_KEYS},
    error::{ApiError, ApiResult},
    http_cache::{compute_etag, stream_file_range, weak_or_strong_match},
    state::{AppState, CachedCover},
};
use ws_media::{
    cover::{encode_resized_cover, sniff_image_mime},
    fs::content_type_for_audio,
    tags::read_embedded_cover,
};

use crate::helpers::{
    clamp_limit, clamp_offset, make_artist_id, parse_json_strings, row_to_track_json,
    scope_cache_key,
};

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/tracks", get(list_tracks))
        .route("/api/v1/tracks/{track_id}", get(get_track))
        .route(
            "/api/v1/tracks/{track_id}/stream",
            get(stream_track).head(head_track),
        )
        .route("/api/v1/tracks/{track_id}/playback", get(get_playback))
        .route("/api/v1/tracks/{track_id}/lyrics", get(get_lyrics))
        .route("/api/v1/tracks/{track_id}/cover", get(get_cover))
        .route("/api/v1/tracks/{track_id}/file-info", get(get_file_info))
        .route("/api/v1/albums", get(list_albums))
        .route("/api/v1/albums/{album_id}", get(get_album))
        .route("/api/v1/albums/{album_id}/tracks", get(get_album_tracks))
        .route("/api/v1/artists", get(list_artists))
        .route("/api/v1/artists/{artist_id}", get(get_artist))
        .route("/api/v1/artists/{artist_id}/albums", get(get_artist_albums))
        .route("/api/v1/artists/{artist_id}/tracks", get(get_artist_tracks))
        .route("/api/v1/browse-index", get(browse_index))
}

const TRACK_SELECT: &str = "
SELECT t.id, t.library_id, t.title, t.title_source, t.artists, t.album, t.album_artists,
       t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
       t.has_cover, t.size_bytes, t.status, t.album_id,
       COALESCE(s.loved, 0), s.loved_at, COALESCE(s.play_count, 0),
       COALESCE(s.listened_ms, 0), s.last_played_at, t.added_at, t.title_group, t.extra
FROM tracks t
LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()
WHERE t.status = 'available' AND library_visible(t.library_id)";

#[derive(Debug, Deserialize)]
struct TracksQuery {
    limit: Option<i64>,
    offset: Option<i64>,
    q: Option<String>,
    album_id: Option<String>,
    artist: Option<String>,
    group: Option<String>,
    sort: Option<String>,
    loved: Option<bool>,
}

async fn list_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<TracksQuery>,
) -> ApiResult<Json<Value>> {
    let limit = clamp_limit(query.limit, 50, 500);
    let offset = clamp_offset(query.offset);
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();

    let order_by = match query.sort.as_deref() {
        Some("recent") | Some("added_at") => "t.added_at DESC, t.title_sort ASC, t.id ASC",
        Some("title") | Some("name") | None => "t.title_sort ASC, t.id ASC",
        Some("album") => "t.album_sort ASC, t.disc_number ASC, t.track_number ASC, t.id ASC",
        Some("artist") => "t.track_artist_sort ASC, t.album_sort ASC, t.track_number ASC, t.id ASC",
        Some("play_count") => "COALESCE(s.play_count, 0) DESC, t.title_sort ASC, t.id ASC",
        _ => "t.title_sort ASC, t.id ASC",
    };

    let q_norm = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| format!("%{}%", s.to_lowercase()));
    let album_id = query.album_id.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(ToString::to_string);
    let artist = query.artist.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(ToString::to_string);
    let group = query.group.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(ToString::to_string);
    let loved_only = query.loved.unwrap_or(false);

    // Fast path for unfiltered catalog pagination (HOT benchmark path!)
    let is_plain = q_norm.is_none()
        && album_id.is_none()
        && artist.is_none()
        && group.is_none()
        && !loved_only
        && req_lib.is_none()
        && matches!(query.sort.as_deref(), None | Some("title") | Some("name"));

    let (items, total) = state.db.read_scoped(&scope, |conn| {
        if is_plain {
            let total: i64 = conn
                .prepare_cached(
                    "SELECT COUNT(*) FROM tracks WHERE status = 'available' AND library_visible(library_id)",
                )?
                .query_row([], |r| r.get(0))?;
            let sql = format!("{TRACK_SELECT} ORDER BY t.title_sort ASC, t.id ASC LIMIT ?1 OFFSET ?2");
            let mut stmt = conn.prepare_cached(&sql)?;
            let rows = stmt
                .query_map(params![limit, offset], row_to_track_json)?
                .collect::<Result<Vec<_>, _>>()?;
            return Ok((rows, total));
        }

        let mut where_sql = String::new();
        let mut binds: Vec<rusqlite::types::Value> = Vec::new();
        if let Some(ref lib) = req_lib {
            where_sql.push_str(" AND t.library_id = ?");
            binds.push(lib.clone().into());
        }
        if let Some(ref q) = q_norm {
            where_sql.push_str(" AND t.search_text LIKE ?");
            binds.push(q.clone().into());
        }
        if let Some(ref aid) = album_id {
            where_sql.push_str(" AND t.album_id = ?");
            binds.push(aid.clone().into());
        }
        if let Some(ref art) = artist {
            where_sql.push_str(" AND (t.artists LIKE ? OR t.album_artists LIKE ?)");
            let pat = format!("%{art}%");
            binds.push(pat.clone().into());
            binds.push(pat.into());
        }
        if let Some(ref grp) = group {
            where_sql.push_str(" AND t.title_group = ?");
            binds.push(grp.clone().into());
        }
        if loved_only {
            where_sql.push_str(" AND COALESCE(s.loved, 0) = 1");
        }

        let count_sql = format!(
            "SELECT COUNT(*) FROM tracks t
             LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()
             WHERE t.status = 'available' AND library_visible(t.library_id){where_sql}"
        );
        let total: i64 = conn
            .prepare(&count_sql)?
            .query_row(rusqlite::params_from_iter(binds.iter()), |r| r.get(0))?;

        let list_sql = format!("{TRACK_SELECT}{where_sql} ORDER BY {order_by} LIMIT ? OFFSET ?");
        let mut list_binds = binds;
        list_binds.push(limit.into());
        list_binds.push(offset.into());
        let rows = conn
            .prepare(&list_sql)?
            .query_map(rusqlite::params_from_iter(list_binds.iter()), row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok((rows, total))
    })?;

    Ok(Json(json!({ "items": items, "total": total })))
}

async fn get_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let item = state.db.read_scoped(&scope, |conn| {
        let sql = format!("{TRACK_SELECT} AND t.id = ?1");
        conn.prepare_cached(&sql)?
            .query_row(params![track_id], row_to_track_json)
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    Ok(Json(item))
}

fn resolve_track_file(
    state: &AppState,
    user: &AuthUser,
    track_id: &str,
) -> ApiResult<(PathBuf, String, String, String)> {
    let scope = user.sql_scope();
    state.db.read_scoped(&scope, |conn| {
        let row: Option<(String, String, String, String, Option<String>)> = conn
            .prepare_cached(
                "SELECT l.root, t.path, t.format, t.library_id, t.sha256
                 FROM tracks t
                 JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?1 AND t.status = 'available' AND library_visible(t.library_id)",
            )?
            .query_row(params![track_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
            })
            .optional()?;
        let (root, rel, fmt, _lib_id, sha) =
            row.ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let full = Path::new(&root).join(&rel);
        Ok((full, fmt, rel, sha.unwrap_or_else(|| track_id.to_string())))
    })
}

async fn stream_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let (path, fmt, _rel, _sha) = resolve_track_file(&state, &user, &track_id)?;
    let ct = content_type_for_audio(&fmt);
    stream_file_range(&path, ct, &headers, false).await
}

async fn head_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let (path, fmt, _rel, _sha) = resolve_track_file(&state, &user, &track_id)?;
    let ct = content_type_for_audio(&fmt);
    stream_file_range(&path, ct, &headers, true).await
}

async fn get_playback(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let track = state.db.read_scoped(&scope, |conn| {
        let sql = format!("{TRACK_SELECT} AND t.id = ?1");
        conn.prepare_cached(&sql)?
            .query_row(params![track_id], row_to_track_json)
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    Ok(Json(json!({
        "track": track,
        "stream_url": format!("/api/v1/tracks/{track_id}/stream"),
        "cover_url": format!("/api/v1/tracks/{track_id}/cover"),
        "lyrics_url": format!("/api/v1/tracks/{track_id}/lyrics"),
        "direct_play": true,
    })))
}

async fn get_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let out = state.db.read_scoped(&scope, |conn| {
        let exists: Option<String> = conn
            .prepare_cached(
                "SELECT id FROM tracks WHERE id = ?1 AND status = 'available' AND library_visible(library_id)",
            )?
            .query_row(params![track_id], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        let row: Option<(Option<String>, i64)> = conn
            .prepare_cached("SELECT text, version FROM track_lyrics WHERE track_id = ?1")?
            .query_row(params![track_id], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()?;
        let (text, version) = row.unwrap_or((None, 1));
        Ok(json!({
            "track_id": track_id,
            "text": text,
            "version": version,
            "has_lyrics": text.as_deref().is_some_and(|s| !s.trim().is_empty()),
        }))
    })?;
    Ok(Json(out))
}

async fn get_file_info(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let info = state.db.read_scoped(&scope, |conn| {
        conn.prepare_cached(
            "SELECT t.id, t.path, t.format, t.size_bytes, t.sample_rate, t.channels, t.duration_ms, t.sha256
             FROM tracks t WHERE t.id = ?1 AND library_visible(t.library_id)",
        )?
        .query_row(params![track_id], |r| {
            Ok(json!({
                "track_id": r.get::<_, String>(0)?,
                "path": r.get::<_, String>(1)?,
                "format": r.get::<_, String>(2)?,
                "size_bytes": r.get::<_, i64>(3)?,
                "sample_rate": r.get::<_, Option<i64>>(4)?,
                "channels": r.get::<_, Option<i64>>(5)?,
                "duration_ms": r.get::<_, i64>(6)?,
                "sha256": r.get::<_, Option<String>>(7)?,
            }))
        })
        .optional()?
        .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    Ok(Json(info))
}

#[derive(Debug, Deserialize)]
struct CoverQuery {
    size: Option<u32>,
}

fn build_cover_response(
    cached: &CachedCover,
    headers: &HeaderMap,
) -> Response {
    let is_304 = weak_or_strong_match(headers, &cached.etag);
    let mut builder = Response::builder()
        .header(header::ETAG, &cached.etag)
        .header(header::CACHE_CONTROL, "private, max-age=86400")
        .header("X-Wildstring-Cover-Source", &cached.source);
    if let Ok(ct) = HeaderValue::from_str(&cached.content_type) {
        builder = builder.header(header::CONTENT_TYPE, ct);
    }
    if is_304 {
        builder
            .status(StatusCode::NOT_MODIFIED)
            .body(Body::empty())
            .unwrap()
    } else {
        builder
            .status(StatusCode::OK)
            .header(header::CONTENT_LENGTH, cached.bytes.len())
            .body(Body::from(cached.bytes.clone()))
            .unwrap()
    }
}

async fn get_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Query(query): Query<CoverQuery>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let size = query.size.unwrap_or(640).min(1600);
    let scope = user.sql_scope();

    // Lookup track & possible artwork override / sibling with cover
    let info = state.db.read_scoped(&scope, |conn| {
        let row: Option<(String, String, String, String, Option<String>, i64)> = conn
            .prepare_cached(
                "SELECT l.root, t.path, t.library_id, t.album_id, t.sha256, t.has_cover
                 FROM tracks t
                 JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?1 AND t.status = 'available' AND library_visible(t.library_id)",
            )?
            .query_row(params![track_id], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                ))
            })
            .optional()?;
        let (root, rel, _lib_id, album_id, sha, has_cover) =
            row.ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let override_file: Option<String> = conn
            .prepare_cached("SELECT filename FROM artwork_choices WHERE track_id = ?1")?
            .query_row(params![track_id], |r| r.get(0))
            .optional()?
            .flatten();
        let sibling_path: Option<(String, String)> = if override_file.is_none() && has_cover == 0 {
            conn.prepare_cached(
                "SELECT l.root, t.path FROM tracks t JOIN libraries l ON l.id = t.library_id
                 WHERE t.album_id = ?1 AND t.id <> ?2 AND t.status = 'available' AND t.has_cover = 1
                 LIMIT 1",
            )?
            .query_row(params![album_id, track_id], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()?
        } else {
            None
        };
        Ok((
            root,
            rel,
            sha.unwrap_or_else(|| track_id.clone()),
            override_file,
            sibling_path,
        ))
    })?;

    let (root, rel, sha, override_file, sibling_path) = info;
    let source_kind = if override_file.is_some() {
        "override"
    } else {
        "embedded"
    };
    let cache_key = format!("{sha}:{size}:{source_kind}");

    if let Some(cached) = state.cover_cache.get(&cache_key) {
        return Ok(build_cover_response(&cached, &headers));
    }

    let disk_cache = state
        .config
        .data_dir
        .join("cache")
        .join("covers")
        .join(format!("{sha}-{size}.jpg"));

    if let Ok(bytes) = tokio::fs::read(&disk_cache).await {
        if !bytes.is_empty() {
            let etag = compute_etag(&bytes);
            let cached = CachedCover {
                bytes,
                content_type: "image/jpeg".to_string(),
                etag,
                source: source_kind.to_string(),
            };
            state.cover_cache.insert(cache_key, cached.clone());
            return Ok(build_cover_response(&cached, &headers));
        }
    }

    // Extract & resize on blocking pool
    let covers_dir = state.config.data_dir.join("covers");
    let audio_path = if let Some((sroot, srel)) = sibling_path {
        PathBuf::from(sroot).join(srel)
    } else {
        PathBuf::from(&root).join(&rel)
    };
    let ov_clone = override_file.clone();
    let disk_clone = disk_cache.clone();

    let encoded = tokio::task::spawn_blocking(move || -> ApiResult<CachedCover> {
        let (raw_bytes, src_label) = if let Some(fname) = ov_clone {
            let ov_path = covers_dir.join(fname);
            let b = std::fs::read(&ov_path).map_err(|_| ApiError::not_found("cover_not_found"))?;
            (b, "override")
        } else {
            // Check embedded cover first
            match read_embedded_cover(&audio_path) {
                Ok(Some(cov)) => (cov.data, "embedded"),
                _ => {
                    // Try sidecar cover.jpg / cover.png
                    let parent = audio_path.parent().unwrap_or(Path::new("."));
                    let mut found = None;
                    for name in ["cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "front.jpg"] {
                        let p = parent.join(name);
                        if p.is_file() {
                            if let Ok(b) = std::fs::read(&p) {
                                found = Some((b, "sidecar"));
                                break;
                            }
                        }
                    }
                    found.ok_or_else(|| ApiError::not_found("cover_not_found"))?
                }
            }
        };

        let result = if size > 0 {
            encode_resized_cover(&raw_bytes, size)
                .map_err(|e| ApiError::internal(format!("cover_encode_error: {e}")))?
        } else {
            let mime = sniff_image_mime(&raw_bytes).to_string();
            let etag = compute_etag(&raw_bytes);
            ws_media::cover::CoverResult {
                bytes: raw_bytes,
                content_type: mime,
                etag,
            }
        };

        if let Some(parent) = disk_clone.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let _ = ws_media::fs::atomic_write(&disk_clone, &result.bytes);

        Ok(CachedCover {
            bytes: result.bytes,
            content_type: result.content_type,
            etag: result.etag,
            source: src_label.to_string(),
        })
    })
    .await
    .map_err(|e| ApiError::internal(format!("cover_join_error: {e}")))??;

    state.cover_cache.insert(cache_key, encoded.clone());
    Ok(build_cover_response(&encoded, &headers))
}

#[derive(Debug, Deserialize)]
struct AlbumsQuery {
    limit: Option<i64>,
    offset: Option<i64>,
    q: Option<String>,
    group: Option<String>,
}

/// CRITICAL BENCHMARK PARITY:
/// When `q` matches a track title inside an album, `total` counts matching albums
/// and `items[i].track_count` is ALWAYS the FULL count of available tracks in that album!
async fn list_albums(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<AlbumsQuery>,
) -> ApiResult<Json<Value>> {
    let limit = clamp_limit(query.limit, 100, 500);
    let offset = clamp_offset(query.offset);
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();
    let q_norm = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| format!("%{}%", s.to_lowercase()));
    let group_filter = query
        .group
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    let (items, total) = state.db.read_scoped(&scope, |conn| {
        let mut where_sql = String::new();
        let mut binds: Vec<rusqlite::types::Value> = Vec::new();
        if let Some(ref lib) = req_lib {
            where_sql.push_str(" AND t.library_id = ?");
            binds.push(lib.clone().into());
        }
        if let Some(ref grp) = group_filter {
            where_sql.push_str(" AND t.album_group = ?");
            binds.push(grp.clone().into());
        }

        let match_clause = if let Some(ref q) = q_norm {
            binds.push(q.clone().into());
            " AND t.album_id IN (
                SELECT DISTINCT m.album_id FROM tracks m
                WHERE m.status = 'available' AND library_visible(m.library_id)
                  AND m.search_text LIKE ?
            )"
        } else {
            ""
        };

        let full_sql = format!(
            "SELECT t.album_id, t.library_id,
                    COALESCE(NULLIF(MAX(t.album), ''), '未命名专辑') AS title,
                    MIN(t.album_artists) AS album_artists,
                    MIN(t.artists) AS artists,
                    COUNT(*) AS track_count,
                    SUM(t.duration_ms) AS duration_ms,
                    MAX(t.has_cover) AS has_cover,
                    MIN(t.id) AS sample_track_id,
                    MIN(t.album_sort) AS album_sort,
                    MIN(t.album_group) AS album_group
             FROM tracks t
             WHERE t.status = 'available' AND library_visible(t.library_id){where_sql}{match_clause}
             GROUP BY t.album_id
             ORDER BY album_sort ASC, t.album_id ASC"
        );

        let all_rows = conn
            .prepare(&full_sql)?
            .query_map(rusqlite::params_from_iter(binds.iter()), |r| {
                let aa = parse_json_strings(&r.get::<_, String>(3)?);
                let ar = parse_json_strings(&r.get::<_, String>(4)?);
                let artists = if !aa.is_empty() { aa } else { ar };
                let album_id: String = r.get(0)?;
                let sample_tid: String = r.get(8)?;
                Ok(json!({
                    "id": album_id,
                    "library_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "artists": artists,
                    "track_count": r.get::<_, i64>(5)?,
                    "duration_ms": r.get::<_, i64>(6)?,
                    "has_cover": r.get::<_, i64>(7)? != 0,
                    "sample_track_id": sample_tid,
                    "cover_track_id": sample_tid,
                    "group": r.get::<_, String>(10)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;

        let total = all_rows.len() as i64;
        let start = (offset as usize).min(all_rows.len());
        let end = (start + limit as usize).min(all_rows.len());
        Ok((all_rows[start..end].to_vec(), total))
    })?;

    Ok(Json(json!({ "items": items, "total": total })))
}

async fn get_album(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let album = state.db.read_scoped(&scope, |conn| {
        let mut row = conn
            .prepare_cached(
                "SELECT t.album_id, t.library_id,
                        COALESCE(NULLIF(MAX(t.album), ''), '未命名专辑') AS title,
                        MIN(t.album_artists), MIN(t.artists),
                        COUNT(*), SUM(t.duration_ms), MAX(t.has_cover), MIN(t.id), MIN(t.album_group)
                 FROM tracks t
                 WHERE t.status = 'available' AND library_visible(t.library_id) AND t.album_id = ?1
                 GROUP BY t.album_id",
            )?
            .query_row(params![album_id], |r| {
                let aa = parse_json_strings(&r.get::<_, String>(3)?);
                let ar = parse_json_strings(&r.get::<_, String>(4)?);
                let artists = if !aa.is_empty() { aa } else { ar };
                let sample_tid: String = r.get(8)?;
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "artists": artists,
                    "track_count": r.get::<_, i64>(5)?,
                    "duration_ms": r.get::<_, i64>(6)?,
                    "has_cover": r.get::<_, i64>(7)? != 0,
                    "sample_track_id": sample_tid,
                    "cover_track_id": sample_tid,
                    "group": r.get::<_, String>(9)?,
                }))
            })
            .optional()?
            .ok_or_else(|| ApiError::not_found("album_not_found"))?;
        let desc: Option<String> = conn
            .prepare_cached("SELECT description FROM album_metadata WHERE album_id = ?1 LIMIT 1")?
            .query_row(params![album_id], |r| r.get(0))
            .optional()?;
        if let Some(obj) = row.as_object_mut() {
            obj.insert("description".to_string(), json!(desc.unwrap_or_default()));
        }
        Ok(row)
    })?;
    Ok(Json(album))
}

async fn get_album_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let items = state.db.read_scoped(&scope, |conn| {
        let sql = format!(
            "{TRACK_SELECT} AND t.album_id = ?1 ORDER BY COALESCE(t.disc_number, 1) ASC, COALESCE(t.track_number, 999999) ASC, t.title_sort ASC, t.id ASC"
        );
        let rows = conn
            .prepare_cached(&sql)?
            .query_map(params![album_id], row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let total = items.len();
    Ok(Json(json!({ "items": items, "total": total })))
}

#[derive(Debug, Deserialize)]
struct ArtistsQuery {
    limit: Option<i64>,
    offset: Option<i64>,
    q: Option<String>,
    group: Option<String>,
}

struct ArtistAgg {
    id: String,
    name: String,
    group: &'static str,
    sort_key: String,
    track_count: i64,
    albums: HashSet<String>,
    sample_track_id: String,
}

fn load_artists(
    conn: &rusqlite::Connection,
    req_lib: Option<&str>,
) -> ApiResult<Vec<ArtistAgg>> {
    let sql = if req_lib.is_some() {
        "SELECT id, artists, album_artists, album_id FROM tracks WHERE status = 'available' AND library_visible(library_id) AND library_id = ?1"
    } else {
        "SELECT id, artists, album_artists, album_id FROM tracks WHERE status = 'available' AND library_visible(library_id)"
    };
    let mut stmt = conn.prepare_cached(sql)?;
    let mut map: HashMap<String, ArtistAgg> = HashMap::new();
    let mut handle_row = |tid: String, ar_raw: String, aa_raw: String, album_id: String| {
        let mut names = parse_json_strings(&aa_raw);
        let track_ar = parse_json_strings(&ar_raw);
        for a in track_ar {
            if !names.contains(&a) {
                names.push(a);
            }
        }
        if names.is_empty() {
            return;
        }
        for name in names {
            let trimmed = name.trim();
            if trimmed.is_empty() {
                continue;
            }
            let aid = make_artist_id(trimmed);
            let entry = map.entry(aid.clone()).or_insert_with(|| {
                let (grp, sk) = name_order(trimmed);
                ArtistAgg {
                    id: aid,
                    name: trimmed.to_string(),
                    group: grp,
                    sort_key: sk,
                    track_count: 0,
                    albums: HashSet::new(),
                    sample_track_id: tid.clone(),
                }
            });
            entry.track_count += 1;
            entry.albums.insert(album_id.clone());
        }
    };

    if let Some(lib) = req_lib {
        let rows = stmt.query_map(params![lib], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
            ))
        })?;
        for row in rows {
            let (tid, ar, aa, aid) = row?;
            handle_row(tid, ar, aa, aid);
        }
    } else {
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
            ))
        })?;
        for row in rows {
            let (tid, ar, aa, aid) = row?;
            handle_row(tid, ar, aa, aid);
        }
    }

    let mut list: Vec<ArtistAgg> = map.into_values().collect();
    list.sort_by(|a, b| a.sort_key.cmp(&b.sort_key).then_with(|| a.id.cmp(&b.id)));
    Ok(list)
}

async fn list_artists(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ArtistsQuery>,
) -> ApiResult<Json<Value>> {
    let limit = clamp_limit(query.limit, 100, 500);
    let offset = clamp_offset(query.offset);
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();
    let q_norm = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_lowercase);
    let grp = query
        .group
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    let (items, total) = state.db.read_scoped(&scope, |conn| {
        let all = load_artists(conn, req_lib.as_deref())?;
        let filtered: Vec<ArtistAgg> = all
            .into_iter()
            .filter(|a| {
                if let Some(ref g) = grp {
                    if a.group != g.as_str() {
                        return false;
                    }
                }
                if let Some(ref q) = q_norm {
                    if !a.name.to_lowercase().contains(q.as_str()) {
                        return false;
                    }
                }
                true
            })
            .collect();
        let total = filtered.len() as i64;
        let start = (offset as usize).min(filtered.len());
        let end = (start + limit as usize).min(filtered.len());
        let page = filtered[start..end]
            .iter()
            .map(|a| {
                json!({
                    "id": a.id,
                    "name": a.name,
                    "track_count": a.track_count,
                    "album_count": a.albums.len(),
                    "group": a.group,
                    "sample_track_id": a.sample_track_id,
                })
            })
            .collect::<Vec<_>>();
        Ok((page, total))
    })?;

    Ok(Json(json!({ "items": items, "total": total })))
}

async fn get_artist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();
    let item = state.db.read_scoped(&scope, |conn| {
        let all = load_artists(conn, req_lib.as_deref())?;
        let found = all
            .into_iter()
            .find(|a| a.id == artist_id || a.name.eq_ignore_ascii_case(&artist_id))
            .ok_or_else(|| ApiError::not_found("artist_not_found"))?;
        Ok(json!({
            "id": found.id,
            "name": found.name,
            "track_count": found.track_count,
            "album_count": found.albums.len(),
            "group": found.group,
            "sample_track_id": found.sample_track_id,
        }))
    })?;
    Ok(Json(item))
}

async fn get_artist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();
    let items = state.db.read_scoped(&scope, |conn| {
        let all = load_artists(conn, req_lib.as_deref())?;
        let name = all
            .into_iter()
            .find(|a| a.id == artist_id || a.name.eq_ignore_ascii_case(&artist_id))
            .map(|a| a.name)
            .ok_or_else(|| ApiError::not_found("artist_not_found"))?;
        let pat = format!("%\"{name}\"%");
        let sql = format!(
            "{TRACK_SELECT} AND (t.artists LIKE ?1 OR t.album_artists LIKE ?1) ORDER BY t.album_sort ASC, COALESCE(t.track_number, 999999) ASC, t.title_sort ASC"
        );
        let rows = conn
            .prepare_cached(&sql)?
            .query_map(params![pat], row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let total = items.len();
    Ok(Json(json!({ "items": items, "total": total })))
}

async fn get_artist_albums(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let scope = user.sql_scope();
    let req_lib = user.requested_library_id.clone();
    let items = state.db.read_scoped(&scope, |conn| {
        let all = load_artists(conn, req_lib.as_deref())?;
        let artist = all
            .into_iter()
            .find(|a| a.id == artist_id || a.name.eq_ignore_ascii_case(&artist_id))
            .ok_or_else(|| ApiError::not_found("artist_not_found"))?;
        let mut out = Vec::new();
        for album_id in &artist.albums {
            let row = conn
                .prepare_cached(
                    "SELECT album_id, library_id, COALESCE(NULLIF(MAX(album), ''), '未命名专辑'),
                            COUNT(*), SUM(duration_ms), MAX(has_cover), MIN(id), MIN(album_group)
                     FROM tracks WHERE status = 'available' AND library_visible(library_id) AND album_id = ?1
                     GROUP BY album_id",
                )?
                .query_row(params![album_id], |r| {
                    let st: String = r.get(6)?;
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, String>(1)?,
                        "title": r.get::<_, String>(2)?,
                        "track_count": r.get::<_, i64>(3)?,
                        "duration_ms": r.get::<_, i64>(4)?,
                        "has_cover": r.get::<_, i64>(5)? != 0,
                        "sample_track_id": st,
                        "cover_track_id": st,
                        "group": r.get::<_, String>(7)?,
                    }))
                })
                .optional()?;
            if let Some(v) = row {
                out.push(v);
            }
        }
        out.sort_by(|a, b| {
            let ta = a["title"].as_str().unwrap_or("");
            let tb = b["title"].as_str().unwrap_or("");
            ta.cmp(tb)
        });
        Ok(out)
    })?;
    let total = items.len();
    Ok(Json(json!({ "items": items, "total": total })))
}

#[derive(Debug, Deserialize)]
struct BrowseIndexQuery {
    kind: Option<String>,
}

fn build_groups(counts: &BTreeMap<&'static str, i64>) -> (i64, Vec<Value>) {
    let mut offset = 0i64;
    let mut groups = Vec::with_capacity(BROWSE_KEYS.len());
    for key in BROWSE_KEYS {
        let count = *counts.get(key).unwrap_or(&0);
        let group_offset = if count > 0 {
            let cur = offset;
            offset += count;
            json!(cur)
        } else {
            Value::Null
        };
        groups.push(json!({
            "key": key,
            "count": count,
            "offset": group_offset,
        }));
    }
    (offset, groups)
}

async fn browse_index(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<BrowseIndexQuery>,
) -> ApiResult<Json<Value>> {
    let kind = match query.kind.as_deref() {
        Some("albums") => "albums",
        Some("artists") => "artists",
        _ => "tracks",
    };
    let req_lib = user.requested_library_id.clone();
    let dv = state.db.data_version();
    let cache_key = format!("{}:{}:{}", scope_cache_key(&user, req_lib.as_deref()), kind, dv);

    if let Some(cached) = state.browse_cache.get(&cache_key) {
        return Ok(Json(cached));
    }

    let scope = user.sql_scope();
    let result = state.db.read_scoped(&scope, |conn| {
        let mut counts: BTreeMap<&'static str, i64> = BTreeMap::new();
        for key in BROWSE_KEYS {
            counts.insert(key, 0);
        }

        match kind {
            "tracks" => {
                let sql = if req_lib.is_some() {
                    "SELECT title_group, COUNT(*) FROM tracks WHERE status = 'available' AND library_visible(library_id) AND library_id = ?1 GROUP BY title_group"
                } else {
                    "SELECT title_group, COUNT(*) FROM tracks WHERE status = 'available' AND library_visible(library_id) GROUP BY title_group"
                };
                let mut stmt = conn.prepare_cached(sql)?;
                let mut apply = |grp: String, c: i64| {
                    let target = BROWSE_KEYS.iter().copied().find(|&k| k == grp).unwrap_or("#");
                    *counts.entry(target).or_insert(0) += c;
                };
                if let Some(ref lib) = req_lib {
                    let rows = stmt.query_map(params![lib], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?;
                    for r in rows {
                        let (g, c) = r?;
                        apply(g, c);
                    }
                } else {
                    let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?;
                    for r in rows {
                        let (g, c) = r?;
                        apply(g, c);
                    }
                }
            }
            "albums" => {
                let sql = if req_lib.is_some() {
                    "SELECT MIN(album_group) FROM tracks WHERE status = 'available' AND library_visible(library_id) AND library_id = ?1 GROUP BY album_id"
                } else {
                    "SELECT MIN(album_group) FROM tracks WHERE status = 'available' AND library_visible(library_id) GROUP BY album_id"
                };
                let mut stmt = conn.prepare_cached(sql)?;
                let mut apply = |grp: String| {
                    let target = BROWSE_KEYS.iter().copied().find(|&k| k == grp).unwrap_or("#");
                    *counts.entry(target).or_insert(0) += 1;
                };
                if let Some(ref lib) = req_lib {
                    let rows = stmt.query_map(params![lib], |r| r.get::<_, String>(0))?;
                    for r in rows {
                        apply(r?);
                    }
                } else {
                    let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
                    for r in rows {
                        apply(r?);
                    }
                }
            }
            "artists" => {
                let all = load_artists(conn, req_lib.as_deref())?;
                for a in all {
                    *counts.entry(a.group).or_insert(0) += 1;
                }
            }
            _ => unreachable!(),
        }

        let (total, groups) = build_groups(&counts);
        Ok(json!({
            "kind": kind,
            "total": total,
            "groups": groups,
        }))
    })?;

    state.browse_cache.insert(cache_key, result.clone());
    Ok(Json(result))
}

#[allow(dead_code)]
fn _keep_album_label_imported() {
    let _ = album_label(None);
}

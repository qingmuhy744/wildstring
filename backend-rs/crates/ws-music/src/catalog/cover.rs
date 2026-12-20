//! `GET /api/v1/tracks/{id}/cover`.

use std::path::{Path, PathBuf};

use axum::{
    body::Body,
    extract::{Path as AxumPath, Query, State},
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::Response,
};
use rusqlite::{params, OptionalExtension};

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    http_cache::{compute_etag, weak_or_strong_match},
    state::{AppState, CachedCover},
};
use ws_media::{
    cover::{encode_resized_cover, sniff_image_mime},
    tags::read_embedded_cover,
};

use crate::helpers::params::{QueryParams, RouteResult};

fn build_cover_response(cached: &CachedCover, headers: &HeaderMap) -> Response {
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

pub async fn get_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
    headers: HeaderMap,
) -> RouteResult<Response> {
    let mut params = QueryParams::new(raw);
    let requested_size = params.int("size", 320, Some(64), Some(768));
    params.finish()?;
    // Python `cover_size`: thumbnails are cached in three buckets.
    let size: u32 = if requested_size <= 96 {
        96
    } else if requested_size <= 320 {
        320
    } else {
        768
    };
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
                    for name in [
                        "cover.jpg",
                        "cover.jpeg",
                        "cover.png",
                        "folder.jpg",
                        "front.jpg",
                    ] {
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

//! `GET /api/v1/tracks/{track_id}/file-info` (`library/file_reorganizer.py::get_track_file_info`).

use std::path::Path;
use std::sync::LazyLock;

use axum::{
    extract::{Path as AxumPath, State},
    Json,
};
use regex::Regex;
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::parse_json_strings;

static RE_UNSAFE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"[<>:"/\\|?*\x00-\x1f\x7f]"#).unwrap());
static RE_RESERVED: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\.|$)").unwrap());

/// Port of Python `library/import_files.py::component`.
fn path_component(value: &str, fallback: &str, limit: usize) -> String {
    use unicode_normalization::UnicodeNormalization;
    let nfkc: String = value.nfkc().collect();
    let replaced = RE_UNSAFE.replace_all(&nfkc, "_");
    let collapsed = replaced
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .trim_matches(|c| c == ' ' || c == '.')
        .to_string();
    let cleaned = if collapsed.is_empty() {
        fallback.to_string()
    } else {
        collapsed
    };
    let mut end = cleaned.len().min(limit);
    while end > 0 && !cleaned.is_char_boundary(end) {
        end -= 1;
    }
    let truncated = cleaned[..end].trim_end_matches([' ', '.']).to_string();
    let final_val = if truncated.is_empty() {
        fallback.to_string()
    } else {
        truncated
    };
    if RE_RESERVED.is_match(&final_val) {
        format!("_{final_val}")
    } else {
        final_val
    }
}

/// Port of Python `library/import_files.py::organized_path`.
fn organized_path(
    title: &str,
    artists: &[String],
    album: Option<&str>,
    album_artists: &[String],
    track_number: Option<i64>,
    disc_number: Option<i64>,
    format: &str,
) -> String {
    let artist_list = if !album_artists.is_empty() {
        album_artists
    } else {
        artists
    };
    let artist = path_component(&artist_list.join("、"), "未知艺人", 120);
    let album_part = path_component(album.unwrap_or(""), "未命名专辑", 160);
    let disc = disc_number.unwrap_or(1).max(1);
    let number = match track_number {
        Some(n) if n > 0 => format!("{n:02}"),
        _ => "未编号".to_string(),
    };
    let name = path_component(&format!("{number} - {title}"), "未命名歌曲", 160);
    format!("{artist}/{album_part}/CD{disc:02}/{name}.{format}")
}

fn string_list_override(val: Option<&Value>) -> Option<Vec<String>> {
    let arr = val?.as_array()?;
    let list: Vec<String> = arr
        .iter()
        .filter_map(Value::as_str)
        .map(str::to_string)
        .collect();
    if list.is_empty() {
        None
    } else {
        Some(list)
    }
}

/// `GET /api/v1/tracks/{track_id}/file-info`
pub async fn get_file_info(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    let include_host_paths = user.role.is_owner();
    let scope = user.sql_scope();
    let info = state.db.read_scoped(&scope, |conn| {
        let row = conn
            .prepare_cached(
                "SELECT t.id, t.path, t.title, t.artists, t.album, t.album_artists,
                        t.track_number, t.disc_number, t.duration_ms, t.format,
                        t.sample_rate, t.channels, t.has_cover, t.size_bytes, t.mtime_ns,
                        l.root, m.observed, m.overrides
                 FROM tracks t
                 JOIN libraries l ON l.id = t.library_id
                 LEFT JOIN track_metadata m ON m.track_id = t.id
                 WHERE t.id = ?1 AND library_visible(t.library_id)",
            )?
            .query_row(params![track_id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, Option<String>>(4)?,
                    r.get::<_, String>(5)?,
                    r.get::<_, Option<i64>>(6)?,
                    r.get::<_, Option<i64>>(7)?,
                    r.get::<_, i64>(8)?,
                    r.get::<_, String>(9)?,
                    r.get::<_, Option<i64>>(10)?,
                    r.get::<_, Option<i64>>(11)?,
                    r.get::<_, i64>(13)?,
                    r.get::<_, i64>(14)?,
                    r.get::<_, String>(15)?,
                    r.get::<_, Option<String>>(16)?,
                    r.get::<_, Option<String>>(17)?,
                ))
            })
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;

        let (
            id,
            current_path,
            title,
            artists_raw,
            album,
            album_artists_raw,
            track_number,
            disc_number,
            duration_ms,
            format,
            sample_rate,
            channels,
            size_bytes,
            mtime_ns,
            lib_root,
            observed_raw,
            overrides_raw,
        ) = row;

        let source_path: Option<String> = conn
            .prepare_cached(
                "SELECT source_path FROM imported_files WHERE target_root = ?1 AND target_path = ?2 LIMIT 1",
            )?
            .query_row(params![lib_root, current_path], |r| r.get(0))
            .optional()?;

        let mut effective = serde_json::Map::new();
        if let Some(obs) = observed_raw
            .as_deref()
            .and_then(|s| serde_json::from_str::<Value>(s).ok())
            .and_then(|v| v.as_object().cloned())
        {
            effective.extend(obs);
        }
        if let Some(ovr) = overrides_raw
            .as_deref()
            .and_then(|s| serde_json::from_str::<Value>(s).ok())
            .and_then(|v| v.as_object().cloned())
        {
            effective.extend(ovr);
        }

        let eff_title = effective
            .get("title")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or(if title.is_empty() {
                "未命名歌曲"
            } else {
                &title
            });
        let eff_artists = string_list_override(effective.get("artists"))
            .unwrap_or_else(|| parse_json_strings(&artists_raw));
        let eff_album = effective
            .get("album")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .or(album.as_deref());
        let eff_album_artists = string_list_override(effective.get("album_artists"))
            .unwrap_or_else(|| parse_json_strings(&album_artists_raw));
        let eff_track_num = effective
            .get("track_number")
            .and_then(Value::as_i64)
            .filter(|&n| n != 0)
            .or(track_number);
        let eff_disc_num = effective
            .get("disc_number")
            .and_then(Value::as_i64)
            .filter(|&n| n != 0)
            .or(disc_number);

        let suggested = organized_path(
            eff_title,
            &eff_artists,
            eff_album,
            &eff_album_artists,
            eff_track_num,
            eff_disc_num,
            &format,
        );

        let full_path = Path::new(&lib_root).join(&current_path);
        let file_exists = full_path.is_file();
        let full_path_str = full_path.to_string_lossy().to_string();
        let source_filename = source_path
            .as_deref()
            .and_then(|p| Path::new(p).file_name())
            .or_else(|| Path::new(&current_path).file_name())
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();

        Ok(json!({
            "track_id": id,
            "title": title,
            "path": current_path,
            "source_path": if include_host_paths { json!(source_path) } else { Value::Null },
            "source_filename": source_filename,
            "library_root": if include_host_paths { json!(lib_root) } else { Value::Null },
            "full_path": if include_host_paths { json!(full_path_str) } else { Value::Null },
            "absolute_path": if include_host_paths { json!(full_path_str) } else { Value::Null },
            "file_exists": file_exists,
            "size_bytes": size_bytes,
            "format": format,
            "sample_rate": sample_rate,
            "channels": channels,
            "duration_ms": duration_ms,
            "mtime_ns": mtime_ns,
            "suggested_path": suggested,
            "in_sync": current_path == suggested,
        }))
    })?;
    Ok(Json(info))
}

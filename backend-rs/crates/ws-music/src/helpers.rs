use std::path::PathBuf;

use chrono::{SecondsFormat, Utc};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use ws_core::{
    auth::AuthUser,
    browse_keys::album_label,
    error::{ApiError, ApiResult},
    state::AppState,
};

pub fn now_iso() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Micros, true)
}

pub fn now_ts() -> f64 {
    Utc::now().timestamp_millis() as f64 / 1000.0
}

pub fn sha256_hex(input: &str) -> String {
    hex::encode(Sha256::digest(input.as_bytes()))
}

pub fn short_id(prefix: &str, input: &str) -> String {
    let h = sha256_hex(input);
    if prefix.is_empty() {
        h[..24].to_string()
    } else {
        format!("{prefix}-{}", &h[..20])
    }
}

pub fn make_track_id(library_id: &str, rel_path: &str) -> String {
    sha256_hex(&format!("{library_id}\0{rel_path}"))[..24].to_string()
}

pub fn make_album_id(library_id: &str, album_title: &str, album_artists: &[String]) -> String {
    let norm_album = album_title.trim().to_lowercase();
    let norm_artists = album_artists
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join("\0");
    sha256_hex(&format!("{library_id}\0album\0{norm_album}\0{norm_artists}"))[..24].to_string()
}

pub fn make_artist_id(name: &str) -> String {
    let norm = name.trim().to_lowercase();
    sha256_hex(&format!("artist\0{norm}"))[..24].to_string()
}

pub fn build_search_text(
    title: &str,
    artists: &[String],
    album: Option<&str>,
    album_artists: &[String],
) -> String {
    let mut parts = Vec::with_capacity(4);
    parts.push(title.trim());
    if let Some(a) = album {
        if !a.trim().is_empty() {
            parts.push(a.trim());
        }
    }
    let artist_joined = artists.join(" ");
    let aa_joined = album_artists.join(" ");
    let mut s = parts.join(" ");
    if !artist_joined.is_empty() {
        s.push(' ');
        s.push_str(&artist_joined);
    }
    if !aa_joined.is_empty() {
        s.push(' ');
        s.push_str(&aa_joined);
    }
    s.to_lowercase()
}

/// Ensure music tables that may not be present in the base schema snapshot exist.
pub fn ensure_music_tables(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS playback_state (
            user_id TEXT PRIMARY KEY,
            track_id TEXT,
            position_ms INTEGER NOT NULL DEFAULT 0,
            is_playing INTEGER NOT NULL DEFAULT 0,
            queue TEXT NOT NULL DEFAULT '[]',
            repeat_mode TEXT NOT NULL DEFAULT 'off',
            shuffle INTEGER NOT NULL DEFAULT 0,
            version INTEGER NOT NULL DEFAULT 1,
            updated_at TEXT NOT NULL
        );",
    )?;
    Ok(())
}

/// Resolve the active library ID from `user.requested_library_id` or default enabled accessible library.
pub fn resolve_library_id(conn: &Connection, user: &AuthUser) -> ApiResult<String> {
    if let Some(ref req_id) = user.requested_library_id {
        if !req_id.is_empty() {
            let exists: Option<String> = conn
                .query_row(
                    "SELECT id FROM libraries WHERE id = ?1 AND enabled = 1",
                    params![req_id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(id) = exists {
                if !user.can_access_library(&id) {
                    return Err(ApiError::forbidden("library_access_denied"));
                }
                return Ok(id);
            }
            return Err(ApiError::not_found("library_not_found"));
        }
    }
    let mut stmt = conn.prepare_cached("SELECT id FROM libraries WHERE enabled = 1 ORDER BY id")?;
    let ids: Vec<String> = stmt
        .query_map([], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for id in ids {
        if user.can_access_library(&id) {
            return Ok(id);
        }
    }
    Err(ApiError::not_found("no_accessible_library"))
}

pub fn scope_cache_key(user: &AuthUser, library_id: Option<&str>) -> String {
    let lib = library_id.unwrap_or("*");
    if user.role.is_owner() {
        format!("owner:{lib}")
    } else {
        let mut allowed: Vec<&str> = user
            .allowed_libraries
            .as_ref()
            .map(|s| s.iter().map(String::as_str).collect())
            .unwrap_or_default();
        allowed.sort_unstable();
        format!("{}:{}:{}", user.id, lib, allowed.join(","))
    }
}

pub fn get_library_root(conn: &Connection, library_id: &str) -> ApiResult<PathBuf> {
    let root: String = conn
        .query_row(
            "SELECT root FROM libraries WHERE id = ?1",
            params![library_id],
            |r| r.get(0),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("library_not_found"))?;
    Ok(PathBuf::from(root))
}

pub fn ensure_default_scan_run(conn: &Connection, library_id: &str) -> ApiResult<String> {
    let id = format!("scan-{}", uuid::Uuid::new_v4().simple());
    let now = now_iso();
    conn.execute(
        "INSERT INTO scan_runs(id, library_id, status, started_at, counts) VALUES (?1, ?2, 'running', ?3, '{}')",
        params![id, library_id, now],
    )?;
    Ok(id)
}

pub fn finish_scan_run(conn: &Connection, scan_id: &str, status: &str, counts: &Value) -> ApiResult<()> {
    conn.execute(
        "UPDATE scan_runs SET status = ?1, finished_at = ?2, counts = ?3 WHERE id = ?4",
        params![status, now_iso(), serde_json::to_string(counts)?, scan_id],
    )?;
    Ok(())
}

pub fn parse_json_strings(raw: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(raw).unwrap_or_default()
}

pub fn row_to_track_json(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let id: String = row.get(0)?;
    let library_id: String = row.get(1)?;
    let title: String = row.get(2)?;
    let title_source: String = row.get(3)?;
    let artists_raw: String = row.get(4)?;
    let album: Option<String> = row.get(5)?;
    let album_artists_raw: String = row.get(6)?;
    let track_number: Option<i64> = row.get(7)?;
    let disc_number: Option<i64> = row.get(8)?;
    let duration_ms: i64 = row.get(9)?;
    let format: String = row.get(10)?;
    let sample_rate: Option<i64> = row.get(11)?;
    let channels: Option<i64> = row.get(12)?;
    let has_cover: i64 = row.get(13)?;
    let size_bytes: i64 = row.get(14)?;
    let status: String = row.get(15)?;
    let album_id: String = row.get(16)?;
    let loved: i64 = row.get(17)?;
    let loved_at: Option<String> = row.get(18)?;
    let play_count: i64 = row.get(19)?;
    let listened_ms: i64 = row.get(20)?;
    let last_played_at: Option<String> = row.get(21)?;
    let added_at: String = row.get(22)?;
    let title_group: String = row.get(23)?;
    let extra_raw: String = row.get(24)?;

    let artists = parse_json_strings(&artists_raw);
    let album_artists = parse_json_strings(&album_artists_raw);
    let extra: Value = serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));

    Ok(json!({
        "id": id,
        "library_id": library_id,
        "title": title,
        "title_source": title_source,
        "artists": artists,
        "album": album,
        "album_title": album.as_deref().unwrap_or_else(|| album_label(None)),
        "album_artists": album_artists,
        "track_number": track_number,
        "disc_number": disc_number,
        "duration_ms": duration_ms,
        "format": format,
        "sample_rate": sample_rate,
        "channels": channels,
        "has_cover": has_cover != 0,
        "size_bytes": size_bytes,
        "status": status,
        "album_id": album_id,
        "loved": loved != 0,
        "loved_at": loved_at,
        "play_count": play_count,
        "listened_ms": listened_ms,
        "last_played_at": last_played_at,
        "added_at": added_at,
        "title_group": title_group,
        "extra": extra,
    }))
}

pub fn publish_catalog_change(state: &AppState, library_id: &str, reason: &str) {
    state.invalidate_browse_cache();
    state.events.publish(
        "catalog_changed",
        json!({
            "type": "catalog_changed",
            "library_id": library_id,
            "reason": reason,
            "at": now_iso(),
        }),
    );
}

pub fn clamp_limit(limit: Option<i64>, default: i64, max: i64) -> i64 {
    limit.unwrap_or(default).clamp(1, max)
}

pub fn clamp_offset(offset: Option<i64>) -> i64 {
    offset.unwrap_or(0).max(0)
}

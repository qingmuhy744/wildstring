use std::path::PathBuf;

pub mod params;

use chrono::{SecondsFormat, Utc};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use ws_core::{
    auth::AuthUser,
    browse_keys::{name_order, normalize},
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
    sha256_hex(&format!(
        "{library_id}\0album\0{norm_album}\0{norm_artists}"
    ))[..24]
        .to_string()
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

pub fn finish_scan_run(
    conn: &Connection,
    scan_id: &str,
    status: &str,
    counts: &Value,
) -> ApiResult<()> {
    conn.execute(
        "UPDATE scan_runs SET status = ?1, finished_at = ?2, counts = ?3 WHERE id = ?4",
        params![status, now_iso(), serde_json::to_string(counts)?, scan_id],
    )?;
    Ok(())
}

pub fn parse_json_strings(raw: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(raw).unwrap_or_default()
}

/// Column list for the public Python `Track` shape; pair with [`row_to_track_json`].
///
/// Expects the aliases `t` (tracks) and `s` (user_track_state for the active user).
/// `has_cover` is the effective cover flag (own cover, chosen artwork or a sibling's).
#[macro_export]
macro_rules! track_columns {
    () => {
        "t.id, t.library_id, t.path, t.title, t.title_source, t.artists, t.album, \
         t.album_artists, t.track_number, t.disc_number, t.duration_ms, t.format, \
         t.sample_rate, t.channels, \
         CASE WHEN t.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id = t.id \
              AND a.filename IS NOT NULL) \
           OR EXISTS(SELECT 1 FROM tracks sibling WHERE sibling.album_id = t.album_id \
              AND sibling.id <> t.id AND sibling.status = 'available' \
              AND (sibling.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a \
                   WHERE a.track_id = sibling.id AND a.filename IS NOT NULL))) \
           THEN 1 ELSE 0 END, \
         t.size_bytes, t.status, t.album_id, COALESCE(s.loved, 0), \
         COALESCE(s.play_count, 0), COALESCE(s.listened_ms, 0), s.last_played_at, \
         t.added_at, t.extra"
    };
}

/// Python `DETAIL_DEFAULTS`: keys stored in `tracks.extra` and merged into every track.
fn detail_value(extra: &Value, key: &str, default: Value) -> Value {
    match extra.get(key) {
        Some(v) if !v.is_null() => v.clone(),
        _ => default,
    }
}

/// Map a row selected with [`track_columns!`] into the Python `Track` response object
/// (exact key set of `library/api.py::Track`).
pub fn row_to_track_json(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let artists_raw: String = row.get(5)?;
    let album_artists_raw: String = row.get(7)?;
    let extra_raw: String = row.get(23)?;
    let extra: Value = serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));
    let text_or_empty = |key: &str| -> Value {
        match extra.get(key) {
            Some(Value::String(s)) => json!(s),
            _ => json!(""),
        }
    };
    let loved: i64 = row.get(18)?;
    let has_cover: i64 = row.get(14)?;

    Ok(json!({
        "id": row.get::<_, String>(0)?,
        "library_id": row.get::<_, String>(1)?,
        "album_id": row.get::<_, String>(17)?,
        "path": row.get::<_, String>(2)?,
        "title": row.get::<_, String>(3)?,
        "title_source": row.get::<_, String>(4)?,
        "artists": parse_json_strings(&artists_raw),
        "album": row.get::<_, Option<String>>(6)?,
        "album_artists": parse_json_strings(&album_artists_raw),
        "track_number": row.get::<_, Option<i64>>(8)?,
        "disc_number": row.get::<_, Option<i64>>(9)?,
        "duration_ms": row.get::<_, i64>(10)?,
        "format": row.get::<_, String>(11)?,
        "sample_rate": row.get::<_, Option<i64>>(12)?,
        "channels": row.get::<_, Option<i64>>(13)?,
        "has_cover": has_cover != 0,
        "size_bytes": row.get::<_, i64>(15)?,
        "status": row.get::<_, String>(16)?,
        "loved": loved != 0,
        "play_count": row.get::<_, i64>(19)?,
        "listened_ms": row.get::<_, i64>(20)?,
        "last_played_at": row.get::<_, Option<String>>(21)?,
        "added_at": row.get::<_, String>(22)?,
        "artist_credit": text_or_empty("artist_credit"),
        "album_artist_credit": text_or_empty("album_artist_credit"),
        "composers": detail_value(&extra, "composers", json!([])),
        "lyricists": detail_value(&extra, "lyricists", json!([])),
        "arrangers": detail_value(&extra, "arrangers", json!([])),
        "vocalists": detail_value(&extra, "vocalists", json!([])),
        "genres": detail_value(&extra, "genres", json!([])),
        "track_total": detail_value(&extra, "track_total", Value::Null),
        "disc_total": detail_value(&extra, "disc_total", Value::Null),
        "release_date": detail_value(&extra, "release_date", Value::Null),
        "original_date": detail_value(&extra, "original_date", Value::Null),
        "external_ids": detail_value(&extra, "external_ids", json!({})),
        "label": text_or_empty("label"),
        "catalog_number": text_or_empty("catalog_number"),
        "description": text_or_empty("description"),
        "tags": detail_value(&extra, "tags", json!([])),
    }))
}

/// Python `library/artists.py::artist_key`: stable person id per library and normalized name.
pub fn artist_key(library_id: &str, name: &str) -> String {
    let lib = serde_json::to_string(library_id).unwrap_or_default();
    let norm = serde_json::to_string(&normalize(name)).unwrap_or_default();
    sha256_hex(&format!("[{lib}, {norm}]"))
}

/// Rebuild `people` / `track_credits` for one track from its effective tag fields
/// (Python `library/edits.py::apply_effective`). Artist, album-artist and role pages read
/// these tables, so every writer that inserts or edits a track must call this.
pub fn sync_track_credits(conn: &Connection, track_id: &str) -> rusqlite::Result<()> {
    let Some((library_id, artists_raw, album_artists_raw, extra_raw)) = conn
        .query_row(
            "SELECT library_id, artists, album_artists, extra FROM tracks WHERE id = ?1",
            params![track_id],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                ))
            },
        )
        .optional()?
    else {
        return Ok(());
    };
    let extra: Value = serde_json::from_str(&extra_raw).unwrap_or_else(|_| json!({}));
    let role_names = |key: &str| -> Vec<String> {
        extra
            .get(key)
            .and_then(Value::as_array)
            .map(|items| {
                items
                    .iter()
                    .filter_map(|v| v.as_str().map(str::to_string))
                    .collect()
            })
            .unwrap_or_default()
    };
    let roles: [(&str, Vec<String>); 6] = [
        ("artist", parse_json_strings(&artists_raw)),
        ("album_artist", parse_json_strings(&album_artists_raw)),
        ("composer", role_names("composers")),
        ("lyricist", role_names("lyricists")),
        ("arranger", role_names("arrangers")),
        ("vocalist", role_names("vocalists")),
    ];
    conn.execute(
        "DELETE FROM track_credits WHERE track_id = ?1",
        params![track_id],
    )?;
    for (role, names) in roles {
        for (position, person) in names.iter().enumerate() {
            let normalized = normalize(person);
            let (group, sort_key) = name_order(person);
            conn.execute(
                "INSERT OR IGNORE INTO people(id, library_id, name, normalized, name_sort, name_group)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![artist_key(&library_id, person), library_id, person, normalized, sort_key, group],
            )?;
            let person_id: String = conn.query_row(
                "SELECT id FROM people WHERE library_id = ?1 AND normalized = ?2",
                params![library_id, normalized],
                |r| r.get(0),
            )?;
            conn.execute(
                "INSERT OR IGNORE INTO track_credits(track_id, person_id, role, position, credited_name)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![track_id, person_id, role, position as i64, person],
            )?;
        }
    }
    Ok(())
}

/// Fill `people` / `track_credits` for tracks that have no credits yet (imported before
/// credits were written). Returns the number of tracks processed.
pub fn backfill_track_credits(conn: &Connection) -> rusqlite::Result<usize> {
    let ids: Vec<String> = conn
        .prepare(
            "SELECT id FROM tracks WHERE id NOT IN (SELECT DISTINCT track_id FROM track_credits)",
        )?
        .query_map([], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for id in &ids {
        sync_track_credits(conn, id)?;
    }
    Ok(ids.len())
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

//! Batch metadata endpoints for folders and albums, plus shared permission helpers.
//!
//! Port of Python `management.py` (`metadata_folders`, `update_metadata_folder`,
//! `metadata_album`, `update_metadata_album`) and `library/album_metadata.py`.

use std::collections::{BTreeSet, HashMap, HashSet};

use axum::{
    extract::{Query, State},
    http::HeaderMap,
    routing::get,
    Json, Router,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use ws_core::{
    auth::{AuthUser, Role},
    browse_keys::{normalize, track_browse_keys},
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::{
    build_search_text, make_album_id, now_iso, parse_json_strings, publish_catalog_change,
    resolve_library_id, sync_track_credits,
};
use crate::transcoding::require_client;

const MAX_ALBUM_DESCRIPTION: usize = 8000;
const MAX_VERSIONS_PER_OBJECT: i64 = 20;

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/manage/metadata/folders",
            get(get_metadata_folders).put(put_metadata_folders),
        )
        .route(
            "/api/v1/manage/metadata/albums",
            get(get_metadata_albums).put(put_metadata_albums),
        )
}

/// Permission scope check matching Python `permissions.py::require_scope`.
pub fn require_scope(user: &AuthUser, scope: &str) -> ApiResult<()> {
    let allowed = match user.role {
        Role::Owner => true,
        Role::Librarian => matches!(
            scope,
            "lyrics:review"
                | "books:review"
                | "books:text"
                | "books:read"
                | "books:write"
                | "books:upload_ebook"
                | "books:manage_libraries"
                | "books:scrape_metadata"
                | "library:read"
                | "library:inspect"
                | "library:import"
                | "library:delete"
                | "library:manage"
                | "metadata:write"
                | "lyrics:write"
                | "release-lock:write"
                | "tasks:control"
                | "diagnostics:read"
                | "personal:read"
                | "personal:write"
                | "web:search"
                | "drafts:write"
                | "drafts:apply"
                | "tasks:write"
                | "notifications:read"
        ),
        Role::Editor => matches!(
            scope,
            "lyrics:review"
                | "books:review"
                | "books:text"
                | "books:read"
                | "books:write"
                | "books:scrape_metadata"
                | "library:read"
                | "library:inspect"
                | "metadata:write"
                | "lyrics:write"
                | "release-lock:write"
                | "personal:read"
                | "personal:write"
                | "web:search"
                | "drafts:write"
                | "drafts:apply"
                | "tasks:write"
                | "notifications:read"
        ),
        Role::Listener => matches!(
            scope,
            "books:read"
                | "library:read"
                | "personal:read"
                | "personal:write"
                | "web:search"
                | "notifications:read"
                | "drafts:write"
                | "drafts:apply"
        ),
    };
    if allowed {
        Ok(())
    } else {
        Err(ApiError::forbidden("permission_required"))
    }
}

fn validate_folder(value: &str) -> ApiResult<String> {
    if value.is_empty() || value.starts_with('/') || value.contains('\0') {
        return Err(ApiError::unprocessable("invalid_folder"));
    }
    let parts: Vec<&str> = value
        .split('/')
        .filter(|p| !p.is_empty() && *p != ".")
        .collect();
    if value.split('/').any(|p| p == "..") {
        return Err(ApiError::unprocessable("invalid_folder"));
    }
    if parts.is_empty() {
        Ok(".".to_string())
    } else {
        Ok(parts.join("/"))
    }
}

fn parent_folder(rel_path: &str) -> String {
    match rel_path.rsplit_once('/') {
        Some((parent, _)) if !parent.is_empty() => parent.to_string(),
        _ => ".".to_string(),
    }
}

fn folder_matches(rel_path: &str, folder: &str) -> bool {
    parent_folder(rel_path) == folder
}

fn album_membership(track_ids: &[String]) -> String {
    let mut sorted = track_ids.to_vec();
    sorted.sort();
    let encoded = serde_json::to_string(&sorted).unwrap_or_else(|_| "[]".to_string());
    hex::encode(Sha256::digest(encoded.as_bytes()))
}

fn cover_version(rows: &[(String, i64, Option<String>)]) -> String {
    let mut members: Vec<(&str, i64, Option<&str>)> = rows
        .iter()
        .map(|(id, ver, custom)| (id.as_str(), *ver, custom.as_deref()))
        .collect();
    members.sort_by(|a, b| (a.0, a.1, a.2).cmp(&(b.0, b.1, b.2)));
    let arr: Vec<Value> = members
        .into_iter()
        .map(|(id, ver, custom)| json!([id, ver, custom]))
        .collect();
    let encoded = serde_json::to_string(&arr).unwrap_or_else(|_| "[]".to_string());
    hex::encode(Sha256::digest(encoded.as_bytes()))
}

fn merge_json_objects(observed: &str, overrides: &str) -> (Map<String, Value>, Map<String, Value>) {
    let obs = serde_json::from_str::<Value>(observed)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let ov = serde_json::from_str::<Value>(overrides)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let mut current = obs;
    for (k, v) in &ov {
        current.insert(k.clone(), v.clone());
    }
    (current, ov)
}

fn normalize_album_description(value: &str) -> ApiResult<String> {
    let cleaned: String = value
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .chars()
        .filter(|&c| {
            let code = c as u32;
            !((code <= 0x08) || (0x0b..=0x1f).contains(&code) || (0x7f..=0x9f).contains(&code))
        })
        .collect();
    let trimmed = cleaned.trim().to_string();
    if trimmed.chars().count() > MAX_ALBUM_DESCRIPTION {
        return Err(ApiError::unprocessable("album_description_too_long"));
    }
    Ok(trimmed)
}

fn read_album_metadata(conn: &Connection, library_id: &str, album_id: &str) -> (String, i64) {
    conn.query_row(
        "SELECT description, version FROM album_metadata WHERE library_id = ?1 AND album_id = ?2",
        params![library_id, album_id],
        |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)),
    )
    .optional()
    .ok()
    .flatten()
    .unwrap_or_else(|| (String::new(), 0))
}

fn upsert_album_metadata(
    conn: &Connection,
    library_id: &str,
    album_id: &str,
    description: &str,
    version: i64,
) -> ApiResult<()> {
    conn.execute(
        "INSERT INTO album_metadata(library_id, album_id, description, version, updated_at)
         VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT(library_id, album_id) DO UPDATE SET
           description = excluded.description,
           version = excluded.version,
           updated_at = excluded.updated_at",
        params![library_id, album_id, description, version, now_iso()],
    )?;
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn record_history(
    conn: &Connection,
    library_id: &str,
    object_kind: &str,
    object_id: &str,
    user_id: &str,
    source: &str,
    before_version: i64,
    after_version: i64,
    before_snapshot: &Value,
    after_snapshot: &Value,
    summary: &Value,
) -> ApiResult<()> {
    if before_snapshot == after_snapshot {
        return Ok(());
    }
    let id = Uuid::new_v4().simple().to_string();
    conn.execute(
        "INSERT INTO edit_history(
            id, library_id, object_kind, object_id, user_id, source, source_ref,
            before_version, after_version, before_snapshot, after_snapshot, summary, created_at
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, NULL, ?7, ?8, ?9, ?10, ?11, ?12)",
        params![
            id,
            library_id,
            object_kind,
            object_id,
            user_id,
            source,
            before_version,
            after_version,
            serde_json::to_string(before_snapshot)?,
            serde_json::to_string(after_snapshot)?,
            serde_json::to_string(summary)?,
            now_iso(),
        ],
    )?;
    conn.execute(
        "DELETE FROM edit_history
         WHERE library_id = ?1 AND object_kind = ?2 AND object_id = ?3
           AND id NOT IN (
               SELECT id FROM edit_history
               WHERE library_id = ?1 AND object_kind = ?2 AND object_id = ?3
               ORDER BY created_at DESC, id DESC
               LIMIT ?4
           )",
        params![library_id, object_kind, object_id, MAX_VERSIONS_PER_OBJECT],
    )?;
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn apply_track_overrides(
    conn: &Connection,
    library_id: &str,
    track_id: &str,
    expected_version: i64,
    new_overrides: &Map<String, Value>,
    user_id: &str,
    source: &str,
    origins: &mut HashMap<String, String>,
) -> ApiResult<()> {
    #[allow(clippy::type_complexity)]
    let row: Option<(
        String,
        String,
        String,
        Option<String>,
        String,
        Option<i64>,
        Option<i64>,
        String,
        String,
        i64,
    )> = conn
        .query_row(
            "SELECT t.path, t.album_id, t.title, t.album, t.artists, t.track_number, t.disc_number,
                    m.observed, m.overrides, m.version
             FROM tracks t
             JOIN track_metadata m ON m.track_id = t.id
             WHERE t.id = ?1 AND t.library_id = ?2",
            params![track_id, library_id],
            |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get(2)?,
                    r.get(3)?,
                    r.get(4)?,
                    r.get(5)?,
                    r.get(6)?,
                    r.get(7)?,
                    r.get(8)?,
                    r.get(9)?,
                ))
            },
        )
        .optional()?;
    let Some((
        _path,
        old_album_id,
        cur_title,
        cur_album,
        cur_artists_raw,
        cur_tn,
        cur_dn,
        observed_raw,
        overrides_raw,
        cur_ver,
    )) = row
    else {
        return Err(ApiError::not_found("track_not_found"));
    };
    if cur_ver != expected_version {
        return Err(ApiError::conflict("metadata_version_conflict"));
    }
    let before_ov: Map<String, Value> = serde_json::from_str::<Value>(&overrides_raw)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let mut after_ov = before_ov.clone();
    for (k, v) in new_overrides {
        after_ov.insert(k.clone(), v.clone());
    }
    let mut changed_fields: Vec<String> = before_ov
        .keys()
        .chain(after_ov.keys())
        .filter(|k| before_ov.get(*k) != after_ov.get(*k))
        .cloned()
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();
    changed_fields.sort();
    record_history(
        conn,
        library_id,
        "track_metadata",
        track_id,
        user_id,
        source,
        cur_ver,
        cur_ver + 1,
        &json!({ "overrides": before_ov }),
        &json!({ "overrides": after_ov }),
        &json!({ "changed_fields": changed_fields }),
    )?;
    conn.execute(
        "UPDATE track_metadata SET overrides = ?1, version = version + 1 WHERE track_id = ?2",
        params![
            serde_json::to_string(&Value::Object(after_ov.clone()))?,
            track_id
        ],
    )?;
    for key in before_ov
        .keys()
        .chain(after_ov.keys())
        .collect::<HashSet<_>>()
    {
        if !after_ov.contains_key(key) {
            conn.execute(
                "DELETE FROM metadata_origins WHERE track_id = ?1 AND field = ?2",
                params![track_id, key],
            )?;
        } else if before_ov.get(key) != after_ov.get(key) {
            conn.execute(
                "INSERT OR REPLACE INTO metadata_origins(track_id, field, source) VALUES (?1, ?2, ?3)",
                params![track_id, key, source],
            )?;
        }
    }

    // Recompute effective fields for `tracks`
    let mut eff = serde_json::from_str::<Value>(&observed_raw)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    for (k, v) in &after_ov {
        eff.insert(k.clone(), v.clone());
    }
    let new_title = eff
        .get("title")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or(cur_title);
    let new_album = if eff.contains_key("album") {
        eff.get("album").and_then(Value::as_str).map(str::to_string)
    } else {
        cur_album
    };
    let str_vec = |map: &Map<String, Value>, key: &str, fallback: Vec<String>| -> Vec<String> {
        map.get(key)
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or(fallback)
    };
    let new_artists = str_vec(&eff, "artists", parse_json_strings(&cur_artists_raw));
    let new_album_artists = str_vec(&eff, "album_artists", Vec::new());
    let new_tn = eff.get("track_number").and_then(Value::as_i64).or(cur_tn);
    let new_dn = eff.get("disc_number").and_then(Value::as_i64).or(cur_dn);
    let title_source_override = if after_ov.contains_key("title") {
        Some("user")
    } else {
        None
    };

    let aa_key = if !new_album_artists.is_empty() {
        new_album_artists.as_slice()
    } else {
        new_artists.as_slice()
    };
    let new_album_id = make_album_id(
        library_id,
        new_album.as_deref().unwrap_or("未命名专辑"),
        aa_key,
    );
    let bk = track_browse_keys(
        &new_title,
        new_album.as_deref(),
        &new_artists,
        &new_album_artists,
    );
    let search_text = build_search_text(
        &new_title,
        &new_artists,
        new_album.as_deref(),
        &new_album_artists,
    );

    let mut extra = Map::new();
    for key in [
        "artist_credit",
        "album_artist_credit",
        "composers",
        "lyricists",
        "arrangers",
        "vocalists",
        "genres",
        "track_total",
        "disc_total",
        "release_date",
        "original_date",
        "label",
        "catalog_number",
        "external_ids",
        "description",
        "tags",
    ] {
        if let Some(v) = eff.get(key) {
            extra.insert(key.to_string(), v.clone());
        }
    }

    if let Some(ts) = title_source_override {
        conn.execute(
            "UPDATE tracks SET title=?1, title_source=?2, artists=?3, album=?4, album_artists=?5,
                    track_number=?6, disc_number=?7, album_id=?8, search_text=?9, extra=?10,
                    title_sort=?11, title_group=?12, album_sort=?13, album_group=?14,
                    album_artist_sort=?15, track_artist_sort=?16
             WHERE id=?17",
            params![
                new_title,
                ts,
                serde_json::to_string(&new_artists)?,
                new_album,
                serde_json::to_string(&new_album_artists)?,
                new_tn,
                new_dn,
                new_album_id,
                search_text,
                serde_json::to_string(&Value::Object(extra))?,
                bk.title_sort,
                bk.title_group,
                bk.album_sort,
                bk.album_group,
                bk.album_artist_sort,
                bk.track_artist_sort,
                track_id,
            ],
        )?;
    } else {
        conn.execute(
            "UPDATE tracks SET title=?1, artists=?2, album=?3, album_artists=?4,
                    track_number=?5, disc_number=?6, album_id=?7, search_text=?8, extra=?9,
                    title_sort=?10, title_group=?11, album_sort=?12, album_group=?13,
                    album_artist_sort=?14, track_artist_sort=?15
             WHERE id=?16",
            params![
                new_title,
                serde_json::to_string(&new_artists)?,
                new_album,
                serde_json::to_string(&new_album_artists)?,
                new_tn,
                new_dn,
                new_album_id,
                search_text,
                serde_json::to_string(&Value::Object(extra))?,
                bk.title_sort,
                bk.title_group,
                bk.album_sort,
                bk.album_group,
                bk.album_artist_sort,
                bk.track_artist_sort,
                track_id,
            ],
        )?;
    }
    sync_track_credits(conn, track_id)?;
    if !old_album_id.is_empty() && old_album_id != new_album_id {
        origins.entry(track_id.to_string()).or_insert(old_album_id);
    }
    Ok(())
}

fn album_available(conn: &Connection, library_id: &str, album_id: &str) -> bool {
    conn.query_row(
        "SELECT 1 FROM tracks WHERE library_id = ?1 AND album_id = ?2 AND status = 'available' LIMIT 1",
        params![library_id, album_id],
        |_| Ok(()),
    )
    .optional()
    .ok()
    .flatten()
    .is_some()
}

fn finish_album_moves(
    conn: &Connection,
    library_id: &str,
    origins: &HashMap<String, String>,
) -> ApiResult<HashSet<String>> {
    if origins.is_empty() {
        return Ok(HashSet::new());
    }
    let mut targets: HashMap<String, HashSet<String>> = HashMap::new();
    for (track_id, old_album) in origins {
        if let Some(new_album) = conn
            .query_row(
                "SELECT album_id FROM tracks WHERE id = ?1 AND library_id = ?2 AND status = 'available'",
                params![track_id, library_id],
                |r| r.get::<_, String>(0),
            )
            .optional()?
        {
            targets.entry(old_album.clone()).or_default().insert(new_album);
        }
    }
    let mut moved = HashSet::new();
    for (old_id, dests) in targets {
        if dests.len() == 1 {
            let new_id = dests.into_iter().next().unwrap();
            if old_id == new_id
                || album_available(conn, library_id, &old_id)
                || !album_available(conn, library_id, &new_id)
            {
                continue;
            }
            let (src_desc, src_ver) = read_album_metadata(conn, library_id, &old_id);
            let (dst_desc, dst_ver) = read_album_metadata(conn, library_id, &new_id);
            if dst_desc.is_empty() {
                let changed = conn.execute(
                    "UPDATE edit_history SET object_id = ?1
                     WHERE library_id = ?2 AND object_id = ?3
                       AND object_kind IN ('album_metadata', 'cover')",
                    params![new_id, library_id, old_id],
                )?;
                if changed > 0 {
                    conn.execute(
                        "DELETE FROM edit_history WHERE id IN (
                             SELECT id FROM (
                                 SELECT id, row_number() OVER (
                                     PARTITION BY object_kind ORDER BY created_at DESC, id DESC
                                 ) AS position
                                 FROM edit_history
                                 WHERE library_id = ?1 AND object_id = ?2
                                   AND object_kind IN ('album_metadata', 'cover')
                             ) WHERE position > ?3
                         )",
                        params![library_id, new_id, MAX_VERSIONS_PER_OBJECT],
                    )?;
                }
            }
            if src_desc.is_empty() {
                upsert_album_metadata(conn, library_id, &old_id, "", src_ver + 1)?;
                continue;
            }
            if !dst_desc.is_empty() {
                continue;
            }
            upsert_album_metadata(
                conn,
                library_id,
                &new_id,
                &src_desc,
                src_ver.max(dst_ver + 1),
            )?;
            upsert_album_metadata(conn, library_id, &old_id, "", src_ver + 1)?;
            moved.insert(new_id);
        } else if !album_available(conn, library_id, &old_id) {
            let (src_desc, src_ver) = read_album_metadata(conn, library_id, &old_id);
            if src_desc.is_empty() {
                upsert_album_metadata(conn, library_id, &old_id, "", src_ver + 1)?;
            }
        }
    }
    Ok(moved)
}

// ---------------------------------------------------------------------------
// Folders
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
struct FoldersQuery {
    limit: Option<i64>,
    offset: Option<i64>,
    folder: Option<String>,
}

fn load_folder_groups(
    conn: &Connection,
    library_id: &str,
    folder_filter: Option<&str>,
) -> ApiResult<Vec<Value>> {
    let mut stmt = conn.prepare(
        "SELECT t.id, t.path, t.title, t.album, t.album_artists, t.artists,
                t.track_number, t.disc_number, m.version, m.observed, m.overrides
         FROM tracks t
         JOIN track_metadata m ON m.track_id = t.id
         WHERE t.library_id = ?1 AND t.status = 'available'
         ORDER BY t.path, t.id",
    )?;
    struct Group {
        folder: String,
        tracks: Vec<Value>,
        albums: BTreeSet<String>,
        album_artists: BTreeSet<String>,
    }
    let mut grouped: HashMap<String, Group> = HashMap::new();
    let rows = stmt.query_map(params![library_id], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, Option<String>>(3)?,
            r.get::<_, String>(4)?,
            r.get::<_, String>(5)?,
            r.get::<_, Option<i64>>(6)?,
            r.get::<_, Option<i64>>(7)?,
            r.get::<_, i64>(8)?,
            r.get::<_, String>(9)?,
            r.get::<_, String>(10)?,
        ))
    })?;
    for row in rows {
        let (id, path, title, album, aa_raw, artists_raw, tn, dn, version, obs_raw, ov_raw) = row?;
        if let Some(f) = folder_filter {
            if !folder_matches(&path, f) {
                continue;
            }
        }
        let parent = parent_folder(&path);
        let (current, overrides) = merge_json_objects(&obs_raw, &ov_raw);
        let aa = parse_json_strings(&aa_raw);
        let artists = parse_json_strings(&artists_raw);
        let g = grouped.entry(parent.clone()).or_insert_with(|| Group {
            folder: parent,
            tracks: Vec::new(),
            albums: BTreeSet::new(),
            album_artists: BTreeSet::new(),
        });
        if let Some(ref a) = album {
            if !a.is_empty() {
                g.albums.insert(a.clone());
            }
        }
        for a in &aa {
            g.album_artists.insert(a.clone());
        }
        g.tracks.push(json!({
            "track_id": id,
            "title": title,
            "album": album,
            "album_artists": aa,
            "artists": artists,
            "track_number": tn,
            "disc_number": dn,
            "metadata_version": version,
            "metadata": Value::Object(current),
            "overrides": Value::Object(overrides),
        }));
    }
    let mut values: Vec<(String, Value)> = grouped
        .into_values()
        .map(|g| {
            let album_variants: Vec<String> = g.albums.into_iter().collect();
            let aa_variants: Vec<String> = g.album_artists.into_iter().collect();
            let warning = album_variants.len() > 1 || aa_variants.len() > 1;
            let folder_name = g.folder.clone();
            let obj = json!({
                "folder": g.folder,
                "tracks": g.tracks,
                "track_count": g.tracks.len(),
                "album_variants": album_variants,
                "album_artist_variants": aa_variants,
                "warning": warning,
            });
            (folder_name, obj)
        })
        .collect();
    values.sort_by(|a, b| a.0.cmp(&b.0));
    Ok(values.into_iter().map(|(_, v)| v).collect())
}

async fn get_metadata_folders(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<FoldersQuery>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    let limit = query.limit.unwrap_or(100);
    let offset = query.offset.unwrap_or(0);
    if !(1..=200).contains(&limit) || offset < 0 {
        return Err(ApiError::unprocessable("invalid_pagination"));
    }
    let folder = match query.folder.as_deref() {
        Some(f) => Some(validate_folder(f)?),
        None => None,
    };
    let out = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let values = load_folder_groups(conn, &lib_id, folder.as_deref())?;
        if folder.is_some() {
            return Ok(values.into_iter().next().unwrap_or(Value::Null));
        }
        let total = values.len();
        let items: Vec<Value> = values
            .into_iter()
            .skip(offset as usize)
            .take(limit as usize)
            .map(|mut v| {
                if let Some(obj) = v.as_object_mut() {
                    obj.remove("tracks");
                }
                v
            })
            .collect();
        Ok(json!({
            "items": items,
            "total": total,
            "limit": limit,
            "offset": offset,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Debug, Deserialize)]
struct TrackRef {
    track_id: String,
    version: i64,
}

async fn put_metadata_folders(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    require_client(&headers)?;
    require_scope(&user, "metadata:write")?;
    let obj = body
        .as_object()
        .ok_or_else(|| ApiError::unprocessable("invalid_body"))?;
    if obj
        .keys()
        .any(|k| !["folder", "tracks", "overrides"].contains(&k.as_str()))
    {
        return Err(ApiError::unprocessable("extra_fields_not_permitted"));
    }
    let folder = validate_folder(
        obj.get("folder")
            .and_then(Value::as_str)
            .ok_or_else(|| ApiError::unprocessable("invalid_folder"))?,
    )?;
    let tracks_arr = obj
        .get("tracks")
        .and_then(Value::as_array)
        .filter(|a| !a.is_empty() && a.len() <= 1000)
        .ok_or_else(|| ApiError::unprocessable("invalid_tracks"))?;
    let mut requested: Vec<TrackRef> = Vec::with_capacity(tracks_arr.len());
    for item in tracks_arr {
        let tid = item
            .get("track_id")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty() && s.len() <= 128)
            .ok_or_else(|| ApiError::unprocessable("invalid_track_id"))?
            .to_string();
        let ver = item
            .get("version")
            .and_then(Value::as_i64)
            .filter(|v| *v >= 1)
            .ok_or_else(|| ApiError::unprocessable("invalid_version"))?;
        requested.push(TrackRef {
            track_id: tid,
            version: ver,
        });
    }
    let overrides = obj
        .get("overrides")
        .and_then(Value::as_object)
        .ok_or_else(|| ApiError::unprocessable("invalid_overrides"))?
        .clone();

    let (lib_id, updated_count, variants) = state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let tx = conn.transaction()?;
        let mut available_in_folder: HashSet<String> = HashSet::new();
        {
            let mut stmt = tx.prepare(
                "SELECT t.id, t.path FROM tracks t JOIN track_metadata m ON m.track_id = t.id
                 WHERE t.library_id = ?1 AND t.status = 'available'",
            )?;
            let rows = stmt.query_map(params![lib_id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            for row in rows {
                let (id, path) = row?;
                if folder_matches(&path, &folder) {
                    available_in_folder.insert(id);
                }
            }
        }
        let req_ids: HashSet<String> = requested.iter().map(|r| r.track_id.clone()).collect();
        let overlap = req_ids.intersection(&available_in_folder).count();
        if overlap != req_ids.len() {
            if available_in_folder.is_empty() {
                return Err(ApiError::not_found("folder_not_found"));
            }
            return Err(ApiError::conflict("folder_membership_changed"));
        }
        let mut origins = HashMap::new();
        for item in &requested {
            apply_track_overrides(
                &tx,
                &lib_id,
                &item.track_id,
                item.version,
                &overrides,
                &user.id,
                "folder-batch",
                &mut origins,
            )?;
        }
        let _ = finish_album_moves(&tx, &lib_id, &origins)?;
        tx.commit()?;
        let groups = load_folder_groups(conn, &lib_id, Some(&folder))?;
        let variants = groups
            .first()
            .and_then(|g| g.get("album_variants"))
            .cloned()
            .unwrap_or_else(|| json!([]));
        Ok((lib_id, requested.len(), variants))
    })?;
    publish_catalog_change(&state, &lib_id, "folder_metadata_updated");
    Ok(Json(json!({
        "folder": folder,
        "updated": updated_count,
        "album_variants": variants,
    })))
}

// ---------------------------------------------------------------------------
// Albums
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
struct AlbumQuery {
    album_id: String,
}

fn load_album_detail(
    conn: &Connection,
    library_id: &str,
    album_id: &str,
) -> ApiResult<Option<Value>> {
    let mut stmt = conn.prepare(
        "SELECT t.id, t.title, t.album, t.album_artists, t.artists, t.track_number, t.disc_number,
                t.has_cover, m.version, m.observed, m.overrides, a.filename
         FROM tracks t
         JOIN track_metadata m ON m.track_id = t.id
         LEFT JOIN artwork_choices a ON a.track_id = t.id
         WHERE t.library_id = ?1 AND t.album_id = ?2 AND t.status = 'available'
         ORDER BY coalesce(t.disc_number, 1), coalesce(t.track_number, 99999), t.path, t.id",
    )?;
    let rows: Vec<_> = stmt
        .query_map(params![library_id, album_id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, Option<i64>>(5)?,
                r.get::<_, Option<i64>>(6)?,
                r.get::<_, i64>(7)? != 0,
                r.get::<_, i64>(8)?,
                r.get::<_, String>(9)?,
                r.get::<_, String>(10)?,
                r.get::<_, Option<String>>(11)?,
            ))
        })?
        .collect::<Result<_, _>>()?;
    if rows.is_empty() {
        return Ok(None);
    }
    let (description, meta_version) = read_album_metadata(conn, library_id, album_id);
    let mut tracks = Vec::with_capacity(rows.len());
    let mut track_ids = Vec::with_capacity(rows.len());
    let mut cover_rows = Vec::with_capacity(rows.len());
    let mut albums = BTreeSet::new();
    let mut album_artists = BTreeSet::new();
    let mut discs = BTreeSet::new();
    let mut genres = BTreeSet::new();
    let mut cover_track_id: Option<String> = None;
    let mut has_custom_cover = false;
    let mut release_date = String::new();
    let mut original_date = String::new();
    let mut label = String::new();
    let mut catalog_number = String::new();
    let mut disc_total = 1i64;

    for (
        id,
        title,
        album,
        aa_raw,
        artists_raw,
        tn,
        dn,
        has_cover,
        version,
        obs_raw,
        ov_raw,
        custom_cover,
    ) in rows
    {
        let (current, overrides) = merge_json_objects(&obs_raw, &ov_raw);
        let aa = parse_json_strings(&aa_raw);
        let artists = parse_json_strings(&artists_raw);
        if has_cover && cover_track_id.is_none() {
            cover_track_id = Some(id.clone());
        }
        if custom_cover.is_some() {
            has_custom_cover = true;
        }
        if let Some(d) = dn {
            if d > 0 {
                discs.insert(d);
                if d > disc_total {
                    disc_total = d;
                }
            }
        }
        if let Some(dt) = current.get("disc_total").and_then(Value::as_i64) {
            if dt > disc_total {
                disc_total = dt;
            }
        }
        if release_date.is_empty() {
            if let Some(s) = current.get("release_date").and_then(Value::as_str) {
                release_date = s.to_string();
            }
        }
        if original_date.is_empty() {
            if let Some(s) = current.get("original_date").and_then(Value::as_str) {
                original_date = s.to_string();
            }
        }
        if label.is_empty() {
            if let Some(s) = current.get("label").and_then(Value::as_str) {
                label = s.to_string();
            }
        }
        if catalog_number.is_empty() {
            if let Some(s) = current.get("catalog_number").and_then(Value::as_str) {
                catalog_number = s.to_string();
            }
        }
        if let Some(gs) = current.get("genres").and_then(Value::as_array) {
            for g in gs.iter().filter_map(Value::as_str) {
                genres.insert(g.to_string());
            }
        }
        if let Some(ref a) = album {
            if !a.is_empty() {
                albums.insert(a.clone());
            }
        }
        for a in &aa {
            album_artists.insert(a.clone());
        }
        track_ids.push(id.clone());
        cover_rows.push((id.clone(), version, custom_cover.clone()));
        tracks.push(json!({
            "track_id": id,
            "title": title,
            "album": album,
            "album_artists": aa,
            "artists": artists,
            "track_number": tn,
            "disc_number": dn,
            "metadata_version": version,
            "metadata": Value::Object(current),
            "overrides": Value::Object(overrides),
            "has_cover": has_cover,
            "custom_cover": custom_cover,
        }));
    }
    if cover_track_id.is_none() {
        cover_track_id = track_ids.first().cloned();
    }
    let primary_title = if albums.len() == 1 {
        albums.iter().next().cloned().unwrap_or_default()
    } else {
        tracks
            .first()
            .and_then(|t| t.get("album"))
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string()
    };
    let primary_artists: Vec<String> = if !album_artists.is_empty() {
        album_artists.iter().cloned().collect()
    } else {
        tracks
            .first()
            .and_then(|t| t.get("album_artists"))
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default()
    };
    let album_variants: Vec<String> = albums.into_iter().collect();
    let aa_variants: Vec<String> = album_artists.into_iter().collect();
    let warning = album_variants.len() > 1 || aa_variants.len() > 1;
    let disc_list: Vec<i64> = if discs.is_empty() {
        vec![1]
    } else {
        discs.into_iter().collect()
    };
    let _ = normalize(&primary_title);

    Ok(Some(json!({
        "album_id": album_id,
        "membership": album_membership(&track_ids),
        "cover_version": cover_version(&cover_rows),
        "primary_title": primary_title,
        "primary_artists": primary_artists,
        "cover_track_id": cover_track_id,
        "has_custom_cover": has_custom_cover,
        "release_date": release_date,
        "original_date": original_date,
        "label": label,
        "catalog_number": catalog_number,
        "disc_total": disc_total,
        "discs": disc_list,
        "genres": genres.into_iter().collect::<Vec<_>>(),
        "description": description,
        "album_metadata_version": meta_version,
        "tracks": tracks,
        "album_variants": album_variants,
        "album_artist_variants": aa_variants,
        "warning": warning,
    })))
}

async fn get_metadata_albums(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<AlbumQuery>,
) -> ApiResult<Json<Value>> {
    require_scope(&user, "library:inspect")?;
    if query.album_id.is_empty() || query.album_id.len() > 128 {
        return Err(ApiError::unprocessable("invalid_album_id"));
    }
    let out = state.db.read(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        load_album_detail(conn, &lib_id, &query.album_id)?
            .ok_or_else(|| ApiError::not_found("album_not_found"))
    })?;
    Ok(Json(out))
}

async fn put_metadata_albums(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    require_client(&headers)?;
    require_scope(&user, "metadata:write")?;
    let mut obj = body
        .as_object()
        .cloned()
        .ok_or_else(|| ApiError::unprocessable("invalid_body"))?;
    if let Some(ov) = obj.get_mut("overrides").and_then(Value::as_object_mut) {
        if let Some(desc) = ov.remove("description") {
            if obj.contains_key("album_description") {
                return Err(ApiError::unprocessable("duplicate_album_description"));
            }
            let val = if desc.is_null() {
                Value::String(String::new())
            } else {
                desc
            };
            obj.insert("album_description".to_string(), val);
        }
    }
    if obj.keys().any(|k| {
        ![
            "album_id",
            "tracks",
            "overrides",
            "album_description",
            "album_metadata_version",
        ]
        .contains(&k.as_str())
    }) {
        return Err(ApiError::unprocessable("extra_fields_not_permitted"));
    }
    let album_id = obj
        .get("album_id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty() && s.len() <= 128)
        .ok_or_else(|| ApiError::unprocessable("invalid_album_id"))?
        .to_string();
    let album_description = obj
        .get("album_description")
        .filter(|v| !v.is_null())
        .map(|v| {
            v.as_str()
                .ok_or_else(|| ApiError::unprocessable("invalid_album_description"))
                .and_then(normalize_album_description)
        })
        .transpose()?;
    let expected_meta_ver = obj
        .get("album_metadata_version")
        .filter(|v| !v.is_null())
        .map(|v| {
            v.as_i64()
                .filter(|n| *n >= 0)
                .ok_or_else(|| ApiError::unprocessable("invalid_album_metadata_version"))
        })
        .transpose()?;
    let overrides = obj
        .get("overrides")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    let requested_tracks: Option<Vec<TrackRef>> = match obj.get("tracks") {
        None | Some(Value::Null) => None,
        Some(Value::Array(arr)) if !arr.is_empty() => {
            let mut out = Vec::with_capacity(arr.len());
            for item in arr {
                let tid = item
                    .get("track_id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty() && s.len() <= 128)
                    .ok_or_else(|| ApiError::unprocessable("invalid_track_id"))?
                    .to_string();
                let ver = item
                    .get("version")
                    .and_then(Value::as_i64)
                    .filter(|v| *v >= 1)
                    .ok_or_else(|| ApiError::unprocessable("invalid_version"))?;
                out.push(TrackRef {
                    track_id: tid,
                    version: ver,
                });
            }
            Some(out)
        }
        _ => return Err(ApiError::unprocessable("invalid_tracks")),
    };

    let (lib_id, result) = state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        let tx = conn.transaction()?;
        let group = load_album_detail(&tx, &lib_id, &album_id)?
            .ok_or_else(|| ApiError::not_found("album_not_found"))?;
        let mut available: HashMap<String, i64> = HashMap::new();
        let mut ordered_available = Vec::new();
        if let Some(arr) = group.get("tracks").and_then(Value::as_array) {
            for t in arr {
                if let (Some(id), Some(ver)) = (
                    t.get("track_id").and_then(Value::as_str),
                    t.get("metadata_version").and_then(Value::as_i64),
                ) {
                    available.insert(id.to_string(), ver);
                    ordered_available.push(TrackRef {
                        track_id: id.to_string(),
                        version: ver,
                    });
                }
            }
        }
        let requested = match requested_tracks {
            None => ordered_available,
            Some(list) => {
                for item in &list {
                    if !available.contains_key(&item.track_id) {
                        return Err(ApiError::conflict("album_membership_changed"));
                    }
                }
                list
            }
        };
        let mut saved_description: Option<String> = None;
        if let Some(ref desc) = album_description {
            let (cur_desc, cur_ver) = read_album_metadata(&tx, &lib_id, &album_id);
            if let Some(exp) = expected_meta_ver {
                if cur_ver != exp {
                    return Err(ApiError::conflict("album_metadata_version_conflict"));
                }
            }
            let next_ver = cur_ver + 1;
            upsert_album_metadata(&tx, &lib_id, &album_id, desc, next_ver)?;
            record_history(
                &tx,
                &lib_id,
                "album_metadata",
                &album_id,
                &user.id,
                "manual",
                cur_ver,
                next_ver,
                &json!({ "description": cur_desc }),
                &json!({ "description": desc }),
                &json!({
                    "before_preview": cur_desc.chars().take(120).collect::<String>(),
                    "after_preview": desc.chars().take(120).collect::<String>(),
                }),
            )?;
            saved_description = Some(desc.clone());
        }
        let mut origins = HashMap::new();
        let updated_count = if !overrides.is_empty() {
            for item in &requested {
                apply_track_overrides(
                    &tx,
                    &lib_id,
                    &item.track_id,
                    item.version,
                    &overrides,
                    &user.id,
                    "album-batch",
                    &mut origins,
                )?;
            }
            requested.len()
        } else {
            0
        };
        let moved = finish_album_moves(&tx, &lib_id, &origins)?;
        let mut album_ids: Vec<String> = Vec::new();
        for item in &requested {
            if let Some(aid) = tx
                .query_row(
                    "SELECT album_id FROM tracks WHERE id = ?1",
                    params![item.track_id],
                    |r| r.get::<_, String>(0),
                )
                .optional()?
            {
                if !album_ids.contains(&aid) {
                    album_ids.push(aid);
                }
            }
        }
        if album_description.is_some() && !origins.is_empty() && moved.is_empty() {
            let safe_clear = saved_description.as_deref() == Some("")
                && album_ids.len() == 1
                && album_ids[0] != album_id
                && !album_available(&tx, &lib_id, &album_id)
                && read_album_metadata(&tx, &lib_id, &album_ids[0]).0.is_empty();
            if !safe_clear {
                return Err(ApiError::conflict("album_metadata_version_conflict"));
            }
        }
        let (dest_count, dest_membership) = if album_ids.len() == 1 {
            let mut stmt = tx.prepare(
                "SELECT id FROM tracks WHERE library_id = ?1 AND album_id = ?2 AND status = 'available'",
            )?;
            let ids: Vec<String> = stmt
                .query_map(params![lib_id, album_ids[0]], |r| r.get(0))?
                .collect::<Result<_, _>>()?;
            (Some(ids.len()), Some(album_membership(&ids)))
        } else {
            (None, None)
        };
        tx.commit()?;
        let primary_id = album_ids.first().cloned().unwrap_or(album_id);
        Ok((
            lib_id,
            json!({
                "album_id": primary_id,
                "album_ids": album_ids,
                "destination_track_count": dest_count,
                "destination_membership": dest_membership,
                "updated": updated_count,
            }),
        ))
    })?;
    publish_catalog_change(&state, &lib_id, "album_metadata_updated");
    Ok(Json(result))
}

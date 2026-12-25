//! `/albums`, `/albums/{id}`, `/artists/{id}/albums` (`library/repository.py::albums`).

use std::collections::{BTreeMap, HashMap};

use axum::{
    extract::{Path as AxumPath, Query, State},
    Json,
};
use rusqlite::{Connection, OptionalExtension};
use serde_json::{json, Value};

use ws_core::{
    auth::AuthUser,
    browse_keys::normalize,
    error::{ApiError, ApiResult},
    state::AppState,
};

use super::artists::require_artist;
use super::common::{library_clause, like_query, status_clause, Binds, ROLES};
use crate::helpers::{
    params::{QueryParams, RouteResult},
    parse_json_strings,
};

const ALBUM_SORTS: [&str; 4] = ["title", "artist", "added_at", "release_date"];

/// Python `library/sorting.py::album_order`.
pub fn album_order(sort: &str, order: Option<&str>) -> String {
    let column = match sort {
        "artist" => "sort_artist",
        "added_at" => "added_at",
        "release_date" => "release_date",
        _ => "album_sort",
    };
    let direction = match order {
        Some("asc") => "ASC",
        Some("desc") => "DESC",
        _ if matches!(sort, "added_at" | "release_date") => "DESC",
        _ => "ASC",
    };
    format!("{column} {direction} NULLS LAST, album_sort, id")
}

/// `_album_selection`: one row per album with sortable aggregates.
pub fn album_selection(
    binds: &mut Binds,
    requested_library: Option<&str>,
    include_unavailable: bool,
    query: &str,
    artist_id: Option<&str>,
    role: Option<&str>,
) -> String {
    let mut sql = format!(
        "SELECT album_id AS id, \
         min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title, \
         count(*) AS track_count, sum(duration_ms) AS duration_ms, \
         min(added_at) AS added_at, \
         min(NULLIF(json_extract(extra, '$.release_date'), '')) AS release_date, \
         min(album_sort) AS album_sort, min(album_group) AS album_group, \
         COALESCE(min(CASE WHEN album_artists != '[]' THEN album_artist_sort END), \
                  min(track_artist_sort)) AS sort_artist \
         FROM tracks WHERE {} AND {}",
        library_clause("tracks", binds, requested_library),
        status_clause("tracks", include_unavailable),
    );
    if let Some(artist_id) = artist_id {
        binds.add("artist_id", artist_id.to_string());
        sql.push_str(
            " AND EXISTS(SELECT 1 FROM track_credits c JOIN people p ON p.id = c.person_id \
             WHERE c.track_id = tracks.id AND p.id = :artist_id",
        );
        if let Some(role) = role {
            binds.add("role", role.to_string());
            sql.push_str(" AND c.role = :role");
        }
        sql.push(')');
    }
    sql.push_str(" GROUP BY album_id");
    if !query.is_empty() {
        binds.add("pattern", format!("%{query}%"));
        sql.push_str(" HAVING max(search_text LIKE :pattern ESCAPE '\\')");
    }
    sql
}

struct AlbumRow {
    id: String,
    title: String,
    track_count: i64,
    duration_ms: i64,
    added_at: Option<String>,
}

struct Member {
    id: String,
    library_id: String,
    artists: String,
    album_artists: String,
    extra: String,
}

/// Python `_hydrate_albums` + `_album_from_members`.
fn hydrate_albums(
    conn: &Connection,
    rows: Vec<AlbumRow>,
    include_unavailable: bool,
) -> ApiResult<Vec<Value>> {
    if rows.is_empty() {
        return Ok(Vec::new());
    }
    let ids: Vec<&str> = rows.iter().map(|r| r.id.as_str()).collect();
    let mut binds = Binds::default();
    binds.add("album_ids", serde_json::to_string(&ids).unwrap_or_default());
    let sql = format!(
        "SELECT album_id, id, artists, album_artists, library_id, extra FROM tracks \
         WHERE library_visible(library_id) \
         AND album_id IN (SELECT value FROM json_each(:album_ids)) AND {} \
         ORDER BY album_id, has_cover DESC, COALESCE(disc_number, 1), \
         COALESCE(track_number, 2147483647), title, id",
        status_clause("tracks", include_unavailable),
    );
    let mut grouped: HashMap<String, Vec<Member>> = HashMap::new();
    let mut stmt = conn.prepare(&sql)?;
    let members = stmt.query_map(binds.params().as_slice(), |r| {
        Ok((
            r.get::<_, String>(0)?,
            Member {
                id: r.get(1)?,
                artists: r.get(2)?,
                album_artists: r.get(3)?,
                library_id: r.get(4)?,
                extra: r.get(5)?,
            },
        ))
    })?;
    for member in members {
        let (album_id, member) = member?;
        grouped.entry(album_id).or_default().push(member);
    }

    let mut out = Vec::with_capacity(rows.len());
    for row in rows {
        let members = grouped.remove(&row.id).unwrap_or_default();
        out.push(album_from_members(row, &members));
    }
    Ok(out)
}

fn album_from_members(row: AlbumRow, members: &[Member]) -> Value {
    let explicit = members
        .iter()
        .map(|m| parse_json_strings(&m.album_artists))
        .find(|a| !a.is_empty())
        .unwrap_or_default();
    let artists = if explicit.is_empty() {
        let mut seen: Vec<String> = Vec::new();
        for m in members {
            for artist in parse_json_strings(&m.artists) {
                if !seen.contains(&artist) {
                    seen.push(artist);
                }
            }
        }
        seen
    } else {
        explicit
    };

    let mut labels: BTreeMap<String, String> = BTreeMap::new();
    let mut genres: BTreeMap<String, String> = BTreeMap::new();
    let mut tags: BTreeMap<String, String> = BTreeMap::new();
    let mut release_date: Option<String> = None;
    for m in members {
        let extra: Value = serde_json::from_str(&m.extra).unwrap_or_else(|_| json!({}));
        if let Some(date) = extra.get("release_date").and_then(Value::as_str) {
            if !date.is_empty() && release_date.as_deref().is_none_or(|cur| date < cur) {
                release_date = Some(date.to_string());
            }
        }
        let add = |target: &mut BTreeMap<String, String>, item: &Value| {
            if let Some(text) = item.as_str() {
                let normalized = normalize(text);
                if !normalized.is_empty() {
                    target
                        .entry(normalized)
                        .or_insert_with(|| text.trim().to_string());
                }
            }
        };
        if let Some(label) = extra.get("label") {
            add(&mut labels, label);
        }
        for (key, target) in [("genres", &mut genres), ("tags", &mut tags)] {
            if let Some(items) = extra.get(key).and_then(Value::as_array) {
                for item in items {
                    add(target, item);
                }
            }
        }
    }
    let label = if labels.len() == 1 {
        labels.values().next().cloned().unwrap_or_default()
    } else {
        String::new()
    };
    let first = members.first();
    json!({
        "id": row.id,
        "library_id": first.map(|m| m.library_id.as_str()).unwrap_or(""),
        "title": row.title,
        "artists": artists,
        "track_count": row.track_count,
        "duration_ms": row.duration_ms,
        "cover_track_id": first.map(|m| m.id.as_str()).unwrap_or(""),
        "added_at": row.added_at,
        "release_date": release_date,
        "label": label,
        "genres": genres.into_values().collect::<Vec<_>>(),
        "tags": tags.into_values().collect::<Vec<_>>(),
    })
}

/// Python `LibraryRepository.albums`.
#[allow(clippy::too_many_arguments)]
pub fn query_albums(
    conn: &Connection,
    requested_library: Option<&str>,
    q: &str,
    limit: i64,
    offset: i64,
    artist_id: Option<&str>,
    role: Option<&str>,
    sort: &str,
    order: Option<&str>,
    include_unavailable: bool,
) -> ApiResult<Value> {
    let query = like_query(q);
    let mut binds = Binds::default();
    let album_sql = album_selection(
        &mut binds,
        requested_library,
        include_unavailable,
        &query,
        artist_id,
        role,
    );
    let total: i64 = conn
        .prepare(&format!("SELECT count(*) FROM ({album_sql})"))?
        .query_row(binds.params().as_slice(), |r| r.get(0))?;
    binds.add("limit", limit);
    binds.add("offset", offset);
    let sql = format!(
        "SELECT id, title, track_count, duration_ms, added_at FROM ({album_sql}) \
         ORDER BY {} LIMIT :limit OFFSET :offset",
        album_order(sort, order)
    );
    let rows = {
        let mut stmt = conn.prepare(&sql)?;
        let mapped = stmt
            .query_map(binds.params().as_slice(), |r| {
                Ok(AlbumRow {
                    id: r.get(0)?,
                    title: r.get(1)?,
                    track_count: r.get(2)?,
                    duration_ms: r.get(3)?,
                    added_at: r.get(4)?,
                })
            })?
            .collect::<Result<Vec<_>, _>>()?;
        mapped
    };
    let items = hydrate_albums(conn, rows, include_unavailable)?;
    Ok(json!({"items": items, "total": total, "limit": limit, "offset": offset}))
}

/// Python `LibraryRepository.album`: `AlbumDetail` (visible libraries, not header-scoped).
pub fn find_album(
    conn: &Connection,
    album_id: &str,
    include_unavailable: bool,
) -> ApiResult<Option<Value>> {
    let sql = format!(
        "SELECT album_id, min(COALESCE(NULLIF(album, ''), '未命名专辑')), count(*), sum(duration_ms) \
         FROM tracks WHERE library_visible(library_id) AND album_id = :album_id AND {} \
         GROUP BY album_id",
        status_clause("tracks", include_unavailable),
    );
    let row = conn
        .prepare(&sql)?
        .query_row(&[(":album_id", &album_id)], |r| {
            Ok(AlbumRow {
                id: r.get(0)?,
                title: r.get(1)?,
                track_count: r.get(2)?,
                duration_ms: r.get(3)?,
                added_at: None,
            })
        })
        .optional()?;
    let Some(row) = row else {
        return Ok(None);
    };
    let mut album = hydrate_albums(conn, vec![row], include_unavailable)?
        .pop()
        .unwrap_or_else(|| json!({}));
    let library_id = album["library_id"].as_str().unwrap_or("").to_string();
    let (description, version): (String, i64) = conn
        .prepare_cached(
            "SELECT description, version FROM album_metadata WHERE library_id = ?1 AND album_id = ?2",
        )?
        .query_row([&library_id, &album_id.to_string()], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })
        .optional()?
        .unwrap_or((String::new(), 0));
    album["description"] = json!(description);
    album["metadata_version"] = json!(version);
    Ok(Some(album))
}

pub fn require_album(
    conn: &Connection,
    album_id: &str,
    include_unavailable: bool,
) -> ApiResult<Value> {
    find_album(conn, album_id, include_unavailable)?
        .ok_or_else(|| ApiError::not_found("album_not_found"))
}

/// `GET /api/v1/albums`
pub async fn list_albums(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let sort = p.choice("sort", &ALBUM_SORTS, "title");
    let order = p.opt_choice("order", &["asc", "desc"]);
    let q = p.string("q", "", Some(256));
    let limit = p.int("limit", 50, Some(1), Some(100));
    let offset = p.int("offset", 0, Some(0), None);
    let include_unavailable = p.boolean("include_unavailable", false);
    p.finish()?;

    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        query_albums(
            conn,
            requested.as_deref(),
            &q,
            limit,
            offset,
            None,
            None,
            &sort,
            order.as_deref(),
            include_unavailable,
        )
    })?;
    Ok(Json(page))
}

/// `GET /api/v1/albums/{album_id}`
pub async fn get_album(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let include_unavailable = p.boolean("include_unavailable", false);
    p.finish()?;
    let scope = user.sql_scope();
    let album = state.db.read_scoped(&scope, |conn| {
        require_album(conn, &album_id, include_unavailable)
    })?;
    Ok(Json(album))
}

/// `GET /api/v1/artists/{artist_id}/albums`
pub async fn artist_albums(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let sort = p.choice("sort", &ALBUM_SORTS, "title");
    let order = p.opt_choice("order", &["asc", "desc"]);
    let q = p.string("q", "", Some(256));
    let limit = p.int("limit", 50, Some(1), Some(100));
    let offset = p.int("offset", 0, Some(0), None);
    let role = p.opt_choice("role", &ROLES);
    let include_unavailable = p.boolean("include_unavailable", false);
    p.finish()?;

    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        require_artist(conn, &artist_id, include_unavailable, requested.as_deref())?;
        query_albums(
            conn,
            requested.as_deref(),
            &q,
            limit,
            offset,
            Some(&artist_id),
            role.as_deref(),
            &sort,
            order.as_deref(),
            include_unavailable,
        )
    })?;
    Ok(Json(page))
}

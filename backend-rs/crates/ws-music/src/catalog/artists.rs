//! `/artists`, `/artists/{id}` (`library/artists.py` ARTIST_CREDITS / ARTIST_SUMMARY).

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

use super::common::{library_clause, like_query, status_clause, Binds, ROLES};
use crate::helpers::params::{QueryParams, RouteResult};

const ARTIST_SUMMARY: &str = "SELECT c.artist_id AS id, min(c.name) AS name, \
    min(c.name_sort) AS name_sort, min(c.name_group) AS name_group, \
    count(DISTINCT t.id) AS track_count, count(DISTINCT t.album_id) AS album_count, \
    COALESCE(sum(t.duration_ms), 0) AS duration_ms, \
    COALESCE(min(CASE WHEN t.has_cover THEN t.id END), min(t.id)) AS cover_track_id \
    FROM (SELECT artist_id, track_id, min(name) AS name, min(name_sort) AS name_sort, \
          min(name_group) AS name_group, min(normalized) AS normalized FROM artist_credits \
          GROUP BY artist_id, track_id) c JOIN tracks t ON t.id = c.track_id ";

/// `WITH artist_credits AS (...)` scoped to the selected libraries, statuses and role.
pub fn artist_credits_cte(
    binds: &mut Binds,
    requested_library: Option<&str>,
    role: Option<&str>,
    include_unavailable: bool,
) -> String {
    let mut sql = format!(
        "WITH artist_credits AS (SELECT DISTINCT t.id AS track_id, p.id AS artist_id, p.name, \
         p.normalized, p.name_sort, p.name_group \
         FROM track_credits c JOIN tracks t ON t.id = c.track_id JOIN people p ON p.id = c.person_id \
         WHERE {} AND {}",
        library_clause("t", binds, requested_library),
        status_clause("t", include_unavailable),
    );
    if let Some(role) = role {
        binds.add("role", role.to_string());
        sql.push_str(" AND c.role = :role");
    }
    sql.push_str(") ");
    sql
}

/// The grouped summary query with a search `HAVING` and optional `WHERE`.
pub fn artist_selection(binds: &mut Binds, query: &str, exact: Option<&str>) -> String {
    if let Some(exact) = exact {
        binds.add("exact_norm", exact.to_string());
        return format!("{ARTIST_SUMMARY}WHERE c.normalized = :exact_norm GROUP BY c.artist_id");
    }
    binds.add("query", query.to_string());
    binds.add("pattern", format!("%{query}%"));
    format!(
        "{ARTIST_SUMMARY}GROUP BY c.artist_id \
         HAVING :query = '' OR max(c.normalized LIKE :pattern ESCAPE '\\')"
    )
}

fn artist_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": r.get::<_, String>(0)?,
        "name": r.get::<_, String>(1)?,
        "track_count": r.get::<_, i64>(4)?,
        "album_count": r.get::<_, i64>(5)?,
        "duration_ms": r.get::<_, i64>(6)?,
        "cover_track_id": r.get::<_, String>(7)?,
    }))
}

/// Python `LibraryRepository.artist`.
pub fn find_artist(
    conn: &Connection,
    artist_id: &str,
    include_unavailable: bool,
    requested_library: Option<&str>,
) -> ApiResult<Option<Value>> {
    let mut binds = Binds::default();
    let cte = artist_credits_cte(&mut binds, requested_library, None, include_unavailable);
    binds.add("artist_id", artist_id.to_string());
    let sql = format!("{cte}{ARTIST_SUMMARY}WHERE c.artist_id = :artist_id GROUP BY c.artist_id");
    let mut stmt = conn.prepare(&sql)?;
    Ok(stmt
        .query_row(binds.params().as_slice(), artist_row)
        .optional()?)
}

pub fn require_artist(
    conn: &Connection,
    artist_id: &str,
    include_unavailable: bool,
    requested_library: Option<&str>,
) -> ApiResult<Value> {
    find_artist(conn, artist_id, include_unavailable, requested_library)?
        .ok_or_else(|| ApiError::not_found("artist_not_found"))
}

/// `GET /api/v1/artists`
pub async fn list_artists(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let q = p.string("q", "", Some(1024));
    let limit = p.int("limit", 50, Some(1), Some(100));
    let offset = p.int("offset", 0, Some(0), None);
    let role = p.opt_choice("role", &ROLES);
    let include_unavailable = p.boolean("include_unavailable", false);
    let exact = p.boolean("exact", false);
    p.finish()?;

    let normalized = normalize(&q);
    if exact && normalized.is_empty() {
        return Ok(Json(
            json!({"items": [], "total": 0, "limit": limit, "offset": offset}),
        ));
    }
    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        let mut binds = Binds::default();
        let cte = artist_credits_cte(
            &mut binds,
            requested.as_deref(),
            role.as_deref(),
            include_unavailable,
        );
        let selection = artist_selection(
            &mut binds,
            &like_query(&q),
            exact.then_some(normalized.as_str()),
        );
        let total: i64 = {
            let sql = format!("{cte}SELECT count(*) FROM ({selection})");
            conn.prepare(&sql)?
                .query_row(binds.params().as_slice(), |r| r.get(0))?
        };
        binds.add("limit", limit);
        binds.add("offset", offset);
        let sql = format!(
            "{cte}SELECT * FROM ({selection}) ORDER BY name_sort, id LIMIT :limit OFFSET :offset"
        );
        let mut stmt = conn.prepare(&sql)?;
        let items = stmt
            .query_map(binds.params().as_slice(), artist_row)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(json!({"items": items, "total": total, "limit": limit, "offset": offset}))
    })?;
    Ok(Json(page))
}

/// `GET /api/v1/artists/{artist_id}`
pub async fn get_artist(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let include_unavailable = p.boolean("include_unavailable", false);
    p.finish()?;
    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let artist = state.db.read_scoped(&scope, |conn| {
        require_artist(conn, &artist_id, include_unavailable, requested.as_deref())
    })?;
    Ok(Json(artist))
}

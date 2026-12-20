//! `/tracks`, `/tracks/{id}`, `/albums/{id}/tracks`, `/artists/{id}/tracks`.
//!
//! Page shape: `{discs, items, total, limit, offset}` (`library/api.py::TrackPage`).

use axum::{
    extract::{Path as AxumPath, Query, State},
    Json,
};
use rusqlite::{Connection, OptionalExtension};
use serde_json::{json, Value};

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};

use super::albums::require_album;
use super::artists::require_artist;
use super::common::{
    library_clause, like_query, register_normalized, status_clause, trimmed, Binds, ROLES,
};
use crate::helpers::{
    params::{QueryParams, RouteResult},
    row_to_track_json,
};
use crate::track_columns;

pub const TRACK_SORTS: [&str; 8] = [
    "title",
    "name",
    "track_number",
    "added_at",
    "duration_ms",
    "play_count",
    "listened_ms",
    "last_played_at",
];
const STATE_SORTS: [&str; 3] = ["play_count", "listened_ms", "last_played_at"];

const STATE_JOIN: &str =
    " LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()";

/// Python `library/sorting.py::track_order` on `t`/`s` aliases.
pub fn track_order(sort: &str, order: Option<&str>, album: bool) -> String {
    let key = if sort == "title" && album {
        "track_number"
    } else {
        sort
    };
    let column = match key {
        "name" | "title" => "t.title_sort",
        "track_number" => "COALESCE(t.disc_number, 1)",
        "added_at" => "t.added_at",
        "duration_ms" => "t.duration_ms",
        "play_count" => "COALESCE(s.play_count, 0)",
        "listened_ms" => "COALESCE(s.listened_ms, 0)",
        _ => "s.last_played_at",
    };
    let direction = match order {
        Some("asc") => "ASC",
        Some("desc") => "DESC",
        _ if matches!(key, "title" | "name" | "track_number") => "ASC",
        _ => "DESC",
    };
    let mut out = format!("{column} {direction} NULLS LAST, ");
    if key == "track_number" {
        out.push_str(&format!("t.track_number {direction} NULLS LAST, "));
    }
    out.push_str("t.title_sort, t.id");
    out
}

/// Filters accepted by `LibraryRepository.tracks`.
#[derive(Default)]
pub struct TrackQuery {
    pub q: String,
    pub limit: i64,
    pub offset: i64,
    pub album_id: Option<String>,
    pub artist_id: Option<String>,
    pub played_only: bool,
    pub sort: String,
    pub order: Option<String>,
    pub role: Option<String>,
    pub include_unavailable: bool,
    pub tag: Option<String>,
    pub genre: Option<String>,
    pub label: Option<String>,
}

pub(super) fn build_where(
    query: &TrackQuery,
    requested_library: Option<&str>,
    binds: &mut Binds,
) -> String {
    let mut clauses = vec![
        library_clause("t", binds, requested_library),
        status_clause("t", query.include_unavailable),
    ];
    let like = like_query(&query.q);
    if !like.is_empty() {
        binds.add("pattern", format!("%{like}%"));
        clauses.push("t.search_text LIKE :pattern ESCAPE '\\'".to_string());
    }
    if let Some(album_id) = &query.album_id {
        binds.add("album_id", album_id.clone());
        clauses.push("t.album_id = :album_id".to_string());
    }
    if query.played_only {
        clauses.push("s.last_played_at IS NOT NULL".to_string());
    }
    if let Some(tag) = &query.tag {
        binds.add("tag_norm", ws_core::browse_keys::normalize(tag));
        clauses.push(
            "EXISTS (SELECT 1 FROM json_each(COALESCE(json_extract(t.extra, '$.tags'), '[]')) m \
             WHERE normalized(m.value) = :tag_norm)"
                .to_string(),
        );
    }
    if let Some(genre) = &query.genre {
        binds.add("genre_norm", ws_core::browse_keys::normalize(genre));
        clauses.push(
            "EXISTS (SELECT 1 FROM json_each(COALESCE(json_extract(t.extra, '$.genres'), '[]')) m \
             WHERE normalized(m.value) = :genre_norm)"
                .to_string(),
        );
    }
    if let Some(label) = &query.label {
        binds.add("label_norm", ws_core::browse_keys::normalize(label));
        clauses.push(
            "normalized(COALESCE(json_extract(t.extra, '$.label'), '')) = :label_norm".to_string(),
        );
    }
    if let (Some(role), None) = (&query.role, &query.artist_id) {
        binds.add("role", role.clone());
        clauses.push(
            "EXISTS (SELECT 1 FROM track_credits c WHERE c.track_id = t.id AND c.role = :role)"
                .to_string(),
        );
    }
    let mut sql = format!(" WHERE {}", clauses.join(" AND "));
    if let Some(artist_id) = &query.artist_id {
        binds.add("artist_id", artist_id.clone());
        if let Some(role) = &query.role {
            binds.add("role", role.clone());
        }
        sql.push_str(
            " AND EXISTS(SELECT 1 FROM track_credits c JOIN people p ON p.id = c.person_id \
             WHERE c.track_id = t.id AND p.id = :artist_id AND (",
        );
        sql.push_str(if query.role.is_some() {
            ":role IS NULL OR c.role = :role"
        } else {
            "1"
        });
        sql.push_str("))");
    }
    sql
}

/// Python `LibraryRepository.tracks`: one ordered page plus disc summaries.
pub fn query_tracks(
    conn: &Connection,
    query: &TrackQuery,
    requested_library: Option<&str>,
) -> ApiResult<Value> {
    if query.tag.is_some() || query.genre.is_some() || query.label.is_some() {
        register_normalized(conn)?;
    }
    let mut binds = Binds::default();
    let where_sql = build_where(query, requested_library, &mut binds);
    let needs_state = query.played_only || STATE_SORTS.contains(&query.sort.as_str());
    let order_sql = track_order(
        &query.sort,
        query.order.as_deref(),
        query.album_id.is_some(),
    );
    let count_from = if query.played_only {
        format!("FROM tracks t{STATE_JOIN}")
    } else {
        "FROM tracks t".to_string()
    };

    let total: i64 = {
        let sql = format!("SELECT count(*) {count_from}{where_sql}");
        let mut stmt = conn.prepare(&sql)?;
        stmt.query_row(binds.params().as_slice(), |r| r.get(0))?
    };

    let inner_from = if needs_state {
        format!("FROM tracks t{STATE_JOIN}")
    } else {
        "FROM tracks t".to_string()
    };
    let page_sql = format!(
        "WITH page AS (SELECT t.id AS pid {inner_from}{where_sql} ORDER BY {order_sql} \
         LIMIT :limit OFFSET :offset) \
         SELECT {cols} FROM page p JOIN tracks t ON t.id = p.pid{STATE_JOIN} ORDER BY {order_sql}",
        cols = track_columns!(),
    );
    binds.add("limit", query.limit);
    binds.add("offset", query.offset);
    let items = {
        let mut stmt = conn.prepare(&page_sql)?;
        let rows = stmt
            .query_map(binds.params().as_slice(), row_to_track_json)?
            .collect::<Result<Vec<_>, _>>()?;
        rows
    };

    let mut discs: Vec<Value> = Vec::new();
    if query.album_id.is_some() {
        // Counts every matching track, not only the loaded page, so disc headers stay
        // accurate across page boundaries.
        let mut disc_binds = Binds::default();
        let disc_where = build_where(query, requested_library, &mut disc_binds);
        let sql = format!(
            "SELECT COALESCE(t.disc_number, 1) AS number, count(*) AS track_count, \
             COALESCE(sum(t.duration_ms), 0) AS duration_ms {count_from}{disc_where} \
             GROUP BY COALESCE(t.disc_number, 1) ORDER BY number"
        );
        let mut stmt = conn.prepare(&sql)?;
        let mut summaries = stmt
            .query_map(disc_binds.params().as_slice(), |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, i64>(2)?,
                ))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        if query.order.as_deref() == Some("desc") {
            summaries.reverse();
        }
        let mut cursor = 0i64;
        for (number, track_count, duration_ms) in summaries {
            discs.push(json!({
                "number": number,
                "track_count": track_count,
                "duration_ms": duration_ms,
                "offset": cursor,
            }));
            cursor += track_count;
        }
    }

    Ok(json!({
        "items": items,
        "discs": discs,
        "total": total,
        "limit": query.limit,
        "offset": query.offset,
    }))
}

fn sort_params(params: &mut QueryParams) -> (String, Option<String>) {
    let sort = params.choice("sort", &TRACK_SORTS, "title");
    let order = params.opt_choice("order", &["asc", "desc"]);
    (sort, order)
}

/// `GET /api/v1/tracks`
pub async fn list_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let q = p.string("q", "", Some(256));
    let limit = p.int("limit", 50, Some(1), Some(200));
    let offset = p.int("offset", 0, Some(0), None);
    let played_only = p.boolean("played_only", false);
    let (sort, order) = sort_params(&mut p);
    let include_unavailable = p.boolean("include_unavailable", false);
    let tag = p.opt_string("tag", Some(128));
    let genre = p.opt_string("genre", Some(128));
    let label = p.opt_string("label", Some(256));
    p.finish()?;

    let query = TrackQuery {
        q,
        limit,
        offset,
        played_only,
        sort,
        order,
        include_unavailable,
        tag: trimmed(tag),
        genre: trimmed(genre),
        label: trimmed(label),
        ..TrackQuery::default()
    };
    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        query_tracks(conn, &query, requested.as_deref())
    })?;
    Ok(Json(page))
}

/// `GET /api/v1/tracks/{track_id}`: visible to every accessible library, any status.
pub async fn get_track(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> RouteResult<Json<Value>> {
    let scope = user.sql_scope();
    let item = state.db.read_scoped(&scope, |conn| {
        let sql = format!(
            "SELECT {cols} FROM tracks t{STATE_JOIN} WHERE t.id = ?1 AND library_visible(t.library_id)",
            cols = track_columns!()
        );
        conn.prepare_cached(&sql)?
            .query_row([&track_id], row_to_track_json)
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    Ok(Json(item))
}

/// `GET /api/v1/albums/{album_id}/tracks`
pub async fn album_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let limit = p.int("limit", 50, Some(1), Some(200));
    let offset = p.int("offset", 0, Some(0), None);
    let (sort, order) = sort_params(&mut p);
    let include_unavailable = p.boolean("include_unavailable", false);
    p.finish()?;

    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        require_album(conn, &album_id, include_unavailable)?;
        let query = TrackQuery {
            limit,
            offset,
            album_id: Some(album_id.clone()),
            sort,
            order,
            include_unavailable,
            ..TrackQuery::default()
        };
        query_tracks(conn, &query, requested.as_deref())
    })?;
    Ok(Json(page))
}

/// `GET /api/v1/artists/{artist_id}/tracks`
pub async fn artist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(artist_id): AxumPath<String>,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let q = p.string("q", "", Some(256));
    let album_id = p.opt_string("album_id", None);
    let limit = p.int("limit", 50, Some(1), Some(200));
    let offset = p.int("offset", 0, Some(0), None);
    let (sort, order) = sort_params(&mut p);
    let role = p.opt_choice("role", &ROLES);
    let include_unavailable = p.boolean("include_unavailable", false);
    let tag = p.opt_string("tag", Some(128));
    let genre = p.opt_string("genre", Some(128));
    let label = p.opt_string("label", Some(256));
    p.finish()?;

    let requested = user.requested_library_id.clone();
    let scope = user.sql_scope();
    let page = state.db.read_scoped(&scope, |conn| {
        require_artist(conn, &artist_id, include_unavailable, requested.as_deref())?;
        let query = TrackQuery {
            q,
            limit,
            offset,
            album_id,
            artist_id: Some(artist_id.clone()),
            sort,
            order,
            role,
            include_unavailable,
            tag: trimmed(tag),
            genre: trimmed(genre),
            label: trimmed(label),
            ..TrackQuery::default()
        };
        query_tracks(conn, &query, requested.as_deref())
    })?;
    Ok(Json(page))
}

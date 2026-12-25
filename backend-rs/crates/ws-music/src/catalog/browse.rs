//! `GET /api/v1/browse-index` (`library/repository.py::browse_index`).

use axum::{
    extract::{Query, State},
    Json,
};
use serde_json::{json, Value};

use ws_core::{auth::AuthUser, browse_keys::BROWSE_KEYS, error::ApiError, state::AppState};

use super::albums::album_selection;
use super::artists::{artist_credits_cte, artist_selection, require_artist};
use super::common::{like_query, register_normalized, trimmed, Binds, ROLES};
use super::tracks::{build_where, TrackQuery};
use crate::helpers::{
    params::{QueryParams, RouteResult},
    scope_cache_key,
};

/// `GET /api/v1/browse-index`
pub async fn browse_index(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> RouteResult<Json<Value>> {
    let mut p = QueryParams::new(raw);
    let kind = p.required_choice("kind", &["tracks", "albums", "artists"]);
    let q = p.string("q", "", Some(256));
    let artist_id = p.opt_string("artist_id", None);
    let album_id = p.opt_string("album_id", None);
    let role = p.opt_choice("role", &ROLES);
    let include_unavailable = p.boolean("include_unavailable", false);
    let tag = trimmed(p.opt_string("tag", Some(128)));
    let genre = trimmed(p.opt_string("genre", Some(128)));
    let label = trimmed(p.opt_string("label", Some(256)));
    p.finish()?;
    let kind = kind.unwrap_or_default();

    // Album members keep disc/track order, so letter offsets would be misleading.
    if album_id.is_some() || (kind == "artists" && artist_id.is_some()) {
        return Err(ApiError::bad_request("browse_index_not_supported").into());
    }

    let requested = user.requested_library_id.clone();
    let cacheable = q.trim().is_empty()
        && artist_id.is_none()
        && role.is_none()
        && !include_unavailable
        && tag.is_none()
        && genre.is_none()
        && label.is_none();
    let cache_key = format!(
        "browse:{}:{}:{}",
        scope_cache_key(&user, requested.as_deref()),
        kind,
        state.db.data_version()
    );
    if cacheable {
        if let Some(cached) = state.browse_cache.get(&cache_key) {
            return Ok(Json(cached));
        }
    }

    let scope = user.sql_scope();
    let result = state.db.read_scoped(&scope, |conn| {
        if let Some(artist_id) = artist_id.as_deref() {
            require_artist(conn, artist_id, include_unavailable, requested.as_deref())?;
        }
        let query = like_query(&q);
        let mut binds = Binds::default();
        let sql = match kind.as_str() {
            "tracks" => {
                if tag.is_some() || genre.is_some() || label.is_some() {
                    register_normalized(conn)?;
                }
                let tq = TrackQuery {
                    q: q.clone(),
                    artist_id: artist_id.clone(),
                    role: role.clone(),
                    include_unavailable,
                    tag: tag.clone(),
                    genre: genre.clone(),
                    label: label.clone(),
                    ..TrackQuery::default()
                };
                let where_sql = build_where(&tq, requested.as_deref(), &mut binds);
                format!(
                    "SELECT t.title_group AS key, count(*) AS count FROM tracks t{where_sql} \
                     GROUP BY t.title_group"
                )
            }
            "albums" => {
                let album_sql = album_selection(
                    &mut binds,
                    requested.as_deref(),
                    include_unavailable,
                    &query,
                    artist_id.as_deref(),
                    role.as_deref(),
                );
                format!(
                    "SELECT album_group AS key, count(*) AS count FROM ({album_sql}) \
                     GROUP BY album_group"
                )
            }
            _ => {
                let cte = artist_credits_cte(
                    &mut binds,
                    requested.as_deref(),
                    role.as_deref(),
                    include_unavailable,
                );
                let selection = artist_selection(&mut binds, &query, None);
                format!(
                    "{cte}SELECT name_group AS key, count(*) AS count FROM ({selection}) \
                     GROUP BY name_group"
                )
            }
        };
        let mut stmt = conn.prepare(&sql)?;
        let counts: std::collections::HashMap<String, i64> = stmt
            .query_map(binds.params().as_slice(), |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
            })?
            .collect::<Result<_, _>>()?;
        let mut groups = Vec::with_capacity(BROWSE_KEYS.len());
        let mut offset = 0i64;
        for key in BROWSE_KEYS {
            let count = counts.get(key).copied().unwrap_or(0);
            groups.push(json!({
                "key": key,
                "offset": if count > 0 { json!(offset) } else { Value::Null },
                "count": count,
            }));
            offset += count;
        }
        Ok(json!({"kind": kind, "total": offset, "groups": groups}))
    })?;

    if cacheable {
        state.browse_cache.insert(cache_key, result.clone());
    }
    Ok(Json(result))
}

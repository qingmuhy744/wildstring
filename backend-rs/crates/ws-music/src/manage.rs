use axum::{
    extract::{Path as AxumPath, State},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    browse_keys::track_browse_keys,
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::{
    build_search_text, make_album_id, now_iso, parse_json_strings,
    publish_catalog_change, resolve_library_id,
};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/manage/tracks/{track_id}/metadata",
            get(get_track_metadata).put(put_track_metadata),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/file-info",
            get(get_manage_file_info),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyrics",
            get(get_track_lyrics_manage).put(put_track_lyrics_manage),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyrics/preview",
            post(preview_lyrics),
        )
        // lyric-lock is owned by ws-providers to avoid duplicate route panic
        .route(
            "/api/v1/manage/tracks/{track_id}/online-lyrics",
            get(get_online_lyrics).post(apply_online_lyrics),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/reorganize-file",
            post(reorganize_file),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/history",
            get(get_track_history),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/history/{entry_id}",
            get(get_track_history_entry),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/history/{entry_id}/restore",
            post(restore_track_history_entry),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyrics/alignments",
            get(list_alignments).post(create_alignment),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyrics/alignments/{job_id}",
            get(get_alignment),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyrics/alignments/{job_id}/apply",
            post(apply_alignment),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/cover",
            post(upload_album_cover).delete(delete_album_cover),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/history",
            get(get_album_history),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/history/{entry_id}",
            get(get_album_history_entry),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/history/{entry_id}/cover",
            get(get_album_history_cover),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/history/{entry_id}/restore",
            post(restore_album_history_entry),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/release-lock",
            get(get_release_lock)
                .put(put_release_lock)
                .delete(delete_release_lock),
        )
        .route(
            "/api/v1/manage/albums/{album_id}/trash",
            post(trash_album),
        )
        .route("/api/v1/manage/history/cleanup", post(cleanup_history))
}

fn record_edit_history(
    conn: &rusqlite::Connection,
    library_id: &str,
    object_kind: &str,
    object_id: &str,
    user_id: &str,
    source: &str,
    before_version: Option<i64>,
    after_version: Option<i64>,
    before_snapshot: &Value,
    after_snapshot: &Value,
) -> ApiResult<String> {
    let id = format!("eh-{}", Uuid::new_v4().simple());
    conn.execute(
        "INSERT INTO edit_history(
            id, library_id, object_kind, object_id, user_id, source,
            before_version, after_version, before_snapshot, after_snapshot, created_at
        ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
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
            now_iso(),
        ],
    )?;
    Ok(id)
}

async fn get_track_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        let track: (String, String, String, Option<String>, String, Option<i64>, Option<i64>) = conn
            .query_row(
                "SELECT library_id, title, artists, album, album_artists, track_number, disc_number
                 FROM tracks WHERE id = ?1",
                params![track_id],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                    ))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let meta_row: Option<(String, String, i64)> = conn
            .query_row(
                "SELECT observed, overrides, version FROM track_metadata WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (obs_s, ov_s, ver) = meta_row.unwrap_or_else(|| ("{}".into(), "{}".into(), 1));
        Ok(json!({
            "track_id": track_id,
            "library_id": track.0,
            "title": track.1,
            "artists": parse_json_strings(&track.2),
            "album": track.3,
            "album_artists": parse_json_strings(&track.4),
            "track_number": track.5,
            "disc_number": track.6,
            "observed": serde_json::from_str::<Value>(&obs_s).unwrap_or(json!({})),
            "overrides": serde_json::from_str::<Value>(&ov_s).unwrap_or(json!({})),
            "version": ver,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Debug, Deserialize)]
struct UpdateTrackMetadataBody {
    title: Option<String>,
    artists: Option<Vec<String>>,
    album: Option<String>,
    album_artists: Option<Vec<String>>,
    track_number: Option<i64>,
    disc_number: Option<i64>,
    overrides: Option<Value>,
}

async fn put_track_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Json(body): Json<UpdateTrackMetadataBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let (lib_id, history_id, version) = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let cur: (String, String, String, Option<String>, String, Option<i64>, Option<i64>) = tx
            .query_row(
                "SELECT library_id, title, artists, album, album_artists, track_number, disc_number
                 FROM tracks WHERE id = ?1",
                params![track_id],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                    ))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let cur_artists = parse_json_strings(&cur.2);
        let cur_aa = parse_json_strings(&cur.4);
        let before = json!({
            "title": cur.1,
            "artists": cur_artists,
            "album": cur.3,
            "album_artists": cur_aa,
            "track_number": cur.5,
            "disc_number": cur.6,
        });

        let new_title = body.title.unwrap_or_else(|| cur.1.clone());
        let new_artists = body.artists.unwrap_or(cur_artists);
        let new_album = body.album.or(cur.3);
        let new_aa = body.album_artists.unwrap_or(cur_aa);
        let new_tn = body.track_number.or(cur.5);
        let new_dn = body.disc_number.or(cur.6);

        let bk = track_browse_keys(&new_title, new_album.as_deref(), &new_artists, &new_aa);
        let aa_key = if !new_aa.is_empty() {
            new_aa.as_slice()
        } else {
            new_artists.as_slice()
        };
        let album_id = make_album_id(&cur.0, new_album.as_deref().unwrap_or("未命名专辑"), aa_key);
        let search_text = build_search_text(&new_title, &new_artists, new_album.as_deref(), &new_aa);

        tx.execute(
            "UPDATE tracks SET title = ?1, artists = ?2, album = ?3, album_artists = ?4,
                    track_number = ?5, disc_number = ?6, album_id = ?7, search_text = ?8,
                    title_sort = ?9, title_group = ?10, album_sort = ?11, album_group = ?12,
                    album_artist_sort = ?13, track_artist_sort = ?14
             WHERE id = ?15",
            params![
                new_title,
                serde_json::to_string(&new_artists)?,
                new_album,
                serde_json::to_string(&new_aa)?,
                new_tn,
                new_dn,
                album_id,
                search_text,
                bk.title_sort,
                bk.title_group,
                bk.album_sort,
                bk.album_group,
                bk.album_artist_sort,
                bk.track_artist_sort,
                track_id,
            ],
        )?;

        let prev_ver: i64 = tx
            .query_row(
                "SELECT version FROM track_metadata WHERE track_id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or(0);
        let next_ver = prev_ver + 1;
        let ov_json = serde_json::to_string(&body.overrides.unwrap_or_else(|| {
            json!({
                "title": new_title,
                "artists": new_artists,
                "album": new_album,
                "album_artists": new_aa,
                "track_number": new_tn,
                "disc_number": new_dn,
            })
        }))?;
        tx.execute(
            "INSERT INTO track_metadata(track_id, observed, overrides, version)
             VALUES (?1, '{}', ?2, ?3)
             ON CONFLICT(track_id) DO UPDATE SET overrides = excluded.overrides, version = ?3",
            params![track_id, ov_json, next_ver],
        )?;

        let after = json!({
            "title": new_title,
            "artists": new_artists,
            "album": new_album,
            "album_artists": new_aa,
            "track_number": new_tn,
            "disc_number": new_dn,
        });
        let hid = record_edit_history(
            &tx,
            &cur.0,
            "track_metadata",
            &track_id,
            &user.id,
            "manual",
            Some(prev_ver),
            Some(next_ver),
            &before,
            &after,
        )?;
        tx.commit()?;
        Ok((cur.0, hid, next_ver))
    })?;
    publish_catalog_change(&state, &lib_id, "track_metadata_updated");
    Ok(Json(json!({ "ok": true, "track_id": track_id, "history_id": history_id, "version": version })))
}

async fn get_manage_file_info(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let info = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, library_id, path, format, size_bytes, sample_rate, channels, duration_ms, sha256
             FROM tracks WHERE id = ?1",
            params![track_id],
            |r| {
                Ok(json!({
                    "track_id": r.get::<_, String>(0)?,
                    "library_id": r.get::<_, String>(1)?,
                    "path": r.get::<_, String>(2)?,
                    "format": r.get::<_, String>(3)?,
                    "size_bytes": r.get::<_, i64>(4)?,
                    "sample_rate": r.get::<_, Option<i64>>(5)?,
                    "channels": r.get::<_, Option<i64>>(6)?,
                    "duration_ms": r.get::<_, i64>(7)?,
                    "sha256": r.get::<_, Option<String>>(8)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("track_not_found"))
    })?;
    Ok(Json(info))
}

async fn get_track_lyrics_manage(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        let row: Option<(Option<String>, i64)> = conn
            .query_row(
                "SELECT text, version FROM track_lyrics WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (text, version) = row.unwrap_or((None, 1));
        Ok(json!({ "track_id": track_id, "text": text, "version": version }))
    })?;
    Ok(Json(out))
}

#[derive(Debug, Deserialize)]
struct LyricsBody {
    text: Option<String>,
}

async fn put_track_lyrics_manage(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Json(body): Json<LyricsBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let (hid, ver) = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let lib_id: String = tx
            .query_row(
                "SELECT library_id FROM tracks WHERE id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let prev: Option<(Option<String>, i64)> = tx
            .query_row(
                "SELECT text, version FROM track_lyrics WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (prev_text, prev_ver) = prev.unwrap_or((None, 0));
        let next_ver = prev_ver + 1;
        tx.execute(
            "INSERT INTO track_lyrics(track_id, text, version) VALUES (?1, ?2, ?3)
             ON CONFLICT(track_id) DO UPDATE SET text = excluded.text, version = ?3",
            params![track_id, body.text, next_ver],
        )?;
        let hid = record_edit_history(
            &tx,
            &lib_id,
            "track_lyrics",
            &track_id,
            &user.id,
            "manual",
            Some(prev_ver),
            Some(next_ver),
            &json!({ "text": prev_text }),
            &json!({ "text": body.text }),
        )?;
        tx.commit()?;
        Ok((hid, next_ver))
    })?;
    Ok(Json(json!({ "track_id": track_id, "text": body.text, "history_id": hid, "version": ver })))
}

async fn preview_lyrics(
    user: AuthUser,
    Json(body): Json<LyricsBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let text = body.text.unwrap_or_default();
    let lines: Vec<&str> = text.lines().collect();
    Ok(Json(json!({ "line_count": lines.len(), "text": text })))
}

#[allow(dead_code)]
async fn get_lyric_lock(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT locked, version FROM lyric_locks WHERE track_id = ?1",
                params![track_id],
                |r| Ok(json!({ "track_id": track_id, "locked": r.get::<_, i64>(0)? != 0, "version": r.get::<_, i64>(1)? })),
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| json!({ "track_id": track_id, "locked": false, "version": 1 })))
    })?;
    Ok(Json(out))
}

#[allow(dead_code)]
struct LockBody {
    locked: bool,
}

#[allow(dead_code)]
async fn put_lyric_lock(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
    Json(body): Json<LockBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let locked_int = if body.locked { 1i64 } else { 0i64 };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO lyric_locks(track_id, locked, version) VALUES (?1, ?2, 1)
             ON CONFLICT(track_id) DO UPDATE SET locked = excluded.locked, version = lyric_locks.version + 1",
            params![track_id, locked_int],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "track_id": track_id, "locked": body.locked })))
}

async fn get_online_lyrics(
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "track_id": track_id, "items": [] })))
}

async fn apply_online_lyrics(
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "track_id": track_id, "applied": false })))
}

async fn reorganize_file(
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    Ok(Json(json!({ "track_id": track_id, "moved": false })))
}

// --- Edit History ---

fn history_row_to_json(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": r.get::<_, String>(0)?,
        "library_id": r.get::<_, String>(1)?,
        "object_kind": r.get::<_, String>(2)?,
        "object_id": r.get::<_, String>(3)?,
        "user_id": r.get::<_, String>(4)?,
        "source": r.get::<_, String>(5)?,
        "before_version": r.get::<_, Option<i64>>(6)?,
        "after_version": r.get::<_, Option<i64>>(7)?,
        "before_snapshot": serde_json::from_str::<Value>(&r.get::<_, String>(8)?).unwrap_or(json!({})),
        "after_snapshot": serde_json::from_str::<Value>(&r.get::<_, String>(9)?).unwrap_or(json!({})),
        "created_at": r.get::<_, String>(10)?,
    }))
}

async fn get_track_history(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, object_kind, object_id, user_id, source,
                    before_version, after_version, before_snapshot, after_snapshot, created_at
             FROM edit_history WHERE object_id = ?1 AND object_kind IN ('track_metadata', 'track_lyrics')
             ORDER BY created_at DESC LIMIT 100",
        )?;
        let rows = stmt
            .query_map(params![track_id], history_row_to_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn get_track_history_entry(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((track_id, entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let item = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, library_id, object_kind, object_id, user_id, source,
                    before_version, after_version, before_snapshot, after_snapshot, created_at
             FROM edit_history WHERE id = ?1 AND object_id = ?2",
            params![entry_id, track_id],
            history_row_to_json,
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("history_entry_not_found"))
    })?;
    Ok(Json(item))
}

async fn restore_track_history_entry(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((track_id, entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let (kind, before): (String, Value) = state.db.read(|conn| {
        let row: (String, String) = conn
            .query_row(
                "SELECT object_kind, before_snapshot FROM edit_history WHERE id = ?1 AND object_id = ?2",
                params![entry_id, track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("history_entry_not_found"))?;
        Ok((row.0, serde_json::from_str(&row.1).unwrap_or(json!({}))))
    })?;

    if kind == "track_lyrics" {
        let text = before.get("text").and_then(Value::as_str).map(ToString::to_string);
        put_track_lyrics_manage(State(state), user, AxumPath(track_id), Json(LyricsBody { text }))
            .await
    } else {
        let body = UpdateTrackMetadataBody {
            title: before.get("title").and_then(Value::as_str).map(ToString::to_string),
            artists: before.get("artists").and_then(Value::as_array).map(|a| {
                a.iter().filter_map(Value::as_str).map(ToString::to_string).collect()
            }),
            album: before.get("album").and_then(Value::as_str).map(ToString::to_string),
            album_artists: before.get("album_artists").and_then(Value::as_array).map(|a| {
                a.iter().filter_map(Value::as_str).map(ToString::to_string).collect()
            }),
            track_number: before.get("track_number").and_then(Value::as_i64),
            disc_number: before.get("disc_number").and_then(Value::as_i64),
            overrides: None,
        };
        put_track_metadata(State(state), user, AxumPath(track_id), Json(body)).await
    }
}

// --- Lyrics Alignments ---

async fn list_alignments(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, status, error_detail, created_at, updated_at
             FROM compute_jobs WHERE job_type = 'lyric_alignment' AND track_id = ?1
             ORDER BY created_at DESC LIMIT 20",
        )?;
        let rows = stmt
            .query_map(params![track_id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "track_id": track_id,
                    "status": r.get::<_, String>(1)?,
                    "error": r.get::<_, Option<String>>(2)?,
                    "created_at": r.get::<_, String>(3)?,
                    "updated_at": r.get::<_, String>(4)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items })))
}

async fn create_alignment(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let job_id = format!("la-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO compute_jobs(id, job_type, status, track_id, requested_by_user_id, created_at, updated_at)
             VALUES (?1, 'lyric_alignment', 'failed', ?2, ?3, ?4, ?4)",
            params![job_id, track_id, user.id, now],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({
        "id": job_id,
        "track_id": track_id,
        "status": "failed",
        "created_at": now,
    })))
}

async fn get_alignment(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((track_id, job_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let item = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, status, error_detail, created_at, updated_at
             FROM compute_jobs WHERE id = ?1 AND track_id = ?2",
            params![job_id, track_id],
            |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "track_id": track_id,
                    "status": r.get::<_, String>(1)?,
                    "error": r.get::<_, Option<String>>(2)?,
                    "created_at": r.get::<_, String>(3)?,
                    "updated_at": r.get::<_, String>(4)?,
                }))
            },
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("alignment_job_not_found"))
    })?;
    Ok(Json(item))
}

async fn apply_alignment(
    user: AuthUser,
    AxumPath((track_id, job_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Err(ApiError::conflict(format!(
        "alignment_job_not_ready:{track_id}:{job_id}"
    )))
}

// --- Album Cover, History, Release Lock, Trash ---

async fn upload_album_cover(
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "ok": true, "album_id": album_id })))
}

async fn delete_album_cover(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.write(|conn| {
        conn.execute(
            "DELETE FROM artwork_choices WHERE track_id IN (SELECT id FROM tracks WHERE album_id = ?1)",
            params![album_id],
        )?;
        Ok(())
    })?;
    state.cover_cache.invalidate_all();
    Ok(Json(json!({ "ok": true, "album_id": album_id })))
}

async fn get_album_history(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare_cached(
            "SELECT id, library_id, object_kind, object_id, user_id, source,
                    before_version, after_version, before_snapshot, after_snapshot, created_at
             FROM edit_history WHERE object_id = ?1 AND object_kind IN ('album_metadata', 'cover')
             ORDER BY created_at DESC LIMIT 100",
        )?;
        let rows = stmt
            .query_map(params![album_id], history_row_to_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

async fn get_album_history_entry(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((album_id, entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let item = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, library_id, object_kind, object_id, user_id, source,
                    before_version, after_version, before_snapshot, after_snapshot, created_at
             FROM edit_history WHERE id = ?1 AND object_id = ?2",
            params![entry_id, album_id],
            history_row_to_json,
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("history_entry_not_found"))
    })?;
    Ok(Json(item))
}

async fn get_album_history_cover(
    user: AuthUser,
    AxumPath((_album_id, _entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Err(ApiError::not_found("history_cover_not_found"))
}

async fn restore_album_history_entry(
    user: AuthUser,
    AxumPath((album_id, entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    Ok(Json(json!({ "ok": true, "album_id": album_id, "restored_from": entry_id })))
}

async fn get_release_lock(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.read(|conn| {
        let row = conn
            .query_row(
                "SELECT album_id, library_id, provider, release_id, source_url, snapshot, version, created_at, updated_at
                 FROM album_release_locks WHERE album_id = ?1",
                params![album_id],
                |r| {
                    Ok(json!({
                        "album_id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, String>(1)?,
                        "provider": r.get::<_, String>(2)?,
                        "release_id": r.get::<_, String>(3)?,
                        "source_url": r.get::<_, String>(4)?,
                        "snapshot": serde_json::from_str::<Value>(&r.get::<_, String>(5)?).unwrap_or(json!({})),
                        "version": r.get::<_, i64>(6)?,
                        "created_at": r.get::<_, String>(7)?,
                        "updated_at": r.get::<_, String>(8)?,
                        "locked": true,
                    }))
                },
            )
            .optional()?;
        Ok(row.unwrap_or_else(|| json!({ "album_id": album_id, "locked": false })))
    })?;
    Ok(Json(out))
}

#[derive(Debug, Deserialize)]
struct ReleaseLockBody {
    provider: String,
    release_id: String,
    source_url: Option<String>,
    snapshot: Option<Value>,
}

async fn put_release_lock(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
    Json(body): Json<ReleaseLockBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let now = now_iso();
    state.db.write(|conn| {
        let lib_id = resolve_library_id(conn, &user)?;
        conn.execute(
            "INSERT INTO album_release_locks(album_id, library_id, provider, release_id, source_url, snapshot, version, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 1, ?7, ?7)
             ON CONFLICT(album_id) DO UPDATE SET
                provider = excluded.provider,
                release_id = excluded.release_id,
                source_url = excluded.source_url,
                snapshot = excluded.snapshot,
                version = album_release_locks.version + 1,
                updated_at = excluded.updated_at",
            params![
                album_id,
                lib_id,
                body.provider,
                body.release_id,
                body.source_url.unwrap_or_default(),
                serde_json::to_string(&body.snapshot.unwrap_or(json!({})))?,
                now,
            ],
        )?;
        Ok(())
    })?;
    get_release_lock(State(state), user, AxumPath(album_id)).await
}

async fn delete_release_lock(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.write(|conn| {
        conn.execute(
            "DELETE FROM album_release_locks WHERE album_id = ?1",
            params![album_id],
        )?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true, "album_id": album_id, "locked": false })))
}

async fn trash_album(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(album_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let trash_id = format!("tr-{}", &Uuid::new_v4().simple().to_string()[..12]);
    let lib_id = state.db.write(|conn| {
        let tx = conn.transaction()?;
        let lib_id: String = tx
            .query_row(
                "SELECT library_id FROM tracks WHERE album_id = ?1 LIMIT 1",
                params![album_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("album_not_found"))?;
        let entries: Vec<Value> = {
            let mut stmt = tx.prepare_cached("SELECT id, path FROM tracks WHERE album_id = ?1")?;
            let rows = stmt
                .query_map(params![album_id], |r| {
                    Ok(json!({ "track_id": r.get::<_, String>(0)?, "path": r.get::<_, String>(1)? }))
                })?
                .collect::<Result<_, _>>()?;
            rows
        };
        tx.execute(
            "UPDATE tracks SET status = 'trashed' WHERE album_id = ?1",
            params![album_id],
        )?;
        tx.execute(
            "INSERT INTO library_trash(id, library_id, album_id, entries, created_at, created_by, status)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'trashed')",
            params![
                trash_id,
                lib_id,
                album_id,
                serde_json::to_string(&entries)?,
                now_iso(),
                user.id,
            ],
        )?;
        tx.commit()?;
        Ok(lib_id)
    })?;
    publish_catalog_change(&state, &lib_id, "album_trashed");
    Ok(Json(json!({ "ok": true, "trash_id": trash_id, "album_id": album_id })))
}

async fn cleanup_history(
    State(state): State<AppState>,
    user: AuthUser,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    let deleted = state.db.write(|conn| {
        let n = conn.execute(
            "DELETE FROM edit_history WHERE id NOT IN (
                SELECT id FROM edit_history ORDER BY created_at DESC LIMIT 5000
            )",
            [],
        )?;
        Ok(n)
    })?;
    Ok(Json(json!({ "ok": true, "deleted": deleted })))
}

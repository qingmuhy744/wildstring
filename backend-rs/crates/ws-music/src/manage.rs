use axum::{
    extract::{Path as AxumPath, State},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    browse_keys::track_browse_keys,
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::{
    build_search_text, make_album_id, now_iso, parse_json_strings, publish_catalog_change,
    resolve_library_id, sync_track_credits,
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
        // lyric-lock and online-lyrics are owned by ws-providers to avoid duplicate route panic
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
        .route("/api/v1/manage/albums/{album_id}/trash", post(trash_album))
        .route("/api/v1/manage/history/cleanup", post(cleanup_history))
}

#[allow(clippy::too_many_arguments)]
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
    let mut changed: Vec<String> = Vec::new();
    let b_map = before_snapshot
        .get("overrides")
        .and_then(Value::as_object)
        .or_else(|| before_snapshot.as_object());
    let a_map = after_snapshot
        .get("overrides")
        .and_then(Value::as_object)
        .or_else(|| after_snapshot.as_object());
    if let (Some(bm), Some(am)) = (b_map, a_map) {
        let keys: std::collections::BTreeSet<&String> = bm.keys().chain(am.keys()).collect();
        for k in keys {
            if bm.get(k) != am.get(k) {
                changed.push(k.clone());
            }
        }
    }
    let summary = json!({ "changed_fields": changed });
    let id = format!("eh-{}", Uuid::new_v4().simple());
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
            serde_json::to_string(&summary)?,
            now_iso(),
        ],
    )?;
    Ok(id)
}

#[allow(clippy::too_many_arguments)]
fn fill_metadata_fields(
    base: &Map<String, Value>,
    title: &str,
    title_source: &str,
    artists: &[String],
    album: Option<&str>,
    album_artists: &[String],
    track_number: Option<i64>,
    disc_number: Option<i64>,
    extra: &Map<String, Value>,
) -> Map<String, Value> {
    let mut m = Map::new();
    let pick = |k: &str, default: Value| -> Value {
        base.get(k)
            .cloned()
            .or_else(|| extra.get(k).cloned())
            .unwrap_or(default)
    };
    let artist_credit = artists.join(", ");
    let album_artist_credit = album_artists.join(", ");
    m.insert("title".into(), pick("title", json!(title)));
    m.insert(
        "title_source".into(),
        pick("title_source", json!(title_source)),
    );
    m.insert("artists".into(), pick("artists", json!(artists)));
    m.insert(
        "artist_credit".into(),
        pick("artist_credit", json!(artist_credit)),
    );
    m.insert("album".into(), pick("album", json!(album.unwrap_or(""))));
    m.insert(
        "album_artists".into(),
        pick("album_artists", json!(album_artists)),
    );
    m.insert(
        "album_artist_credit".into(),
        pick("album_artist_credit", json!(album_artist_credit)),
    );
    m.insert(
        "track_number".into(),
        pick("track_number", json!(track_number)),
    );
    m.insert("track_total".into(), pick("track_total", Value::Null));
    m.insert(
        "disc_number".into(),
        pick("disc_number", json!(disc_number)),
    );
    m.insert("disc_total".into(), pick("disc_total", Value::Null));
    m.insert("composers".into(), pick("composers", json!([])));
    m.insert("lyricists".into(), pick("lyricists", json!([])));
    m.insert("arrangers".into(), pick("arrangers", json!([])));
    m.insert("vocalists".into(), pick("vocalists", json!([])));
    m.insert("genres".into(), pick("genres", json!([])));
    m.insert("release_date".into(), pick("release_date", Value::Null));
    m.insert("original_date".into(), pick("original_date", Value::Null));
    m.insert("label".into(), pick("label", json!("")));
    m.insert("catalog_number".into(), pick("catalog_number", json!("")));
    m.insert("external_ids".into(), pick("external_ids", json!({})));
    m.insert("description".into(), pick("description", json!("")));
    m.insert("tags".into(), pick("tags", json!([])));
    m
}

fn build_track_metadata_record(
    conn: &rusqlite::Connection,
    track_id: &str,
    include_host_paths: bool,
) -> ApiResult<Value> {
    #[allow(clippy::type_complexity)]
    let track: (
        String,
        String,
        String,
        String,
        String,
        Option<String>,
        String,
        Option<i64>,
        Option<i64>,
        String,
        String,
        String,
    ) = conn
        .query_row(
            "SELECT t.library_id, t.path, t.title, t.title_source, t.artists, t.album, t.album_artists,
                    t.track_number, t.disc_number, COALESCE(t.album_id, ''), t.extra, l.root
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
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
                    r.get(7)?,
                    r.get(8)?,
                    r.get(9)?,
                    r.get(10)?,
                    r.get(11)?,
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
    let obs_raw = serde_json::from_str::<Value>(&obs_s)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let ov_raw = serde_json::from_str::<Value>(&ov_s)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let extra_raw = serde_json::from_str::<Value>(&track.10)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let artists = parse_json_strings(&track.4);
    let album_artists = parse_json_strings(&track.6);

    let observed = fill_metadata_fields(
        &obs_raw,
        &track.2,
        &track.3,
        &artists,
        track.5.as_deref(),
        &album_artists,
        track.7,
        track.8,
        &extra_raw,
    );
    let mut effective = observed.clone();
    let mut origins = Map::new();
    for (k, v) in &ov_raw {
        effective.insert(k.clone(), v.clone());
        origins.insert(k.clone(), json!("user"));
    }
    let source_path_db: Option<String> = conn
        .query_row(
            "SELECT source_path FROM imported_files WHERE target_root = ?1 AND target_path = ?2 LIMIT 1",
            params![track.11, track.1],
            |r| r.get(0),
        )
        .optional()?;
    let filename = std::path::Path::new(&track.1)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(&track.1)
        .to_string();
    let stem = std::path::Path::new(&track.1)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(&filename)
        .to_string();
    let source_path_val = if include_host_paths {
        source_path_db.map(Value::String).unwrap_or(Value::Null)
    } else {
        Value::Null
    };
    Ok(json!({
        "track_id": track_id,
        "path": track.1,
        "source_path": source_path_val,
        "source_filename": filename,
        "source_stem": stem,
        "album_id": track.9,
        "version": ver,
        "observed": Value::Object(observed),
        "overrides": Value::Object(ov_raw),
        "effective": Value::Object(effective),
        "origins": Value::Object(origins),
    }))
}

async fn get_track_metadata(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let is_owner = user.role.is_owner();
    let out = state
        .db
        .read(|conn| build_track_metadata_record(conn, &track_id, is_owner))?;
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
    let is_owner = user.role.is_owner();
    let (lib_id, record) = state.db.write(|conn| {
        let tx = conn.transaction()?;
        #[allow(clippy::type_complexity)]
        let cur: (
            String,
            String,
            String,
            Option<String>,
            String,
            Option<i64>,
            Option<i64>,
        ) = tx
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

        let prev_meta: Option<(String, String, i64)> = tx
            .query_row(
                "SELECT observed, overrides, version FROM track_metadata WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (prev_obs_s, prev_ov_s, prev_ver) =
            prev_meta.unwrap_or_else(|| ("{}".into(), "{}".into(), 1));
        let prev_obs: Map<String, Value> = serde_json::from_str::<Value>(&prev_obs_s)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let prev_ov: Map<String, Value> = serde_json::from_str::<Value>(&prev_ov_s)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();

        let mut next_ov = prev_ov.clone();
        if let Some(ov_val) = body.overrides {
            if let Some(map) = ov_val.as_object() {
                next_ov = map.clone();
            }
        }
        if let Some(t) = body.title {
            next_ov.insert("title".into(), json!(t));
        }
        if let Some(a) = body.artists {
            next_ov.insert("artists".into(), json!(a));
        }
        if let Some(al) = body.album {
            next_ov.insert("album".into(), json!(al));
        }
        if let Some(aa) = body.album_artists {
            next_ov.insert("album_artists".into(), json!(aa));
        }
        if let Some(tn) = body.track_number {
            next_ov.insert("track_number".into(), json!(tn));
        }
        if let Some(dn) = body.disc_number {
            next_ov.insert("disc_number".into(), json!(dn));
        }

        let eff_title = next_ov
            .get("title")
            .and_then(Value::as_str)
            .map(ToString::to_string)
            .or_else(|| {
                prev_obs
                    .get("title")
                    .and_then(Value::as_str)
                    .map(ToString::to_string)
            })
            .unwrap_or_else(|| cur.1.clone());
        let eff_artists: Vec<String> = next_ov
            .get("artists")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .or_else(|| {
                prev_obs.get("artists").and_then(Value::as_array).map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToString::to_string)
                        .collect()
                })
            })
            .unwrap_or(cur_artists);
        let eff_album = next_ov
            .get("album")
            .and_then(Value::as_str)
            .map(ToString::to_string)
            .or_else(|| {
                prev_obs
                    .get("album")
                    .and_then(Value::as_str)
                    .map(ToString::to_string)
            })
            .or(cur.3);
        let eff_aa: Vec<String> = next_ov
            .get("album_artists")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .or_else(|| {
                prev_obs
                    .get("album_artists")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .map(ToString::to_string)
                            .collect()
                    })
            })
            .unwrap_or(cur_aa);
        let eff_tn = next_ov
            .get("track_number")
            .and_then(Value::as_i64)
            .or_else(|| prev_obs.get("track_number").and_then(Value::as_i64))
            .or(cur.5);
        let eff_dn = next_ov
            .get("disc_number")
            .and_then(Value::as_i64)
            .or_else(|| prev_obs.get("disc_number").and_then(Value::as_i64))
            .or(cur.6);

        let bk = track_browse_keys(&eff_title, eff_album.as_deref(), &eff_artists, &eff_aa);
        let aa_key = if !eff_aa.is_empty() {
            eff_aa.as_slice()
        } else {
            eff_artists.as_slice()
        };
        let album_id = make_album_id(&cur.0, eff_album.as_deref().unwrap_or("未命名专辑"), aa_key);
        let search_text =
            build_search_text(&eff_title, &eff_artists, eff_album.as_deref(), &eff_aa);

        tx.execute(
            "UPDATE tracks SET title = ?1, artists = ?2, album = ?3, album_artists = ?4,
                track_number = ?5, disc_number = ?6, album_id = ?7, search_text = ?8,
                title_sort = ?9, title_group = ?10, album_sort = ?11, album_group = ?12,
                album_artist_sort = ?13, track_artist_sort = ?14
         WHERE id = ?15",
            params![
                eff_title,
                serde_json::to_string(&eff_artists)?,
                eff_album,
                serde_json::to_string(&eff_aa)?,
                eff_tn,
                eff_dn,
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

        let next_ver = prev_ver + 1;
        let ov_json = serde_json::to_string(&Value::Object(next_ov.clone()))?;
        tx.execute(
            "INSERT INTO track_metadata(track_id, observed, overrides, version)
         VALUES (?1, '{}', ?2, ?3)
         ON CONFLICT(track_id) DO UPDATE SET overrides = excluded.overrides, version = ?3",
            params![track_id, ov_json, next_ver],
        )?;
        sync_track_credits(&tx, &track_id)?;

        let before_snap = json!({ "overrides": Value::Object(prev_ov) });
        let after_snap = json!({ "overrides": Value::Object(next_ov) });
        record_edit_history(
            &tx,
            &cur.0,
            "track_metadata",
            &track_id,
            &user.id,
            "manual",
            Some(prev_ver),
            Some(next_ver),
            &before_snap,
            &after_snap,
        )?;
        let record = build_track_metadata_record(&tx, &track_id, is_owner)?;
        tx.commit()?;
        Ok((cur.0, record))
    })?;
    publish_catalog_change(&state, &lib_id, "track_metadata_updated");
    Ok(Json(record))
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
        let (size_bytes, mtime_ns): (i64, i64) = conn
            .query_row(
                "SELECT size_bytes, mtime_ns FROM tracks WHERE id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("track_not_found"))?;
        let row: Option<(Option<String>, Option<String>, i64)> = conn
            .query_row(
                "SELECT text, selected_candidate, version FROM track_lyrics WHERE track_id = ?1",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?;
        let (override_text, selected_cand_raw, version) = row.unwrap_or((None, None, 1));
        let selected_candidate: Value = selected_cand_raw
            .as_deref()
            .and_then(|s| serde_json::from_str(s).ok())
            .unwrap_or(Value::Null);
        let text_str = override_text.clone().unwrap_or_default();
        let file_version = format!("{size_bytes}:{mtime_ns}");
        let mut hasher = Sha256::new();
        hasher.update(text_str.as_bytes());
        let source_digest = hex::encode(hasher.finalize());
        let observed = json!({ "kind": "none", "source": Value::Null, "lines": [] });
        let effective = if text_str.trim().is_empty() {
            observed.clone()
        } else {
            let lines: Vec<Value> = text_str
                .lines()
                .map(|l| json!({ "text": l.trim() }))
                .collect();
            json!({ "kind": "plain", "source": "user", "lines": lines })
        };
        Ok(json!({
            "track_id": track_id,
            "version": version,
            "file_version": file_version,
            "override": override_text,
            "selected_candidate": selected_candidate,
            "observed": observed,
            "observed_text": "",
            "effective": effective,
            "source_digest": source_digest,
            "text": text_str,
        }))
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
    Ok(Json(
        json!({ "track_id": track_id, "text": body.text, "history_id": hid, "version": ver }),
    ))
}

async fn preview_lyrics(user: AuthUser, Json(body): Json<LyricsBody>) -> ApiResult<Json<Value>> {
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

async fn reorganize_file(
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    Ok(Json(json!({ "track_id": track_id, "moved": false })))
}

// --- Edit History ---

fn history_row_to_json(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let summary_raw: Option<String> = r.get(12)?;
    let summary: Value = summary_raw
        .as_deref()
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or_else(|| json!({ "changed_fields": [] }));
    Ok(json!({
        "id": r.get::<_, String>(0)?,
        "library_id": r.get::<_, String>(1)?,
        "object_kind": r.get::<_, String>(2)?,
        "object_id": r.get::<_, String>(3)?,
        "user_id": r.get::<_, String>(4)?,
        "username": r.get::<_, Option<String>>(13)?.unwrap_or_else(|| r.get::<_, String>(4).unwrap_or_default()),
        "source": r.get::<_, String>(5)?,
        "source_ref": r.get::<_, Option<String>>(11)?,
        "before_version": r.get::<_, Option<i64>>(6)?,
        "after_version": r.get::<_, Option<i64>>(7)?,
        "before_snapshot": serde_json::from_str::<Value>(&r.get::<_, String>(8)?).unwrap_or(json!({})),
        "after_snapshot": serde_json::from_str::<Value>(&r.get::<_, String>(9)?).unwrap_or(json!({})),
        "summary": summary,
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
            "SELECT h.id, h.library_id, h.object_kind, h.object_id, h.user_id, h.source,
                    h.before_version, h.after_version, h.before_snapshot, h.after_snapshot,
                    h.created_at, h.source_ref, h.summary, u.username
             FROM edit_history h
             LEFT JOIN users u ON u.id = h.user_id
             WHERE h.object_id = ?1 AND h.object_kind IN ('track_metadata', 'track_lyrics')
             ORDER BY h.created_at DESC LIMIT 100",
        )?;
        let rows = stmt
            .query_map(params![track_id], history_row_to_json)?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    let total = items.len();
    Ok(Json(
        json!({ "items": items, "total": total, "limit": 50, "offset": 0 }),
    ))
}

async fn get_track_history_entry(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath((track_id, entry_id)): AxumPath<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let item = state.db.read(|conn| {
        conn.query_row(
            "SELECT h.id, h.library_id, h.object_kind, h.object_id, h.user_id, h.source,
                    h.before_version, h.after_version, h.before_snapshot, h.after_snapshot,
                    h.created_at, h.source_ref, h.summary, u.username
             FROM edit_history h
             LEFT JOIN users u ON u.id = h.user_id
             WHERE h.id = ?1 AND h.object_id = ?2",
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
        let text = before
            .get("text")
            .and_then(Value::as_str)
            .map(ToString::to_string);
        let Json(rec) = put_track_lyrics_manage(
            State(state),
            user,
            AxumPath(track_id.clone()),
            Json(LyricsBody { text }),
        )
        .await?;
        Ok(Json(json!({
            "object_kind": kind,
            "track_id": track_id,
            "restored": true,
            "record": rec,
        })))
    } else {
        let overrides = before.get("overrides").cloned();
        let body = if overrides.is_some() {
            UpdateTrackMetadataBody {
                title: None,
                artists: None,
                album: None,
                album_artists: None,
                track_number: None,
                disc_number: None,
                overrides,
            }
        } else {
            UpdateTrackMetadataBody {
                title: before
                    .get("title")
                    .and_then(Value::as_str)
                    .map(ToString::to_string),
                artists: before.get("artists").and_then(Value::as_array).map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToString::to_string)
                        .collect()
                }),
                album: before
                    .get("album")
                    .and_then(Value::as_str)
                    .map(ToString::to_string),
                album_artists: before
                    .get("album_artists")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .map(ToString::to_string)
                            .collect()
                    }),
                track_number: before.get("track_number").and_then(Value::as_i64),
                disc_number: before.get("disc_number").and_then(Value::as_i64),
                overrides: None,
            }
        };
        let Json(rec) =
            put_track_metadata(State(state), user, AxumPath(track_id.clone()), Json(body)).await?;
        Ok(Json(json!({
            "object_kind": kind,
            "track_id": track_id,
            "restored": true,
            "record": rec,
        })))
    }
}

// --- Lyrics Alignments ---

async fn list_alignments(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let job_id: Option<String> = state.db.read(|conn| {
        conn.query_row(
            "SELECT id FROM compute_jobs WHERE job_type = 'lyric_alignment' AND track_id = ?1
             AND status IN ('queued', 'running', 'completed')
             ORDER BY created_at DESC LIMIT 1",
            params![track_id],
            |r| r.get(0),
        )
        .optional()
        .map_err(Into::into)
    })?;
    Ok(Json(json!({ "job_id": job_id })))
}

async fn create_alignment(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let exists: Option<i64> = state.db.read(|conn| {
        conn.query_row(
            "SELECT 1 FROM tracks WHERE id = ?1",
            params![track_id],
            |r| r.get(0),
        )
        .optional()
        .map_err(Into::into)
    })?;
    if exists.is_none() {
        return Err(ApiError::not_found("track_not_found"));
    }
    Err(ApiError::conflict("lyrics_alignment_unavailable"))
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
    Ok(Json(
        json!({ "ok": true, "album_id": album_id, "restored_from": entry_id }),
    ))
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
    Ok(Json(
        json!({ "album_id": album_id, "cleared": true, "locked": false }),
    ))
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
    Ok(Json(
        json!({ "ok": true, "trash_id": trash_id, "album_id": album_id }),
    ))
}

async fn cleanup_history(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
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

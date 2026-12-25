use std::collections::HashMap;

use axum::{
    extract::{Path, State},
    routing::{get, post},
    Json, Router,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{new_id, now_iso, require_episode, require_podcast};

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/podcasts/episodes/{episode_id}/speakers",
            get(get_episode_speakers).patch(patch_episode_speakers),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/people",
            get(list_podcast_people),
        )
        .route(
            "/api/v1/podcasts/{podcast_id}/people/discovery",
            get(discover_podcast_people),
        )
        .route(
            "/api/v1/podcasts/people/{person_id}",
            get(get_person_detail),
        )
        .route(
            "/api/v1/podcasts/people/{person_id}/matches/preview",
            post(preview_person_matches),
        )
        .route(
            "/api/v1/podcasts/people/{person_id}/matches/apply",
            post(apply_person_matches),
        )
        .route(
            "/api/v1/podcasts/people/{person_id}/matches/{batch_id}/undo",
            post(undo_person_matches),
        )
}

fn cosine_similarity(a: &[f64], b: &[f64]) -> f64 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let mut dot = 0.0;
    let mut na = 0.0;
    let mut nb = 0.0;
    for (x, y) in a.iter().zip(b.iter()) {
        dot += x * y;
        na += x * x;
        nb += y * y;
    }
    let denom = na.sqrt() * nb.sqrt();
    if denom == 0.0 {
        0.0
    } else {
        dot / denom
    }
}

async fn get_episode_speakers(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        require_episode(conn, &user, &episode_id)?;
        let speaker_map_json: Option<String> = conn
            .query_row(
                "SELECT speaker_map_json FROM podcast_episode_transcripts WHERE episode_id = ?1",
                params![episode_id],
                |r| r.get(0),
            )
            .optional()?;
        let speaker_map: HashMap<String, String> = speaker_map_json
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();

        let mut stmt = conn.prepare(
            "SELECT speaker_id, name, person_id, sample_model, sample_json, batch_id, previous_name, auto_score
             FROM podcast_episode_people
             WHERE episode_id = ?1
             ORDER BY speaker_id ASC",
        )?;
        let rows = stmt
            .query_map(params![episode_id], |r| {
                Ok(json!({
                    "speaker_id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "person_id": r.get::<_, Option<String>>(2)?,
                    "sample_model": r.get::<_, Option<String>>(3)?,
                    "batch_id": r.get::<_, Option<String>>(5)?,
                    "previous_name": r.get::<_, Option<String>>(6)?,
                    "auto_score": r.get::<_, Option<f64>>(7)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;

        Ok(json!({
            "episode_id": episode_id,
            "speakers": rows,
            "speaker_map": speaker_map,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct SpeakerPatchItem {
    speaker_id: String,
    name: String,
    person_id: Option<String>,
}

#[derive(Deserialize)]
struct PatchSpeakersBody {
    speakers: Option<Vec<SpeakerPatchItem>>,
    speaker_map: Option<HashMap<String, String>>,
}

async fn patch_episode_speakers(
    State(state): State<AppState>,
    user: AuthUser,
    Path(episode_id): Path<String>,
    Json(body): Json<PatchSpeakersBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let out = state.db.write(|conn| {
        require_episode(conn, &user, &episode_id)?;
        let exists: Option<String> = conn
            .query_row(
                "SELECT speaker_map_json FROM podcast_episode_transcripts WHERE episode_id = ?1",
                params![episode_id],
                |r| r.get(0),
            )
            .optional()?;
        let Some(map_raw) = exists else {
            return Err(ApiError::not_found("transcript_not_found"));
        };
        let mut speaker_map: HashMap<String, String> =
            serde_json::from_str(&map_raw).unwrap_or_default();

        if let Some(map_updates) = body.speaker_map {
            for (sid, name) in map_updates {
                let clean = name.trim().to_string();
                if clean.is_empty() {
                    continue;
                }
                speaker_map.insert(sid.clone(), clean.clone());
                conn.execute(
                    "INSERT INTO podcast_episode_people (episode_id, speaker_id, name)
                     VALUES (?1, ?2, ?3)
                     ON CONFLICT(episode_id, speaker_id) DO UPDATE SET
                       previous_name = podcast_episode_people.name,
                       name = excluded.name",
                    params![episode_id, sid, clean],
                )?;
            }
        }

        if let Some(items) = body.speakers {
            for item in items {
                let clean = item.name.trim().to_string();
                if clean.is_empty() {
                    continue;
                }
                let person_id = if let Some(ref pid) = item.person_id {
                    let found: Option<String> = conn
                        .query_row(
                            "SELECT id FROM podcast_people WHERE id = ?1",
                            params![pid],
                            |r| r.get(0),
                        )
                        .optional()?;
                    found
                } else {
                    let existing: Option<String> = conn
                        .query_row(
                            "SELECT id FROM podcast_people WHERE name = ?1",
                            params![clean],
                            |r| r.get(0),
                        )
                        .optional()?;
                    match existing {
                        Some(id) => Some(id),
                        None => {
                            let id = new_id();
                            conn.execute(
                                "INSERT INTO podcast_people (id, name) VALUES (?1, ?2)",
                                params![id, clean],
                            )?;
                            Some(id)
                        }
                    }
                };
                speaker_map.insert(item.speaker_id.clone(), clean.clone());
                conn.execute(
                    "INSERT INTO podcast_episode_people (episode_id, speaker_id, name, person_id)
                     VALUES (?1, ?2, ?3, ?4)
                     ON CONFLICT(episode_id, speaker_id) DO UPDATE SET
                       previous_name = podcast_episode_people.name,
                       name = excluded.name,
                       person_id = excluded.person_id",
                    params![episode_id, item.speaker_id, clean, person_id],
                )?;
            }
        }

        let new_map_json = serde_json::to_string(&speaker_map)?;
        conn.execute(
            "UPDATE podcast_episode_transcripts SET speaker_map_json = ?1, updated_at = ?2 WHERE episode_id = ?3",
            params![new_map_json, now_iso(), episode_id],
        )?;
        Ok(json!({
            "episode_id": episode_id,
            "speaker_map": speaker_map,
        }))
    })?;
    Ok(Json(out))
}

async fn list_podcast_people(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT pp.id, pp.name, COUNT(DISTINCT ep.episode_id) AS episode_count
             FROM podcast_people pp
             JOIN podcast_episode_people ep ON ep.person_id = pp.id
             JOIN podcast_episodes e ON e.id = ep.episode_id
             WHERE e.podcast_id = ?1
             GROUP BY pp.id
             ORDER BY episode_count DESC, pp.name ASC",
        )?;
        let rows = stmt
            .query_map(params![podcast_id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "episode_count": r.get::<_, i64>(2)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(
        json!({ "podcast_id": podcast_id, "people": items, "items": items }),
    ))
}

async fn discover_podcast_people(
    State(state): State<AppState>,
    user: AuthUser,
    Path(podcast_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let items = state.db.read(|conn| {
        require_podcast(conn, &user, &podcast_id)?;
        let mut stmt = conn.prepare(
            "SELECT e.id, e.title, ep.speaker_id, ep.name, ep.sample_model
             FROM podcast_episode_people ep
             JOIN podcast_episodes e ON e.id = ep.episode_id
             WHERE e.podcast_id = ?1 AND ep.person_id IS NULL
             ORDER BY e.pub_date DESC
             LIMIT 100",
        )?;
        let rows = stmt
            .query_map(params![podcast_id], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "episode_title": r.get::<_, String>(1)?,
                    "speaker_id": r.get::<_, String>(2)?,
                    "name": r.get::<_, String>(3)?,
                    "sample_model": r.get::<_, Option<String>>(4)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    })?;
    Ok(Json(
        json!({ "podcast_id": podcast_id, "candidates": items, "items": items }),
    ))
}

async fn get_person_detail(
    State(state): State<AppState>,
    _user: AuthUser,
    Path(person_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let out = state.db.read(|conn| {
        let (id, name): (String, String) = conn
            .query_row(
                "SELECT id, name FROM podcast_people WHERE id = ?1",
                params![person_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("person_not_found"))?;
        let mut stmt = conn.prepare(
            "SELECT e.id, e.podcast_id, p.title, e.title, ep.speaker_id, ep.name, ep.batch_id, ep.auto_score
             FROM podcast_episode_people ep
             JOIN podcast_episodes e ON e.id = ep.episode_id
             JOIN podcasts p ON p.id = e.podcast_id
             WHERE ep.person_id = ?1
             ORDER BY e.pub_date DESC",
        )?;
        let appearances = stmt
            .query_map(params![id], |r| {
                Ok(json!({
                    "episode_id": r.get::<_, String>(0)?,
                    "podcast_id": r.get::<_, String>(1)?,
                    "podcast_title": r.get::<_, String>(2)?,
                    "episode_title": r.get::<_, String>(3)?,
                    "speaker_id": r.get::<_, String>(4)?,
                    "name": r.get::<_, String>(5)?,
                    "batch_id": r.get::<_, Option<String>>(6)?,
                    "auto_score": r.get::<_, Option<f64>>(7)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        let mut bstmt = conn.prepare(
            "SELECT id, created_at, hit_count, reverted_at FROM podcast_people_batches
             WHERE person_id = ?1 ORDER BY created_at DESC LIMIT 20",
        )?;
        let batches = bstmt
            .query_map(params![id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "created_at": r.get::<_, String>(1)?,
                    "hit_count": r.get::<_, i64>(2)?,
                    "reverted_at": r.get::<_, Option<String>>(3)?,
                }))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(json!({
            "id": id,
            "name": name,
            "appearances": appearances,
            "batches": batches,
        }))
    })?;
    Ok(Json(out))
}

#[derive(Deserialize)]
struct MatchPreviewBody {
    threshold: Option<f64>,
    limit: Option<usize>,
}

fn find_person_candidates(
    conn: &rusqlite::Connection,
    person_id: &str,
    threshold: f64,
    limit: usize,
) -> ApiResult<Vec<Value>> {
    let mut seed_stmt = conn.prepare(
        "SELECT sample_model, sample_json FROM podcast_episode_people
         WHERE person_id = ?1 AND sample_json IS NOT NULL",
    )?;
    let seeds: Vec<(String, Vec<f64>)> = seed_stmt
        .query_map(params![person_id], |r| {
            Ok((
                r.get::<_, Option<String>>(0)?,
                r.get::<_, Option<String>>(1)?,
            ))
        })?
        .filter_map(|r| r.ok())
        .filter_map(|(m, j)| {
            let vec: Vec<f64> = serde_json::from_str(&j?).ok()?;
            Some((m.unwrap_or_default(), vec))
        })
        .collect();
    if seeds.is_empty() {
        return Ok(Vec::new());
    }

    let mut cand_stmt = conn.prepare(
        "SELECT ep.episode_id, ep.speaker_id, ep.name, ep.sample_model, ep.sample_json, e.title
         FROM podcast_episode_people ep
         JOIN podcast_episodes e ON e.id = ep.episode_id
         WHERE ep.person_id IS NULL
           AND ep.sample_json IS NOT NULL
           AND NOT EXISTS (
               SELECT 1 FROM podcast_speaker_rejections r
               WHERE r.episode_id = ep.episode_id
                 AND r.speaker_id = ep.speaker_id
                 AND r.person_id = ?1
           )",
    )?;
    let mut matches = Vec::new();
    let rows = cand_stmt.query_map(params![person_id], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, Option<String>>(3)?,
            r.get::<_, Option<String>>(4)?,
            r.get::<_, String>(5)?,
        ))
    })?;
    for row in rows {
        let (ep_id, sid, cur_name, model, sample_raw, ep_title) = row?;
        let Some(vec): Option<Vec<f64>> = sample_raw.and_then(|s| serde_json::from_str(&s).ok())
        else {
            continue;
        };
        let model_str = model.unwrap_or_default();
        let best = seeds
            .iter()
            .filter(|(sm, _)| sm.is_empty() || model_str.is_empty() || *sm == model_str)
            .map(|(_, sv)| cosine_similarity(sv, &vec))
            .fold(0.0f64, f64::max);
        if best >= threshold {
            matches.push(json!({
                "episode_id": ep_id,
                "episode_title": ep_title,
                "speaker_id": sid,
                "current_name": cur_name,
                "score": best,
            }));
        }
    }
    matches.sort_by(|a, b| {
        let sa = a["score"].as_f64().unwrap_or(0.0);
        let sb = b["score"].as_f64().unwrap_or(0.0);
        sb.partial_cmp(&sa).unwrap_or(std::cmp::Ordering::Equal)
    });
    matches.truncate(limit);
    Ok(matches)
}

async fn preview_person_matches(
    State(state): State<AppState>,
    user: AuthUser,
    Path(person_id): Path<String>,
    Json(body): Json<MatchPreviewBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let threshold = body.threshold.unwrap_or(0.75).clamp(0.0, 1.0);
    let limit = body.limit.unwrap_or(50).clamp(1, 200);
    let matches = state.db.read(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM podcast_people WHERE id = ?1",
                params![person_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("person_not_found"));
        }
        find_person_candidates(conn, &person_id, threshold, limit)
    })?;
    Ok(Json(json!({
        "person_id": person_id,
        "threshold": threshold,
        "matches": matches,
    })))
}

#[derive(Deserialize)]
struct MatchApplyItem {
    episode_id: String,
    speaker_id: String,
    score: Option<f64>,
}

#[derive(Deserialize)]
struct MatchApplyBody {
    matches: Vec<MatchApplyItem>,
}

async fn apply_person_matches(
    State(state): State<AppState>,
    user: AuthUser,
    Path(person_id): Path<String>,
    Json(body): Json<MatchApplyBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let batch_id = new_id();
    let now = now_iso();
    let hit_count = state.db.write(|conn| {
        let person_name: String = conn
            .query_row(
                "SELECT name FROM podcast_people WHERE id = ?1",
                params![person_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("person_not_found"))?;
        conn.execute(
            "INSERT INTO podcast_people_batches (id, person_id, created_at, hit_count)
             VALUES (?1, ?2, ?3, 0)",
            params![batch_id, person_id, now],
        )?;
        let mut applied = 0i64;
        for item in &body.matches {
            let n = conn.execute(
                "UPDATE podcast_episode_people
                 SET previous_name = name, name = ?1, person_id = ?2, batch_id = ?3, auto_score = ?4
                 WHERE episode_id = ?5 AND speaker_id = ?6 AND person_id IS NULL",
                params![
                    person_name,
                    person_id,
                    batch_id,
                    item.score,
                    item.episode_id,
                    item.speaker_id
                ],
            )?;
            applied += n as i64;
        }
        conn.execute(
            "UPDATE podcast_people_batches SET hit_count = ?1 WHERE id = ?2",
            params![applied, batch_id],
        )?;
        Ok(applied)
    })?;
    Ok(Json(json!({
        "batch_id": batch_id,
        "person_id": person_id,
        "hit_count": hit_count,
    })))
}

async fn undo_person_matches(
    State(state): State<AppState>,
    user: AuthUser,
    Path((person_id, batch_id)): Path<(String, String)>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let reverted = state.db.write(|conn| {
        let changed = conn.execute(
            "UPDATE podcast_people_batches SET reverted_at = ?1
             WHERE id = ?2 AND person_id = ?3 AND reverted_at IS NULL",
            params![now_iso(), batch_id, person_id],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("batch_not_found_or_already_reverted"));
        }
        let n = conn.execute(
            "UPDATE podcast_episode_people
             SET name = COALESCE(previous_name, name),
                 previous_name = NULL,
                 person_id = NULL,
                 batch_id = NULL,
                 auto_score = NULL
             WHERE batch_id = ?1 AND person_id = ?2",
            params![batch_id, person_id],
        )?;
        Ok(n)
    })?;
    Ok(Json(json!({
        "batch_id": batch_id,
        "person_id": person_id,
        "reverted_count": reverted,
    })))
}

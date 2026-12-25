//! Lyric scan queue worker, LRCLIB + plugin lookup, online-lyrics & candidate-apply routes.

use std::time::Duration;

use axum::{
    extract::{Path, Query, State},
    routing::{get, post},
    Json, Router,
};
use reqwest::header::USER_AGENT;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::common::{
    ensure_lyric_scan_settings_row, now_unix, parse_json_value, parse_string_list,
};
use crate::provider_client::{
    score_candidate, wait_provider_limit, ProviderEndpoints, TrackLookupInput, DEFAULT_UA,
};

const QUALITY_LABELS: [&str; 6] = [
    "无歌词",
    "静态歌词",
    "逐行动态",
    "双语逐行动态",
    "逐字动态",
    "双语逐字动态",
];

#[derive(Debug, Deserialize)]
pub struct LyricScanSettingsBody {
    pub default_profile: Option<String>,
    pub low_seconds: Option<i64>,
    pub medium_seconds: Option<i64>,
    pub high_seconds: Option<i64>,
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct LyricScanCreateBody {
    #[serde(default)]
    pub library_id: Option<String>,
    #[serde(default)]
    pub scope: Option<String>,
    #[serde(default)]
    pub profile: Option<String>,
    #[serde(default)]
    pub rate_profile: Option<String>,
    #[serde(default)]
    pub interval_seconds: Option<i64>,
    #[serde(default)]
    pub track_ids: Option<Vec<String>>,
    #[serde(default)]
    pub overwrite: Option<bool>,
    #[serde(default)]
    pub providers: Option<Vec<String>>,
    #[serde(default)]
    pub plugin_ids: Option<Vec<String>>,
}

#[derive(Debug, Deserialize)]
pub struct LyricScanControlBody {
    pub action: String,
}

#[derive(Debug, Default, Deserialize)]
pub struct LyricScanApplyBody {
    #[serde(default)]
    pub item_ids: Option<Vec<String>>,
}

#[derive(Debug, Deserialize)]
pub struct LyricLockBody {
    pub locked: bool,
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct OnlineLyricQueryBody {
    #[serde(default)]
    pub plugin_ids: Option<Vec<String>>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ApplyCandidateBody {
    #[serde(default)]
    pub offset_ms: Option<i64>,
    #[serde(default)]
    pub expected_version: Option<i64>,
    #[serde(default)]
    pub version: Option<i64>,
}

#[derive(Debug, Default, Deserialize)]
pub struct ListQuery {
    pub library_id: Option<String>,
    pub limit: Option<usize>,
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/manage/lyric-scan-settings",
            get(read_settings).put(save_settings),
        )
        .route(
            "/api/v1/manage/lyric-scans",
            get(list_batches).post(create_batch),
        )
        .route("/api/v1/manage/lyric-scans/preview", post(preview_batch))
        .route("/api/v1/manage/lyric-scans/sources", get(list_sources))
        .route("/api/v1/manage/lyric-scans/{identity}", get(read_batch))
        .route(
            "/api/v1/manage/lyric-scans/{identity}/apply",
            post(apply_batch),
        )
        .route(
            "/api/v1/manage/lyric-scans/{identity}/control",
            post(control_batch),
        )
        .route(
            "/api/v1/manage/lyric-scan-items/{identity}/restore",
            post(restore_item),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/lyric-lock",
            get(read_lock).put(save_lock),
        )
        .route(
            "/api/v1/manage/tracks/{track_id}/online-lyrics",
            get(get_online_lyrics).post(query_online_lyrics),
        )
        .route(
            "/api/v1/manage/lyric-candidates/{identity}/apply",
            post(apply_lyric_candidate),
        )
}

/// Parse LRC or plain lyrics text into a WildString normalized lyric bundle.
pub fn parse_lrc_or_plain(raw: &str, source: &str) -> Value {
    let mut lines = Vec::new();
    let mut has_synced = false;
    for orig in raw.lines() {
        let trimmed = orig.trim();
        if trimmed.is_empty() {
            continue;
        }
        // Skip LRC metadata tags like [ar:...], [ti:...], [al:...], [by:...]
        if trimmed.starts_with('[')
            && !trimmed.chars().nth(1).is_some_and(|c| c.is_ascii_digit())
            && trimmed.contains(']')
            && !trimmed.starts_with("[0")
        {
            continue;
        }
        let mut rest = trimmed;
        let mut stamps = Vec::new();
        while rest.starts_with('[') {
            if let Some(close) = rest.find(']') {
                let tag = &rest[1..close];
                if let Some(ms) = parse_lrc_timestamp(tag) {
                    stamps.push(ms);
                    rest = &rest[close + 1..];
                    continue;
                }
            }
            break;
        }
        let text = rest.trim().to_string();
        if !stamps.is_empty() {
            has_synced = true;
            for ms in stamps {
                lines.push(json!({ "time_ms": ms, "text": text }));
            }
        } else if !text.is_empty() {
            lines.push(json!({ "time_ms": Value::Null, "text": text }));
        }
    }
    if has_synced {
        lines.sort_by_key(|l| l["time_ms"].as_i64().unwrap_or(i64::MAX));
    }
    let kind = if lines.is_empty() {
        "none"
    } else if has_synced {
        "synced"
    } else {
        "plain"
    };
    json!({
        "kind": kind,
        "format": "lrc",
        "source": source,
        "lines": lines,
    })
}

fn parse_lrc_timestamp(tag: &str) -> Option<i64> {
    let (mins_s, rest) = tag.split_once(':')?;
    let mins: i64 = mins_s.parse().ok()?;
    let (secs_s, frac_s) = match rest.split_once('.') {
        Some((s, f)) => (s, f),
        None => match rest.split_once(':') {
            Some((s, f)) => (s, f),
            None => (rest, "0"),
        },
    };
    let secs: i64 = secs_s.parse().ok()?;
    let ms: i64 = match frac_s.len() {
        0 => 0,
        1 => frac_s.parse::<i64>().ok()? * 100,
        2 => frac_s.parse::<i64>().ok()? * 10,
        _ => frac_s[..3].parse::<i64>().ok()?,
    };
    if mins < 0 || !(0..60).contains(&secs) {
        return None;
    }
    Some(mins * 60_000 + secs * 1000 + ms)
}

/// Normalize a plugin `lyrics` method result into a WildString bundle.
pub fn normalize_plugin_lyrics(raw: &Value, source: &str) -> Option<Value> {
    if raw.is_null() {
        return None;
    }
    if let Some(norm) = raw.get("normalized") {
        if norm.is_object() && norm.get("lines").and_then(Value::as_array).is_some() {
            let mut out = norm.clone();
            out["source"] = json!(source);
            return Some(out);
        }
    }
    let original = raw.get("original").and_then(Value::as_str)?;
    let mut bundle = parse_lrc_or_plain(original, source);
    if let Some(fmt) = raw.get("format").and_then(Value::as_str) {
        bundle["format"] = json!(fmt);
    }
    let mut layers = serde_json::Map::new();
    for key in ["translation", "romanization"] {
        if let Some(layer_raw) = raw.get(key).and_then(Value::as_str) {
            if !layer_raw.trim().is_empty() {
                let parsed = parse_lrc_or_plain(layer_raw, source);
                if let Some(arr) = parsed.get("lines").cloned() {
                    layers.insert(key.to_string(), arr);
                }
            }
        }
    }
    if !layers.is_empty() {
        bundle["layers"] = Value::Object(layers);
    }
    Some(bundle)
}

/// Render a normalized bundle back into plain/LRC text for `track_lyrics.text`.
pub fn bundle_to_text(bundle: &Value) -> String {
    let lines = bundle
        .get("lines")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut out = Vec::with_capacity(lines.len());
    for line in lines {
        let text = line.get("text").and_then(Value::as_str).unwrap_or("");
        if let Some(ms) = line.get("time_ms").and_then(Value::as_i64) {
            let total_secs = ms / 1000;
            let mins = total_secs / 60;
            let secs = total_secs % 60;
            let cs = (ms % 1000) / 10;
            out.push(format!("[{mins:02}:{secs:02}.{cs:02}]{text}"));
        } else {
            out.push(text.to_string());
        }
    }
    out.join("\n")
}

/// Compute lyric quality matching Python `lyric_quality.py`.
pub fn lyric_quality(bundle: &Value) -> Value {
    let lines: Vec<&Value> = bundle
        .get("lines")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter(|l| {
                    l.get("text")
                        .and_then(Value::as_str)
                        .is_some_and(|t| !t.trim().is_empty())
                })
                .collect()
        })
        .unwrap_or_default();
    let count = lines.len();
    let denom = count.max(1) as f64;
    let timed_cnt = lines
        .iter()
        .filter(|l| l.get("time_ms").and_then(Value::as_i64).is_some())
        .count();
    let words_cnt = lines
        .iter()
        .filter(|l| {
            l.get("words")
                .and_then(Value::as_array)
                .is_some_and(|w| !w.is_empty())
        })
        .count();
    let trans_layer = bundle
        .get("layers")
        .and_then(|ly| ly.get("translation"))
        .and_then(Value::as_array)
        .map(|a| a.len())
        .unwrap_or(0);
    let inline_trans = lines
        .iter()
        .filter(|l| {
            l.get("translation")
                .and_then(Value::as_str)
                .is_some_and(|s| !s.trim().is_empty())
        })
        .count();
    let translated_cov = (inline_trans.max(trans_layer.min(count)) as f64) / denom;
    let timed_cov = (timed_cnt as f64) / denom;
    let word_cov = (words_cnt as f64) / denom;

    let starts: Vec<i64> = lines
        .iter()
        .filter_map(|l| l.get("time_ms").and_then(Value::as_i64))
        .collect();
    let monotonic = starts.windows(2).all(|w| w[0] <= w[1]);
    let synced = bundle.get("kind").and_then(Value::as_str) == Some("synced")
        && timed_cov >= 0.8
        && monotonic;
    let word_timed = synced && word_cov >= 0.8;
    let bilingual = synced && translated_cov >= 0.8;
    let level = if word_timed {
        if bilingual {
            5
        } else {
            4
        }
    } else if synced {
        if bilingual {
            3
        } else {
            2
        }
    } else if count > 0 {
        1
    } else {
        0
    };
    json!({
        "level": level,
        "label": QUALITY_LABELS[level],
        "word_timed": word_timed,
        "bilingual": bilingual,
        "timeline_monotonic": if starts.is_empty() { Value::Null } else { json!(monotonic) },
        "timed_coverage": (timed_cov * 1000.0).round() / 1000.0,
        "word_coverage": (word_cov * 1000.0).round() / 1000.0,
        "translation_coverage": (translated_cov * 1000.0).round() / 1000.0,
        "lines": count,
    })
}

/// Query LRCLIB `/api/get` then `/api/search` using configured base URL.
pub async fn fetch_lrclib_candidates(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    input: &TrackLookupInput,
) -> ApiResult<Vec<(String, String, Value, Value, Value)>> {
    if input.title.trim().is_empty() {
        return Ok(Vec::new());
    }
    wait_provider_limit(state, "lrclib").await;
    let artist = input.artists.first().map(String::as_str).unwrap_or("");
    let get_url = format!("{}/get", endpoints.lrclib);
    let mut query: Vec<(&str, String)> = vec![("track_name", input.title.clone())];
    if !artist.trim().is_empty() {
        query.push(("artist_name", artist.to_string()));
    }
    if let Some(ref album) = input.album {
        if !album.trim().is_empty() {
            query.push(("album_name", album.clone()));
        }
    }
    if let Some(dur_ms) = input.duration_ms.filter(|&d| d > 0) {
        query.push((
            "duration",
            format!("{}", (dur_ms as f64 / 1000.0).round() as i64),
        ));
    }

    let mut records = Vec::new();
    if let Ok(resp) = state
        .http
        .get(&get_url)
        .query(&query)
        .header(USER_AGENT, DEFAULT_UA)
        .timeout(Duration::from_secs(10))
        .send()
        .await
    {
        if resp.status().is_success() {
            if let Ok(v) = resp.json::<Value>().await {
                if v.is_object() {
                    records.push(v);
                }
            }
        }
    }

    if records.is_empty() {
        let search_url = format!("{}/search", endpoints.lrclib);
        let q = format!("{} {}", input.title, artist).trim().to_string();
        if let Ok(resp) = state
            .http
            .get(&search_url)
            .query(&[("q", q.as_str())])
            .header(USER_AGENT, DEFAULT_UA)
            .timeout(Duration::from_secs(10))
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(Value::Array(arr)) = resp.json::<Value>().await {
                    records.extend(arr.into_iter().take(5));
                }
            }
        }
    }

    let mut out = Vec::new();
    for rec in records {
        let raw_text = rec
            .get("syncedLyrics")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                rec.get("plainLyrics")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
            });
        let Some(text) = raw_text else {
            continue;
        };
        let sid = rec
            .get("id")
            .map(|v| v.to_string().trim_matches('"').to_string())
            .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
        let title = rec
            .get("trackName")
            .and_then(Value::as_str)
            .unwrap_or(&input.title);
        let art = rec
            .get("artistName")
            .and_then(Value::as_str)
            .map(|s| vec![s.to_string()])
            .unwrap_or_default();
        let dur_ms = rec
            .get("duration")
            .and_then(Value::as_f64)
            .map(|s| (s * 1000.0) as i64);
        let normalized = parse_lrc_or_plain(text, "lrclib");
        let match_info = score_candidate(input, title, &art, dur_ms);
        let source_url = format!("https://lrclib.net/api/get/{sid}");
        out.push((sid, source_url, rec, normalized, match_info));
    }
    Ok(out)
}

/// Run lyric lookup for a single track across selected sources and persist `lyric_lookup_jobs` + `lyric_candidates`.
pub async fn run_track_lyric_lookup(
    state: &AppState,
    track_id: &str,
    sources: Option<&[String]>,
    pacing_ms: Option<u64>,
) -> ApiResult<(String, Vec<String>)> {
    let track_row: Option<(String, String, Option<String>, i64, String)> =
        state.db.read(|conn| {
            Ok(conn
                .query_row(
                    "SELECT title, artists, album, duration_ms, COALESCE(sha256, '')
                 FROM tracks WHERE id = ?",
                    params![track_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
                )
                .optional()?)
        })?;
    let (title, artists_raw, album, duration_ms, file_version) =
        track_row.ok_or_else(|| ApiError::not_found("track_not_found"))?;
    let input = TrackLookupInput {
        title: title.clone(),
        artists: parse_string_list(Some(artists_raw)),
        album,
        duration_ms: Some(duration_ms),
        file_path: None,
    };
    let lyrics_version: i64 = state
        .db
        .read(|conn| {
            Ok(conn
                .query_row(
                    "SELECT version FROM track_lyrics WHERE track_id = ?",
                    params![track_id],
                    |r| r.get(0),
                )
                .optional()?)
        })
        .ok()
        .flatten()
        .unwrap_or(1);

    let job_id = uuid::Uuid::new_v4().to_string();
    let now = now_unix();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO lyric_lookup_jobs(id, track_id, status, created_at, updated_at)
             VALUES(?, ?, 'running', ?, ?)",
            params![job_id, track_id, now, now],
        )?;
        Ok(())
    })?;

    let active_sources: Vec<String> = match sources {
        Some(s) if !s.is_empty() => s.to_vec(),
        _ => {
            let mut list = vec!["lrclib".to_string()];
            for (pid, _, _) in crate::plugins::list_enabled_lyric_plugins(state) {
                list.push(pid);
            }
            list
        }
    };

    let endpoints = ProviderEndpoints::from_env();
    let mut warnings = Vec::new();
    let mut created_candidate_ids = Vec::new();

    for source_id in active_sources {
        if source_id == "lrclib" {
            match fetch_lrclib_candidates(state, &endpoints, &input).await {
                Ok(cands) => {
                    for (sid, source_url, raw, normalized, match_info) in cands {
                        let cid = uuid::Uuid::new_v4().to_string();
                        let _ = state.db.write(|conn| {
                            conn.execute(
                                "INSERT INTO lyric_candidates(id, job_id, track_id, plugin_id, source_id, source_url, match, raw, normalized, lyrics_version, file_version, created_at)
                                 VALUES(?, ?, ?, 'lrclib', ?, ?, ?, ?, ?, ?, ?, ?)",
                                params![
                                    cid,
                                    job_id,
                                    track_id,
                                    sid,
                                    source_url,
                                    serde_json::to_string(&match_info).unwrap_or_else(|_| "{}".to_string()),
                                    serde_json::to_string(&raw).unwrap_or_else(|_| "{}".to_string()),
                                    serde_json::to_string(&normalized).unwrap_or_else(|_| "{}".to_string()),
                                    lyrics_version,
                                    file_version,
                                    now_unix(),
                                ],
                            )?;
                            Ok(())
                        });
                        created_candidate_ids.push(cid);
                    }
                }
                Err(e) => warnings.push(format!("lrclib:{}", e.detail())),
            }
        } else {
            let keyword = format!("{} {}", input.title, input.artists.join(" "))
                .trim()
                .to_string();
            match crate::plugins::invoke_plugin_with_options(
                state,
                &source_id,
                "search",
                json!(keyword),
                pacing_ms,
                None,
            )
            .await
            {
                Ok(Value::Array(cands)) => {
                    for cand in cands.into_iter().take(3) {
                        match crate::plugins::invoke_plugin_with_options(
                            state,
                            &source_id,
                            "lyrics",
                            cand.clone(),
                            pacing_ms,
                            None,
                        )
                        .await
                        {
                            Ok(raw_lyric) if !raw_lyric.is_null() => {
                                if let Some(normalized) =
                                    normalize_plugin_lyrics(&raw_lyric, &source_id)
                                {
                                    let sid = cand
                                        .get("id")
                                        .and_then(Value::as_str)
                                        .map(str::to_string)
                                        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
                                    let source_url = cand
                                        .get("source_url")
                                        .and_then(Value::as_str)
                                        .unwrap_or("")
                                        .to_string();
                                    let ctitle = cand
                                        .get("title")
                                        .and_then(Value::as_str)
                                        .unwrap_or(&input.title);
                                    let cart = cand
                                        .get("artists")
                                        .and_then(Value::as_array)
                                        .map(|a| {
                                            a.iter()
                                                .filter_map(Value::as_str)
                                                .map(str::to_string)
                                                .collect::<Vec<_>>()
                                        })
                                        .unwrap_or_default();
                                    let cdur = cand.get("duration_ms").and_then(Value::as_i64);
                                    let match_info = score_candidate(&input, ctitle, &cart, cdur);
                                    let cid = uuid::Uuid::new_v4().to_string();
                                    let _ = state.db.write(|conn| {
                                        conn.execute(
                                            "INSERT INTO lyric_candidates(id, job_id, track_id, plugin_id, source_id, source_url, match, raw, normalized, lyrics_version, file_version, created_at)
                                             VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                            params![
                                                cid,
                                                job_id,
                                                track_id,
                                                source_id,
                                                sid,
                                                source_url,
                                                serde_json::to_string(&match_info).unwrap_or_else(|_| "{}".to_string()),
                                                serde_json::to_string(&raw_lyric).unwrap_or_else(|_| "{}".to_string()),
                                                serde_json::to_string(&normalized).unwrap_or_else(|_| "{}".to_string()),
                                                lyrics_version,
                                                file_version,
                                                now_unix(),
                                            ],
                                        )?;
                                        Ok(())
                                    });
                                    created_candidate_ids.push(cid);
                                }
                            }
                            Ok(_) => {}
                            Err(e) => warnings.push(format!("{source_id}:{}", e.detail())),
                        }
                    }
                }
                Ok(_) => {}
                Err(e) => warnings.push(format!("{source_id}:{}", e.detail())),
            }
        }
    }

    let final_status = if created_candidate_ids.is_empty() && !warnings.is_empty() {
        "failed"
    } else {
        "completed"
    };
    let err_msg = if final_status == "failed" {
        warnings.first().cloned()
    } else {
        None
    };
    state.db.write(|conn| {
        conn.execute(
            "UPDATE lyric_lookup_jobs SET status = ?, error = ?, warnings = ?, updated_at = ?
             WHERE id = ?",
            params![
                final_status,
                err_msg,
                serde_json::to_string(&warnings).unwrap_or_else(|_| "[]".to_string()),
                now_unix(),
                job_id
            ],
        )?;
        Ok(())
    })?;

    Ok((job_id, created_candidate_ids))
}

/// Process at most one queued item from a `running` (or `queued`) lyric scan batch.
pub async fn process_next_lyric_scan_item(state: &AppState) -> bool {
    let now = now_unix();
    let claimed: Option<(String, String, String, String, i64)> = state
        .db
        .write(|conn| {
            let row: Option<(String, String, String, String, i64)> = conn
                .query_row(
                    "SELECT i.id, i.batch_id, i.track_id, b.options, i.attempts
                     FROM lyric_scan_items i
                     JOIN lyric_scan_batches b ON b.id = i.batch_id
                     WHERE b.status IN ('running', 'queued')
                       AND i.status = 'queued'
                       AND i.next_at <= ?
                     ORDER BY b.created_at ASC, i.id ASC
                     LIMIT 1",
                    params![now],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
                )
                .optional()?;
            if let Some((ref item_id, ref batch_id, _, _, _)) = row {
                conn.execute(
                    "UPDATE lyric_scan_batches SET status = 'running', updated_at = ? WHERE id = ? AND status = 'queued'",
                    params![now, batch_id],
                )?;
                conn.execute(
                    "UPDATE lyric_scan_items SET status = 'running', attempts = attempts + 1, updated_at = ? WHERE id = ?",
                    params![now, item_id],
                )?;
            }
            Ok(row)
        })
        .ok()
        .flatten();

    let Some((item_id, batch_id, track_id, options_raw, _attempts)) = claimed else {
        return false;
    };

    let opts = parse_json_value(Some(options_raw), json!({}));
    let providers: Vec<String> = opts
        .get("providers")
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default();
    let interval_secs = opts
        .get("interval_seconds")
        .and_then(Value::as_u64)
        .unwrap_or(2);
    let src_opt = if providers.is_empty() {
        None
    } else {
        Some(providers.as_slice())
    };

    let outcome =
        run_track_lyric_lookup(state, &track_id, src_opt, Some(interval_secs * 1000)).await;
    let done_at = now_unix();

    let _ = state.db.write(|conn| {
        match outcome {
            Ok((job_id, cand_ids)) => {
                if let Some(best_id) = cand_ids.first() {
                    let norm_raw: Option<String> = conn
                        .query_row(
                            "SELECT normalized FROM lyric_candidates WHERE id = ?",
                            params![best_id],
                            |r| r.get(0),
                        )
                        .optional()?;
                    let q = norm_raw
                        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
                        .map(|v| lyric_quality(&v));
                    conn.execute(
                        "UPDATE lyric_scan_items
                         SET status = 'matched', job_id = ?, candidate_id = ?, quality = ?, error = NULL, updated_at = ?
                         WHERE id = ?",
                        params![
                            job_id,
                            best_id,
                            q.map(|v| v.to_string()),
                            done_at,
                            item_id
                        ],
                    )?;
                } else {
                    conn.execute(
                        "UPDATE lyric_scan_items
                         SET status = 'not_found', job_id = ?, error = NULL, updated_at = ?
                         WHERE id = ?",
                        params![job_id, done_at, item_id],
                    )?;
                }
            }
            Err(err) => {
                conn.execute(
                    "UPDATE lyric_scan_items
                     SET status = 'failed', error = ?, updated_at = ?
                     WHERE id = ?",
                    params![err.detail(), done_at, item_id],
                )?;
            }
        }
        // Complete batch if no queued/running items remain.
        let pending: i64 = conn.query_row(
            "SELECT COUNT(*) FROM lyric_scan_items WHERE batch_id = ? AND status IN ('queued', 'running')",
            params![batch_id],
            |r| r.get(0),
        )?;
        if pending == 0 {
            conn.execute(
                "UPDATE lyric_scan_batches SET status = 'completed', updated_at = ?
                 WHERE id = ? AND status = 'running'",
                params![done_at, batch_id],
            )?;
        }
        Ok(())
    });

    true
}

pub fn spawn_lyric_scan_worker(state: AppState) {
    // Re-queue items left in `running` state after an unclean restart.
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE lyric_scan_items SET status = 'queued' WHERE status = 'running'",
            [],
        )?;
        Ok(())
    });

    let mut rx = state.shutdown.subscribe();
    tokio::spawn(async move {
        loop {
            if *rx.borrow() {
                break;
            }
            if process_next_lyric_scan_item(&state).await {
                continue;
            }
            tokio::select! {
                _ = rx.changed() => {
                    if *rx.borrow() { break; }
                }
                _ = tokio::time::sleep(Duration::from_millis(500)) => {}
            }
        }
    });
}

// ---------------------------------------------------------------------------
// Online Lyrics & Lyric Candidate Apply Routes
// ---------------------------------------------------------------------------

async fn get_online_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.read(|conn| {
        let exists: Option<String> = conn
            .query_row("SELECT id FROM tracks WHERE id = ?", params![track_id], |r| {
                r.get(0)
            })
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        let jobs: Vec<Value> = {
            let mut stmt = conn.prepare(
                "SELECT id, status, error, warnings, created_at, updated_at
                 FROM lyric_lookup_jobs
                 WHERE track_id = ?
                 ORDER BY created_at DESC
                 LIMIT 20",
            )?;
            let rows = stmt.query_map(params![track_id], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "status": r.get::<_, String>(1)?,
                    "error": r.get::<_, Option<String>>(2)?,
                    "warnings": parse_json_value(r.get(3)?, json!([])),
                    "created_at": r.get::<_, f64>(4)?,
                    "updated_at": r.get::<_, f64>(5)?,
                }))
            })?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        let candidates: Vec<Value> = {
            let mut stmt = conn.prepare(
                "SELECT id, job_id, plugin_id, source_id, source_url, match, normalized, lyrics_version, created_at
                 FROM lyric_candidates
                 WHERE track_id = ?
                 ORDER BY created_at DESC
                 LIMIT 50",
            )?;
            let rows = stmt.query_map(params![track_id], |r| {
                let norm = parse_json_value(r.get(6)?, json!({ "kind": "none", "lines": [] }));
                let qual = lyric_quality(&norm);
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "job_id": r.get::<_, String>(1)?,
                    "plugin_id": r.get::<_, String>(2)?,
                    "source_id": r.get::<_, String>(3)?,
                    "source_url": r.get::<_, String>(4)?,
                    "match": parse_json_value(r.get(5)?, json!({})),
                    "normalized": norm,
                    "quality": qual,
                    "lyrics_version": r.get::<_, i64>(7)?,
                    "created_at": r.get::<_, f64>(8)?,
                }))
            })?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        let selected: Option<String> = conn
            .query_row(
                "SELECT selected_candidate FROM track_lyrics WHERE track_id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        Ok(Json(json!({
            "track_id": track_id,
            "jobs": jobs,
            "candidates": candidates,
            "selected": parse_json_value(selected, Value::Null),
        })))
    })
}

async fn query_online_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
    body: Option<Json<OnlineLyricQueryBody>>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let plugin_ids = body.and_then(|b| b.0.plugin_ids);
    let (job_id, cand_ids) =
        run_track_lyric_lookup(&state, &track_id, plugin_ids.as_deref(), None).await?;
    Ok(Json(json!({
        "ok": true,
        "job_id": job_id,
        "track_id": track_id,
        "candidate_count": cand_ids.len(),
        "candidate_ids": cand_ids,
    })))
}

async fn apply_lyric_candidate(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    body: Option<Json<ApplyCandidateBody>>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    let offset_ms = body.as_ref().and_then(|b| b.offset_ms).unwrap_or(0);
    let expected_ver = body.as_ref().and_then(|b| b.expected_version.or(b.version));

    let res = state.db.write(|conn| {
        let row: Option<(String, String, String, String)> = conn
            .query_row(
                "SELECT track_id, plugin_id, source_id, normalized
                 FROM lyric_candidates WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let (track_id, plugin_id, source_id, norm_raw) =
            row.ok_or_else(|| ApiError::not_found("lyric_candidate_not_found"))?;

        let cur_ver: Option<i64> = conn
            .query_row(
                "SELECT version FROM track_lyrics WHERE track_id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?;
        if let (Some(exp), Some(cur)) = (expected_ver, cur_ver) {
            if exp != cur {
                return Err(ApiError::conflict("lyrics_version_conflict"));
            }
        }

        let norm = parse_json_value(
            Some(norm_raw.clone()),
            json!({ "kind": "none", "lines": [] }),
        );
        let text = bundle_to_text(&norm);
        let selection = json!({
            "id": identity,
            "plugin_id": plugin_id,
            "source_id": source_id,
            "offset_ms": offset_ms,
        })
        .to_string();

        conn.execute(
            "INSERT INTO track_lyrics(track_id, text, version, selected_candidate, portable_bundle)
             VALUES(?, ?, 1, ?, ?)
             ON CONFLICT(track_id) DO UPDATE SET
               text = excluded.text,
               selected_candidate = excluded.selected_candidate,
               portable_bundle = excluded.portable_bundle,
               version = track_lyrics.version + 1",
            params![track_id, text, selection, norm_raw],
        )?;
        let version: i64 = conn.query_row(
            "SELECT version FROM track_lyrics WHERE track_id = ?",
            params![track_id],
            |r| r.get(0),
        )?;
        Ok(json!({
            "ok": true,
            "track_id": track_id,
            "candidate_id": identity,
            "version": version,
            "offset_ms": offset_ms,
            "quality": lyric_quality(&norm),
        }))
    })?;
    Ok(Json(res))
}

// ---------------------------------------------------------------------------
// Lyric Scan Settings, Batches, Control & Locks
// ---------------------------------------------------------------------------

fn read_settings_value(state: &AppState) -> ApiResult<Value> {
    state.db.write(|conn| {
        ensure_lyric_scan_settings_row(conn)?;
        let (profile, low, medium, high, version): (String, i64, i64, i64, i64) = conn.query_row(
            "SELECT default_profile, low_seconds, medium_seconds, high_seconds, version
             FROM lyric_scan_settings WHERE id = 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )?;
        Ok(json!({
            "default_profile": profile,
            "low_seconds": low,
            "medium_seconds": medium,
            "high_seconds": high,
            "version": version,
        }))
    })
}

async fn read_settings(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    Ok(Json(read_settings_value(&state)?))
}

async fn save_settings(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanSettingsBody>,
) -> ApiResult<Json<Value>> {
    user.require_owner()?;
    if let Some(ref p) = body.default_profile {
        if !matches!(p.as_str(), "low" | "medium" | "high") {
            return Err(ApiError::unprocessable("invalid_profile"));
        }
    }
    state.db.write(|conn| {
        ensure_lyric_scan_settings_row(conn)?;
        let (cur_profile, cur_low, cur_med, cur_high, cur_ver): (String, i64, i64, i64, i64) = conn
            .query_row(
                "SELECT default_profile, low_seconds, medium_seconds, high_seconds, version
                 FROM lyric_scan_settings WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )?;
        if let Some(expected) = body.version {
            if expected != cur_ver {
                return Err(ApiError::conflict("lyric_scan_settings_conflict"));
            }
        }
        let next_profile = body.default_profile.unwrap_or(cur_profile);
        let next_low = body.low_seconds.unwrap_or(cur_low).clamp(1, 300);
        let next_med = body.medium_seconds.unwrap_or(cur_med).clamp(1, 300);
        let next_high = body.high_seconds.unwrap_or(cur_high).clamp(1, 300);
        conn.execute(
            "UPDATE lyric_scan_settings
             SET default_profile = ?, low_seconds = ?, medium_seconds = ?, high_seconds = ?, version = version + 1
             WHERE id = 1",
            params![next_profile, next_low, next_med, next_high],
        )?;
        Ok(())
    })?;
    Ok(Json(read_settings_value(&state)?))
}

async fn list_sources(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let mut sources = vec![
        json!({ "id": "lrclib", "name": "LRCLIB", "enabled": true, "kind": "builtin", "supports_synced": true }),
    ];
    let plugin_rows = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT plugin_id, enabled, lyrics_enabled, priority
             FROM source_plugin_settings
             WHERE lyrics_enabled = 1
             ORDER BY priority ASC, plugin_id ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "name": r.get::<_, String>(0)?,
                "enabled": r.get::<_, i64>(1)? != 0,
                "lyrics_enabled": r.get::<_, i64>(2)? != 0,
                "priority": r.get::<_, i64>(3)?,
                "kind": "plugin",
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    sources.extend(plugin_rows);
    Ok(Json(json!({ "items": sources, "sources": sources })))
}

async fn list_batches(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let limit = query.limit.unwrap_or(50).clamp(1, 200) as i64;
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, library_id, options, status, total, created_at, updated_at
             FROM lyric_scan_batches
             WHERE (?1 IS NULL OR library_id = ?1)
             ORDER BY created_at DESC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![query.library_id, limit], |r| {
            Ok(json!({
                "id": r.get::<_, String>(0)?,
                "library_id": r.get::<_, String>(1)?,
                "options": parse_json_value(r.get(2)?, json!({})),
                "status": r.get::<_, String>(3)?,
                "total": r.get::<_, i64>(4)?,
                "created_at": r.get::<_, f64>(5)?,
                "updated_at": r.get::<_, f64>(6)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(json!({ "items": items })))
}

fn select_target_tracks(
    state: &AppState,
    body: &LyricScanCreateBody,
) -> ApiResult<(String, Vec<(String, String)>)> {
    state.db.read(|conn| {
        let library_id = match body.library_id.clone() {
            Some(id) => id,
            None => conn
                .query_row("SELECT id FROM libraries ORDER BY id LIMIT 1", [], |r| {
                    r.get::<_, String>(0)
                })
                .optional()?
                .ok_or_else(|| ApiError::not_found("library_not_found"))?,
        };
        let overwrite = body.overwrite.unwrap_or(false);
        let mut stmt = conn.prepare(
            "SELECT t.id, t.title
             FROM tracks t
             LEFT JOIN lyric_locks ll ON ll.track_id = t.id
             LEFT JOIN track_lyrics tl ON tl.track_id = t.id
             WHERE t.library_id = ?1
               AND t.status = 'available'
               AND COALESCE(ll.locked, 0) = 0
               AND (?2 = 1 OR tl.text IS NULL OR TRIM(tl.text) = '')
             ORDER BY t.title ASC",
        )?;
        let all_rows: Vec<(String, String)> = stmt
            .query_map(params![library_id, i64::from(overwrite)], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })?
            .collect::<Result<_, _>>()?;
        let filtered = if let Some(ref ids) = body.track_ids {
            all_rows
                .into_iter()
                .filter(|(id, _)| ids.contains(id))
                .collect()
        } else {
            all_rows
        };
        Ok((library_id, filtered))
    })
}

async fn preview_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanCreateBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (library_id, tracks) = select_target_tracks(&state, &body)?;
    Ok(Json(json!({
        "library_id": library_id,
        "total": tracks.len(),
        "sample": tracks
            .iter()
            .take(20)
            .map(|(id, title)| json!({ "track_id": id, "title": title }))
            .collect::<Vec<_>>(),
    })))
}

async fn create_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<LyricScanCreateBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let (library_id, tracks) = select_target_tracks(&state, &body)?;
    let batch_id = uuid::Uuid::new_v4().to_string();
    let now = now_unix();
    let providers = body.providers.or(body.plugin_ids).unwrap_or_default();
    let options = json!({
        "scope": body.scope.unwrap_or_else(|| "missing".to_string()),
        "profile": body.profile.or(body.rate_profile).unwrap_or_else(|| "low".to_string()),
        "interval_seconds": body.interval_seconds.unwrap_or(2).clamp(1, 120),
        "overwrite": body.overwrite.unwrap_or(false),
        "providers": providers,
    });
    let total = tracks.len() as i64;
    let status = if total == 0 { "completed" } else { "queued" };

    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO lyric_scan_batches(id, library_id, options, status, total, created_at, updated_at)
             VALUES(?, ?, ?, ?, ?, ?, ?)",
            params![
                batch_id,
                library_id,
                serde_json::to_string(&options).unwrap_or_else(|_| "{}".to_string()),
                status,
                total,
                now,
                now
            ],
        )?;
        for (track_id, title) in &tracks {
            let item_id = uuid::Uuid::new_v4().to_string();
            conn.execute(
                "INSERT INTO lyric_scan_items(id, batch_id, track_id, title, status, updated_at)
                 VALUES(?, ?, ?, ?, 'queued', ?)",
                params![item_id, batch_id, track_id, title, now],
            )?;
        }
        Ok(())
    })?;

    Ok(Json(json!({
        "id": batch_id,
        "library_id": library_id,
        "options": options,
        "status": status,
        "total": total,
        "created_at": now,
        "updated_at": now,
    })))
}

async fn read_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    state.db.read(|conn| {
        let batch = conn
            .query_row(
                "SELECT id, library_id, options, status, total, created_at, updated_at
                 FROM lyric_scan_batches WHERE id = ?",
                params![identity],
                |r| {
                    Ok(json!({
                        "id": r.get::<_, String>(0)?,
                        "library_id": r.get::<_, String>(1)?,
                        "options": parse_json_value(r.get(2)?, json!({})),
                        "status": r.get::<_, String>(3)?,
                        "total": r.get::<_, i64>(4)?,
                        "created_at": r.get::<_, f64>(5)?,
                        "updated_at": r.get::<_, f64>(6)?,
                    }))
                },
            )
            .optional()?
            .ok_or_else(|| ApiError::not_found("lyric_scan_not_found"))?;
        let mut stmt = conn.prepare(
            "SELECT id, track_id, title, status, candidate_id, quality, error, applied_version, updated_at
             FROM lyric_scan_items
             WHERE batch_id = ?
             ORDER BY title ASC",
        )?;
        let items: Vec<Value> = stmt
            .query_map(params![identity], |r| {
                Ok(json!({
                    "id": r.get::<_, String>(0)?,
                    "track_id": r.get::<_, String>(1)?,
                    "title": r.get::<_, String>(2)?,
                    "status": r.get::<_, String>(3)?,
                    "candidate_id": r.get::<_, Option<String>>(4)?,
                    "quality": r.get::<_, Option<String>>(5)?,
                    "error": r.get::<_, Option<String>>(6)?,
                    "applied_version": r.get::<_, Option<i64>>(7)?,
                    "updated_at": r.get::<_, f64>(8)?,
                }))
            })?
            .collect::<Result<_, _>>()?;
        let mut out = batch;
        out["items"] = Value::Array(items);
        Ok(Json(out))
    })
}

async fn apply_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    body: Option<Json<LyricScanApplyBody>>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let filter_ids = body.and_then(|b| b.0.item_ids);
    let applied = state.db.write(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, track_id, candidate_id
             FROM lyric_scan_items
             WHERE batch_id = ? AND candidate_id IS NOT NULL AND status IN ('matched','ready')",
        )?;
        let rows: Vec<(String, String, String)> = stmt
            .query_map(params![identity], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .collect::<Result<_, _>>()?;
        let mut count = 0i64;
        for (item_id, track_id, cand_id) in rows {
            if let Some(ref ids) = filter_ids {
                if !ids.contains(&item_id) {
                    continue;
                }
            }
            let cand_text: Option<String> = conn
                .query_row(
                    "SELECT normalized FROM lyric_candidates WHERE id = ?",
                    params![cand_id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(norm_raw) = cand_text {
                let norm = parse_json_value(Some(norm_raw.clone()), json!({ "kind": "none", "lines": [] }));
                let text = bundle_to_text(&norm);
                let prev: Option<String> = conn
                    .query_row(
                        "SELECT text FROM track_lyrics WHERE track_id = ?",
                        params![track_id],
                        |r| r.get(0),
                    )
                    .optional()?
                    .flatten();
                conn.execute(
                    "INSERT INTO track_lyrics(track_id, text, version, selected_candidate, portable_bundle)
                     VALUES(?, ?, 1, ?, ?)
                     ON CONFLICT(track_id) DO UPDATE SET
                       text = excluded.text,
                       selected_candidate = excluded.selected_candidate,
                       portable_bundle = excluded.portable_bundle,
                       version = track_lyrics.version + 1",
                    params![track_id, text, json!({ "id": cand_id, "offset_ms": 0 }).to_string(), norm_raw],
                )?;
                let ver: i64 = conn.query_row(
                    "SELECT version FROM track_lyrics WHERE track_id = ?",
                    params![track_id],
                    |r| r.get(0),
                )?;
                conn.execute(
                    "UPDATE lyric_scan_items SET status = 'applied', previous = ?, applied_version = ?, updated_at = ? WHERE id = ?",
                    params![prev, ver, now, item_id],
                )?;
                count += 1;
            }
        }
        Ok(count)
    })?;
    Ok(Json(json!({ "ok": true, "applied": applied })))
}

async fn control_batch(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
    Json(body): Json<LyricScanControlBody>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    let next_status = match body.action.as_str() {
        "pause" => "paused",
        "resume" => "queued",
        "cancel" => "cancelled",
        "retry_failed" => "queued",
        _ => return Err(ApiError::unprocessable("invalid_action")),
    };
    state.db.write(|conn| {
        if body.action == "retry_failed" {
            conn.execute(
                "UPDATE lyric_scan_items SET status = 'queued', error = NULL, updated_at = ?
                 WHERE batch_id = ? AND status = 'failed'",
                params![now, identity],
            )?;
        }
        let changed = conn.execute(
            "UPDATE lyric_scan_batches SET status = ?, updated_at = ? WHERE id = ?",
            params![next_status, now, identity],
        )?;
        if changed == 0 {
            return Err(ApiError::not_found("lyric_scan_not_found"));
        }
        Ok(())
    })?;
    Ok(Json(json!({ "id": identity, "status": next_status })))
}

async fn restore_item(
    State(state): State<AppState>,
    user: AuthUser,
    Path(identity): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_librarian()?;
    let now = now_unix();
    state.db.write(|conn| {
        let row: Option<(String, Option<String>)> = conn
            .query_row(
                "SELECT track_id, previous FROM lyric_scan_items WHERE id = ?",
                params![identity],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (track_id, previous) =
            row.ok_or_else(|| ApiError::not_found("lyric_scan_item_not_found"))?;
        conn.execute(
            "INSERT INTO track_lyrics(track_id, text, version)
             VALUES(?, ?, 1)
             ON CONFLICT(track_id) DO UPDATE SET
               text = excluded.text,
               version = track_lyrics.version + 1",
            params![track_id, previous],
        )?;
        conn.execute(
            "UPDATE lyric_scan_items SET status = 'restored', updated_at = ? WHERE id = ?",
            params![now, identity],
        )?;
        Ok(Json(
            json!({ "id": identity, "track_id": track_id, "status": "restored" }),
        ))
    })
}

async fn read_lock(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.read(|conn| {
        let row: Option<(i64, i64)> = conn
            .query_row(
                "SELECT locked, version FROM lyric_locks WHERE track_id = ?",
                params![track_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let (locked, version) = row.unwrap_or((0, 1));
        Ok(Json(json!({
            "track_id": track_id,
            "locked": locked != 0,
            "version": version,
        })))
    })
}

async fn save_lock(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
    Json(body): Json<LyricLockBody>,
) -> ApiResult<Json<Value>> {
    user.require_editor()?;
    state.db.write(|conn| {
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM tracks WHERE id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::not_found("track_not_found"));
        }
        let current: Option<i64> = conn
            .query_row(
                "SELECT version FROM lyric_locks WHERE track_id = ?",
                params![track_id],
                |r| r.get(0),
            )
            .optional()?;
        if let (Some(expected), Some(cur)) = (body.version, current) {
            if expected != cur {
                return Err(ApiError::conflict("lyric_lock_version_conflict"));
            }
        }
        conn.execute(
            "INSERT INTO lyric_locks(track_id, locked, version)
             VALUES(?, ?, 1)
             ON CONFLICT(track_id) DO UPDATE SET
               locked = excluded.locked,
               version = lyric_locks.version + 1",
            params![track_id, i64::from(body.locked)],
        )?;
        let (locked, version): (i64, i64) = conn.query_row(
            "SELECT locked, version FROM lyric_locks WHERE track_id = ?",
            params![track_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        Ok(Json(json!({
            "track_id": track_id,
            "locked": locked != 0,
            "version": version,
        })))
    })
}

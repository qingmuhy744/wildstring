//! `GET /api/v1/tracks/{track_id}/lyrics` (`library/api.py::lyrics` + `library/lyrics.py`).
//!
//! Matches Python's `response_model=Lyrics, response_model_exclude_unset=True` shape:
//! - Base keys always present: `kind`, `source`, `lines`.
//! - Optional keys (`source_id`, `source_url`, `offset_ms`, `format`, `layers`) appear only
//!   when the source sets them.
//! - Response always carries `Cache-Control: private, no-store`.

use std::collections::BTreeMap;
use std::path::Path;

use axum::{
    extract::{Path as AxumPath, State},
    http::{header, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use regex::Regex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use std::sync::LazyLock;

use ws_core::{
    auth::AuthUser,
    error::{ApiError, ApiResult},
    state::AppState,
};

const MAX_TEXT_BYTES: usize = 512 * 1024;
const MAX_LINES: usize = 5000;

static RE_TIMESTAMP: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\[(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?\]").unwrap());
static RE_META: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^\[[a-zA-Z][a-zA-Z0-9_]*:.*\]$").unwrap());
static RE_OFFSET: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)\[offset:([+-]?\d{1,8})\]").unwrap());
static RE_WORD_TIME: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"<\d{1,4}:[0-5]\d(?:[.:]\d{1,3})?>").unwrap());

fn no_lyrics() -> Value {
    json!({
        "kind": "none",
        "source": Value::Null,
        "lines": [],
    })
}

fn synced_lines(entries: Vec<(i64, String)>, source: &str) -> Value {
    let total_bytes: usize = entries.iter().take(MAX_LINES).map(|(_, t)| t.len()).sum();
    if total_bytes > MAX_TEXT_BYTES {
        return no_lyrics();
    }
    let mut grouped: BTreeMap<i64, Vec<String>> = BTreeMap::new();
    for (ts, text) in entries.into_iter().take(MAX_LINES) {
        let key = ts.max(0);
        let list = grouped.entry(key).or_default();
        if !list.contains(&text) {
            list.push(text);
        }
    }
    let lines: Vec<Value> = grouped
        .into_iter()
        .map(|(time_ms, texts)| json!({ "time_ms": time_ms, "text": texts.join("\n") }))
        .collect();
    json!({
        "kind": "synced",
        "source": source,
        "lines": lines,
    })
}

/// Port of Python `library/lyrics.py::parse_lyrics`.
pub fn parse_lyrics(text: &str, source: &str) -> Value {
    if text.len() > MAX_TEXT_BYTES {
        return no_lyrics();
    }
    let offset: i64 = RE_OFFSET
        .captures_iter(text)
        .last()
        .and_then(|c| c.get(1))
        .and_then(|m| m.as_str().parse().ok())
        .unwrap_or(0);

    let mut entries: Vec<(i64, String)> = Vec::new();
    let mut plain: Vec<Value> = Vec::new();

    for raw_line in text.lines().take(MAX_LINES) {
        let line = raw_line.trim().trim_start_matches('\u{feff}');
        if line.is_empty() {
            continue;
        }
        let matches: Vec<_> = RE_TIMESTAMP.captures_iter(line).collect();
        if !matches.is_empty() {
            let stripped = RE_TIMESTAMP.replace_all(line, "");
            let body = RE_WORD_TIME.replace_all(&stripped, "").trim().to_string();
            for cap in matches {
                let min: i64 = cap[1].parse().unwrap_or(0);
                let sec: i64 = cap[2].parse().unwrap_or(0);
                let frac_raw = cap.get(3).map(|m| m.as_str()).unwrap_or("0");
                let mut frac_padded = frac_raw.to_string();
                while frac_padded.len() < 3 {
                    frac_padded.push('0');
                }
                let frac: i64 = frac_padded[..3].parse().unwrap_or(0);
                let ms = (min * 60 + sec) * 1000 + frac;
                // LRC positive offset advances lyric display.
                entries.push((ms - offset, body.clone()));
                if entries.len() >= MAX_LINES {
                    break;
                }
            }
        } else if !RE_META.is_match(line) {
            plain.push(json!({ "time_ms": Value::Null, "text": line }));
        }
        if entries.len() >= MAX_LINES {
            break;
        }
    }

    if !entries.is_empty() {
        return synced_lines(entries, source);
    }
    if !plain.is_empty() {
        json!({
            "kind": "plain",
            "source": source,
            "lines": plain,
        })
    } else {
        no_lyrics()
    }
}

fn shift_bundle_offsets(value: &mut Value, offset: i64) {
    if offset == 0 {
        return;
    }
    let shift_lines = |arr: &mut Vec<Value>| {
        for line in arr.iter_mut() {
            if let Some(obj) = line.as_object_mut() {
                if let Some(t) = obj.get("time_ms").and_then(Value::as_i64) {
                    obj.insert("time_ms".to_string(), json!((t + offset).max(0)));
                }
                if let Some(e) = obj.get("end_ms").and_then(Value::as_i64) {
                    obj.insert("end_ms".to_string(), json!((e + offset).max(0)));
                }
                if let Some(words) = obj.get_mut("words").and_then(Value::as_array_mut) {
                    for word in words.iter_mut() {
                        if let Some(wobj) = word.as_object_mut() {
                            if let Some(s) = wobj.get("start_ms").and_then(Value::as_i64) {
                                wobj.insert("start_ms".to_string(), json!((s + offset).max(0)));
                            }
                            if let Some(e) = wobj.get("end_ms").and_then(Value::as_i64) {
                                wobj.insert("end_ms".to_string(), json!((e + offset).max(0)));
                            }
                        }
                    }
                }
            }
        }
    };
    if let Some(lines) = value.get_mut("lines").and_then(Value::as_array_mut) {
        shift_lines(lines);
    }
    if let Some(layers) = value.get_mut("layers").and_then(Value::as_object_mut) {
        for layer in layers.values_mut() {
            if let Some(arr) = layer.as_array_mut() {
                shift_lines(arr);
            }
        }
    }
}

/// Pair timed language layers (`translation`, `romanization`) within 250ms, matching Python
/// `library/online_lyrics.py::display_lyrics`.
fn display_lyrics(mut value: Value) -> Value {
    let Some(lines) = value.get("lines").and_then(Value::as_array).cloned() else {
        return value;
    };
    let mut timed: Vec<(i64, usize)> = lines
        .iter()
        .enumerate()
        .filter_map(|(idx, l)| l.get("time_ms").and_then(Value::as_i64).map(|t| (t, idx)))
        .collect();
    timed.sort_by_key(|&(t, idx)| (t, idx));

    let mut out_lines: Vec<Value> = lines;
    for field in ["translation", "romanization"] {
        for line in &mut out_lines {
            if let Some(obj) = line.as_object_mut() {
                obj.remove(field);
            }
        }
        let Some(extras) = value
            .get("layers")
            .and_then(|l| l.get(field))
            .and_then(Value::as_array)
        else {
            continue;
        };
        let mut grouped: BTreeMap<usize, Vec<String>> = BTreeMap::new();
        for extra in extras {
            let Some(at) = extra.get("time_ms").and_then(Value::as_i64) else {
                continue;
            };
            let text = extra
                .get("text")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("");
            if text.is_empty() || timed.is_empty() {
                continue;
            }
            let pos = timed.partition_point(|&(t, _)| t < at);
            let start = pos.saturating_sub(1);
            let end = (pos + 1).min(timed.len());
            let Some(&(best_t, best_idx)) = timed[start..end]
                .iter()
                .min_by_key(|&&(t, _)| (t - at).abs())
            else {
                continue;
            };
            if (best_t - at).abs() > 250 {
                continue;
            }
            let main_text = out_lines[best_idx]
                .get("text")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("");
            if text == main_text {
                continue;
            }
            let list = grouped.entry(best_idx).or_default();
            if !list.iter().any(|s| s == text) {
                list.push(text.to_string());
            }
        }
        for (idx, texts) in grouped {
            if let Some(obj) = out_lines[idx].as_object_mut() {
                obj.insert(field.to_string(), json!(texts.join("\n")));
            }
        }
    }
    if let Some(obj) = value.as_object_mut() {
        obj.insert("lines".to_string(), Value::Array(out_lines));
    }
    value
}

fn filter_lyrics_model(raw: Value) -> Value {
    let kind = raw
        .get("kind")
        .and_then(Value::as_str)
        .filter(|k| matches!(*k, "none" | "plain" | "synced"))
        .unwrap_or("none");
    let source = raw.get("source").cloned().unwrap_or(Value::Null);
    let lines = raw
        .get("lines")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut obj = serde_json::Map::new();
    obj.insert("kind".to_string(), json!(kind));
    obj.insert("source".to_string(), source);
    obj.insert("lines".to_string(), Value::Array(lines));
    for key in ["source_id", "source_url", "offset_ms", "format", "layers"] {
        if let Some(val) = raw.get(key) {
            obj.insert(key.to_string(), val.clone());
        }
    }
    Value::Object(obj)
}

fn selected_lyrics(conn: &Connection, selection_raw: &str) -> Option<Value> {
    let selection: Value = serde_json::from_str(selection_raw).ok()?;
    let id = selection.get("id").and_then(Value::as_str)?;
    let offset_ms = selection
        .get("offset_ms")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let row: Option<(String, String, String)> = conn
        .prepare_cached(
            "SELECT normalized, source_id, source_url FROM lyric_candidates WHERE id = ?1",
        )
        .ok()?
        .query_row(params![id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .optional()
        .ok()?;
    let (normalized_raw, source_id, source_url) = row?;
    let normalized: Value = serde_json::from_str(&normalized_raw).ok()?;
    let mut result = display_lyrics(normalized);
    shift_bundle_offsets(&mut result, offset_ms);
    if let Some(obj) = result.as_object_mut() {
        obj.insert("source_id".to_string(), json!(source_id));
        obj.insert("source_url".to_string(), json!(source_url));
        obj.insert("offset_ms".to_string(), json!(offset_ms));
    }
    Some(filter_lyrics_model(result))
}

fn read_sidecar_text(root: &Path, rel_path: &str, exts: &[&str], source: &str) -> Option<Value> {
    let rel = Path::new(rel_path);
    let stem = rel.file_stem()?.to_str()?;
    let parent = root.join(rel.parent().unwrap_or(Path::new("")));
    let entries = std::fs::read_dir(&parent).ok()?;
    let mut candidates: Vec<(usize, String)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if !entry.file_type().ok().is_some_and(|ft| ft.is_file()) {
            continue;
        }
        let lower = name.to_lowercase();
        for (idx, ext) in exts.iter().enumerate() {
            let expected = format!("{}{}", stem.to_lowercase(), ext);
            if lower == expected {
                candidates.push((idx, name.clone()));
                break;
            }
        }
    }
    candidates.sort();
    for (_, name) in candidates {
        let path = parent.join(name);
        let meta = std::fs::metadata(&path).ok()?;
        if meta.len() > MAX_TEXT_BYTES as u64 {
            continue;
        }
        let bytes = std::fs::read(&path).ok()?;
        if bytes.contains(&0) {
            continue;
        }
        let text = String::from_utf8(bytes).ok()?;
        let parsed = parse_lyrics(text.trim_start_matches('\u{feff}'), source);
        if parsed.get("kind").and_then(Value::as_str) != Some("none") {
            return Some(parsed);
        }
    }
    None
}

/// `GET /api/v1/tracks/{track_id}/lyrics`
pub async fn get_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(track_id): AxumPath<String>,
) -> ApiResult<Response> {
    let scope = user.sql_scope();
    let payload = state.db.read_scoped(&scope, |conn| {
        let track_row: Option<(String, String, String, String)> = conn
            .prepare_cached(
                "SELECT t.status, t.path, l.root, l.storage_backend
                 FROM tracks t
                 JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?1 AND library_visible(t.library_id)",
            )?
            .query_row(params![track_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
            })
            .optional()?;
        let Some((status, rel_path, lib_root, storage_backend)) = track_row else {
            return Err(ApiError::not_found("track_not_found"));
        };
        if status != "available" {
            return Err(ApiError::conflict("track_unavailable"));
        }

        #[allow(clippy::type_complexity)]
        let row: Option<(
            Option<String>,
            Option<String>,
            Option<String>,
            Option<String>,
        )> = conn
            .prepare_cached(
                "SELECT text, selected_candidate, portable_bundle, remote_text
                 FROM track_lyrics WHERE track_id = ?1",
            )?
            .query_row(params![track_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
            })
            .optional()?;

        if let Some((text, selected_candidate, portable_bundle, remote_text)) = row {
            if let Some(sel) = selected_candidate.as_deref().filter(|s| !s.is_empty()) {
                if let Some(val) = selected_lyrics(conn, sel) {
                    return Ok(val);
                }
            }
            if let Some(bundle_raw) = portable_bundle.as_deref().filter(|s| !s.is_empty()) {
                if let Ok(bundle) = serde_json::from_str::<Value>(bundle_raw) {
                    if bundle.get("lines").is_some() {
                        return Ok(filter_lyrics_model(display_lyrics(bundle)));
                    }
                }
            }
            if let Some(user_text) = text {
                return Ok(parse_lyrics(&user_text, "user"));
            }
            if storage_backend == "gdrive" {
                return Ok(remote_text
                    .as_deref()
                    .filter(|s| !s.is_empty())
                    .map(|t| parse_lyrics(t, "embedded"))
                    .unwrap_or_else(no_lyrics));
            }
        }

        if storage_backend == "gdrive" {
            return Ok(no_lyrics());
        }

        let root = Path::new(&lib_root);
        if let Some(val) = read_sidecar_text(root, &rel_path, &[".lrc", ".lryc"], "sidecar_lrc") {
            return Ok(val);
        }
        if let Some(val) = read_sidecar_text(root, &rel_path, &[".txt"], "sidecar_text") {
            return Ok(val);
        }
        Ok(no_lyrics())
    })?;

    let mut resp = (StatusCode::OK, Json(payload)).into_response();
    resp.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, no-store"),
    );
    Ok(resp)
}

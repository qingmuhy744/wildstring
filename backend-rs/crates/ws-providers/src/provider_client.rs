//! Real metadata & scrobble provider clients (MusicBrainz, Cover Art Archive, AcoustID, Last.fm)
//! with configurable base URLs, `provider_limits` rate limiting, and `provider_cache` support.

use std::collections::BTreeMap;
use std::time::Duration;

use md5::{Digest as Md5Digest, Md5};
use reqwest::header::USER_AGENT;
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use ws_core::{ApiError, ApiResult, AppState};

use crate::common::{normalize_text, now_unix};

pub const DEFAULT_UA: &str = "WildString/0.9.1 (https://github.com/qingmuhy744/wildstring)";

#[derive(Debug, Clone)]
pub struct ProviderEndpoints {
    pub musicbrainz: String,
    pub caa: String,
    pub acoustid: String,
    pub lastfm: String,
    pub lastfm_auth: String,
    pub lrclib: String,
}

impl ProviderEndpoints {
    pub fn from_env() -> Self {
        let env_or = |key: &str, default: &str| {
            std::env::var(key)
                .ok()
                .map(|s| s.trim().trim_end_matches('/').to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| default.to_string())
        };
        Self {
            musicbrainz: env_or(
                "WILDSTRING_MUSICBRAINZ_BASE_URL",
                "https://musicbrainz.org/ws/2",
            ),
            caa: env_or("WILDSTRING_CAA_BASE_URL", "https://coverartarchive.org"),
            acoustid: env_or(
                "WILDSTRING_ACOUSTID_BASE_URL",
                "https://api.acoustid.org/v2",
            ),
            lastfm: env_or(
                "WILDSTRING_LASTFM_BASE_URL",
                "https://ws.audioscrobbler.com/2.0",
            ),
            lastfm_auth: env_or("WILDSTRING_LASTFM_AUTH_URL", "https://www.last.fm/api/auth"),
            lrclib: env_or("WILDSTRING_LRCLIB_BASE_URL", "https://lrclib.net/api"),
        }
    }
}

/// Compute Last.fm legacy MD5 `api_sig` per https://www.last.fm/api/authspec.
pub fn lastfm_signature(params: &BTreeMap<String, String>, secret: &str) -> String {
    let mut raw = String::new();
    for (k, v) in params {
        if k == "format" || k == "callback" {
            continue;
        }
        raw.push_str(k);
        raw.push_str(v);
    }
    raw.push_str(secret);
    let digest = Md5::digest(raw.as_bytes());
    hex::encode(digest)
}

pub fn provider_min_interval_secs(provider: &str) -> f64 {
    match provider {
        "musicbrainz" => 1.1,
        "lastfm" => 0.25,
        "acoustid" => 0.35,
        "caa" => 0.25,
        "lrclib" => 0.4,
        _ => 0.5,
    }
}

/// Wait until the provider's minimum rate-limit interval recorded in `provider_limits` has elapsed.
pub async fn wait_provider_limit(state: &AppState, provider: &str) {
    wait_provider_limit_with_interval(state, provider, provider_min_interval_secs(provider)).await;
}

pub async fn wait_provider_limit_with_interval(state: &AppState, provider: &str, interval: f64) {
    let p = provider.to_string();
    let sleep_secs = state
        .db
        .write(|conn| {
            let now = now_unix();
            let last: Option<f64> = conn
                .query_row(
                    "SELECT called_at FROM provider_limits WHERE provider = ?",
                    params![p],
                    |r| r.get(0),
                )
                .optional()?;
            let wait = last.map(|t| (t + interval - now).max(0.0)).unwrap_or(0.0);
            let stamp = now + wait;
            conn.execute(
                "INSERT INTO provider_limits(provider, called_at) VALUES(?, ?)
                 ON CONFLICT(provider) DO UPDATE SET called_at = excluded.called_at",
                params![p, stamp],
            )?;
            Ok(wait)
        })
        .unwrap_or(0.0);
    if sleep_secs > 0.001 {
        tokio::time::sleep(Duration::from_secs_f64(sleep_secs.min(5.0))).await;
    }
}

pub fn read_provider_cache(state: &AppState, provider: &str, cache_key: &str) -> Option<Value> {
    let now = now_unix();
    state
        .db
        .read(|conn| {
            Ok(conn
                .query_row(
                    "SELECT payload FROM provider_cache
                     WHERE provider = ? AND cache_key = ? AND expires_at > ?",
                    params![provider, cache_key, now],
                    |r| r.get::<_, String>(0),
                )
                .optional()?)
        })
        .ok()
        .flatten()
        .and_then(|s| serde_json::from_str(&s).ok())
}

pub fn write_provider_cache(
    state: &AppState,
    provider: &str,
    cache_key: &str,
    payload: &Value,
    ttl_secs: f64,
) {
    let expires = now_unix() + ttl_secs;
    if let Ok(raw) = serde_json::to_string(payload) {
        let _ = state.db.write(|conn| {
            conn.execute(
                "INSERT INTO provider_cache(provider, cache_key, payload, expires_at)
                 VALUES(?, ?, ?, ?)
                 ON CONFLICT(provider, cache_key) DO UPDATE SET
                   payload = excluded.payload,
                   expires_at = excluded.expires_at",
                params![provider, cache_key, raw, expires],
            )?;
            Ok(())
        });
    }
}

#[derive(Debug, Clone)]
pub struct TrackLookupInput {
    pub title: String,
    pub artists: Vec<String>,
    pub album: Option<String>,
    pub duration_ms: Option<i64>,
    pub file_path: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ProviderSuggestionCandidate {
    pub provider: String,
    pub source_url: String,
    pub fields: Value,
    pub cover_url: Option<String>,
    pub match_info: Value,
}

/// Simple token-overlap similarity score in [0.0, 1.0].
pub fn text_similarity(a: &str, b: &str) -> f64 {
    let na = normalize_text(a);
    let nb = normalize_text(b);
    if na.is_empty() || nb.is_empty() {
        return 0.0;
    }
    if na == nb {
        return 1.0;
    }
    if na.contains(&nb) || nb.contains(&na) {
        let min_len = na.chars().count().min(nb.chars().count()) as f64;
        let max_len = na.chars().count().max(nb.chars().count()) as f64;
        return (min_len / max_len).max(0.75);
    }
    let ta: std::collections::HashSet<&str> = na.split_whitespace().collect();
    let tb: std::collections::HashSet<&str> = nb.split_whitespace().collect();
    let inter = ta.intersection(&tb).count() as f64;
    let union = ta.union(&tb).count().max(1) as f64;
    inter / union
}

pub fn score_candidate(
    input: &TrackLookupInput,
    cand_title: &str,
    cand_artists: &[String],
    cand_duration_ms: Option<i64>,
) -> Value {
    let title_s = text_similarity(&input.title, cand_title);
    let in_art = input.artists.join(" ");
    let ca_art = cand_artists.join(" ");
    let artist_s = if !in_art.is_empty() && !ca_art.is_empty() {
        text_similarity(&in_art, &ca_art)
    } else {
        0.0
    };
    let diff = match (input.duration_ms, cand_duration_ms) {
        (Some(a), Some(b)) if a > 0 && b > 0 => Some((a - b).abs()),
        _ => None,
    };
    let dur_s = diff
        .map(|d| (1.0 - (d as f64) / 10_000.0).max(0.0))
        .unwrap_or(0.0);
    let version_flags = [
        "live",
        "现场",
        "demo",
        "remaster",
        "acoustic",
        "unplugged",
        "instrumental",
        "伴奏",
    ];
    let lt = input.title.to_lowercase();
    let ct = cand_title.to_lowercase();
    let version_mismatch = version_flags
        .iter()
        .any(|f| lt.contains(f) != ct.contains(f));
    let raw_score =
        0.45 * title_s + 0.4 * artist_s + if diff.is_some() { 0.15 * dur_s } else { 0.0 };
    let score = if version_mismatch {
        raw_score * 0.5
    } else {
        raw_score
    };
    json!({
        "method": "title_artist_duration",
        "score": (score * 1000.0).round() / 1000.0,
        "version_mismatch": version_mismatch,
        "duration_difference_ms": diff,
        "automatic_match": false,
    })
}

/// Escape Lucene special chars in MusicBrainz queries.
fn mb_escape(s: &str) -> String {
    s.chars()
        .map(|c| if matches!(c, '"' | '\\') { ' ' } else { c })
        .collect::<String>()
        .trim()
        .to_string()
}

/// Query MusicBrainz recording search (+ optional Cover Art Archive cover URL).
pub async fn search_musicbrainz(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    input: &TrackLookupInput,
    include_caa: bool,
) -> ApiResult<Vec<ProviderSuggestionCandidate>> {
    let mut parts = Vec::new();
    if !input.title.trim().is_empty() {
        parts.push(format!("recording:\"{}\"", mb_escape(&input.title)));
    }
    if let Some(artist) = input.artists.first().filter(|a| !a.trim().is_empty()) {
        parts.push(format!("artist:\"{}\"", mb_escape(artist)));
    }
    if let Some(album) = input.album.as_deref().filter(|a| !a.trim().is_empty()) {
        parts.push(format!("release:\"{}\"", mb_escape(album)));
    }
    if parts.is_empty() {
        return Ok(Vec::new());
    }
    let query = parts.join(" AND ");
    let cache_key = format!("mb:{}", crate::common::sha256_hex(query.as_bytes()));
    let body = if let Some(cached) = read_provider_cache(state, "musicbrainz", &cache_key) {
        cached
    } else {
        wait_provider_limit(state, "musicbrainz").await;
        let url = format!("{}/recording", endpoints.musicbrainz);
        let resp = state
            .http
            .get(&url)
            .query(&[("query", query.as_str()), ("fmt", "json"), ("limit", "5")])
            .header(USER_AGENT, DEFAULT_UA)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| ApiError::BadGateway(format!("musicbrainz_unavailable: {e}")))?;
        if !resp.status().is_success() {
            return Err(ApiError::BadGateway(format!(
                "musicbrainz_http_{}",
                resp.status().as_u16()
            )));
        }
        let v: Value = resp
            .json()
            .await
            .map_err(|_| ApiError::BadGateway("musicbrainz_invalid_json".to_string()))?;
        write_provider_cache(state, "musicbrainz", &cache_key, &v, 3600.0);
        v
    };

    let mut out = Vec::new();
    let recordings = body
        .get("recordings")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    for rec in recordings.into_iter().take(5) {
        let rec_id = rec.get("id").and_then(Value::as_str).unwrap_or("");
        let title = rec.get("title").and_then(Value::as_str).unwrap_or("");
        if rec_id.is_empty() || title.is_empty() {
            continue;
        }
        let artists: Vec<String> = rec
            .get("artist-credit")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|item| {
                        item.get("name")
                            .or_else(|| item.get("artist").and_then(|a| a.get("name")))
                            .and_then(Value::as_str)
                            .map(str::to_string)
                    })
                    .collect()
            })
            .unwrap_or_default();
        let duration_ms = rec.get("length").and_then(Value::as_i64);
        let first_release = rec
            .get("releases")
            .and_then(Value::as_array)
            .and_then(|a| a.first());
        let release_id = first_release
            .and_then(|r| r.get("id"))
            .and_then(Value::as_str)
            .map(str::to_string);
        let album = first_release
            .and_then(|r| r.get("title"))
            .and_then(Value::as_str)
            .map(str::to_string);
        let release_date = first_release
            .and_then(|r| r.get("date"))
            .and_then(Value::as_str)
            .map(str::to_string);

        let cover_url = if include_caa {
            if let Some(ref mbid) = release_id {
                fetch_caa_front_url(state, endpoints, mbid)
                    .await
                    .ok()
                    .flatten()
            } else {
                None
            }
        } else {
            None
        };

        let mut fields = json!({
            "title": title,
            "artists": artists,
            "external_ids": {
                "recording": rec_id,
            }
        });
        if let Some(ref a) = album {
            fields["album"] = json!(a);
        }
        if let Some(ref d) = release_date {
            fields["release_date"] = json!(d);
        }
        if let Some(ref rid) = release_id {
            fields["external_ids"]["release"] = json!(rid);
        }
        let match_info = score_candidate(input, title, &artists, duration_ms);
        out.push(ProviderSuggestionCandidate {
            provider: "musicbrainz".to_string(),
            source_url: format!("https://musicbrainz.org/recording/{rec_id}"),
            fields,
            cover_url,
            match_info,
        });
    }
    Ok(out)
}

/// Fetch the front cover URL from Cover Art Archive for a MusicBrainz release MBID.
pub async fn fetch_caa_front_url(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    release_mbid: &str,
) -> ApiResult<Option<String>> {
    if release_mbid.trim().is_empty() {
        return Ok(None);
    }
    let cache_key = format!("caa:{release_mbid}");
    if let Some(cached) = read_provider_cache(state, "caa", &cache_key) {
        return Ok(cached
            .get("front_url")
            .and_then(Value::as_str)
            .map(str::to_string));
    }
    wait_provider_limit(state, "caa").await;
    let url = format!("{}/release/{release_mbid}", endpoints.caa);
    let resp = state
        .http
        .get(&url)
        .header(USER_AGENT, DEFAULT_UA)
        .timeout(Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("caa_unavailable: {e}")))?;
    if resp.status().as_u16() == 404 {
        write_provider_cache(
            state,
            "caa",
            &cache_key,
            &json!({ "front_url": Value::Null }),
            3600.0,
        );
        return Ok(None);
    }
    if !resp.status().is_success() {
        return Ok(None);
    }
    let body: Value = resp
        .json()
        .await
        .map_err(|_| ApiError::BadGateway("caa_invalid_json".to_string()))?;
    let front_url = body
        .get("images")
        .and_then(Value::as_array)
        .and_then(|imgs| {
            imgs.iter()
                .find(|img| img.get("front").and_then(Value::as_bool) == Some(true))
                .or_else(|| imgs.first())
        })
        .and_then(|img| {
            img.get("thumbnails")
                .and_then(|t| t.get("500").or_else(|| t.get("large")))
                .or_else(|| img.get("image"))
                .and_then(Value::as_str)
        })
        .map(str::to_string);
    write_provider_cache(
        state,
        "caa",
        &cache_key,
        &json!({ "front_url": front_url }),
        86400.0,
    );
    Ok(front_url)
}

/// Query AcoustID using an already-computed Chromaprint fingerprint and duration.
pub async fn lookup_acoustid(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    api_key: &str,
    duration_secs: f64,
    fingerprint: &str,
    input: &TrackLookupInput,
) -> ApiResult<Vec<ProviderSuggestionCandidate>> {
    if api_key.trim().is_empty() || fingerprint.trim().is_empty() {
        return Ok(Vec::new());
    }
    wait_provider_limit(state, "acoustid").await;
    let url = format!("{}/lookup", endpoints.acoustid);
    let dur_str = format!("{}", duration_secs.round().max(1.0) as i64);
    let resp = state
        .http
        .post(&url)
        .form(&[
            ("client", api_key),
            ("meta", "recordings releasegroups compress"),
            ("duration", dur_str.as_str()),
            ("fingerprint", fingerprint),
        ])
        .header(USER_AGENT, DEFAULT_UA)
        .timeout(Duration::from_secs(12))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("acoustid_unavailable: {e}")))?;
    if !resp.status().is_success() {
        return Err(ApiError::BadGateway(format!(
            "acoustid_http_{}",
            resp.status().as_u16()
        )));
    }
    let body: Value = resp
        .json()
        .await
        .map_err(|_| ApiError::BadGateway("acoustid_invalid_json".to_string()))?;
    if body.get("status").and_then(Value::as_str) != Some("ok") {
        let code = body
            .get("error")
            .and_then(|e| e.get("code"))
            .and_then(Value::as_i64)
            .unwrap_or(0);
        return Err(ApiError::BadGateway(format!("acoustid_error_{code}")));
    }

    let mut out = Vec::new();
    for res in body
        .get("results")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .take(3)
    {
        let ac_score = res.get("score").and_then(Value::as_f64).unwrap_or(0.0);
        for rec in res
            .get("recordings")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default()
            .into_iter()
            .take(3)
        {
            let rec_id = rec.get("id").and_then(Value::as_str).unwrap_or("");
            let title = rec.get("title").and_then(Value::as_str).unwrap_or("");
            if rec_id.is_empty() || title.is_empty() {
                continue;
            }
            let artists: Vec<String> = rec
                .get("artists")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|a| a.get("name").and_then(Value::as_str).map(str::to_string))
                        .collect()
                })
                .unwrap_or_default();
            let dur_ms = rec
                .get("duration")
                .and_then(Value::as_f64)
                .map(|s| (s * 1000.0) as i64);
            let mut match_info = score_candidate(input, title, &artists, dur_ms);
            match_info["method"] = json!("acoustid");
            match_info["acoustid_score"] = json!((ac_score * 1000.0).round() / 1000.0);
            out.push(ProviderSuggestionCandidate {
                provider: "acoustid".to_string(),
                source_url: format!("https://musicbrainz.org/recording/{rec_id}"),
                fields: json!({
                    "title": title,
                    "artists": artists,
                    "external_ids": { "recording": rec_id }
                }),
                cover_url: None,
                match_info,
            });
        }
    }
    Ok(out)
}

/// Query Last.fm `track.getInfo`.
pub async fn fetch_lastfm_track_info(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    api_key: &str,
    input: &TrackLookupInput,
) -> ApiResult<Vec<ProviderSuggestionCandidate>> {
    if api_key.trim().is_empty() || input.title.trim().is_empty() {
        return Ok(Vec::new());
    }
    let artist = input.artists.first().map(String::as_str).unwrap_or("");
    if artist.trim().is_empty() {
        return Ok(Vec::new());
    }
    let cache_key = format!(
        "lfm:{}",
        crate::common::sha256_hex(format!("{artist}|{0}", input.title).as_bytes())
    );
    let body = if let Some(cached) = read_provider_cache(state, "lastfm", &cache_key) {
        cached
    } else {
        wait_provider_limit(state, "lastfm").await;
        let resp = state
            .http
            .get(&endpoints.lastfm)
            .query(&[
                ("method", "track.getInfo"),
                ("api_key", api_key),
                ("artist", artist),
                ("track", input.title.as_str()),
                ("format", "json"),
            ])
            .header(USER_AGENT, DEFAULT_UA)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| ApiError::BadGateway(format!("lastfm_unavailable: {e}")))?;
        if !resp.status().is_success() {
            return Err(ApiError::BadGateway(format!(
                "lastfm_http_{}",
                resp.status().as_u16()
            )));
        }
        let v: Value = resp
            .json()
            .await
            .map_err(|_| ApiError::BadGateway("lastfm_invalid_json".to_string()))?;
        write_provider_cache(state, "lastfm", &cache_key, &v, 3600.0);
        v
    };

    if let Some(code) = body.get("error").and_then(Value::as_i64) {
        if code == 6 {
            return Ok(Vec::new()); // Track not found
        }
        return Err(ApiError::BadGateway(format!("lastfm_error_{code}")));
    }
    let Some(track) = body.get("track") else {
        return Ok(Vec::new());
    };
    let title = track.get("name").and_then(Value::as_str).unwrap_or("");
    if title.is_empty() {
        return Ok(Vec::new());
    }
    let art_name = track
        .get("artist")
        .and_then(|a| a.get("name"))
        .and_then(Value::as_str)
        .map(str::to_string);
    let artists = art_name.into_iter().collect::<Vec<_>>();
    let album = track
        .get("album")
        .and_then(|a| a.get("title"))
        .and_then(Value::as_str)
        .map(str::to_string);
    let cover_url = track
        .get("album")
        .and_then(|a| a.get("image"))
        .and_then(Value::as_array)
        .and_then(|imgs| {
            imgs.iter().rev().find_map(|img| {
                img.get("#text")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
            })
        })
        .map(str::to_string);
    let duration_ms = track
        .get("duration")
        .and_then(|d| {
            d.as_str()
                .and_then(|s| s.parse::<i64>().ok())
                .or_else(|| d.as_i64())
        })
        .filter(|&d| d > 0);
    let source_url = track
        .get("url")
        .and_then(Value::as_str)
        .unwrap_or("https://www.last.fm")
        .to_string();

    let mut fields = json!({
        "title": title,
        "artists": artists,
    });
    if let Some(a) = album {
        fields["album"] = json!(a);
    }
    if let Some(mbid) = track
        .get("mbid")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
    {
        fields["external_ids"] = json!({ "recording": mbid });
    }
    let match_info = score_candidate(input, title, &artists, duration_ms);
    Ok(vec![ProviderSuggestionCandidate {
        provider: "lastfm".to_string(),
        source_url,
        fields,
        cover_url,
        match_info,
    }])
}

/// Exchange a Last.fm auth callback token for `(username, session_key)`.
pub async fn lastfm_get_session(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    api_key: &str,
    api_secret: &str,
    token: &str,
) -> ApiResult<(String, String)> {
    let mut params = BTreeMap::new();
    params.insert("method".to_string(), "auth.getSession".to_string());
    params.insert("api_key".to_string(), api_key.to_string());
    params.insert("token".to_string(), token.to_string());
    let sig = lastfm_signature(&params, api_secret);
    params.insert("api_sig".to_string(), sig);
    params.insert("format".to_string(), "json".to_string());

    let query: Vec<(&str, &str)> = params
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    let resp = state
        .http
        .get(&endpoints.lastfm)
        .query(&query)
        .header(USER_AGENT, DEFAULT_UA)
        .timeout(Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("lastfm_unavailable: {e}")))?;
    let body: Value = resp
        .json()
        .await
        .map_err(|_| ApiError::BadGateway("lastfm_invalid_json".to_string()))?;
    if let Some(code) = body.get("error").and_then(Value::as_i64) {
        return Err(ApiError::BadGateway(format!("lastfm_error_{code}")));
    }
    let sess = body
        .get("session")
        .ok_or_else(|| ApiError::BadGateway("lastfm_missing_session".to_string()))?;
    let name = sess
        .get("name")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError::BadGateway("lastfm_missing_username".to_string()))?
        .to_string();
    let key = sess
        .get("key")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError::BadGateway("lastfm_missing_key".to_string()))?
        .to_string();
    Ok((name, key))
}

/// Submit a Last.fm `track.updateNowPlaying` or `track.scrobble` call.
pub async fn lastfm_submit_track(
    state: &AppState,
    endpoints: &ProviderEndpoints,
    api_key: &str,
    api_secret: &str,
    session_key: &str,
    kind: &str,
    payload: &Value,
) -> ApiResult<()> {
    wait_provider_limit(state, "lastfm").await;
    let mut params = BTreeMap::new();
    let artist = payload.get("artist").and_then(Value::as_str).unwrap_or("");
    let track = payload.get("track").and_then(Value::as_str).unwrap_or("");
    if kind == "now_playing" {
        params.insert("method".to_string(), "track.updateNowPlaying".to_string());
        params.insert("artist".to_string(), artist.to_string());
        params.insert("track".to_string(), track.to_string());
        if let Some(album) = payload
            .get("album")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            params.insert("album".to_string(), album.to_string());
        }
        if let Some(dur) = payload
            .get("duration")
            .and_then(Value::as_i64)
            .filter(|&d| d > 0)
        {
            params.insert("duration".to_string(), dur.to_string());
        }
    } else {
        params.insert("method".to_string(), "track.scrobble".to_string());
        params.insert("artist[0]".to_string(), artist.to_string());
        params.insert("track[0]".to_string(), track.to_string());
        let ts = payload
            .get("timestamp")
            .and_then(Value::as_i64)
            .unwrap_or_else(|| now_unix() as i64);
        params.insert("timestamp[0]".to_string(), ts.to_string());
        if let Some(album) = payload
            .get("album")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            params.insert("album[0]".to_string(), album.to_string());
        }
    }
    params.insert("api_key".to_string(), api_key.to_string());
    params.insert("sk".to_string(), session_key.to_string());
    let sig = lastfm_signature(&params, api_secret);
    params.insert("api_sig".to_string(), sig);
    params.insert("format".to_string(), "json".to_string());

    let form: Vec<(String, String)> = params.into_iter().collect();
    let resp = state
        .http
        .post(&endpoints.lastfm)
        .form(&form)
        .header(USER_AGENT, DEFAULT_UA)
        .timeout(Duration::from_secs(10))
        .send()
        .await
        .map_err(|e| ApiError::BadGateway(format!("lastfm_unavailable: {e}")))?;
    let body: Value = resp
        .json()
        .await
        .map_err(|_| ApiError::BadGateway("lastfm_invalid_json".to_string()))?;
    if let Some(code) = body.get("error").and_then(Value::as_i64) {
        if code == 9 {
            return Err(ApiError::unauthorized("lastfm_reauthorize"));
        }
        return Err(ApiError::BadGateway(format!("lastfm_error_{code}")));
    }
    Ok(())
}

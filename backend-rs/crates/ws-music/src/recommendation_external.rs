//! Per-user external collection suggestions (Python `recommendation_external.py` +
//! `recommendation_sources.py`): public chart/similarity facts, never downloads.
//!
//! Base URLs of the public sources are read from the environment at call time so tests
//! and self-hosters can point them at a local mirror:
//! `WILDSTRING_LASTFM_BASE_URL`, `WILDSTRING_APPLE_MUSIC_BASE_URL`.
//! `WILDSTRING_PROVIDER_MIN_INTERVAL_MS` overrides the per-provider 1.05s spacing.
//! Last.fm credentials come from `<data>/providers/.env` (Python's JSON secret store) or
//! `WILDSTRING_LASTFM_API_KEY` / `WILDSTRING_LASTFM_API_SECRET`.

use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use axum::{
    body::Bytes,
    extract::State,
    routing::{get, post},
    Json, Router,
};
use rusqlite::{functions::FunctionFlags, params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};

use ws_core::{
    auth::AuthUser,
    browse_keys::normalize,
    error::{ApiError, ApiResult},
    state::AppState,
};

use crate::helpers::{now_iso, resolve_library_id};

pub const DEFAULT_LASTFM_URL: &str = "https://ws.audioscrobbler.com/2.0/";
pub const DEFAULT_APPLE_URL: &str = "https://rss.marketingtools.apple.com/api/v2/";
const UNMATCHED_SUFFIX: &str = "；尚未与本库精确匹配";
const SCOPE: &str = "new_to_library_not_new_release";
const APPLE_REGIONS: [(&str, &str); 3] = [
    ("cn", "Apple Music 中国大陆榜"),
    ("hk", "Apple Music 香港榜"),
    ("tw", "Apple Music 台湾榜"),
];
const SOURCE_LABELS: [(&str, &str); 4] = [
    ("lastfm_similar", "Last.fm 歌曲相似关系"),
    ("lastfm_charts", "Last.fm 公共热门榜"),
    ("lastfm_tags", "Last.fm 标签热门歌曲"),
    ("lastfm_artists", "Last.fm 艺人关联与热门歌曲"),
];
const SOURCE_LABELS_EN: [(&str, &str); 7] = [
    ("Apple Music 中国大陆榜", "Apple Music mainland China chart"),
    ("Apple Music 香港榜", "Apple Music Hong Kong chart"),
    ("Apple Music 台湾榜", "Apple Music Taiwan chart"),
    ("Last.fm 歌曲相似关系", "Last.fm similar tracks"),
    ("Last.fm 公共热门榜", "Last.fm public charts"),
    ("Last.fm 标签热门歌曲", "Last.fm top tracks by tag"),
    (
        "Last.fm 艺人关联与热门歌曲",
        "Last.fm related artists & top tracks",
    ),
];
const ALL_SOURCES: [&str; 9] = [
    "personal",
    "community",
    "discovery",
    "revisit",
    "apple_music_charts",
    "listenbrainz_artists",
    "lastfm_similar",
    "lastfm_charts",
    "lastfm_tags",
];

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/recommendations/external", get(external_get))
        .route(
            "/api/v1/recommendations/external/refresh",
            post(external_refresh),
        )
        .route(
            "/api/v1/recommendations/external/feedback",
            post(external_feedback),
        )
}

// ---------------------------------------------------------------------------
// Source configuration (environment read at call time)
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
pub struct SourceEnv {
    pub lastfm_url: String,
    pub apple_url: String,
    pub min_interval: f64,
}

impl SourceEnv {
    pub fn from_env() -> Self {
        fn var(name: &str, default: &str) -> String {
            std::env::var(name)
                .ok()
                .map(|v| v.trim().to_string())
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| default.to_string())
        }
        let mut apple = var("WILDSTRING_APPLE_MUSIC_BASE_URL", DEFAULT_APPLE_URL);
        if !apple.ends_with('/') {
            apple.push('/');
        }
        Self {
            lastfm_url: var("WILDSTRING_LASTFM_BASE_URL", DEFAULT_LASTFM_URL),
            apple_url: apple,
            min_interval: std::env::var("WILDSTRING_PROVIDER_MIN_INTERVAL_MS")
                .ok()
                .and_then(|v| v.parse::<f64>().ok())
                .map(|ms| ms.max(0.0) / 1000.0)
                .unwrap_or(1.05),
        }
    }
}

struct ProviderCfg {
    enabled: bool,
    lastfm: bool,
    version: i64,
    api_key: Option<String>,
    lastfm_configured: bool,
}

fn read_secrets(state: &AppState) -> Map<String, Value> {
    let dir = state
        .db
        .path()
        .parent()
        .map(|p| p.join("providers"))
        .unwrap_or_default();
    let mut values = std::fs::read_to_string(dir.join(".env"))
        .ok()
        .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    for (name, key) in [
        ("WILDSTRING_LASTFM_API_KEY", "api_key"),
        ("WILDSTRING_LASTFM_API_SECRET", "api_secret"),
    ] {
        if !values.contains_key(key) {
            if let Ok(v) = std::env::var(name) {
                if !v.trim().is_empty() {
                    values.insert(key.to_string(), Value::String(v));
                }
            }
        }
    }
    values
}

fn provider_cfg(state: &AppState) -> ApiResult<ProviderCfg> {
    let row = state.db.read(|conn| {
        Ok(conn
            .query_row(
                "SELECT enabled, lastfm, version FROM provider_settings WHERE id=1",
                [],
                |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, i64>(1)?,
                        r.get::<_, i64>(2)?,
                    ))
                },
            )
            .optional()?)
    })?;
    let secrets = read_secrets(state);
    let text = |k: &str| {
        secrets
            .get(k)
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    let api_key = text("api_key");
    let (enabled, lastfm, version) = row.unwrap_or((0, 1, 1));
    Ok(ProviderCfg {
        enabled: enabled != 0,
        lastfm: lastfm != 0,
        version,
        lastfm_configured: api_key.is_some() && text("api_secret").is_some(),
        api_key,
    })
}

// ---------------------------------------------------------------------------
// Parsing public source payloads
// ---------------------------------------------------------------------------

/// Python `json.dumps(sort_keys=True, ensure_ascii=False)` (", " and ": " separators).
pub fn py_json(value: &Value) -> String {
    match value {
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            let parts: Vec<String> = keys
                .into_iter()
                .map(|k| {
                    format!(
                        "{}: {}",
                        serde_json::to_string(k).unwrap_or_default(),
                        py_json(&map[k])
                    )
                })
                .collect();
            format!("{{{}}}", parts.join(", "))
        }
        Value::Array(items) => format!(
            "[{}]",
            items.iter().map(py_json).collect::<Vec<_>>().join(", ")
        ),
        other => serde_json::to_string(other).unwrap_or_default(),
    }
}

fn sha256_hex(input: &str) -> String {
    hex::encode(Sha256::digest(input.as_bytes()))
}

fn truncate_chars(value: &str, max: usize) -> String {
    value.chars().take(max).collect()
}

fn source_url(value: &Value, region: Option<&str>) -> Option<String> {
    let raw = value.as_str()?;
    if raw.chars().count() > 2048 {
        return None;
    }
    let parts = url::Url::parse(raw).ok()?;
    if !matches!(parts.scheme(), "http" | "https")
        || !matches!(parts.port(), None | Some(80) | Some(443))
        || !parts.username().is_empty()
        || parts.password().is_some()
        || raw.chars().any(|c| (c as u32) < 32)
    {
        return None;
    }
    if let Some(region) = region {
        if parts.scheme() != "https"
            || parts.host_str() != Some("music.apple.com")
            || !(parts.path().starts_with(&format!("/{region}/album/"))
                || parts.path().starts_with(&format!("/{region}/song/")))
        {
            return None;
        }
        let song = parts
            .query_pairs()
            .find(|(k, _)| k == "i")
            .map(|(_, v)| v.to_string())
            .unwrap_or_default();
        let query = if !song.is_empty() && song.chars().all(|c| c.is_ascii_digit()) {
            format!("?i={song}")
        } else {
            String::new()
        };
        return Some(format!("https://music.apple.com{}{query}", parts.path()));
    }
    match parts.host_str() {
        Some("www.last.fm") | Some("last.fm") => {
            Some(format!("https://www.last.fm{}", parts.path()))
        }
        _ => None,
    }
}

fn source_label(source: &str, region: Option<&str>) -> String {
    if let Some(region) = region {
        return APPLE_REGIONS
            .iter()
            .find(|(r, _)| *r == region)
            .map(|(_, l)| l.to_string())
            .unwrap_or_default();
    }
    SOURCE_LABELS
        .iter()
        .find(|(s, _)| *s == source)
        .map(|(_, l)| l.to_string())
        .unwrap_or_default()
}

fn track_item(item: &Value, source: &str, region: Option<&str>) -> Option<Value> {
    let obj = item.as_object()?;
    let name = obj.get("name")?.as_str()?;
    let artist_value = obj.get(if region.is_some() {
        "artistName"
    } else {
        "artist"
    })?;
    let artist = match artist_value {
        Value::Object(m) => m.get("name")?.as_str()?,
        other => other.as_str()?,
    };
    if name.trim().is_empty() || artist.trim().is_empty() {
        return None;
    }
    let name = truncate_chars(name.trim(), 300);
    let artist = truncate_chars(artist.trim(), 200);
    let identity = sha256_hex(&format!("{}\n{}", normalize(&artist), normalize(&name)));
    let album = match obj.get("album") {
        Some(Value::Object(m)) => m
            .get("title")
            .filter(|v| v.as_str().is_some_and(|s| !s.is_empty()))
            .or_else(|| m.get("name")),
        other => other,
    }
    .and_then(Value::as_str)
    .filter(|s| !s.trim().is_empty())
    .map(|s| truncate_chars(s, 300));
    let url = obj
        .get("url")
        .and_then(|u| source_url(u, region))
        .map(Value::String)
        .unwrap_or(Value::Null);
    let summary = source_label(source, region);
    Some(json!({
        "external_id": format!("{}{identity}", if region.is_some() { "apple_music:" } else { "lastfm:" }),
        "name": name,
        "artists": [artist],
        "album": album,
        "source_url": url,
        "source": source,
        "evidence": [{"source": source, "summary": summary, "url": url}],
    }))
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Lastfm,
    Apple,
}

fn parse_source(
    payload: &Value,
    source: &str,
    root: &str,
    kind: Kind,
) -> Result<Vec<Value>, String> {
    if kind == Kind::Apple {
        let rows = payload
            .get("feed")
            .and_then(|f| f.get("results"))
            .and_then(Value::as_array)
            .ok_or("apple_music_invalid_response")?;
        let mut items = Vec::new();
        for row in rows.iter().take(100) {
            if let Some(mut entry) = track_item(row, source, Some(root)) {
                if let Some(id) = row.get("id").and_then(Value::as_str) {
                    if !id.is_empty() && id.chars().all(|c| c.is_ascii_digit()) {
                        entry["apple_id"] = Value::String(id.to_string());
                    }
                }
                items.push(entry);
            }
        }
        return Ok(items);
    }
    let mut section = payload.get(root);
    if root == "tracks" && section.is_none() {
        section = payload.get("toptracks");
    }
    let key = if root == "similarartists" {
        "artist"
    } else {
        "track"
    };
    let rows: Vec<Value> = match section.and_then(|s| s.as_object()).and_then(|s| s.get(key)) {
        Some(Value::Array(a)) => a.clone(),
        Some(v @ Value::Object(_)) => vec![v.clone()],
        _ => return Err("lastfm_invalid_response".into()),
    };
    if key == "artist" {
        Ok(rows
            .iter()
            .take(5)
            .filter_map(|v| v.as_object()?.get("name")?.as_str())
            .filter(|n| !n.trim().is_empty())
            .map(|n| Value::String(truncate_chars(n, 200)))
            .collect())
    } else {
        Ok(rows
            .iter()
            .take(50)
            .filter_map(|v| track_item(v, source, None))
            .collect())
    }
}

fn lastfm_error(payload: &Value) -> Option<String> {
    let code = payload.get("error")?;
    let code = code
        .as_i64()
        .or_else(|| code.as_str().and_then(|s| s.parse().ok()))?;
    Some(if code == 9 {
        "lastfm_reauthorize".to_string()
    } else {
        format!("lastfm_error_{code}")
    })
}

// ---------------------------------------------------------------------------
// Request adapter: bounded calls, shared cache, rate spacing
// ---------------------------------------------------------------------------

struct ProviderError {
    code: String,
    http_status: Option<u16>,
}

fn provider_lock(name: &str) -> &'static tokio::sync::Mutex<()> {
    static LASTFM: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();
    static APPLE: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();
    match name {
        "lastfm" => LASTFM.get_or_init(Default::default),
        _ => APPLE.get_or_init(Default::default),
    }
}

fn now_secs() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

fn params_map(pairs: &[(&str, Value)]) -> Map<String, Value> {
    pairs
        .iter()
        .map(|(k, v)| (k.to_string(), v.clone()))
        .collect()
}

struct Adapter {
    state: AppState,
    env: SourceEnv,
    cfg: ProviderCfg,
    calls: u32,
    max_calls: u32,
    warnings: Vec<Value>,
    deadline: Instant,
}

impl Adapter {
    fn new(state: &AppState, env: SourceEnv, max_calls: u32) -> ApiResult<Self> {
        Ok(Self {
            state: state.clone(),
            env,
            cfg: provider_cfg(state)?,
            calls: 0,
            max_calls,
            warnings: Vec::new(),
            deadline: Instant::now() + Duration::from_secs(25),
        })
    }

    async fn request(
        &mut self,
        source: &str,
        parameters: Map<String, Value>,
        root: &str,
        kind: Kind,
        url: &str,
    ) -> Result<(Vec<Value>, bool), String> {
        if !self.cfg.enabled {
            return Err("provider_disabled".into());
        }
        if kind == Kind::Lastfm && !(self.cfg.lastfm && self.cfg.lastfm_configured) {
            return Err("lastfm_not_configured".into());
        }
        let key = sha256_hex(&py_json(&json!({
            "url": url,
            "parameters": parameters,
            "configuration_version": self.cfg.version,
        })));
        let now = now_secs();
        let cached: Option<String> = self
            .state
            .db
            .read(|conn| {
                Ok(conn
                    .query_row(
                        "SELECT payload FROM recommendation_source_cache WHERE source=?1 AND cache_key=?2 AND expires_at>?3",
                        params![source, key, now],
                        |r| r.get(0),
                    )
                    .optional()?)
            })
            .map_err(|_| "source_unavailable".to_string())?;
        if let Some(payload) = cached {
            let result: Value = serde_json::from_str(&payload)
                .unwrap_or_else(|_| json!({"error_code": "source_unavailable"}));
            if let Some(code) = result.get("error_code").and_then(Value::as_str) {
                return Err(code.to_string());
            }
            let items = result
                .get("items")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            return Ok((items, true));
        }
        let remaining = self.deadline.saturating_duration_since(Instant::now());
        if self.calls >= self.max_calls || remaining.is_zero() {
            return Err("source_call_budget_exhausted".into());
        }
        self.calls += 1;
        let timeout_limit = remaining.as_secs_f64().min(5.0);
        let outcome = self
            .fetch(kind, url, &parameters, timeout_limit)
            .await
            .and_then(|payload| {
                parse_source(&payload, source, root, kind).map_err(|code| ProviderError {
                    code,
                    http_status: None,
                })
            });
        let (result, ttl) = match outcome {
            Ok(items) => {
                let ttl = if matches!(source, "lastfm_charts" | "apple_music_charts") {
                    21600.0
                } else {
                    86400.0
                };
                (json!({ "items": items }), ttl)
            }
            Err(error) => {
                let code = if error.http_status == Some(429) {
                    "source_rate_limited".to_string()
                } else {
                    error.code
                };
                (json!({ "error_code": code }), 300.0)
            }
        };
        let payload = result.to_string();
        let created = now_secs();
        let _ = self.state.db.write(|conn| {
            conn.execute(
                "DELETE FROM recommendation_source_cache WHERE expires_at<?1",
                params![created],
            )?;
            let size: i64 = conn.query_row(
                "SELECT count(*) FROM recommendation_source_cache",
                [],
                |r| r.get(0),
            )?;
            if size >= 300 {
                conn.execute(
                    "DELETE FROM recommendation_source_cache WHERE rowid IN (SELECT rowid FROM recommendation_source_cache ORDER BY created_at LIMIT 100)",
                    [],
                )?;
            }
            conn.execute(
                "INSERT OR REPLACE INTO recommendation_source_cache VALUES (?1,?2,?3,?4,?5)",
                params![source, key, payload, created, created + ttl],
            )?;
            Ok(())
        });
        if let Some(code) = result.get("error_code").and_then(Value::as_str) {
            return Err(code.to_string());
        }
        let items = result["items"].as_array().cloned().unwrap_or_default();
        Ok((items, false))
    }

    async fn fetch(
        &self,
        kind: Kind,
        url: &str,
        parameters: &Map<String, Value>,
        timeout_limit: f64,
    ) -> Result<Value, ProviderError> {
        let fail = |code: &str, http_status: Option<u16>| ProviderError {
            code: code.to_string(),
            http_status,
        };
        let mut query: Vec<(String, String)> = parameters
            .iter()
            .map(|(k, v)| {
                (
                    k.clone(),
                    match v {
                        Value::String(s) => s.clone(),
                        other => other.to_string(),
                    },
                )
            })
            .collect();
        let provider = match kind {
            Kind::Lastfm => {
                let Some(api_key) = self.cfg.api_key.clone() else {
                    return Err(fail("lastfm_not_configured", None));
                };
                query.push(("api_key".into(), api_key));
                query.push(("format".into(), "json".into()));
                "lastfm"
            }
            Kind::Apple => "apple_music",
        };
        let limit = timeout_limit.clamp(0.01, 15.0);
        let hard_stop = Instant::now() + Duration::from_secs_f64(limit);
        // Provider calls are serialised and spaced; the spacing is shared via the DB.
        let _guard = tokio::time::timeout(
            Duration::from_secs_f64(limit),
            provider_lock(provider).lock(),
        )
        .await
        .map_err(|_| fail("provider_request_timeout", None))?;
        let previous: Option<f64> = self
            .state
            .db
            .read(|conn| {
                Ok(conn
                    .query_row(
                        "SELECT called_at FROM provider_limits WHERE provider=?1",
                        params![provider],
                        |r| r.get(0),
                    )
                    .optional()?)
            })
            .map_err(|_| fail("source_unavailable", None))?;
        let delay = previous
            .map(|p| (self.env.min_interval - (now_secs() - p)).max(0.0))
            .unwrap_or(0.0);
        if delay > 0.0
            && delay
                >= hard_stop
                    .saturating_duration_since(Instant::now())
                    .as_secs_f64()
        {
            return Err(fail("provider_request_timeout", None));
        }
        if delay > 0.0 {
            tokio::time::sleep(Duration::from_secs_f64(delay)).await;
        }
        let called = now_secs();
        let _ = self.state.db.write(|conn| {
            conn.execute(
                "INSERT OR REPLACE INTO provider_limits VALUES (?1,?2)",
                params![provider, called],
            )?;
            Ok(())
        });
        let remaining = hard_stop
            .saturating_duration_since(Instant::now())
            .max(Duration::from_millis(10));
        let response = self
            .state
            .http
            .get(url)
            .query(&query)
            .header("Accept", "application/json")
            .timeout(remaining)
            .send()
            .await
            .map_err(|error| {
                let text = format!("{error:?}").to_lowercase();
                let code = if error.is_timeout() {
                    "timeout"
                } else if text.contains("dns") || text.contains("resolve") {
                    "dns_error"
                } else if error.is_connect() {
                    "connection_refused"
                } else {
                    "network_unavailable"
                };
                fail(code, None)
            })?;
        let status = response.status().as_u16();
        let body = response
            .bytes()
            .await
            .map_err(|_| fail("network_unavailable", None))?;
        if body.len() > 2 * 1024 * 1024 {
            return Err(fail("provider_response_too_large", None));
        }
        let parsed: Result<Value, _> = serde_json::from_slice(&body);
        if !(200..300).contains(&status) {
            if kind == Kind::Lastfm {
                if let Some(code) = parsed.as_ref().ok().and_then(lastfm_error) {
                    return Err(fail(&code, Some(status)));
                }
            }
            let code = match status {
                404 => "provider_not_found",
                407 => "proxy_auth_required",
                _ => "provider_http_error",
            };
            return Err(fail(code, Some(status)));
        }
        let payload = parsed.map_err(|_| fail("provider_invalid_response", None))?;
        if !payload.is_object() {
            return Err(fail("provider_invalid_response", None));
        }
        if kind == Kind::Lastfm {
            if let Some(code) = lastfm_error(&payload) {
                return Err(fail(&code, None));
            }
        }
        Ok(payload)
    }

    async fn lastfm(
        &mut self,
        source: &str,
        parameters: Map<String, Value>,
        root: &str,
    ) -> Result<(Vec<Value>, bool), String> {
        let url = self.env.lastfm_url.clone();
        self.request(source, parameters, root, Kind::Lastfm, &url)
            .await
    }

    /// Python `RecommendationSources.collect`.
    async fn collect(
        &mut self,
        source: &str,
        seeds: &[Seed],
        tags: &[String],
    ) -> Result<(Vec<Value>, bool), String> {
        let mut cached = true;
        let mut failures: Vec<String> = Vec::new();
        let mut results: Vec<Value> = Vec::new();
        match source {
            "lastfm_charts" => {
                return self
                    .lastfm(
                        source,
                        params_map(&[
                            ("method", json!("chart.getTopTracks")),
                            ("limit", json!(50)),
                        ]),
                        "tracks",
                    )
                    .await;
            }
            "apple_music_charts" => {
                let mut charts: Vec<Vec<Value>> = Vec::new();
                for (region, _) in APPLE_REGIONS {
                    let url = format!(
                        "{}{region}/music/most-played/100/songs.json",
                        self.env.apple_url
                    );
                    match self
                        .request(source, Map::new(), region, Kind::Apple, &url)
                        .await
                    {
                        Ok((rows, hit)) => {
                            cached = cached && hit;
                            charts.push(rows);
                        }
                        Err(code) => {
                            failures.push(code);
                            cached = false;
                            charts.push(Vec::new());
                        }
                    }
                }
                results = merge_apple_charts(charts);
            }
            "lastfm_tags" => {
                if tags.is_empty() {
                    return Err("lastfm_tags_not_selected".into());
                }
                let mut seen = HashSet::new();
                for tag in tags.iter().filter(|t| seen.insert((*t).clone())).take(3) {
                    match self
                        .lastfm(
                            source,
                            params_map(&[
                                ("method", json!("tag.getTopTracks")),
                                ("tag", json!(truncate_chars(tag, 50))),
                                ("limit", json!(50)),
                            ]),
                            "tracks",
                        )
                        .await
                    {
                        Ok((rows, hit)) => {
                            cached = cached && hit;
                            results.extend(rows);
                        }
                        Err(code) => {
                            failures.push(code);
                            cached = false;
                        }
                    }
                }
            }
            "lastfm_similar" => {
                for track in seeds.iter().filter(|s| !s.artists.is_empty()).take(2) {
                    match self
                        .lastfm(
                            source,
                            params_map(&[
                                ("method", json!("track.getSimilar")),
                                ("artist", json!(truncate_chars(&track.artists[0], 200))),
                                ("track", json!(truncate_chars(&track.title, 200))),
                                ("limit", json!(30)),
                                ("autocorrect", json!(0)),
                            ]),
                            "similartracks",
                        )
                        .await
                    {
                        Ok((rows, hit)) => {
                            cached = cached && hit;
                            results.extend(rows);
                        }
                        Err(code) => {
                            failures.push(code);
                            cached = false;
                        }
                    }
                }
            }
            "lastfm_artists" => {
                let mut artists: Vec<String> = Vec::new();
                for artist in seeds.iter().flat_map(|s| s.artists.iter()) {
                    if !artists.contains(artist) {
                        artists.push(artist.clone());
                    }
                }
                artists.truncate(2);
                if let Some(first) = artists.first().cloned() {
                    let related = match self
                        .lastfm(
                            source,
                            params_map(&[
                                ("method", json!("artist.getSimilar")),
                                ("artist", json!(truncate_chars(&first, 200))),
                                ("limit", json!(1)),
                                ("autocorrect", json!(0)),
                            ]),
                            "similarartists",
                        )
                        .await
                    {
                        Ok((rows, hit)) => {
                            cached = cached && hit;
                            rows
                        }
                        Err(code) => {
                            failures.push(code);
                            cached = false;
                            Vec::new()
                        }
                    };
                    let mut names = vec![first];
                    if let Some(name) = related.first().and_then(Value::as_str) {
                        if !names.iter().any(|n| n == name) {
                            names.push(name.to_string());
                        }
                    }
                    for artist in names {
                        match self
                            .lastfm(
                                source,
                                params_map(&[
                                    ("method", json!("artist.getTopTracks")),
                                    ("artist", json!(truncate_chars(&artist, 200))),
                                    ("limit", json!(30)),
                                    ("autocorrect", json!(0)),
                                ]),
                                "toptracks",
                            )
                            .await
                        {
                            Ok((rows, hit)) => {
                                cached = cached && hit;
                                results.extend(rows);
                            }
                            Err(code) => {
                                failures.push(code);
                                cached = false;
                            }
                        }
                    }
                }
            }
            _ => return Err("unknown_recommendation_source".into()),
        }
        if !failures.is_empty() && results.is_empty() {
            return Err(failures.remove(0));
        }
        let mut seen = HashSet::new();
        for code in failures {
            if seen.insert(code.clone()) {
                self.warnings.push(json!({"source": source, "code": code}));
            }
        }
        if source == "apple_music_charts" {
            return Ok((results, cached));
        }
        let mut order: Vec<String> = Vec::new();
        let mut unique: HashMap<String, Value> = HashMap::new();
        for item in results {
            let id = item["external_id"].as_str().unwrap_or("").to_string();
            if !unique.contains_key(&id) {
                order.push(id.clone());
            }
            unique.insert(id, item);
        }
        let rows: Vec<Value> = order
            .into_iter()
            .filter_map(|k| unique.remove(&k))
            .take(100)
            .collect();
        Ok((rows, cached))
    }
}

/// Merge the regional Apple charts rank by rank; storefront spellings of the same
/// song (same Apple song id) share the first-seen identity and become aliases.
fn merge_apple_charts(charts: Vec<Vec<Value>>) -> Vec<Value> {
    let mut song_ids: HashMap<String, String> = HashMap::new();
    for item in charts.iter().flatten() {
        if let Some(id) = item.get("apple_id").and_then(Value::as_str) {
            song_ids
                .entry(id.to_string())
                .or_insert_with(|| item["external_id"].as_str().unwrap_or("").to_string());
        }
    }
    let mut order: Vec<String> = Vec::new();
    let mut merged: HashMap<String, Value> = HashMap::new();
    let longest = charts.iter().map(Vec::len).max().unwrap_or(0);
    for rank in 0..longest {
        for chart in &charts {
            let Some(item) = chart.get(rank) else {
                continue;
            };
            let mut item = item.clone();
            let apple_id = item
                .as_object_mut()
                .and_then(|o| o.remove("apple_id"))
                .and_then(|v| v.as_str().map(str::to_string));
            let own = item["external_id"].as_str().unwrap_or("").to_string();
            let identity = apple_id
                .and_then(|id| song_ids.get(&id).cloned())
                .unwrap_or(own);
            if let Some(existing) = merged.get_mut(&identity) {
                let extra = item["evidence"].as_array().cloned().unwrap_or_default();
                if let Some(list) = existing["evidence"].as_array_mut() {
                    list.extend(extra);
                }
                let alias = json!({"name": item["name"], "artists": item["artists"]});
                if item["name"] != existing["name"] || item["artists"] != existing["artists"] {
                    if let Some(map) = existing.as_object_mut() {
                        let aliases = map.entry("aliases").or_insert_with(|| json!([]));
                        if let Some(list) = aliases.as_array_mut() {
                            if !list.contains(&alias) {
                                list.push(alias);
                            }
                        }
                    }
                }
            } else {
                item["external_id"] = Value::String(identity.clone());
                order.push(identity.clone());
                merged.insert(identity, item);
            }
        }
    }
    order
        .into_iter()
        .filter_map(|k| merged.remove(&k))
        .collect()
}

// ---------------------------------------------------------------------------
// Local catalog helpers
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
struct Seed {
    id: String,
    title: String,
    artists: Vec<String>,
    genres: Vec<String>,
    loved: bool,
    play_count: i64,
    listened_ms: i64,
}

fn string_list(value: Option<&Value>) -> Vec<String> {
    value
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(|v| v.as_str().map(str::to_string))
                .collect()
        })
        .unwrap_or_default()
}

fn json_strings(raw: &str) -> Vec<String> {
    serde_json::from_str::<Value>(raw)
        .ok()
        .map(|v| string_list(Some(&v)))
        .unwrap_or_default()
}

fn sample_fraction(seed: &str, id: &str) -> f64 {
    let digest = sha256_hex(&format!("{seed}:{id}"));
    u64::from_str_radix(&digest[..12], 16).unwrap_or(0) as f64 / 16f64.powi(12)
}

/// Python `candidates(repository, "external-seeds")` (history head + stable sample).
fn seed_candidates(conn: &Connection, library_id: &str) -> ApiResult<Vec<Seed>> {
    let map = |r: &rusqlite::Row<'_>| -> rusqlite::Result<Seed> {
        let extra: Value =
            serde_json::from_str(&r.get::<_, String>(3)?).unwrap_or_else(|_| json!({}));
        Ok(Seed {
            id: r.get(0)?,
            title: r.get(1)?,
            artists: json_strings(&r.get::<_, String>(2)?),
            genres: string_list(extra.get("genres")),
            loved: r.get::<_, i64>(4)? != 0,
            play_count: r.get(5)?,
            listened_ms: r.get(6)?,
        })
    };
    let columns = "id,title,artists,extra,loved,play_count,listened_ms";
    let mut rows: Vec<Seed> = conn
        .prepare(&format!(
            "SELECT {columns} FROM personal_tracks WHERE library_id=?1 AND status='available' ORDER BY loved DESC,play_count DESC,id LIMIT 400"
        ))?
        .query_map(params![library_id], map)?
        .collect::<Result<_, _>>()?;
    let ids: Vec<String> = conn
        .prepare("SELECT id FROM personal_tracks WHERE library_id=?1 AND status='available'")?
        .query_map(params![library_id], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    let mut ranked: Vec<(f64, String)> = ids
        .into_iter()
        .map(|id| (sample_fraction("external-seeds", &id), id))
        .collect();
    ranked.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    ranked.truncate(800);
    let mut stmt = conn.prepare(&format!(
        "SELECT {columns} FROM personal_tracks WHERE id=?1 AND library_id=?2"
    ))?;
    for (_, id) in ranked {
        if let Some(seed) = stmt.query_row(params![id, library_id], map).optional()? {
            rows.push(seed);
        }
    }
    let mut seen = HashSet::new();
    rows.retain(|s| seen.insert(s.id.clone()));
    Ok(rows)
}

/// Python `statistics(repository, "community", "30d")` as `{track_id: play_count}`.
fn community_plays(conn: &Connection) -> ApiResult<HashMap<String, i64>> {
    let cutoff = now_secs() - 30.0 * 86400.0;
    let mut stmt = conn.prepare(
        "SELECT s.track_id, sum(s.counted) FROM listening_sessions s JOIN tracks t ON t.id=s.track_id \
         JOIN users u ON u.id=s.user_id WHERE library_visible(t.library_id) AND t.status='available' \
         AND u.enabled=1 AND s.started_at>=?1 GROUP BY s.track_id \
         HAVING sum(s.counted)>0 OR sum(s.reported_ms)>0",
    )?;
    let rows = stmt
        .query_map(params![cutoff], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
        })?
        .collect::<Result<HashMap<_, _>, _>>()?;
    Ok(rows)
}

/// Python `local_track_ids(..., use_browsing_scope=True)`: exact title + credited artist
/// (+ album when the source names one) among available visible tracks.
fn local_track_ids(conn: &Connection, items: &[&Value]) -> ApiResult<HashMap<String, Vec<String>>> {
    type Variant = (String, HashSet<String>, String);
    let mut by_title: HashMap<String, Vec<Variant>> = HashMap::new();
    for item in items {
        let external_id = item["external_id"].as_str().unwrap_or("").to_string();
        let mut variants: Vec<&Value> = vec![item];
        if let Some(aliases) = item.get("aliases").and_then(Value::as_array) {
            variants.extend(aliases.iter());
        }
        for variant in variants {
            let Some(name) = variant.get("name").and_then(Value::as_str) else {
                continue;
            };
            let artists: HashSet<String> = string_list(variant.get("artists"))
                .iter()
                .map(|a| normalize(a))
                .collect();
            let album = normalize(item.get("album").and_then(Value::as_str).unwrap_or(""));
            by_title.entry(normalize(name)).or_default().push((
                external_id.clone(),
                artists,
                album,
            ));
        }
    }
    let mut found: HashMap<String, Vec<String>> = HashMap::new();
    if by_title.is_empty() {
        return Ok(found);
    }
    conn.create_scalar_function(
        "recommend_normalized",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| Ok(normalize(&ctx.get::<String>(0)?)),
    )?;
    let titles = serde_json::to_string(&by_title.keys().collect::<Vec<_>>()).unwrap_or_default();
    let mut stmt = conn.prepare(
        "SELECT id,title,artists,album FROM tracks WHERE status='available' AND library_visible(library_id) \
         AND recommend_normalized(title) IN (SELECT value FROM json_each(?1)) ORDER BY album_sort,id",
    )?;
    let rows = stmt.query_map(params![titles], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, Option<String>>(3)?,
        ))
    })?;
    for row in rows {
        let (id, title, artists, album) = row?;
        let credited: HashSet<String> = json_strings(&artists)
            .iter()
            .map(|a| normalize(a))
            .collect();
        let album = normalize(album.as_deref().unwrap_or(""));
        for (identity, wanted, wanted_album) in
            by_title.get(&normalize(&title)).into_iter().flatten()
        {
            if !credited.is_disjoint(wanted) && (wanted_album.is_empty() || *wanted_album == album)
            {
                let matches = found.entry(identity.clone()).or_default();
                if !matches.contains(&id) {
                    matches.push(id.clone());
                }
            }
        }
    }
    Ok(found)
}

/// Python `repository.public_track` for `personal_tracks` rows (path stripped).
fn public_tracks(conn: &Connection, ids: &[String]) -> ApiResult<HashMap<String, Value>> {
    let mut out = HashMap::new();
    if ids.is_empty() {
        return Ok(out);
    }
    let mut stmt = conn.prepare(
        "SELECT * FROM personal_tracks WHERE library_visible(library_id) AND status='available' \
         AND id IN (SELECT value FROM json_each(?1))",
    )?;
    let names: Vec<String> = stmt.column_names().iter().map(|s| s.to_string()).collect();
    let rows = stmt.query_map(
        params![serde_json::to_string(ids).unwrap_or_default()],
        |r| {
            let mut map = Map::new();
            for (i, name) in names.iter().enumerate() {
                let value = match r.get_ref(i)? {
                    rusqlite::types::ValueRef::Null | rusqlite::types::ValueRef::Blob(_) => {
                        Value::Null
                    }
                    rusqlite::types::ValueRef::Integer(n) => json!(n),
                    rusqlite::types::ValueRef::Real(f) => json!(f),
                    rusqlite::types::ValueRef::Text(t) => {
                        Value::String(String::from_utf8_lossy(t).into())
                    }
                };
                map.insert(name.clone(), value);
            }
            Ok(map)
        },
    )?;
    for row in rows {
        let mut track = row?;
        let extra: Value = track
            .remove("extra")
            .and_then(|v| v.as_str().and_then(|s| serde_json::from_str(s).ok()))
            .unwrap_or_else(|| json!({}));
        let defaults = json!({
            "artist_credit": "", "album_artist_credit": "", "composers": [], "lyricists": [],
            "arrangers": [], "vocalists": [], "genres": [], "track_total": null, "disc_total": null,
            "release_date": null, "original_date": null, "label": "", "catalog_number": "",
            "external_ids": {}, "description": "", "tags": [],
        });
        for part in [&defaults, &extra] {
            if let Some(entries) = part.as_object() {
                for (k, v) in entries {
                    track.insert(k.clone(), v.clone());
                }
            }
        }
        for key in ["label", "catalog_number"] {
            if track.get(key).is_none_or(Value::is_null) {
                track.insert(key.to_string(), json!(""));
            }
        }
        for key in [
            "seen_run",
            "search_text",
            "mtime_ns",
            "sha256",
            "title_sort",
            "title_group",
            "path",
            "loved_at",
        ] {
            track.remove(key);
        }
        for key in ["artists", "album_artists"] {
            let list = track
                .get(key)
                .and_then(Value::as_str)
                .map(json_strings)
                .unwrap_or_default();
            track.insert(key.to_string(), json!(list));
        }
        for key in ["has_cover", "loved"] {
            let flag = track.get(key).and_then(Value::as_i64).unwrap_or(0) != 0;
            track.insert(key.to_string(), json!(flag));
        }
        if let Some(id) = track.get("id").and_then(Value::as_str).map(str::to_string) {
            out.insert(id, Value::Object(track));
        }
    }
    Ok(out)
}

// ---------------------------------------------------------------------------
// Preferences / options
// ---------------------------------------------------------------------------

struct Options {
    connection_id: String,
    count: usize,
    sources: Vec<String>,
    lastfm_tags: Vec<String>,
    external_enabled: bool,
    external_refresh_days: i64,
    external_sources: Vec<String>,
    external_use_ai: bool,
    external_call_limit: u32,
    warnings: Vec<Value>,
}

impl Options {
    fn defaults() -> Self {
        Self {
            connection_id: "local".into(),
            count: 20,
            sources: ["personal", "community", "discovery", "revisit"]
                .map(String::from)
                .to_vec(),
            lastfm_tags: Vec::new(),
            external_enabled: false,
            external_refresh_days: 7,
            external_sources: ["lastfm_charts", "lastfm_tags", "lastfm_artists"]
                .map(String::from)
                .to_vec(),
            external_use_ai: false,
            external_call_limit: 6,
            warnings: Vec::new(),
        }
    }
}

/// Python `GenerationOptions` request body (`connection_id`, `sources`; extras rejected).
pub struct GenerationOptions {
    connection_set: bool,
    connection_id: Option<String>,
    sources: Option<Vec<String>>,
}

fn parse_generation(body: &Bytes) -> ApiResult<Option<GenerationOptions>> {
    if body.iter().all(u8::is_ascii_whitespace) {
        return Ok(None);
    }
    let value: Value =
        serde_json::from_slice(body).map_err(|_| ApiError::unprocessable("invalid_json_body"))?;
    if value.is_null() {
        return Ok(None);
    }
    let Some(obj) = value.as_object() else {
        return Err(ApiError::unprocessable("invalid_request_body"));
    };
    if obj.keys().any(|k| k != "connection_id" && k != "sources") {
        return Err(ApiError::unprocessable("invalid_request_body"));
    }
    let connection_id = match obj.get("connection_id") {
        None | Some(Value::Null) => None,
        Some(Value::String(s)) if s.chars().count() <= 128 => Some(s.trim().to_string()),
        Some(_) => return Err(ApiError::unprocessable("invalid_connection_id")),
    };
    let sources = match obj.get("sources") {
        None | Some(Value::Null) => None,
        Some(Value::Array(a)) if a.len() <= ALL_SOURCES.len() => {
            let mut out: Vec<String> = Vec::new();
            for v in a {
                match v.as_str() {
                    Some(s) if ALL_SOURCES.contains(&s) => {
                        if !out.iter().any(|x| x == s) {
                            out.push(s.to_string());
                        }
                    }
                    _ => return Err(ApiError::unprocessable("invalid_recommendation_source")),
                }
            }
            Some(out)
        }
        Some(_) => return Err(ApiError::unprocessable("invalid_recommendation_source")),
    };
    Ok(Some(GenerationOptions {
        connection_set: obj.contains_key("connection_id"),
        connection_id,
        sources,
    }))
}

type PreferenceRow = (
    Option<String>,
    i64,
    String,
    String,
    i64,
    i64,
    String,
    i64,
    i64,
);

fn load_options(
    conn: &Connection,
    user: &AuthUser,
    library_id: Option<&str>,
    body: Option<&GenerationOptions>,
) -> ApiResult<Options> {
    let mut options = Options::defaults();
    if let Some(library_id) = library_id {
        let row: Option<PreferenceRow> = conn
            .query_row(
                "SELECT connection_id,count,sources,lastfm_tags,external_enabled,external_refresh_days,\
                 external_sources,external_use_ai,external_call_limit FROM recommendation_preferences \
                 WHERE user_id=?1 AND library_id=?2",
                params![user.id, library_id],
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
                    ))
                },
            )
            .optional()?;
        if let Some(r) = row {
            options.connection_id =
                r.0.filter(|c| !c.is_empty())
                    .unwrap_or_else(|| "local".into());
            options.count = r.1.clamp(1, 50) as usize;
            options.sources = json_strings(&r.2);
            options.lastfm_tags = json_strings(&r.3);
            options.external_enabled = r.4 != 0;
            options.external_refresh_days = r.5;
            options.external_sources = json_strings(&r.6);
            options.external_use_ai = r.7 != 0;
            options.external_call_limit = r.8.clamp(1, 8) as u32;
        }
    }
    let explicit = body.is_some_and(|b| b.connection_set);
    if let Some(body) = body {
        if explicit {
            options.connection_id = body
                .connection_id
                .clone()
                .filter(|c| !c.is_empty())
                .unwrap_or_else(|| "local".into());
        }
        if let Some(sources) = &body.sources {
            options.sources = sources.clone();
        }
    }
    if options.connection_id != "local" {
        let found: Option<i64> = conn
            .query_row(
                "SELECT c.enabled FROM agent_connections c JOIN users u ON u.id=c.user_id \
                 WHERE c.id=?1 AND u.enabled=1 AND (c.user_id=?2 OR (c.scope='instance' AND c.shared=1 AND u.profile='owner'))",
                params![options.connection_id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        let failure = match found {
            None => Some(ApiError::not_found("ai_connection_not_found")),
            Some(0) => Some(ApiError::forbidden("ai_connection_disabled")),
            Some(_) => None,
        };
        if let Some(error) = failure {
            if explicit {
                return Err(error);
            }
            options.connection_id = "local".into();
            options
                .warnings
                .push(json!({"source": "ai", "code": "saved_ai_connection_unavailable"}));
        }
    }
    Ok(options)
}

fn connection_warnings(mut result: Value, options: &Options) -> Value {
    if options.warnings.is_empty() {
        return result;
    }
    let mut warnings = result["warnings"].as_array().cloned().unwrap_or_default();
    for warning in &options.warnings {
        if !warnings.contains(warning) {
            warnings.push(warning.clone());
        }
    }
    result["warnings"] = json!(warnings);
    result["degraded"] = json!(true);
    result["connection_id"] = json!("local");
    result
}

fn library_or_none(conn: &Connection, user: &AuthUser) -> ApiResult<Option<String>> {
    match resolve_library_id(conn, user) {
        Ok(id) => Ok(Some(id)),
        Err(ApiError::NotFound(detail)) if detail == "no_accessible_library" => Ok(None),
        Err(error) => Err(error),
    }
}

// ---------------------------------------------------------------------------
// Materialisation of a stored batch
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
struct StoredRow {
    id: Option<String>,
    generated_at: Option<String>,
    next_refresh_at: f64,
    last_attempt_at: f64,
    items: String,
    details: String,
}

impl StoredRow {
    fn empty() -> Self {
        Self {
            id: None,
            generated_at: None,
            next_refresh_at: 0.0,
            last_attempt_at: 0.0,
            items: "[]".into(),
            details: "{}".into(),
        }
    }
}

fn load_row(conn: &Connection, user_id: &str, library_id: &str) -> ApiResult<Option<StoredRow>> {
    Ok(conn
        .query_row(
            "SELECT id,generated_at,next_refresh_at,last_attempt_at,items,details FROM recommendation_external \
             WHERE user_id=?1 AND library_id=?2",
            params![user_id, library_id],
            |r| {
                Ok(StoredRow {
                    id: Some(r.get(0)?),
                    generated_at: Some(r.get(1)?),
                    next_refresh_at: r.get(2)?,
                    last_attempt_at: r.get(3)?,
                    items: r.get(4)?,
                    details: r.get(5)?,
                })
            },
        )
        .optional()?)
}

fn localize_item(mut item: Value, english: bool) -> Value {
    if !english {
        return item;
    }
    let translate = |text: &str| {
        SOURCE_LABELS_EN
            .iter()
            .find(|(zh, _)| *zh == text)
            .map(|(_, en)| en.to_string())
            .unwrap_or_else(|| text.to_string())
    };
    if let Some(evidence) = item.get_mut("evidence").and_then(Value::as_array_mut) {
        for entry in evidence {
            if let Some(summary) = entry.get("summary").and_then(Value::as_str) {
                entry["summary"] = json!(translate(summary));
            }
        }
    }
    if let Some(reason) = item.get("reason").and_then(Value::as_str) {
        let mut reason = reason.to_string();
        for (zh, en) in SOURCE_LABELS_EN {
            reason = reason.replace(zh, en);
        }
        item["reason"] =
            json!(reason.replace(UNMATCHED_SUFFIX, "; not yet matched in local library"));
    }
    item
}

fn rfc3339_utc(secs: f64) -> String {
    let whole = secs.floor() as i64;
    let micros = ((secs - secs.floor()) * 1_000_000.0).round() as u32;
    let dt =
        chrono::DateTime::from_timestamp(whole, micros.min(999_999) * 1000).unwrap_or_default();
    if micros == 0 {
        dt.format("%Y-%m-%dT%H:%M:%S+00:00").to_string()
    } else {
        dt.format("%Y-%m-%dT%H:%M:%S%.6f+00:00").to_string()
    }
}

fn materialize(
    conn: &Connection,
    user: &AuthUser,
    library_id: Option<&str>,
    row: &StoredRow,
    cached: bool,
) -> ApiResult<Value> {
    let english = user.language == "en";
    let details: Value = serde_json::from_str(&row.details).unwrap_or_else(|_| json!({}));
    let mut items: Vec<Value> = serde_json::from_str(&row.items).unwrap_or_default();
    let mut records: Vec<(String, String, String)> = Vec::new();
    if let Some(library_id) = library_id {
        records = conn
            .prepare(
                "SELECT external_id,action,item FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2",
            )?
            .query_map(params![user.id, library_id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?
            .collect::<Result<_, _>>()?;
    }
    let feedback: HashMap<&str, &str> = records
        .iter()
        .map(|(e, a, _)| (e.as_str(), a.as_str()))
        .collect();
    let present: HashSet<String> = items
        .iter()
        .filter_map(|i| i["external_id"].as_str().map(str::to_string))
        .collect();
    for (external_id, action, item) in &records {
        if action == "want" && !present.contains(external_id) {
            if let Ok(value) = serde_json::from_str::<Value>(item) {
                items.push(value);
            }
        }
    }
    let source_candidates = details
        .get("source_candidates")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    let mut candidates: HashMap<String, &Value> = HashMap::new();
    for item in &items {
        if let Some(id) = item["external_id"].as_str() {
            candidates.insert(id.to_string(), item);
        }
    }
    for (id, candidate) in &source_candidates {
        candidates.insert(id.clone(), candidate);
    }
    let candidate_list: Vec<&Value> = candidates.values().copied().collect();
    let matches = local_track_ids(conn, &candidate_list)?;
    let mut wanted_ids: Vec<String> = Vec::new();
    for (identity, action) in &feedback {
        if *action == "want" {
            for id in matches.get(*identity).into_iter().flatten() {
                if !wanted_ids.contains(id) {
                    wanted_ids.push(id.clone());
                }
            }
        }
    }
    let tracks = public_tracks(conn, &wanted_ids)?;
    let mut result: Vec<Value> = Vec::new();
    for item in &items {
        let identity = item["external_id"].as_str().unwrap_or("");
        let action = feedback.get(identity).copied();
        let track_ids = matches.get(identity).cloned().unwrap_or_default();
        if action == Some("dismiss") || (!track_ids.is_empty() && action != Some("want")) {
            continue;
        }
        let versions: Vec<Value> = track_ids
            .iter()
            .filter_map(|id| tracks.get(id).cloned())
            .collect();
        let reason = item.get("reason").cloned().unwrap_or(Value::Null);
        let reason = if versions.is_empty() {
            reason
        } else {
            json!(reason
                .as_str()
                .unwrap_or("")
                .trim_end_matches(UNMATCHED_SUFFIX)
                .to_string())
        };
        let mut merged = item.clone();
        merged["reason"] = reason;
        merged["local_track"] = if versions.len() == 1 {
            versions[0].clone()
        } else {
            Value::Null
        };
        merged["local_versions"] = if versions.len() > 1 {
            json!(versions)
        } else {
            json!([])
        };
        merged["wanted"] = json!(action == Some("want"));
        result.push(localize_item(merged, english));
    }
    let mut statuses = details
        .get("source_status")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    if !source_candidates.is_empty() {
        for status in &mut statuses {
            let id = status["id"].as_str().unwrap_or("").to_string();
            if matches!(status["status"].as_str(), Some("ok" | "empty")) {
                let source_ids: HashSet<&String> = source_candidates
                    .iter()
                    .filter(|(_, c)| {
                        c["sources"]
                            .as_array()
                            .is_some_and(|s| s.iter().any(|v| v.as_str() == Some(&id)))
                    })
                    .map(|(identity, _)| identity)
                    .collect();
                let matched = source_ids
                    .iter()
                    .filter(|i| matches.contains_key(**i))
                    .count();
                status["matched"] = json!(matched);
                status["unmatched"] = json!(source_ids.len() - matched);
            }
        }
    }
    let mut status = details
        .get("status")
        .and_then(Value::as_str)
        .unwrap_or("empty")
        .to_string();
    if status == "ready" || status == "empty" {
        let open = result.iter().any(|i| {
            i["local_track"].is_null() && i["local_versions"].as_array().is_none_or(Vec::is_empty)
        });
        status = if open { "ready" } else { "empty" }.to_string();
    }
    let wanted_items: Vec<&Value> = result
        .iter()
        .filter(|i| i["wanted"] == json!(true))
        .collect();
    Ok(json!({
        "id": row.id,
        "items": result,
        "wanted_items": wanted_items,
        "generated_at": row.generated_at,
        "next_refresh_at": if row.next_refresh_at != 0.0 { json!(rfc3339_utc(row.next_refresh_at)) } else { Value::Null },
        "cached": cached,
        "stale": row.next_refresh_at != 0.0 && row.next_refresh_at < now_secs(),
        "status": status,
        "warnings": details.get("warnings").cloned().unwrap_or_else(|| json!([])),
        "degraded": details.get("degraded").cloned().unwrap_or(json!(false)),
        "source_status": statuses,
        "connection_id": details.get("connection_id").cloned().unwrap_or_else(|| json!("local")),
        "scope": SCOPE,
    }))
}

fn empty_result(connection_id: &str) -> Value {
    json!({
        "id": null, "items": [], "wanted_items": [], "generated_at": null,
        "next_refresh_at": null, "cached": false, "stale": false, "warnings": [],
        "degraded": false, "source_status": [], "connection_id": connection_id,
        "scope": SCOPE,
    })
}

fn merge(mut base: Value, over: Value) -> Value {
    if let (Some(b), Some(o)) = (base.as_object_mut(), over.as_object()) {
        for (k, v) in o {
            b.insert(k.clone(), v.clone());
        }
    }
    base
}

// ---------------------------------------------------------------------------
// Generation
// ---------------------------------------------------------------------------

fn generation_locks() -> &'static Mutex<HashSet<String>> {
    static LOCKS: OnceLock<Mutex<HashSet<String>>> = OnceLock::new();
    LOCKS.get_or_init(Default::default)
}

struct GenerationGuard(String);

impl Drop for GenerationGuard {
    fn drop(&mut self) {
        if let Ok(mut set) = generation_locks().lock() {
            set.remove(&self.0);
        }
    }
}

async fn acquire_generation(key: String) -> ApiResult<GenerationGuard> {
    for _ in 0..10 {
        {
            let mut set = generation_locks().lock().unwrap_or_else(|e| e.into_inner());
            if set.insert(key.clone()) {
                return Ok(GenerationGuard(key));
            }
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    Err(ApiError::conflict(
        "external_recommendation_generation_in_progress",
    ))
}

/// Python `ExternalRecommendations.external` with environment-configured sources.
pub async fn external(
    state: &AppState,
    user: &AuthUser,
    refresh: bool,
    body: Option<GenerationOptions>,
) -> ApiResult<Value> {
    external_with_env(state, user, refresh, body, SourceEnv::from_env()).await
}

async fn external_with_env(
    state: &AppState,
    user: &AuthUser,
    refresh: bool,
    body: Option<GenerationOptions>,
    env: SourceEnv,
) -> ApiResult<Value> {
    let scope = user.sql_scope();
    let (library_id, options, old) = state.db.read_scoped(&scope, |conn| {
        let library_id = library_or_none(conn, user)?;
        let options = load_options(conn, user, library_id.as_deref(), body.as_ref())?;
        let old = match &library_id {
            Some(id) => load_row(conn, &user.id, id)?,
            None => None,
        };
        Ok((library_id, options, old))
    })?;
    let finish = |value: Value| connection_warnings(value, &options);
    let materialize_row = |row: &StoredRow, cached: bool| -> ApiResult<Value> {
        state.db.read_scoped(&scope, |conn| {
            materialize(conn, user, library_id.as_deref(), row, cached)
        })
    };
    let empty = empty_result(&options.connection_id);
    if !options.external_enabled {
        if refresh {
            return Err(ApiError::conflict("external_recommendations_disabled"));
        }
        let saved = materialize_row(&StoredRow::empty(), true)?;
        // Python: `empty | saved | {"status": "disabled"}` (saved's connection_id wins).
        let merged = merge(merge(empty, saved), json!({"status": "disabled"}));
        return Ok(finish(merged));
    }
    let Some(library_id) = library_id.clone() else {
        if refresh {
            return Err(ApiError::conflict("music_library_required"));
        }
        return Ok(finish(merge(empty, json!({"status": "empty"}))));
    };
    let interval = options.external_refresh_days;
    if !refresh {
        if let Some(old) = &old {
            if interval == 0 || old.next_refresh_at > now_secs() {
                return Ok(finish(materialize_row(old, true)?));
            }
        } else if interval == 0 {
            return Ok(finish(merge(empty, json!({"status": "manual"}))));
        }
        if let Some(old) = &old {
            if now_secs() - old.last_attempt_at < 900.0 {
                return Ok(finish(materialize_row(old, true)?));
            }
        }
    }
    let _guard = acquire_generation(format!("{}:{library_id}", user.id)).await?;
    // Recheck after taking the generation lock: concurrent GETs never bill twice.
    let latest = state
        .db
        .read(|conn| load_row(conn, &user.id, &library_id))?;
    if !refresh {
        if let Some(latest) = &latest {
            if latest.next_refresh_at > now_secs() || now_secs() - latest.last_attempt_at < 900.0 {
                return Ok(finish(materialize_row(latest, true)?));
            }
        }
    }
    let mut adapter = Adapter::new(state, env, options.external_call_limit)?;
    let (candidates, community, mut identities, dismissed) =
        state.db.read_scoped(&scope, |conn| {
            let candidates = seed_candidates(conn, &library_id)?;
            let community = if options.sources.iter().any(|s| s == "community") {
                community_plays(conn)?
            } else {
                HashMap::new()
            };
            let mut identities: HashMap<String, String> = HashMap::new();
            let mut dismissed: HashSet<String> = HashSet::new();
            let mut stmt = conn.prepare(
                "SELECT external_id, action FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2",
            )?;
            for row in stmt.query_map(params![user.id, library_id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })? {
                let (external_id, action) = row?;
                let tail = external_id.rsplit(':').next().unwrap_or("").to_string();
                if action == "dismiss" {
                    dismissed.insert(external_id.clone());
                }
                identities.insert(tail, external_id);
            }
            Ok((candidates, community, identities, dismissed))
        })?;
    let mut seeds = candidates.clone();
    seeds.sort_by(|a, b| {
        let key = |s: &Seed| {
            (
                s.loved,
                s.play_count + community.get(&s.id).copied().unwrap_or(0),
                s.listened_ms,
            )
        };
        key(b).cmp(&key(a))
    });
    seeds.truncate(2);
    let tags: Vec<String> = if !options.lastfm_tags.is_empty() {
        options.lastfm_tags.clone()
    } else {
        let mut genres: Vec<String> = Vec::new();
        for genre in seeds.iter().flat_map(|s| s.genres.iter()) {
            if !genres.contains(genre) {
                genres.push(genre.clone());
            }
        }
        genres.truncate(3);
        genres
    };
    let mut order: Vec<String> = Vec::new();
    let mut items: HashMap<String, Value> = HashMap::new();
    let mut warnings: Vec<Value> = Vec::new();
    let mut statuses: Vec<Value> = Vec::new();
    let mut sources = options.external_sources.clone();
    sources.sort_by_key(|s| s != "apple_music_charts");
    for source in &sources {
        match adapter.collect(source, &seeds, &tags).await {
            Ok((rows, cached)) => {
                statuses.push(json!({
                    "id": source,
                    "status": if rows.is_empty() { "empty" } else { "ok" },
                    "candidate_count": rows.len(), "matched": 0, "unmatched": rows.len(),
                    "cached": cached,
                }));
                for mut row in rows {
                    let identity = row["external_id"].as_str().unwrap_or("").to_string();
                    let tail = identity.rsplit(':').next().unwrap_or("").to_string();
                    let resolved = identities.entry(tail).or_insert(identity).clone();
                    row["external_id"] = json!(resolved);
                    if let Some(existing) = items.get_mut(&resolved) {
                        let extra = row["evidence"].as_array().cloned().unwrap_or_default();
                        if let Some(list) = existing["evidence"].as_array_mut() {
                            for entry in extra {
                                if !list.contains(&entry) {
                                    list.push(entry);
                                }
                            }
                        }
                    } else {
                        order.push(resolved.clone());
                        items.insert(resolved, row);
                    }
                }
            }
            Err(code) => {
                statuses.push(json!({
                    "id": source, "status": "unavailable", "error_code": code,
                    "candidate_count": 0, "matched": 0, "unmatched": 0,
                }));
                warnings.push(json!({"source": source, "code": code}));
            }
        }
    }
    warnings.extend(adapter.warnings.clone());
    let ordered: Vec<&Value> = order.iter().filter_map(|k| items.get(k)).collect();
    let known = state
        .db
        .read_scoped(&scope, |conn| local_track_ids(conn, &ordered))?;
    let priority = |source: &str| match source {
        "lastfm_artists" => 0,
        "lastfm_similar" => 1,
        "lastfm_tags" => 2,
        _ => 3,
    };
    let mut bucket_sources = options.external_sources.clone();
    bucket_sources.sort_by_key(|s| priority(s));
    let buckets: Vec<Vec<&Value>> = bucket_sources
        .iter()
        .map(|source| {
            order
                .iter()
                .filter(|identity| !known.contains_key(*identity) && !dismissed.contains(*identity))
                .filter_map(|identity| items.get(identity))
                .filter(|item| {
                    item["evidence"]
                        .as_array()
                        .is_some_and(|e| e.iter().any(|x| x["source"].as_str() == Some(source)))
                })
                .collect()
        })
        .collect();
    let mut selected: Vec<Value> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for index in 0..buckets.iter().map(Vec::len).max().unwrap_or(0) {
        for bucket in &buckets {
            if let Some(item) = bucket.get(index) {
                let id = item["external_id"].as_str().unwrap_or("").to_string();
                if seen.insert(id) {
                    selected.push((*item).clone());
                }
            }
        }
    }
    selected.truncate(80);
    for item in &mut selected {
        let mut summaries: Vec<String> = Vec::new();
        for evidence in item["evidence"].as_array().into_iter().flatten() {
            let summary = evidence["summary"].as_str().unwrap_or("").to_string();
            if !summaries.contains(&summary) {
                summaries.push(summary);
            }
        }
        item["reason"] = json!(format!("{}{UNMATCHED_SUFFIX}", summaries.join(" / ")));
    }
    if options.external_use_ai && options.connection_id != "local" && !selected.is_empty() {
        // Model-assisted selection needs the agent platform, which this build lacks.
        warnings.push(json!({"source": "ai", "code": "agent_platform_unavailable"}));
    }
    selected.truncate(options.count);
    let source_candidates: Map<String, Value> = order
        .iter()
        .filter_map(|identity| {
            let item = items.get(identity)?;
            let mut entry = Map::new();
            for field in ["external_id", "name", "artists", "album", "aliases"] {
                if let Some(v) = item.get(field) {
                    entry.insert(field.to_string(), v.clone());
                }
            }
            let sources: Vec<Value> = item["evidence"]
                .as_array()
                .into_iter()
                .flatten()
                .map(|e| e["source"].clone())
                .collect();
            entry.insert("sources".into(), json!(sources));
            Some((identity.clone(), Value::Object(entry)))
        })
        .collect();
    let mut detail = json!({
        "status": if selected.is_empty() { "empty" } else { "ready" },
        "warnings": warnings,
        "degraded": !warnings.is_empty(),
        "source_status": statuses,
        "source_candidates": source_candidates,
        "connection_id": options.connection_id,
        "source_calls": adapter.calls,
    });
    let any_ok = statuses.iter().any(|s| s["status"] == "ok");
    if items.is_empty() && !warnings.is_empty() && !any_ok {
        if let Some(old) = old {
            let previous: Vec<Value> = serde_json::from_str(&old.items).unwrap_or_default();
            detail["status"] = json!(if previous.is_empty() {
                "unavailable"
            } else {
                "ready"
            });
            let mut row = old.clone();
            row.last_attempt_at = now_secs();
            row.details = detail.to_string();
            let (attempt, details) = (row.last_attempt_at, row.details.clone());
            state.db.write(|conn| {
                conn.execute(
                    "UPDATE recommendation_external SET last_attempt_at=?1,details=?2 WHERE user_id=?3 AND library_id=?4",
                    params![attempt, details, user.id, library_id],
                )?;
                Ok(())
            })?;
            return Ok(finish(materialize_row(&row, true)?));
        }
        detail["status"] = json!("unavailable");
    }
    let unavailable = detail["status"] == "unavailable";
    let row = StoredRow {
        id: Some(uuid::Uuid::new_v4().simple().to_string()),
        generated_at: Some(now_iso()),
        next_refresh_at: if interval != 0 {
            now_secs()
                + if unavailable {
                    900.0
                } else {
                    interval as f64 * 86400.0
                }
        } else {
            0.0
        },
        last_attempt_at: now_secs(),
        items: serde_json::to_string(&selected).unwrap_or_else(|_| "[]".into()),
        details: detail.to_string(),
    };
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO recommendation_external VALUES (?1,?2,?3,?4,?5,?6,?7,?8) ON CONFLICT(user_id,library_id) \
             DO UPDATE SET id=excluded.id,generated_at=excluded.generated_at,next_refresh_at=excluded.next_refresh_at,\
             last_attempt_at=excluded.last_attempt_at,items=excluded.items,details=excluded.details",
            params![
                user.id,
                library_id,
                row.id,
                row.generated_at,
                row.next_refresh_at,
                row.last_attempt_at,
                row.items,
                row.details
            ],
        )?;
        Ok(())
    })?;
    Ok(finish(materialize_row(&row, false)?))
}

// ---------------------------------------------------------------------------
// Handlers
// ---------------------------------------------------------------------------

async fn external_get(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    Ok(Json(external(&state, &user, false, None).await?))
}

async fn external_refresh(
    State(state): State<AppState>,
    user: AuthUser,
    body: Bytes,
) -> ApiResult<Json<Value>> {
    let body = parse_generation(&body)?;
    Ok(Json(external(&state, &user, true, body).await?))
}

fn valid_external_id(id: &str) -> bool {
    let Some((prefix, hash)) = id.split_once(':') else {
        return false;
    };
    matches!(prefix, "lastfm" | "apple_music")
        && hash.len() == 64
        && hash.chars().all(|c| matches!(c, '0'..='9' | 'a'..='f'))
}

async fn external_feedback(
    State(state): State<AppState>,
    user: AuthUser,
    body: Bytes,
) -> ApiResult<Json<Value>> {
    let value: Value =
        serde_json::from_slice(&body).map_err(|_| ApiError::unprocessable("invalid_json_body"))?;
    let obj = value
        .as_object()
        .filter(|o| o.keys().all(|k| k == "external_id" || k == "action"))
        .ok_or_else(|| ApiError::unprocessable("invalid_request_body"))?;
    let external_id = obj
        .get("external_id")
        .and_then(Value::as_str)
        .filter(|id| valid_external_id(id))
        .ok_or_else(|| ApiError::unprocessable("invalid_external_id"))?
        .to_string();
    let action = obj
        .get("action")
        .and_then(Value::as_str)
        .filter(|a| matches!(*a, "want" | "dismiss" | "clear"))
        .ok_or_else(|| ApiError::unprocessable("invalid_action"))?
        .to_string();
    let scope = user.sql_scope();
    state.db.write_scoped(&scope, |conn| {
        let Some(library_id) = library_or_none(conn, &user)? else {
            return Err(ApiError::not_found("external_recommendation_not_found"));
        };
        let tx = conn.transaction()?;
        let stored: Option<String> = tx
            .query_row(
                "SELECT items FROM recommendation_external WHERE user_id=?1 AND library_id=?2",
                params![user.id, library_id],
                |r| r.get(0),
            )
            .optional()?;
        let from_batch = stored
            .and_then(|raw| serde_json::from_str::<Vec<Value>>(&raw).ok())
            .and_then(|items| {
                items
                    .into_iter()
                    .find(|i| i["external_id"].as_str() == Some(&external_id))
            });
        let previous: Option<String> = tx
            .query_row(
                "SELECT item FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2 AND external_id=?3",
                params![user.id, library_id, external_id],
                |r| r.get(0),
            )
            .optional()?;
        let item = match from_batch {
            Some(item) => item,
            None => previous
                .as_deref()
                .and_then(|raw| serde_json::from_str(raw).ok())
                .ok_or_else(|| ApiError::not_found("external_recommendation_not_found"))?,
        };
        if action == "clear" {
            tx.execute(
                "DELETE FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2 AND external_id=?3",
                params![user.id, library_id, external_id],
            )?;
        } else {
            if previous.is_none() {
                let size: i64 = tx.query_row(
                    "SELECT count(*) FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2",
                    params![user.id, library_id],
                    |r| r.get(0),
                )?;
                if size >= 5000 {
                    return Err(ApiError::conflict("external_feedback_limit_reached"));
                }
            }
            if action == "want" {
                let size: i64 = tx.query_row(
                    "SELECT count(*) FROM recommendation_external_feedback WHERE user_id=?1 AND library_id=?2 AND action='want' AND external_id<>?3",
                    params![user.id, library_id, external_id],
                    |r| r.get(0),
                )?;
                if size >= 500 {
                    return Err(ApiError::conflict("external_wanted_limit_reached"));
                }
            }
            tx.execute(
                "INSERT INTO recommendation_external_feedback VALUES (?1,?2,?3,?4,?5,?6) ON CONFLICT(user_id,library_id,external_id) \
                 DO UPDATE SET action=excluded.action,updated_at=excluded.updated_at,item=excluded.item",
                params![user.id, library_id, external_id, action, now_iso(), item.to_string()],
            )?;
        }
        tx.commit()?;
        Ok(())
    })?;
    Ok(Json(json!({ "ok": true })))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;
    use tempfile::TempDir;
    use tokio::net::TcpListener;
    use ws_core::{auth::Role, config::Config, db::Db};

    fn test_state() -> (TempDir, AppState, AuthUser) {
        let tmp = TempDir::new().unwrap();
        let data_dir = tmp.path().join("data");
        let music_dir = tmp.path().join("music");
        std::fs::create_dir_all(&data_dir).unwrap();
        std::fs::create_dir_all(&music_dir).unwrap();
        let config = Config::for_test(&data_dir, &music_dir);
        let db = Db::open(config.db_path()).unwrap();
        db.write(|conn| {
            conn.execute(
                "INSERT INTO libraries(id, root, name, enabled) VALUES ('lib1', ?1, 'Test', 1)",
                params![music_dir.to_string_lossy().to_string()],
            )?;
            conn.execute(
                "INSERT INTO scan_runs(id, library_id, status, started_at, counts) VALUES ('r1', 'lib1', 'completed', '2026-01-01T00:00:00Z', '{}')",
                [],
            )?;
            conn.execute(
                "INSERT INTO tracks(id, library_id, path, title, title_source, artists, album_artists, duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album)
                 VALUES ('t1', 'lib1', 'owned.flac', '曲目01.flac', 'tag', '[\"艺人1\"]', '[]', 1000, 'flac', 0, 100, 1, 'available', 'r1', '曲目01.flac 艺人1', '专辑1')",
                [],
            )?;
            conn.execute("UPDATE provider_settings SET enabled = 1, lastfm = 1 WHERE id = 1", [])?;
            Ok(())
        })
        .unwrap();
        // Write synthetic Last.fm credentials into <data>/providers/.env
        let providers_dir = data_dir.join("providers");
        std::fs::create_dir_all(&providers_dir).unwrap();
        std::fs::write(
            providers_dir.join(".env"),
            r#"{"api_key":"test-key","api_secret":"test-secret"}"#,
        )
        .unwrap();
        let state = AppState::new(config, db);
        let user = AuthUser {
            id: "admin".to_string(),
            username: "admin".to_string(),
            profile: "owner".to_string(),
            role: Role::Owner,
            version: 1,
            display_name: "Admin".to_string(),
            email: "".to_string(),
            enabled: true,
            language: "zh".to_string(),
            token_scopes: None,
            session_token_hash: None,
            allowed_libraries: None,
            requested_library_id: Some("lib1".to_string()),
        };
        (tmp, state, user)
    }

    fn save_prefs(
        state: &AppState,
        enabled: bool,
        refresh_days: i64,
        sources: &[&str],
        call_limit: i64,
    ) {
        let sources_json = serde_json::to_string(sources).unwrap();
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO recommendation_preferences(user_id, library_id, version, external_enabled, external_refresh_days, external_sources, external_call_limit)
                     VALUES ('admin', 'lib1', 1, ?1, ?2, ?3, ?4)
                     ON CONFLICT(user_id, library_id) DO UPDATE SET
                       external_enabled = excluded.external_enabled,
                       external_refresh_days = excluded.external_refresh_days,
                       external_sources = excluded.external_sources,
                       external_call_limit = excluded.external_call_limit",
                    params![enabled as i64, refresh_days, sources_json, call_limit],
                )?;
                Ok(())
            })
            .unwrap();
    }

    async fn spawn_mock_server() -> (String, Arc<AtomicUsize>) {
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_apple = Arc::clone(&hits);
        let hits_lfm = Arc::clone(&hits);
        let app = Router::new()
            .route(
                "/apple/{region}/music/most-played/100/songs.json",
                get(move |axum::extract::Path(region): axum::extract::Path<String>| {
                    let hits = Arc::clone(&hits_apple);
                    async move {
                        hits.fetch_add(1, Ordering::SeqCst);
                        Json(json!({
                            "feed": {
                                "results": [
                                    {
                                        "name": "跨区新歌",
                                        "artistName": "合成艺人",
                                        "url": format!("https://music.apple.com/{region}/album/synthetic/1?i=2&tracking=ignored")
                                    },
                                    {
                                        "name": format!("{region} 新歌"),
                                        "artistName": "合成艺人",
                                        "url": "https://music.apple.com.invalid/hk/album/123"
                                    },
                                    { "name": "曲目01.flac", "artistName": "艺人1" },
                                    { "name": "缺少艺人" }
                                ]
                            }
                        }))
                    }
                }),
            )
            .route(
                "/lastfm",
                get(move || {
                    let hits = Arc::clone(&hits_lfm);
                    async move {
                        hits.fetch_add(1, Ordering::SeqCst);
                        Json(json!({
                            "tracks": {
                                "track": [
                                    {
                                        "name": "跨区新歌",
                                        "artist": { "name": "合成艺人" },
                                        "url": "https://www.last.fm/music/a/_/b?tracking=remove"
                                    },
                                    {
                                        "name": "Lastfm 独有",
                                        "artist": { "name": "合成艺人" }
                                    }
                                ]
                            }
                        }))
                    }
                }),
            );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        (format!("http://{addr}"), hits)
    }

    #[tokio::test]
    async fn disabled_and_manual_modes_match_python() {
        let (_tmp, state, user) = test_state();
        let env = SourceEnv {
            lastfm_url: "http://127.0.0.1:1/lastfm".into(),
            apple_url: "http://127.0.0.1:1/apple/".into(),
            min_interval: 0.0,
        };
        let res = external_with_env(&state, &user, false, None, env.clone())
            .await
            .unwrap();
        assert_eq!(res["status"], "disabled");
        assert_eq!(res["items"], json!([]));
        assert_eq!(res["scope"], SCOPE);

        let err = external_with_env(&state, &user, true, None, env.clone())
            .await
            .unwrap_err();
        assert_eq!(err.detail(), "external_recommendations_disabled");

        save_prefs(&state, true, 0, &["apple_music_charts"], 6);
        let manual = external_with_env(&state, &user, false, None, env)
            .await
            .unwrap();
        assert_eq!(manual["status"], "manual");
    }

    #[tokio::test]
    async fn apple_charts_merge_cache_match_and_call_limit() {
        let (base, hits) = spawn_mock_server().await;
        let (_tmp, state, user) = test_state();
        let env = SourceEnv {
            lastfm_url: format!("{base}/lastfm"),
            apple_url: format!("{base}/apple/"),
            min_interval: 0.0,
        };
        save_prefs(&state, true, 7, &["apple_music_charts"], 6);

        let first = external_with_env(&state, &user, true, None, env.clone())
            .await
            .unwrap();
        assert_eq!(hits.load(Ordering::SeqCst), 3);
        assert_eq!(first["status"], "ready");
        assert_eq!(first["degraded"], false);
        assert_eq!(first["cached"], false);
        let names: Vec<&str> = first["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|i| i["name"].as_str().unwrap())
            .collect();
        assert_eq!(names, vec!["跨区新歌", "cn 新歌", "hk 新歌", "tw 新歌"]);
        let shared = &first["items"][0];
        assert_eq!(
            shared["source_url"],
            "https://music.apple.com/cn/album/synthetic/1?i=2"
        );
        assert_eq!(shared["evidence"].as_array().unwrap().len(), 3);
        assert!(first["items"][1]["source_url"].is_null());
        assert_eq!(first["source_status"][0]["matched"], 1);
        assert_eq!(first["source_status"][0]["candidate_count"], 5);

        // Second refresh hits recommendation_source_cache (no extra HTTP requests).
        let second = external_with_env(&state, &user, true, None, env.clone())
            .await
            .unwrap();
        assert_eq!(hits.load(Ordering::SeqCst), 3);
        assert_eq!(second["source_status"][0]["cached"], true);

        // Call budget exhaustion degrades cleanly on uncached source.
        let (_tmp2, state2, user2) = test_state();
        save_prefs(&state2, true, 7, &["apple_music_charts"], 2);
        hits.store(0, Ordering::SeqCst);
        let limited = external_with_env(&state2, &user2, true, None, env)
            .await
            .unwrap();
        assert_eq!(hits.load(Ordering::SeqCst), 2);
        assert_eq!(limited["degraded"], true);
        let codes: Vec<&str> = limited["warnings"]
            .as_array()
            .unwrap()
            .iter()
            .map(|w| w["code"].as_str().unwrap())
            .collect();
        assert!(codes.contains(&"source_call_budget_exhausted"));
    }

    #[tokio::test]
    async fn feedback_persists_across_lastfm_and_apple_by_recording_hash() {
        let (base, _hits) = spawn_mock_server().await;
        let (_tmp, state, user) = test_state();
        let env = SourceEnv {
            lastfm_url: format!("{base}/lastfm"),
            apple_url: format!("{base}/apple/"),
            min_interval: 0.0,
        };
        save_prefs(&state, true, 7, &["lastfm_charts"], 6);

        let initial = external_with_env(&state, &user, true, None, env.clone())
            .await
            .unwrap();
        let first = &initial["items"][0];
        let ext_id = first["external_id"].as_str().unwrap().to_string();
        assert!(ext_id.starts_with("lastfm:"));
        assert_eq!(first["source_url"], "https://www.last.fm/music/a/_/b");

        // Dismiss via feedback handler
        let body = Bytes::from(json!({ "external_id": ext_id, "action": "dismiss" }).to_string());
        let ok = external_feedback(State(state.clone()), user.clone(), body)
            .await
            .unwrap();
        assert_eq!(ok.0["ok"], true);

        // Switching to Apple Music keeps the dismissed recording filtered out.
        save_prefs(&state, true, 7, &["apple_music_charts"], 6);
        let after = external_with_env(&state, &user, true, None, env.clone())
            .await
            .unwrap();
        let names: Vec<&str> = after["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|i| i["name"].as_str().unwrap())
            .collect();
        assert!(!names.contains(&"跨区新歌"));
        assert!(names.contains(&"cn 新歌"));

        // Invalid feedback payload -> 422
        let bad = external_feedback(
            State(state.clone()),
            user.clone(),
            Bytes::from(r#"{"external_id":"bad","action":"want"}"#),
        )
        .await
        .unwrap_err();
        assert_eq!(bad.status(), axum::http::StatusCode::UNPROCESSABLE_ENTITY);

        // Unknown valid-shaped external_id -> 404
        let missing_id = format!("lastfm:{}", "0".repeat(64));
        let missing = external_feedback(
            State(state),
            user,
            Bytes::from(json!({ "external_id": missing_id, "action": "want" }).to_string()),
        )
        .await
        .unwrap_err();
        assert_eq!(missing.status(), axum::http::StatusCode::NOT_FOUND);
    }
}

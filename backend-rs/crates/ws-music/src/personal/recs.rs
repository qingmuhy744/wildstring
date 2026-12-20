//! Recommendation preferences, daily batches, feedback and listening rankings.
//!
//! Parity port of Python `mobile_experience.py`, `recommendations.py` (local engine),
//! and `recommendation_rankings.py`.

use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use axum::{
    body::Bytes,
    extract::{Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use chrono::{Duration, FixedOffset, Utc};
use parking_lot::Mutex;
use regex::Regex;
use rusqlite::{functions::FunctionFlags, params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use ws_core::{
    auth::AuthUser,
    browse_keys::normalize,
    error::{ApiError, ApiResult},
    state::AppState,
};

use super::{fetch_tracks, require_client};
use crate::helpers::{
    now_iso, now_ts,
    params::{QueryParams, RouteError, RouteResult},
    sha256_hex,
};

const ALL_SOURCES: &[&str] = &[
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
const LOCAL_SOURCES: &[&str] = &["personal", "community", "discovery", "revisit"];
const EXTERNAL_SOURCES: &[&str] = &[
    "lastfm_charts",
    "lastfm_tags",
    "lastfm_artists",
    "apple_music_charts",
    "lastfm_similar",
];
const DEFAULT_SOURCES: &[&str] = LOCAL_SOURCES;
const DEFAULT_EXTERNAL_SOURCES: &[&str] = &["lastfm_charts", "lastfm_tags", "lastfm_artists"];
const REFRESH_DAYS_ALLOWED: &[i64] = &[0, 1, 3, 7, 14, 30];
const FEEDBACK_ACTIONS: &[&str] = &["dismiss_track", "less_artist", "accept", "skip", "complete"];
const DAILY_TIME_RE_STR: &str = r"^(?:[01]\d|2[0-3]):[0-5]\d$";

static DAILY_TIME_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(DAILY_TIME_RE_STR).expect("valid daily_time regex"));
static DAILY_LOCK: Mutex<()> = Mutex::new(());

pub(super) fn router() -> Router<AppState> {
    Router::new()
        .route(
            "/api/v1/recommendations/preferences",
            get(get_preferences).put(put_preferences),
        )
        .route("/api/v1/recommendations/daily", get(get_daily))
        .route(
            "/api/v1/recommendations/daily/cached",
            get(get_cached_daily),
        )
        .route("/api/v1/recommendations/daily/refresh", post(refresh_daily))
        .route("/api/v1/recommendations/feedback", post(post_feedback))
        .route("/api/v1/recommendations/rankings", get(get_rankings))
}

fn private_response(mut resp: Response) -> Response {
    resp.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("private, no-store"),
    );
    resp.headers_mut()
        .insert(header::VARY, header::HeaderValue::from_static("Cookie"));
    resp
}

fn wrap_result(result: RouteResult<Response>) -> Response {
    let resp = match result {
        Ok(r) => r,
        Err(e) => e.into_response(),
    };
    private_response(resp)
}

fn json_ok(value: Value) -> RouteResult<Response> {
    Ok((StatusCode::OK, Json(value)).into_response())
}

fn body_error(field: &str, kind: &str, msg: &str, input: Value, ctx: Option<Value>) -> Value {
    let mut entry = json!({
        "type": kind,
        "loc": ["body", field],
        "msg": msg,
        "input": input,
    });
    if let Some(ctx) = ctx {
        entry["ctx"] = ctx;
    }
    entry
}

fn json_invalid_error(raw: &Bytes) -> RouteError {
    RouteError::Validation(vec![json!({
        "type": "json_invalid",
        "loc": ["body", 0],
        "msg": "JSON decode error",
        "input": Value::Null,
        "ctx": { "error": String::from_utf8_lossy(raw).chars().take(120).collect::<String>() },
    })])
}

fn parse_body_object(raw: &Bytes) -> RouteResult<Map<String, Value>> {
    if raw.is_empty() {
        return Err(RouteError::Validation(vec![json!({
            "type": "missing",
            "loc": ["body"],
            "msg": "Field required",
            "input": Value::Null,
        })]));
    }
    let value: Value = serde_json::from_slice(raw).map_err(|_| json_invalid_error(raw))?;
    match value {
        Value::Object(map) => Ok(map),
        other => Err(RouteError::Validation(vec![json!({
            "type": "model_type",
            "loc": ["body"],
            "msg": "Input should be a valid dictionary or object",
            "input": other,
        })])),
    }
}

fn parse_optional_body_object(raw: &Bytes) -> RouteResult<Option<Map<String, Value>>> {
    if raw.is_empty() || raw.iter().all(|b| b.is_ascii_whitespace()) {
        return Ok(None);
    }
    let value: Value = serde_json::from_slice(raw).map_err(|_| json_invalid_error(raw))?;
    match value {
        Value::Null => Ok(None),
        Value::Object(map) => Ok(Some(map)),
        other => Err(RouteError::Validation(vec![json!({
            "type": "model_type",
            "loc": ["body"],
            "msg": "Input should be a valid dictionary or object",
            "input": other,
        })])),
    }
}

fn strict_bool(field: &str, v: &Value, errors: &mut Vec<Value>) -> Option<bool> {
    match v {
        Value::Bool(b) => Some(*b),
        other => {
            errors.push(body_error(
                field,
                "bool_type",
                "Input should be a valid boolean",
                other.clone(),
                None,
            ));
            None
        }
    }
}

fn strict_int(
    field: &str,
    v: &Value,
    ge: Option<i64>,
    le: Option<i64>,
    errors: &mut Vec<Value>,
) -> Option<i64> {
    let Some(n) = v.as_i64() else {
        errors.push(body_error(
            field,
            "int_type",
            "Input should be a valid integer",
            v.clone(),
            None,
        ));
        return None;
    };
    if let Some(ge) = ge {
        if n < ge {
            errors.push(body_error(
                field,
                "greater_than_equal",
                &format!("Input should be greater than or equal to {ge}"),
                v.clone(),
                Some(json!({ "ge": ge })),
            ));
            return None;
        }
    }
    if let Some(le) = le {
        if n > le {
            errors.push(body_error(
                field,
                "less_than_equal",
                &format!("Input should be less than or equal to {le}"),
                v.clone(),
                Some(json!({ "le": le })),
            ));
            return None;
        }
    }
    Some(n)
}

fn strict_opt_string(
    field: &str,
    v: &Value,
    max_len: usize,
    errors: &mut Vec<Value>,
) -> Option<Option<String>> {
    match v {
        Value::Null => Some(None),
        Value::String(s) => {
            let trimmed = s.trim().to_string();
            if trimmed.chars().count() > max_len {
                errors.push(body_error(
                    field,
                    "string_too_long",
                    &format!("String should have at most {max_len} characters"),
                    v.clone(),
                    Some(json!({ "max_length": max_len })),
                ));
                return None;
            }
            Some(Some(trimmed))
        }
        other => {
            errors.push(body_error(
                field,
                "string_type",
                "Input should be a valid string",
                other.clone(),
                None,
            ));
            None
        }
    }
}

fn strict_string_list(
    field: &str,
    v: &Value,
    max_len: usize,
    allowed: Option<&[&str]>,
    errors: &mut Vec<Value>,
) -> Option<Vec<String>> {
    let Some(arr) = v.as_array() else {
        errors.push(body_error(
            field,
            "list_type",
            "Input should be a valid list",
            v.clone(),
            None,
        ));
        return None;
    };
    if arr.len() > max_len {
        errors.push(body_error(
            field,
            "too_long",
            &format!(
                "List should have at most {max_len} items after validation, not {}",
                arr.len()
            ),
            v.clone(),
            Some(json!({ "max_length": max_len })),
        ));
        return None;
    }
    let mut out = Vec::with_capacity(arr.len());
    let mut ok = true;
    for (idx, item) in arr.iter().enumerate() {
        let Some(s) = item.as_str() else {
            errors.push(json!({
                "type": "string_type",
                "loc": ["body", field, idx],
                "msg": "Input should be a valid string",
                "input": item.clone(),
            }));
            ok = false;
            continue;
        };
        let trimmed = s.trim();
        if let Some(allowed) = allowed {
            if !allowed.contains(&trimmed) {
                let expected = allowed
                    .iter()
                    .map(|a| format!("'{a}'"))
                    .collect::<Vec<_>>()
                    .join(", ");
                errors.push(json!({
                    "type": "literal_error",
                    "loc": ["body", field, idx],
                    "msg": format!("Input should be {expected}"),
                    "input": item.clone(),
                    "ctx": { "expected": expected },
                }));
                ok = false;
                continue;
            }
        }
        out.push(trimmed.to_string());
    }
    ok.then_some(out)
}

fn dedup_preserve(items: impl IntoIterator<Item = String>) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for item in items {
        if seen.insert(item.clone()) {
            out.push(item);
        }
    }
    out
}

#[derive(Debug, Clone)]
struct Prefs {
    version: i64,
    use_ai: bool,
    use_lastfm: bool,
    count: i64,
    connection_id: String,
    sources: Vec<String>,
    lastfm_tags: Vec<String>,
    external_enabled: bool,
    external_refresh_days: i64,
    external_sources: Vec<String>,
    external_use_ai: bool,
    external_call_limit: i64,
    daily_enabled: bool,
    daily_time: String,
}

impl Default for Prefs {
    fn default() -> Self {
        Self {
            version: 1,
            use_ai: false,
            use_lastfm: false,
            count: 20,
            connection_id: "local".to_string(),
            sources: DEFAULT_SOURCES.iter().map(|s| s.to_string()).collect(),
            lastfm_tags: Vec::new(),
            external_enabled: false,
            external_refresh_days: 7,
            external_sources: DEFAULT_EXTERNAL_SOURCES
                .iter()
                .map(|s| s.to_string())
                .collect(),
            external_use_ai: false,
            external_call_limit: 6,
            daily_enabled: false,
            daily_time: "00:00".to_string(),
        }
    }
}

impl Prefs {
    fn to_json(&self) -> Value {
        json!({
            "version": self.version,
            "use_ai": self.use_ai,
            "use_lastfm": self.use_lastfm,
            "count": self.count,
            "connection_id": self.connection_id,
            "sources": self.sources,
            "lastfm_tags": self.lastfm_tags,
            "external_enabled": self.external_enabled,
            "external_refresh_days": self.external_refresh_days,
            "external_sources": self.external_sources,
            "external_use_ai": self.external_use_ai,
            "external_call_limit": self.external_call_limit,
            "daily_enabled": self.daily_enabled,
            "daily_time": self.daily_time,
        })
    }
}

struct PrefsPatch {
    fields_set: HashSet<String>,
    version: i64,
    use_ai: bool,
    use_lastfm: bool,
    count: i64,
    connection_id: Option<String>,
    sources: Vec<String>,
    lastfm_tags: Vec<String>,
    external_enabled: bool,
    external_refresh_days: i64,
    external_sources: Vec<String>,
    external_use_ai: bool,
    external_call_limit: i64,
    daily_enabled: bool,
    daily_time: String,
}

fn parse_preferences_body(raw: &Bytes) -> RouteResult<PrefsPatch> {
    let map = parse_body_object(raw)?;
    let mut errors = Vec::new();
    const KNOWN: &[&str] = &[
        "version",
        "use_ai",
        "use_lastfm",
        "count",
        "connection_id",
        "sources",
        "lastfm_tags",
        "external_enabled",
        "external_refresh_days",
        "external_sources",
        "external_use_ai",
        "external_call_limit",
        "daily_enabled",
        "daily_time",
    ];
    for (k, v) in &map {
        if !KNOWN.contains(&k.as_str()) {
            errors.push(body_error(
                k,
                "extra_forbidden",
                "Extra inputs are not permitted",
                v.clone(),
                None,
            ));
        }
    }
    let fields_set: HashSet<String> = map.keys().cloned().collect();
    let version = match map.get("version") {
        None => {
            errors.push(body_error(
                "version",
                "missing",
                "Field required",
                Value::Null,
                None,
            ));
            1
        }
        Some(v) => strict_int("version", v, Some(1), None, &mut errors).unwrap_or(1),
    };
    let use_ai = map
        .get("use_ai")
        .and_then(|v| strict_bool("use_ai", v, &mut errors))
        .unwrap_or(false);
    let use_lastfm = map
        .get("use_lastfm")
        .and_then(|v| strict_bool("use_lastfm", v, &mut errors))
        .unwrap_or(false);
    let count = map
        .get("count")
        .and_then(|v| strict_int("count", v, Some(1), Some(50), &mut errors))
        .unwrap_or(20);
    let connection_id = map
        .get("connection_id")
        .and_then(|v| strict_opt_string("connection_id", v, 128, &mut errors))
        .flatten();
    let sources = map
        .get("sources")
        .and_then(|v| {
            strict_string_list(
                "sources",
                v,
                ALL_SOURCES.len(),
                Some(ALL_SOURCES),
                &mut errors,
            )
        })
        .unwrap_or_else(|| DEFAULT_SOURCES.iter().map(|s| s.to_string()).collect());
    let lastfm_tags = match map.get("lastfm_tags") {
        None => Vec::new(),
        Some(v) => {
            let parsed = strict_string_list("lastfm_tags", v, 3, None, &mut errors);
            if let Some(tags) = parsed {
                if tags.iter().any(|t| {
                    t.trim().is_empty()
                        || t.chars().count() > 50
                        || t.chars().any(|c| (c as u32) < 32)
                }) {
                    errors.push(body_error(
                        "lastfm_tags",
                        "value_error",
                        "invalid_recommendation_tag",
                        v.clone(),
                        None,
                    ));
                    Vec::new()
                } else {
                    dedup_preserve(tags.into_iter().map(|t| t.trim().to_string()))
                }
            } else {
                Vec::new()
            }
        }
    };
    let external_enabled = map
        .get("external_enabled")
        .and_then(|v| strict_bool("external_enabled", v, &mut errors))
        .unwrap_or(false);
    let external_refresh_days = match map.get("external_refresh_days") {
        None => 7,
        Some(v) => {
            if let Some(n) = v.as_i64() {
                if REFRESH_DAYS_ALLOWED.contains(&n) {
                    n
                } else {
                    errors.push(body_error(
                        "external_refresh_days",
                        "literal_error",
                        "Input should be 0, 1, 3, 7, 14 or 30",
                        v.clone(),
                        Some(json!({ "expected": "0, 1, 3, 7, 14 or 30" })),
                    ));
                    7
                }
            } else {
                errors.push(body_error(
                    "external_refresh_days",
                    "value_error",
                    "invalid_refresh_interval",
                    v.clone(),
                    None,
                ));
                7
            }
        }
    };
    let external_sources = map
        .get("external_sources")
        .and_then(|v| {
            strict_string_list(
                "external_sources",
                v,
                EXTERNAL_SOURCES.len(),
                Some(EXTERNAL_SOURCES),
                &mut errors,
            )
        })
        .unwrap_or_else(|| {
            DEFAULT_EXTERNAL_SOURCES
                .iter()
                .map(|s| s.to_string())
                .collect()
        });
    let external_use_ai = map
        .get("external_use_ai")
        .and_then(|v| strict_bool("external_use_ai", v, &mut errors))
        .unwrap_or(false);
    let external_call_limit = map
        .get("external_call_limit")
        .and_then(|v| strict_int("external_call_limit", v, Some(1), Some(8), &mut errors))
        .unwrap_or(6);
    let daily_enabled = map
        .get("daily_enabled")
        .and_then(|v| strict_bool("daily_enabled", v, &mut errors))
        .unwrap_or(false);
    let daily_time = match map.get("daily_time") {
        None => "00:00".to_string(),
        Some(Value::String(s)) => {
            let t = s.trim();
            if DAILY_TIME_RE.is_match(t) {
                t.to_string()
            } else {
                errors.push(body_error(
                    "daily_time",
                    "string_pattern_mismatch",
                    &format!("String should match pattern '{DAILY_TIME_RE_STR}'"),
                    Value::String(s.clone()),
                    Some(json!({ "pattern": DAILY_TIME_RE_STR })),
                ));
                "00:00".to_string()
            }
        }
        Some(other) => {
            errors.push(body_error(
                "daily_time",
                "string_type",
                "Input should be a valid string",
                other.clone(),
                None,
            ));
            "00:00".to_string()
        }
    };
    if !errors.is_empty() {
        return Err(RouteError::Validation(errors));
    }
    Ok(PrefsPatch {
        fields_set,
        version,
        use_ai,
        use_lastfm,
        count,
        connection_id,
        sources,
        lastfm_tags,
        external_enabled,
        external_refresh_days,
        external_sources,
        external_use_ai,
        external_call_limit,
        daily_enabled,
        daily_time,
    })
}

struct GenOptionsBody {
    explicit_connection: bool,
    connection_id: Option<String>,
    sources: Option<Vec<String>>,
}

fn parse_gen_options(raw: &Bytes) -> RouteResult<Option<GenOptionsBody>> {
    let Some(map) = parse_optional_body_object(raw)? else {
        return Ok(None);
    };
    let mut errors = Vec::new();
    for (k, v) in &map {
        if !matches!(k.as_str(), "connection_id" | "sources") {
            errors.push(body_error(
                k,
                "extra_forbidden",
                "Extra inputs are not permitted",
                v.clone(),
                None,
            ));
        }
    }
    let explicit_connection = map.contains_key("connection_id");
    let connection_id = map
        .get("connection_id")
        .and_then(|v| strict_opt_string("connection_id", v, 128, &mut errors))
        .flatten();
    let sources = map.get("sources").and_then(|v| {
        if v.is_null() {
            None
        } else {
            strict_string_list(
                "sources",
                v,
                ALL_SOURCES.len(),
                Some(ALL_SOURCES),
                &mut errors,
            )
        }
    });
    if !errors.is_empty() {
        return Err(RouteError::Validation(errors));
    }
    Ok(Some(GenOptionsBody {
        explicit_connection,
        connection_id,
        sources,
    }))
}

struct FeedbackBody {
    event_id: String,
    track_id: String,
    action: String,
}

fn parse_feedback_body(raw: &Bytes) -> RouteResult<FeedbackBody> {
    let map = parse_body_object(raw)?;
    let mut errors = Vec::new();
    for (k, v) in &map {
        if !matches!(k.as_str(), "event_id" | "track_id" | "action") {
            errors.push(body_error(
                k,
                "extra_forbidden",
                "Extra inputs are not permitted",
                v.clone(),
                None,
            ));
        }
    }
    let event_id = match map.get("event_id") {
        None => {
            errors.push(body_error(
                "event_id",
                "missing",
                "Field required",
                Value::Null,
                None,
            ));
            String::new()
        }
        Some(Value::String(s)) => match Uuid::parse_str(s.trim()) {
            Ok(u) => u.to_string(),
            Err(_) => {
                errors.push(body_error(
                    "event_id",
                    "uuid_parsing",
                    "Input should be a valid UUID",
                    Value::String(s.clone()),
                    None,
                ));
                String::new()
            }
        },
        Some(other) => {
            errors.push(body_error(
                "event_id",
                "uuid_type",
                "UUID input should be a string, bytes or UUID object",
                other.clone(),
                None,
            ));
            String::new()
        }
    };
    let track_id = match map.get("track_id") {
        None => {
            errors.push(body_error(
                "track_id",
                "missing",
                "Field required",
                Value::Null,
                None,
            ));
            String::new()
        }
        Some(Value::String(s)) => {
            let len = s.chars().count();
            if len < 1 {
                errors.push(body_error(
                    "track_id",
                    "string_too_short",
                    "String should have at least 1 character",
                    Value::String(s.clone()),
                    Some(json!({ "min_length": 1 })),
                ));
            } else if len > 128 {
                errors.push(body_error(
                    "track_id",
                    "string_too_long",
                    "String should have at most 128 characters",
                    Value::String(s.clone()),
                    Some(json!({ "max_length": 128 })),
                ));
            }
            s.clone()
        }
        Some(other) => {
            errors.push(body_error(
                "track_id",
                "string_type",
                "Input should be a valid string",
                other.clone(),
                None,
            ));
            String::new()
        }
    };
    let action = match map.get("action") {
        None => {
            errors.push(body_error(
                "action",
                "missing",
                "Field required",
                Value::Null,
                None,
            ));
            String::new()
        }
        Some(Value::String(s)) if FEEDBACK_ACTIONS.contains(&s.as_str()) => s.clone(),
        Some(other) => {
            let expected = FEEDBACK_ACTIONS
                .iter()
                .map(|a| format!("'{a}'"))
                .collect::<Vec<_>>()
                .join(", ");
            errors.push(body_error(
                "action",
                "literal_error",
                &format!("Input should be {expected}"),
                other.clone(),
                Some(json!({ "expected": expected })),
            ));
            String::new()
        }
    };
    if !errors.is_empty() {
        return Err(RouteError::Validation(errors));
    }
    Ok(FeedbackBody {
        event_id,
        track_id,
        action,
    })
}

/// Mirror Python `repository.library_id()`: returns `None` when the user has no accessible library.
fn resolve_optional_library_id(conn: &Connection, user: &AuthUser) -> ApiResult<Option<String>> {
    if let Some(ref req_id) = user.requested_library_id {
        if !req_id.is_empty() {
            let exists: Option<String> = conn
                .query_row(
                    "SELECT id FROM libraries WHERE id = ?1 AND enabled = 1",
                    params![req_id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(id) = exists {
                if user.can_access_library(&id) {
                    return Ok(Some(id));
                }
            }
            return Ok(None);
        }
    }
    let mut stmt = conn.prepare_cached("SELECT id FROM libraries WHERE enabled = 1 ORDER BY id")?;
    let ids: Vec<String> = stmt
        .query_map([], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for id in ids {
        if user.can_access_library(&id) {
            return Ok(Some(id));
        }
    }
    Ok(None)
}

fn load_preferences(
    conn: &Connection,
    user_id: &str,
    library_id: Option<&str>,
) -> ApiResult<Prefs> {
    let Some(lib_id) = library_id else {
        return Ok(Prefs::default());
    };
    let row = conn
        .query_row(
            "SELECT version, use_ai, use_lastfm, count, connection_id, sources, lastfm_tags, \
                    external_enabled, external_refresh_days, external_sources, external_use_ai, \
                    external_call_limit, daily_enabled, daily_time \
             FROM recommendation_preferences WHERE user_id = ?1 AND library_id = ?2",
            params![user_id, lib_id],
            |r| {
                let sources_raw: String = r.get(5)?;
                let tags_raw: String = r.get(6)?;
                let ext_sources_raw: String = r.get(9)?;
                Ok(Prefs {
                    version: r.get(0)?,
                    use_ai: r.get::<_, i64>(1)? != 0,
                    use_lastfm: r.get::<_, i64>(2)? != 0,
                    count: r.get(3)?,
                    connection_id: r.get(4)?,
                    sources: serde_json::from_str(&sources_raw).unwrap_or_default(),
                    lastfm_tags: serde_json::from_str(&tags_raw).unwrap_or_default(),
                    external_enabled: r.get::<_, i64>(7)? != 0,
                    external_refresh_days: r.get(8)?,
                    external_sources: serde_json::from_str(&ext_sources_raw).unwrap_or_default(),
                    external_use_ai: r.get::<_, i64>(10)? != 0,
                    external_call_limit: r.get(11)?,
                    daily_enabled: r.get::<_, i64>(12)? != 0,
                    daily_time: r.get(13)?,
                })
            },
        )
        .optional()?;
    Ok(row.unwrap_or_default())
}

fn is_english_user(conn: &Connection, user_id: &str) -> bool {
    conn.query_row(
        "SELECT language FROM users WHERE id = ?1",
        params![user_id],
        |r| r.get::<_, String>(0),
    )
    .optional()
    .ok()
    .flatten()
    .map(|lang| lang == "en")
    .unwrap_or(false)
}

fn reason_en(reason: &str) -> &str {
    match reason {
        "来自你的收藏" => "From your favorites",
        "根据你之前的收听反馈" => "Based on your listening feedback",
        "来自你听过或收藏的艺人" => "From artists you listen to or love",
        "重听曲库里的熟悉旋律" => "Revisit a familiar tune in your library",
        "探索曲库中尚未听过的歌曲" => "Discover an unplayed track in your library",
        "探索本曲库中你尚未听过的歌曲" => {
            "Discover an unplayed track in this library"
        }
        "来自曲库用户近30天的实际收听热度" => {
            "Popular across the library in the last 30 days"
        }
        "你已超过30天没有重听这首歌" => {
            "You haven't revisited this track in over 30 days"
        }
        "Last.fm 公共来源中找到与本库标题、艺人一致的歌曲" => {
            "Matched in your library via public Last.fm charts/tags"
        }
        "根据你听过或收藏歌曲的 Last.fm 相似关系，在本地曲库找到" => {
            "Matched in your library via Last.fm similar tracks"
        }
        "这首歌登上了 Apple Music 地区榜单" => {
            "This song appears on a regional Apple Music chart"
        }
        "ListenBrainz 找到了与你常听或收藏的艺人相似的艺人" => {
            "ListenBrainz linked this artist to one you listen to or love"
        }
        "从本地曲库中选取" => "Selected from your local library",
        other => other,
    }
}

fn localize_items(items: Vec<Value>, english: bool) -> Vec<Value> {
    if !english {
        return items;
    }
    items
        .into_iter()
        .map(|mut item| {
            if let Some(obj) = item.as_object_mut() {
                if let Some(r) = obj.get("reason").and_then(|v| v.as_str()) {
                    let translated = reason_en(r).to_string();
                    obj.insert("reason".to_string(), Value::String(translated));
                }
                if let Some(sigs) = obj.get_mut("signals").and_then(|v| v.as_array_mut()) {
                    for sig in sigs {
                        if let Some(so) = sig.as_object_mut() {
                            if let Some(r) = so.get("reason").and_then(|v| v.as_str()) {
                                let translated = reason_en(r).to_string();
                                so.insert("reason".to_string(), Value::String(translated));
                            }
                        }
                    }
                }
            }
            item
        })
        .collect()
}

fn today_utc8() -> String {
    let offset = FixedOffset::east_opt(8 * 3600).expect("UTC+8 valid");
    Utc::now().with_timezone(&offset).date_naive().to_string()
}

fn fraction(seed: &str, identity: &str) -> f64 {
    let mut hasher = Sha256::new();
    hasher.update(format!("{seed}:{identity}").as_bytes());
    let hex_str = hex::encode(hasher.finalize());
    let prefix = u64::from_str_radix(&hex_str[..12], 16).unwrap_or(0);
    prefix as f64 / (1u64 << 48) as f64
}

fn register_rec_udfs(conn: &Connection, seed: String) -> rusqlite::Result<()> {
    conn.create_scalar_function("sample_rank", 1, FunctionFlags::SQLITE_UTF8, move |ctx| {
        let id: String = ctx.get(0)?;
        Ok(fraction(&seed, &id))
    })?;
    conn.create_scalar_function(
        "normalized",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| {
            let v: Option<String> = ctx.get(0)?;
            Ok(normalize(v.as_deref().unwrap_or("")))
        },
    )?;
    Ok(())
}

struct Signals {
    dismissed: HashSet<String>,
    less_artists: HashSet<String>,
    actions: HashMap<String, HashMap<String, i64>>,
}

fn load_signals(conn: &Connection, user_id: &str, library_id: Option<&str>) -> ApiResult<Signals> {
    let Some(lib_id) = library_id else {
        return Ok(Signals {
            dismissed: HashSet::new(),
            less_artists: HashSet::new(),
            actions: HashMap::new(),
        });
    };
    let mut stmt = conn.prepare_cached(
        "SELECT track_id, action, artists, count(*) AS count FROM recommendation_feedback \
         WHERE user_id = ?1 AND library_id = ?2 GROUP BY track_id, action, artists",
    )?;
    let mut dismissed = HashSet::new();
    let mut less_artists = HashSet::new();
    let mut actions: HashMap<String, HashMap<String, i64>> = HashMap::new();
    let rows = stmt.query_map(params![user_id, lib_id], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, i64>(3)?,
        ))
    })?;
    for row in rows {
        let (track_id, action, artists_raw, count) = row?;
        match action.as_str() {
            "dismiss_track" => {
                dismissed.insert(track_id);
            }
            "less_artist" => {
                if let Ok(artists) = serde_json::from_str::<Vec<String>>(&artists_raw) {
                    for a in artists {
                        less_artists.insert(normalize(&a));
                    }
                }
            }
            _ => {
                actions.entry(track_id).or_default().insert(action, count);
            }
        }
    }
    Ok(Signals {
        dismissed,
        less_artists,
        actions,
    })
}

#[derive(Debug, Clone, Copy)]
struct TrackStats {
    play_count: i64,
    listened_ms: i64,
}

fn compute_statistics(
    conn: &Connection,
    user_id: &str,
    library_id: Option<&str>,
    scope: &str,
    period: &str,
    use_browsing_scope: bool,
) -> ApiResult<HashMap<String, TrackStats>> {
    let user_filter: Option<&str> = if scope == "personal" {
        Some(user_id)
    } else {
        None
    };
    let browse_flag = if use_browsing_scope { 1i64 } else { 0i64 };
    let mut out = HashMap::new();
    if period == "all" {
        let mut stmt = conn.prepare_cached(
            "SELECT s.track_id, sum(s.play_count) AS play_count, sum(s.listened_ms) AS listened_ms \
             FROM user_track_state s \
             JOIN tracks t ON t.id = s.track_id \
             JOIN users u ON u.id = s.user_id \
             WHERE (?1 OR t.library_id = ?2) AND library_selected(t.library_id, ?3) \
               AND t.status = 'available' AND u.enabled = 1 \
               AND (?4 IS NULL OR s.user_id = ?5) \
             GROUP BY s.track_id \
             HAVING sum(s.play_count) > 0 OR sum(s.listened_ms) > 0",
        )?;
        let rows = stmt.query_map(
            params![
                browse_flag,
                library_id,
                library_id,
                user_filter,
                user_filter
            ],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    TrackStats {
                        play_count: r.get(1)?,
                        listened_ms: r.get(2)?,
                    },
                ))
            },
        )?;
        for row in rows {
            let (id, s) = row?;
            out.insert(id, s);
        }
    } else {
        let days = match period {
            "7d" => 7.0,
            "90d" => 90.0,
            _ => 30.0,
        };
        let cutoff = now_ts() - days * 86_400.0;
        let mut stmt = conn.prepare_cached(
            "SELECT s.track_id, sum(s.counted) AS play_count, sum(s.reported_ms) AS listened_ms \
             FROM listening_sessions s \
             JOIN tracks t ON t.id = s.track_id \
             JOIN users u ON u.id = s.user_id \
             WHERE (?1 OR t.library_id = ?2) AND library_selected(t.library_id, ?3) \
               AND t.status = 'available' AND u.enabled = 1 AND s.started_at >= ?4 \
               AND (?5 IS NULL OR s.user_id = ?6) \
             GROUP BY s.track_id \
             HAVING sum(s.counted) > 0 OR sum(s.reported_ms) > 0",
        )?;
        let rows = stmt.query_map(
            params![
                browse_flag,
                library_id,
                library_id,
                cutoff,
                user_filter,
                user_filter
            ],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    TrackStats {
                        play_count: r.get(1)?,
                        listened_ms: r.get(2)?,
                    },
                ))
            },
        )?;
        for row in rows {
            let (id, s) = row?;
            out.insert(id, s);
        }
    }
    Ok(out)
}

fn track_artists(track: &Value) -> Vec<String> {
    track
        .get("artists")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(String::from))
                .collect()
        })
        .unwrap_or_default()
}

fn track_str<'a>(track: &'a Value, key: &str) -> &'a str {
    track.get(key).and_then(|v| v.as_str()).unwrap_or("")
}

fn track_bool(track: &Value, key: &str) -> bool {
    track.get(key).and_then(|v| v.as_bool()).unwrap_or(false)
}

fn track_i64(track: &Value, key: &str) -> i64 {
    track.get(key).and_then(|v| v.as_i64()).unwrap_or(0)
}

fn track_opt_str<'a>(track: &'a Value, key: &str) -> Option<&'a str> {
    track.get(key).and_then(|v| v.as_str())
}

fn recording_key(track: &Value) -> (String, String) {
    if let Some(rec) = track
        .get("external_ids")
        .and_then(|v| v.as_object())
        .and_then(|m| m.get("recording"))
        .and_then(|v| v.as_str())
    {
        if let Ok(u) = Uuid::parse_str(rec) {
            return ("recording".to_string(), u.to_string());
        }
    }
    ("track".to_string(), track_str(track, "id").to_string())
}

fn local_reason(
    track: &Value,
    liked_artists: &HashSet<String>,
    action: &HashMap<String, i64>,
) -> &'static str {
    if track_bool(track, "loved") {
        return "来自你的收藏";
    }
    if action.get("accept").copied().unwrap_or(0) > 0
        || action.get("complete").copied().unwrap_or(0) > 0
    {
        return "根据你之前的收听反馈";
    }
    if track_artists(track)
        .iter()
        .any(|a| liked_artists.contains(&normalize(a)))
    {
        return "来自你听过或收藏的艺人";
    }
    if track_opt_str(track, "last_played_at").is_some() {
        return "重听曲库里的熟悉旋律";
    }
    "探索曲库中尚未听过的歌曲"
}

fn fetch_candidate_ids(conn: &Connection, library_id: &str, seed: &str) -> ApiResult<Vec<String>> {
    register_rec_udfs(conn, seed.to_string())?;
    let mut seen = HashSet::new();
    let mut ids = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT id FROM personal_tracks WHERE library_id = ?1 AND status = 'available' \
             ORDER BY loved DESC, play_count DESC, id LIMIT 400",
        )?;
        let rows = stmt.query_map(params![library_id], |r| r.get::<_, String>(0))?;
        for r in rows {
            let id = r?;
            if seen.insert(id.clone()) {
                ids.push(id);
            }
        }
    }
    {
        let mut stmt = conn.prepare(
            "SELECT id FROM personal_tracks WHERE library_id = ?1 AND status = 'available' \
             ORDER BY sample_rank(id) LIMIT 800",
        )?;
        let rows = stmt.query_map(params![library_id], |r| r.get::<_, String>(0))?;
        for r in rows {
            let id = r?;
            if seen.insert(id.clone()) {
                ids.push(id);
            }
        }
    }
    Ok(ids)
}

struct RankOutput {
    items: Vec<Value>,
    details: Value,
}

fn rank_local(
    conn: &Connection,
    user_id: &str,
    library_id: &str,
    seed: &str,
    count: usize,
    previous: &HashSet<String>,
    options: &Prefs,
) -> ApiResult<RankOutput> {
    let sources = &options.sources;
    let signals_data = load_signals(conn, user_id, Some(library_id))?;
    let candidate_ids = fetch_candidate_ids(conn, library_id, seed)?;
    let fetched = fetch_tracks(conn, &candidate_ids)?;
    let candidates: Vec<Value> = fetched
        .into_values()
        .filter(|t| !signals_data.dismissed.contains(track_str(t, "id")))
        .collect();

    let mut statuses: Vec<Value> = ALL_SOURCES
        .iter()
        .map(|s| {
            json!({
                "id": s,
                "status": if sources.iter().any(|x| x == s) { "empty" } else { "disabled" },
                "matched": 0,
            })
        })
        .collect();

    let mut warnings: Vec<Value> = Vec::new();
    for status in &mut statuses {
        let s = status["id"].as_str().unwrap_or("").to_string();
        if sources.iter().any(|x| x == &s) && !LOCAL_SOURCES.contains(&s.as_str()) {
            status["status"] = json!("unavailable");
            status["error_code"] = json!("provider_disabled");
            warnings.push(json!({ "source": s, "code": "provider_disabled" }));
        }
    }

    let liked_artists: HashSet<String> = candidates
        .iter()
        .filter(|t| track_bool(t, "loved") || track_i64(t, "play_count") > 0)
        .flat_map(|t| track_artists(t).into_iter().map(|a| normalize(&a)))
        .collect();

    let community = if sources.iter().any(|x| x == "community") {
        compute_statistics(conn, user_id, Some(library_id), "community", "30d", false)?
    } else {
        HashMap::new()
    };

    let recent_cutoff = (Utc::now() - Duration::days(3)).to_rfc3339();
    let revisit_cutoff = (Utc::now() - Duration::days(30)).to_rfc3339();

    struct Scored {
        score: f64,
        track: Value,
        signals: Vec<Value>,
        artists_norm: Vec<String>,
        album_id: String,
    }

    let empty_actions = HashMap::new();
    let mut scored: Vec<Scored> = Vec::with_capacity(candidates.len());
    let mut source_counts: HashMap<String, i64> = HashMap::new();
    let has_personal = sources.iter().any(|x| x == "personal");
    let has_discovery = sources.iter().any(|x| x == "discovery");
    let has_revisit = sources.iter().any(|x| x == "revisit");

    for track in candidates {
        let id = track_str(&track, "id");
        let action = signals_data.actions.get(id).unwrap_or(&empty_actions);
        let mut score = fraction(seed, id) * 4.0;
        let mut sigs = Vec::new();
        let play_count = track_i64(&track, "play_count");
        let loved = track_bool(&track, "loved");
        let last_played = track_opt_str(&track, "last_played_at");
        let accept = action.get("accept").copied().unwrap_or(0);
        let complete = action.get("complete").copied().unwrap_or(0);
        let skip = action.get("skip").copied().unwrap_or(0);

        if has_personal {
            score +=
                (1.0 + play_count as f64).log2().min(4.0) * 0.35 + if loved { 2.0 } else { 0.0 };
            if loved || play_count > 0 || accept > 0 || complete > 0 {
                sigs.push(json!({
                    "source": "personal",
                    "reason": local_reason(&track, &liked_artists, action),
                }));
            }
        }
        if let Some(agg) = community.get(id) {
            if agg.play_count > 0 || agg.listened_ms > 0 {
                score += (1.0 + agg.play_count as f64).log2().min(4.0) * 0.7;
                sigs.push(json!({
                    "source": "community",
                    "reason": "来自曲库用户近30天的实际收听热度",
                }));
            }
        }
        if has_discovery && last_played.is_none() {
            score += 1.5;
            sigs.push(json!({
                "source": "discovery",
                "reason": "探索本曲库中你尚未听过的歌曲",
            }));
        }
        if has_revisit {
            if let Some(lp) = last_played {
                if lp < revisit_cutoff.as_str() {
                    score += 2.0;
                    sigs.push(json!({
                        "source": "revisit",
                        "reason": "你已超过30天没有重听这首歌",
                    }));
                }
            }
        }
        score += (accept + complete).min(4) as f64 * 0.3;
        score -= skip.min(4) as f64 * 0.5;
        if let Some(lp) = last_played {
            if lp > recent_cutoff.as_str() {
                score -= 3.0;
            }
        }
        if previous.contains(id) {
            score -= 5.0;
        }
        let artists_norm: Vec<String> =
            track_artists(&track).iter().map(|a| normalize(a)).collect();
        if artists_norm
            .iter()
            .any(|a| signals_data.less_artists.contains(a))
        {
            score -= 4.0;
        }
        for s in &sigs {
            if let Some(src) = s.get("source").and_then(|v| v.as_str()) {
                *source_counts.entry(src.to_string()).or_default() += 1;
            }
        }
        let album_id = track_str(&track, "album_id").to_string();
        scored.push(Scored {
            score,
            track,
            signals: sigs,
            artists_norm,
            album_id,
        });
    }

    for status in &mut statuses {
        if let Some(id) = status.get("id").and_then(|v| v.as_str()) {
            if let Some(&c) = source_counts.get(id) {
                if c > 0 {
                    status["status"] = json!("ok");
                    status["matched"] = json!(c);
                }
            }
        }
    }

    let target = count.max(80);
    let mut selected = Vec::new();
    let mut artist_count: HashMap<String, i64> = HashMap::new();
    let mut album_count: HashMap<String, i64> = HashMap::new();
    let mut recordings: HashSet<(String, String)> = HashSet::new();

    while !scored.is_empty() && selected.len() < target {
        let mut best_idx = 0usize;
        let mut best_val = f64::NEG_INFINITY;
        for (idx, item) in scored.iter().enumerate() {
            let artist_pen: f64 = item
                .artists_norm
                .iter()
                .map(|a| artist_count.get(a).copied().unwrap_or(0) as f64 * 1.6)
                .sum();
            let album_pen = album_count.get(&item.album_id).copied().unwrap_or(0) as f64 * 1.2;
            let adjusted = item.score - artist_pen - album_pen;
            if adjusted > best_val {
                best_val = adjusted;
                best_idx = idx;
            }
        }
        let chosen = scored.remove(best_idx);
        let rec_key = recording_key(&chosen.track);
        if !recordings.insert(rec_key) {
            continue;
        }
        let reason = chosen
            .signals
            .first()
            .and_then(|s| s.get("reason").and_then(|v| v.as_str()))
            .unwrap_or("从本地曲库中选取")
            .to_string();
        let source_ids: Vec<Value> = chosen
            .signals
            .iter()
            .filter_map(|s| s.get("source").cloned())
            .collect();
        selected.push(json!({
            "track": chosen.track,
            "reason": reason,
            "source_ids": source_ids,
            "signals": chosen.signals,
        }));
        for a in chosen.artists_norm {
            *artist_count.entry(a).or_default() += 1;
        }
        *album_count.entry(chosen.album_id).or_default() += 1;
    }

    let degraded = !warnings.is_empty();
    Ok(RankOutput {
        items: selected,
        details: json!({
            "enriched": false,
            "source_status": statuses,
            "warnings": warnings,
            "degraded": degraded,
        }),
    })
}

struct DailyRow {
    id: String,
    day: String,
    generation: i64,
    items_json: String,
    engine: String,
    details_json: String,
}

fn load_daily_row(
    conn: &Connection,
    user_id: &str,
    library_id: &str,
) -> ApiResult<Option<DailyRow>> {
    Ok(conn
        .query_row(
            "SELECT id, day, generation, items, engine, details \
             FROM recommendation_daily WHERE user_id = ?1 AND library_id = ?2",
            params![user_id, library_id],
            |r| {
                Ok(DailyRow {
                    id: r.get(0)?,
                    day: r.get(1)?,
                    generation: r.get(2)?,
                    items_json: r.get(3)?,
                    engine: r.get(4)?,
                    details_json: r.get(5)?,
                })
            },
        )
        .optional()?)
}

fn materialize_daily(
    conn: &Connection,
    user_id: &str,
    library_id: &str,
    row: &DailyRow,
) -> ApiResult<Value> {
    let english = is_english_user(conn, user_id);
    let signals = load_signals(conn, user_id, Some(library_id))?;
    let raw_items: Vec<Value> = serde_json::from_str(&row.items_json).unwrap_or_default();
    let ids: Vec<String> = raw_items
        .iter()
        .filter_map(|i| i.get("track_id").and_then(|v| v.as_str()).map(String::from))
        .filter(|id| !signals.dismissed.contains(id))
        .collect();
    let tracks = fetch_tracks(conn, &ids)?;
    let mut recordings = HashSet::new();
    let mut items = Vec::new();
    for item in raw_items {
        let Some(track_id) = item.get("track_id").and_then(|v| v.as_str()) else {
            continue;
        };
        if signals.dismissed.contains(track_id) {
            continue;
        }
        let Some(track) = tracks.get(track_id) else {
            continue;
        };
        if track_str(track, "status") != "available" {
            continue;
        }
        if !recordings.insert(recording_key(track)) {
            continue;
        }
        items.push(json!({
            "track": track,
            "reason": item.get("reason").cloned().unwrap_or_else(|| json!("")),
            "source_ids": item.get("source_ids").cloned().unwrap_or_else(|| json!([])),
            "signals": item.get("signals").cloned().unwrap_or_else(|| json!([])),
        }));
    }
    let items = localize_items(items, english);
    let details: Value = serde_json::from_str(&row.details_json).unwrap_or_else(|_| json!({}));
    Ok(json!({
        "id": row.id,
        "date": row.day,
        "items": items,
        "engine": row.engine,
        "connection_id": details.get("connection_id").cloned().unwrap_or_else(|| json!("local")),
        "source_status": details.get("source_status").cloned().unwrap_or_else(|| json!([])),
        "warnings": details.get("warnings").cloned().unwrap_or_else(|| json!([])),
        "degraded": details.get("degraded").cloned().unwrap_or(Value::Bool(false)),
        "generated_at": details.get("generated_at").cloned().unwrap_or(Value::Null),
    }))
}

async fn get_preferences(State(state): State<AppState>, user: AuthUser) -> Response {
    let scope = user.sql_scope();
    let res: RouteResult<Response> = (|| {
        let val = state.db.read_scoped(&scope, |conn| {
            let lib_id = resolve_optional_library_id(conn, &user)?;
            let prefs = load_preferences(conn, &user.id, lib_id.as_deref())?;
            Ok(prefs.to_json())
        })?;
        json_ok(val)
    })();
    wrap_result(res)
}

async fn put_preferences(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    raw: Bytes,
) -> Response {
    let res: RouteResult<Response> = (|| {
        require_client(&headers)?;
        let patch = parse_preferences_body(&raw)?;
        let scope = user.sql_scope();
        let val = state.db.write_scoped(&scope, |conn| {
            let lib_id = resolve_optional_library_id(conn, &user)?;
            let current = load_preferences(conn, &user.id, lib_id.as_deref())?;
            let mut merged = current.clone();
            if patch.fields_set.contains("use_ai") {
                merged.use_ai = patch.use_ai;
            }
            if patch.fields_set.contains("use_lastfm") {
                merged.use_lastfm = patch.use_lastfm;
            }
            if patch.fields_set.contains("count") {
                merged.count = patch.count;
            }
            if patch.fields_set.contains("connection_id") {
                merged.connection_id = patch
                    .connection_id
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "local".to_string());
            } else if patch.fields_set.contains("use_ai") {
                if patch.use_ai {
                    return Err(ApiError::unprocessable("ai_connection_required"));
                }
                merged.connection_id = "local".to_string();
            }
            if patch.fields_set.contains("sources") {
                merged.sources = patch.sources;
            } else if patch.fields_set.contains("use_lastfm") {
                let mut s: Vec<String> = current
                    .sources
                    .into_iter()
                    .filter(|x| x != "lastfm_similar")
                    .collect();
                if patch.use_lastfm {
                    s.push("lastfm_similar".to_string());
                }
                merged.sources = s;
            }
            if patch.fields_set.contains("lastfm_tags") {
                merged.lastfm_tags = patch.lastfm_tags;
            }
            if patch.fields_set.contains("external_enabled") {
                merged.external_enabled = patch.external_enabled;
            }
            if patch.fields_set.contains("external_refresh_days") {
                merged.external_refresh_days = patch.external_refresh_days;
            }
            if patch.fields_set.contains("external_sources") {
                merged.external_sources = patch.external_sources;
            }
            if patch.fields_set.contains("external_use_ai") {
                merged.external_use_ai = patch.external_use_ai;
            }
            if patch.fields_set.contains("external_call_limit") {
                merged.external_call_limit = patch.external_call_limit;
            }
            if patch.fields_set.contains("daily_enabled") {
                merged.daily_enabled = patch.daily_enabled;
            }
            if patch.fields_set.contains("daily_time") {
                merged.daily_time = patch.daily_time;
            }

            merged.sources = dedup_preserve(merged.sources);
            merged.use_ai = merged.connection_id != "local";
            merged.use_lastfm = merged.sources.iter().any(|s| s.starts_with("lastfm_"));
            if merged.connection_id != "local" {
                return Err(ApiError::service_unavailable("agent_platform_unavailable"));
            }
            let Some(lib_id) = lib_id else {
                return Err(ApiError::conflict("music_library_required"));
            };
            let existing_version: Option<i64> = conn
                .query_row(
                    "SELECT version FROM recommendation_preferences WHERE user_id = ?1 AND library_id = ?2",
                    params![user.id, lib_id],
                    |r| r.get(0),
                )
                .optional()?;
            if patch.version != existing_version.unwrap_or(1) {
                return Err(ApiError::conflict("recommendation_version_conflict"));
            }
            conn.execute(
                "INSERT INTO recommendation_preferences(\
                    user_id, library_id, version, use_ai, use_lastfm, count, connection_id, \
                    sources, lastfm_tags, external_enabled, external_refresh_days, \
                    external_sources, external_use_ai, external_call_limit, daily_enabled, daily_time\
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16) \
                 ON CONFLICT(user_id, library_id) DO UPDATE SET \
                    version=excluded.version, use_ai=excluded.use_ai, use_lastfm=excluded.use_lastfm, \
                    count=excluded.count, connection_id=excluded.connection_id, \
                    sources=excluded.sources, lastfm_tags=excluded.lastfm_tags, \
                    external_enabled=excluded.external_enabled, \
                    external_refresh_days=excluded.external_refresh_days, \
                    external_sources=excluded.external_sources, \
                    external_use_ai=excluded.external_use_ai, \
                    external_call_limit=excluded.external_call_limit, \
                    daily_enabled=excluded.daily_enabled, daily_time=excluded.daily_time",
                params![
                    user.id,
                    lib_id,
                    patch.version + 1,
                    merged.use_ai as i64,
                    merged.use_lastfm as i64,
                    merged.count,
                    merged.connection_id,
                    serde_json::to_string(&merged.sources)?,
                    serde_json::to_string(&merged.lastfm_tags)?,
                    merged.external_enabled as i64,
                    merged.external_refresh_days,
                    serde_json::to_string(&merged.external_sources)?,
                    merged.external_use_ai as i64,
                    merged.external_call_limit,
                    merged.daily_enabled as i64,
                    merged.daily_time,
                ],
            )?;
            let updated = load_preferences(conn, &user.id, Some(&lib_id))?;
            Ok(updated.to_json())
        })?;
        json_ok(val)
    })();
    wrap_result(res)
}

async fn run_daily(
    state: AppState,
    user: AuthUser,
    refresh: bool,
    opts: Option<GenOptionsBody>,
) -> RouteResult<Response> {
    let scope = user.sql_scope();
    let _guard = DAILY_LOCK.lock();
    let val = state.db.write_scoped(&scope, |conn| {
        let lib_id = resolve_optional_library_id(conn, &user)?;
        let mut options = load_preferences(conn, &user.id, lib_id.as_deref())?;
        if let Some(body) = opts {
            if body.explicit_connection {
                options.connection_id = body
                    .connection_id
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "local".to_string());
            }
            if let Some(srcs) = body.sources {
                options.sources = dedup_preserve(srcs);
            }
        }
        if options.connection_id != "local" {
            return Err(ApiError::service_unavailable("agent_platform_unavailable"));
        }
        let Some(lib_id) = lib_id else {
            if refresh {
                return Err(ApiError::conflict("music_library_required"));
            }
            return Ok(json!({
                "id": Value::Null,
                "date": today_utc8(),
                "items": [],
                "engine": "local",
                "connection_id": options.connection_id,
                "source_status": [],
                "warnings": [],
                "degraded": false,
                "generated_at": Value::Null,
            }));
        };
        let identity = sha256_hex(&format!("{}:{}", user.id, lib_id));
        let previous = load_daily_row(conn, &user.id, &lib_id)?;
        let day = today_utc8();
        if let Some(ref prev) = previous {
            if prev.day == day && !refresh {
                return materialize_daily(conn, &user.id, &lib_id, prev);
            }
        }
        let generation = match previous {
            Some(ref prev) if prev.day == day => prev.generation + 1,
            _ => 0,
        };
        let prev_ids: HashSet<String> = previous
            .as_ref()
            .and_then(|p| serde_json::from_str::<Vec<Value>>(&p.items_json).ok())
            .map(|arr| {
                arr.into_iter()
                    .filter_map(|v| v.get("track_id").and_then(|x| x.as_str()).map(String::from))
                    .collect()
            })
            .unwrap_or_default();
        let seed = format!("{identity}:{day}:{generation}");
        let mut ranked = rank_local(
            conn,
            &user.id,
            &lib_id,
            &seed,
            options.count as usize,
            &prev_ids,
            &options,
        )?;
        ranked.details["connection_id"] = json!(options.connection_id);
        ranked.details["generated_at"] = json!(now_iso());
        let selected: Vec<Value> = ranked
            .items
            .into_iter()
            .take(options.count as usize)
            .map(|item| {
                let track_id = item
                    .get("track")
                    .and_then(|t| t.get("id"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                json!({
                    "track_id": track_id,
                    "reason": item.get("reason").cloned().unwrap_or_else(|| json!("")),
                    "source_ids": item.get("source_ids").cloned().unwrap_or_else(|| json!([])),
                    "signals": item.get("signals").cloned().unwrap_or_else(|| json!([])),
                })
            })
            .collect();
        let row = DailyRow {
            id: Uuid::new_v4().simple().to_string(),
            day,
            generation,
            items_json: serde_json::to_string(&selected)?,
            engine: "local".to_string(),
            details_json: serde_json::to_string(&ranked.details)?,
        };
        conn.execute(
            "INSERT INTO recommendation_daily(user_id, library_id, id, day, generation, items, engine, details) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8) \
             ON CONFLICT(user_id, library_id) DO UPDATE SET \
                id=excluded.id, day=excluded.day, generation=excluded.generation, \
                items=excluded.items, engine=excluded.engine, details=excluded.details",
            params![
                user.id,
                lib_id,
                row.id,
                row.day,
                row.generation,
                row.items_json,
                row.engine,
                row.details_json,
            ],
        )?;
        materialize_daily(conn, &user.id, &lib_id, &row)
    })?;
    json_ok(val)
}

async fn get_daily(State(state): State<AppState>, user: AuthUser) -> Response {
    wrap_result(run_daily(state, user, false, None).await)
}

async fn refresh_daily(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    raw: Bytes,
) -> Response {
    let res = async {
        require_client(&headers)?;
        let opts = parse_gen_options(&raw)?;
        run_daily(state, user, true, opts).await
    }
    .await;
    wrap_result(res)
}

async fn get_cached_daily(State(state): State<AppState>, user: AuthUser) -> Response {
    let scope = user.sql_scope();
    let res: RouteResult<Response> = (|| {
        let maybe = state.db.read_scoped(&scope, |conn| {
            let Some(lib_id) = resolve_optional_library_id(conn, &user)? else {
                return Ok(None);
            };
            let Some(row) = load_daily_row(conn, &user.id, &lib_id)? else {
                return Ok(None);
            };
            Ok(Some(materialize_daily(conn, &user.id, &lib_id, &row)?))
        })?;
        match maybe {
            Some(val) => json_ok(val),
            None => Ok(StatusCode::NO_CONTENT.into_response()),
        }
    })();
    wrap_result(res)
}

async fn post_feedback(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    raw: Bytes,
) -> Response {
    let res: RouteResult<Response> = (|| {
        require_client(&headers)?;
        let body = parse_feedback_body(&raw)?;
        let scope = user.sql_scope();
        let val = state.db.write_scoped(&scope, |conn| {
            let Some(lib_id) = resolve_optional_library_id(conn, &user)? else {
                return Err(ApiError::conflict("music_library_required"));
            };
            let previous: Option<(String, String, String)> = conn
                .query_row(
                    "SELECT track_id, action, library_id FROM recommendation_feedback \
                     WHERE user_id = ?1 AND event_id = ?2",
                    params![user.id, body.event_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            if let Some((prev_track, prev_action, prev_lib)) = previous {
                if prev_track != body.track_id || prev_action != body.action || prev_lib != lib_id {
                    return Err(ApiError::conflict("recommendation_event_conflict"));
                }
                return Ok(json!({ "ok": true, "duplicate": true }));
            }
            let artists: Option<String> = conn
                .query_row(
                    "SELECT artists FROM personal_tracks \
                     WHERE id = ?1 AND library_id = ?2 AND status = 'available'",
                    params![body.track_id, lib_id],
                    |r| r.get(0),
                )
                .optional()?;
            let Some(artists) = artists else {
                return Err(ApiError::not_found("track_not_found"));
            };
            conn.execute(
                "INSERT INTO recommendation_feedback(\
                    user_id, event_id, library_id, track_id, action, artists, created_at\
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                params![
                    user.id,
                    body.event_id,
                    lib_id,
                    body.track_id,
                    body.action,
                    artists,
                    now_iso(),
                ],
            )?;
            Ok(json!({ "ok": true, "duplicate": false }))
        })?;
        json_ok(val)
    })();
    wrap_result(res)
}

async fn get_rankings(
    State(state): State<AppState>,
    user: AuthUser,
    Query(raw): Query<Vec<(String, String)>>,
) -> Response {
    let res: RouteResult<Response> = (|| {
        let mut p = QueryParams::new(raw);
        let scope_name = p.choice("scope", &["personal", "community"], "personal");
        let period = p.choice("period", &["7d", "30d", "90d", "all"], "30d");
        let metric = p.choice("metric", &["plays", "listened_ms"], "plays");
        let limit = p.int("limit", 20, Some(1), Some(100));
        let offset = p.int("offset", 0, Some(0), Some(1_000_000));
        p.finish()?;

        let sql_scope = user.sql_scope();
        let val = state.db.read_scoped(&sql_scope, |conn| {
            let lib_id = resolve_optional_library_id(conn, &user)?;
            let stats = compute_statistics(
                conn,
                &user.id,
                lib_id.as_deref(),
                &scope_name,
                &period,
                scope_name == "personal",
            )?;
            let by_plays = metric == "plays";
            let mut ids: Vec<String> = stats
                .iter()
                .filter(|(_, s)| {
                    if by_plays {
                        s.play_count > 0
                    } else {
                        s.listened_ms > 0
                    }
                })
                .map(|(id, _)| id.clone())
                .collect();
            ids.sort_by(|a, b| {
                let sa = stats[a];
                let sb = stats[b];
                let pa = if by_plays {
                    sa.play_count
                } else {
                    sa.listened_ms
                };
                let pb = if by_plays {
                    sb.play_count
                } else {
                    sb.listened_ms
                };
                pb.cmp(&pa)
                    .then_with(|| sb.listened_ms.cmp(&sa.listened_ms))
                    .then_with(|| a.cmp(b))
            });
            let total = ids.len();
            let start = (offset as usize).min(total);
            let end = (start + limit as usize).min(total);
            let page_ids = &ids[start..end];
            let tracks = fetch_tracks(conn, page_ids)?;
            let english = is_english_user(conn, &user.id);
            let reason = if english {
                let prefix = if scope_name == "personal" {
                    "Your "
                } else {
                    "Library-wide "
                };
                let window = if period == "all" {
                    "all-time listening stats".to_string()
                } else {
                    format!("listening in the last {} days", &period[..period.len() - 1])
                };
                format!("{prefix}{window}")
            } else {
                let prefix = if scope_name == "personal" {
                    "你的"
                } else {
                    "曲库用户汇总的"
                };
                let window = if period == "all" {
                    "累计收听统计".to_string()
                } else {
                    format!("近{}天实际收听记录", &period[..period.len() - 1])
                };
                format!("{prefix}{window}")
            };
            let mut items = Vec::with_capacity(page_ids.len());
            for (idx, id) in page_ids.iter().enumerate() {
                if let Some(mut track) = tracks.get(id).cloned() {
                    if let Some(obj) = track.as_object_mut() {
                        obj.remove("path");
                    }
                    let s = stats[id];
                    items.push(json!({
                        "rank": start + idx + 1,
                        "track": track,
                        "play_count": s.play_count,
                        "listened_ms": s.listened_ms,
                        "reason": reason,
                    }));
                }
            }
            Ok(json!({
                "items": items,
                "total": total,
                "limit": limit,
                "offset": offset,
                "scope": scope_name,
                "period": period,
                "metric": metric,
                "generated_at": now_iso(),
                "evidence": if period == "all" {
                    "all_time_aggregate"
                } else {
                    "server_session_start_window"
                },
            }))
        })?;
        json_ok(val)
    })();
    wrap_result(res)
}

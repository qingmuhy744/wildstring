//! Manual, smart and built-in favorites playlists (Python `library/playlists.py` and
//! `library/smart_playlists.py`).

use std::collections::{HashMap, HashSet};

use axum::{
    body::Bytes,
    extract::{Path as AxumPath, RawQuery, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post, put},
    Json, Router,
};
use chrono::{NaiveDate, SecondsFormat, Utc};
use rusqlite::{
    functions::FunctionFlags,
    params,
    types::{Value as SqlValue, ValueRef},
    Connection, ToSql,
};
use serde_json::{json, Map, Value};
use uuid::Uuid;

use ws_core::{auth::AuthUser, browse_keys::normalize, error::ApiError, state::AppState};

use super::{fetch_tracks_filtered, require_client};
use crate::helpers::params::{QueryParams, RouteError, RouteResult};

pub(super) fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/playlists", get(listing).post(create))
        .route(
            "/api/v1/playlists/{playlist_id}",
            get(detail).put(update).delete(delete),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/tracks",
            get(tracks).post(append),
        )
        .route(
            "/api/v1/playlists/{playlist_id}/tracks/{track_id}",
            axum::routing::delete(remove),
        )
        .route("/api/v1/playlists/{playlist_id}/order", put(reorder))
        .route("/api/v1/playlists/{playlist_id}/move", post(move_track))
}

// ---------------------------------------------------------------------------------------------
// Time and SQL helpers
// ---------------------------------------------------------------------------------------------

/// Python `datetime.now(UTC).isoformat()`.
fn now() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Micros, false)
}

fn like_escape(value: &str) -> String {
    value
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
}

/// Python `tag_fields.valid_date`: `YYYY`, `YYYY-MM` or `YYYY-MM-DD` of a real date.
fn valid_date(value: &str) -> Option<&str> {
    let bytes = value.as_bytes();
    let digits = |s: &[u8]| s.iter().all(u8::is_ascii_digit);
    let (year, month, day) = match bytes.len() {
        4 if digits(bytes) => (&value[..4], "01", "01"),
        7 if digits(&bytes[..4]) && bytes[4] == b'-' && digits(&bytes[5..]) => {
            (&value[..4], &value[5..7], "01")
        }
        10 if digits(&bytes[..4])
            && bytes[4] == b'-'
            && digits(&bytes[5..7])
            && bytes[7] == b'-'
            && digits(&bytes[8..]) =>
        {
            (&value[..4], &value[5..7], &value[8..10])
        }
        _ => return None,
    };
    let year: i32 = year.parse().ok()?;
    if year < 1 {
        return None;
    }
    NaiveDate::from_ymd_opt(year, month.parse().ok()?, day.parse().ok()?)?;
    Some(value)
}

/// Register the SQL helpers the Python `configure_artist_queries` provides.
fn register_udfs(conn: &Connection) -> rusqlite::Result<()> {
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    conn.create_scalar_function("normalized", 1, flags, |ctx| {
        Ok(match ctx.get_raw(0) {
            ValueRef::Null => None,
            ValueRef::Text(text) => Some(normalize(&String::from_utf8_lossy(text))),
            ValueRef::Integer(n) => Some(normalize(&n.to_string())),
            ValueRef::Real(f) => Some(normalize(&f.to_string())),
            ValueRef::Blob(_) => None,
        })
    })?;
    conn.create_scalar_function("valid_date", 1, flags, |ctx| {
        Ok(match ctx.get_raw(0) {
            ValueRef::Text(text) => {
                let text = String::from_utf8_lossy(text);
                valid_date(&text).map(str::to_string)
            }
            _ => None,
        })
    })?;
    Ok(())
}

type Bind = Vec<(String, SqlValue)>;

/// Run `sql` with the named parameters it actually mentions (Python's sqlite3 ignores extras).
fn run_query<T>(
    conn: &Connection,
    sql: &str,
    binds: &Bind,
    map: impl FnMut(&rusqlite::Row<'_>) -> rusqlite::Result<T>,
) -> Result<Vec<T>, ApiError> {
    let mut stmt = conn.prepare(sql)?;
    let mut bound: Vec<(&str, &dyn ToSql)> = Vec::new();
    for (name, value) in binds {
        if stmt.parameter_index(name)?.is_some() {
            bound.push((name.as_str(), value));
        }
    }
    let rows = stmt
        .query_map(bound.as_slice(), map)?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(rows)
}

// ---------------------------------------------------------------------------------------------
// Smart playlist rules
// ---------------------------------------------------------------------------------------------

fn text_column(field: &str) -> Option<&'static str> {
    Some(match field {
        "title" => "t.title",
        "album" => "t.album",
        "filetype" => "t.format",
        "label" => "json_extract(t.extra, '$.label')",
        _ => return None,
    })
}

fn array_column(field: &str) -> Option<&'static str> {
    Some(match field {
        "artist" => "t.artists",
        "albumartist" => "t.album_artists",
        "tag" => "COALESCE(json_extract(t.extra, '$.tags'), '[]')",
        "genre" => "COALESCE(json_extract(t.extra, '$.genres'), '[]')",
        "composer" => "COALESCE(json_extract(t.extra, '$.composers'), '[]')",
        "lyricist" => "COALESCE(json_extract(t.extra, '$.lyricists'), '[]')",
        "arranger" => "COALESCE(json_extract(t.extra, '$.arrangers'), '[]')",
        "vocalist" => "COALESCE(json_extract(t.extra, '$.vocalists'), '[]')",
        _ => return None,
    })
}

fn year_column(field: &str) -> Option<&'static str> {
    Some(match field {
        "releaseYear" => "json_extract(t.extra, '$.release_date')",
        "originalYear" => "json_extract(t.extra, '$.original_date')",
        _ => return None,
    })
}

fn number_column(field: &str) -> Option<&'static str> {
    Some(match field {
        "duration" => "t.duration_ms / 1000.0",
        "playCount" => "t.play_count",
        "listened" => "t.listened_ms / 1000.0",
        _ => return None,
    })
}

fn date_column(field: &str) -> Option<&'static str> {
    Some(match field {
        "lastPlayed" => "t.last_played_at",
        "dateAdded" => "t.added_at",
        "dateLoved" => "t.loved_at",
        _ => return None,
    })
}

const SORTS: [&str; 9] = [
    "title",
    "artist",
    "album",
    "duration",
    "playCount",
    "listened",
    "lastPlayed",
    "dateAdded",
    "dateLoved",
];

fn sort_column(sort: &str) -> &'static str {
    match sort {
        "artist" => "t.artists",
        other => text_column(other)
            .or_else(|| number_column(other))
            .or_else(|| date_column(other))
            .unwrap_or("t.title"),
    }
}

struct Compiler {
    binds: Bind,
    visited: usize,
}

type RuleResult<T> = Result<T, String>;

impl Compiler {
    fn bind(&mut self, value: SqlValue) -> String {
        let key = format!(":rule_{}", self.binds.len());
        self.binds.push((key.clone(), value));
        key
    }

    fn numeric(&mut self, item: &Value, year: bool) -> RuleResult<String> {
        let Value::Number(number) = item else {
            return Err(if year {
                "Year must be an integer from 1 to 9999".into()
            } else {
                "Invalid numeric rule".into()
            });
        };
        if year {
            match number.as_i64() {
                Some(n) if (1..=9999).contains(&n) => Ok(self.bind(SqlValue::Integer(n))),
                _ => Err("Year must be an integer from 1 to 9999".into()),
            }
        } else if let Some(n) = number.as_i64() {
            if (n as f64).abs() > 1e12 {
                return Err("Invalid numeric rule".into());
            }
            Ok(self.bind(SqlValue::Integer(n)))
        } else {
            match number.as_f64() {
                Some(f) if f.is_finite() && f.abs() <= 1e12 => Ok(self.bind(SqlValue::Real(f))),
                _ => Err("Invalid numeric rule".into()),
            }
        }
    }

    fn expression(&mut self, node: &Value, depth: usize) -> RuleResult<String> {
        self.visited += 1;
        let limit = || "Rules are limited to 50 nodes and depth 5".to_string();
        let Value::Object(map) = node else {
            return Err(limit());
        };
        if depth > 5 || self.visited > 50 || map.len() != 1 {
            return Err(limit());
        }
        let (operator, payload) = map.iter().next().expect("one entry");
        if operator == "all" || operator == "any" {
            let Value::Array(children) = payload else {
                return Err("Each group needs 1 to 30 rules".into());
            };
            if !(1..=30).contains(&children.len()) {
                return Err("Each group needs 1 to 30 rules".into());
            }
            let separator = if operator == "all" { " AND " } else { " OR " };
            let mut parts = Vec::with_capacity(children.len());
            for child in children {
                parts.push(self.expression(child, depth + 1)?);
            }
            return Ok(format!("({})", parts.join(separator)));
        }
        let Value::Object(fields) = payload else {
            return Err("A rule needs exactly one field".into());
        };
        if fields.len() != 1 {
            return Err("A rule needs exactly one field".into());
        }
        let (field, value) = fields.iter().next().expect("one entry");
        let op = operator.as_str();
        if field == "loved" {
            let Value::Bool(flag) = value else {
                return Err("Loved supports is/isNot with a boolean".into());
            };
            if op != "is" && op != "isNot" {
                return Err("Loved supports is/isNot with a boolean".into());
            }
            let wanted = if op == "is" { *flag } else { !*flag };
            let key = self.bind(SqlValue::Integer(i64::from(wanted)));
            return Ok(format!("(t.loved = {key})"));
        }
        let text = text_column(field);
        let array = array_column(field);
        if text.is_some() || array.is_some() {
            let valid_op = matches!(
                op,
                "is" | "isNot" | "contains" | "notContains" | "startsWith" | "endsWith"
            );
            let literal = match value {
                Value::String(s) if valid_op && s.chars().count() <= 256 => s,
                _ => return Err("Invalid text rule".into()),
            };
            let mut literal = normalize(literal);
            let negative = op == "isNot" || op == "notContains";
            let like = !(op == "is" || op == "isNot");
            if like {
                literal = like_escape(&literal);
                if op != "startsWith" {
                    literal.insert(0, '%');
                }
                if op != "endsWith" {
                    literal.push('%');
                }
            }
            let key = self.bind(SqlValue::Text(literal));
            let mut clause = format!(
                "normalized(COALESCE({}, '')) {} {key}",
                text.unwrap_or("credit.value"),
                if like { "LIKE" } else { "=" }
            );
            if like {
                clause.push_str(" ESCAPE '\\'");
            }
            if let Some(column) = array {
                clause =
                    format!("EXISTS (SELECT 1 FROM json_each({column}) credit WHERE {clause})");
            }
            return Ok(format!(
                "({}({clause}))",
                if negative { "NOT " } else { "" }
            ));
        }
        let year = year_column(field);
        let number = number_column(field);
        if year.is_some() || number.is_some() {
            let (column, valid_year) = match year {
                Some(date) => (
                    format!("CAST(substr({date}, 1, 4) AS INTEGER)"),
                    Some(format!("valid_date({date}) IS NOT NULL")),
                ),
                None => (number.expect("number column").to_string(), None),
            };
            let is_year = year.is_some();
            if matches!(op, "is" | "isNot" | "gt" | "lt") {
                let comparison = match op {
                    "is" => "=",
                    "isNot" => "!=",
                    "gt" => ">",
                    _ => "<",
                };
                let bound = self.numeric(value, is_year)?;
                let mut clause = format!("{column} {comparison} {bound}");
                if let Some(valid) = &valid_year {
                    let guard = if op == "isNot" {
                        format!("NOT ({valid}) OR")
                    } else {
                        format!("{valid} AND")
                    };
                    clause = format!("{guard} {clause}");
                }
                return Ok(format!("({clause})"));
            }
            if op == "inTheRange" {
                if let Value::Array(range) = value {
                    if range.len() == 2 {
                        let low = self.numeric(&range[0], is_year)?;
                        let high = self.numeric(&range[1], is_year)?;
                        let (a, b) = (
                            range[0].as_f64().unwrap_or(0.0),
                            range[1].as_f64().unwrap_or(0.0),
                        );
                        if a > b {
                            return Err("Invalid range".into());
                        }
                        let guard = valid_year.map(|v| format!("{v} AND ")).unwrap_or_default();
                        return Ok(format!("({guard}{column} BETWEEN {low} AND {high})"));
                    }
                }
            }
        }
        if let Some(column) = date_column(field) {
            if let (true, Value::Number(n)) = (op == "inTheLast" || op == "notInTheLast", value) {
                if let Some(days) = n.as_i64().filter(|d| (1..=36500).contains(d)) {
                    let key = self.bind(SqlValue::Text(format!("-{days} days")));
                    let clause = format!("julianday({column}) >= julianday('now', {key})");
                    return Ok(if op == "inTheLast" {
                        format!("({clause})")
                    } else {
                        format!("({column} IS NULL OR NOT ({clause}))")
                    });
                }
            }
        }
        Err("Unsupported field or operator".into())
    }
}

fn compile_rules(root: &Value) -> RuleResult<(String, Bind)> {
    let mut compiler = Compiler {
        binds: Vec::new(),
        visited: 0,
    };
    let sql = compiler.expression(root, 0)?;
    Ok((sql, compiler.binds))
}

#[derive(Debug, Clone)]
struct Definition {
    all: Option<Vec<Value>>,
    any: Option<Vec<Value>>,
    sort: String,
    order: String,
    limit: i64,
}

impl Definition {
    fn root(&self) -> Value {
        match (&self.all, &self.any) {
            (Some(all), _) => json!({ "all": all }),
            (_, Some(any)) => json!({ "any": any }),
            _ => Value::Null,
        }
    }

    /// Python `SmartDefinition.model_dump_json(exclude_none=True)`.
    fn dump(&self) -> String {
        let mut out = Map::new();
        if let Some(all) = &self.all {
            out.insert("all".into(), json!(all));
        }
        if let Some(any) = &self.any {
            out.insert("any".into(), json!(any));
        }
        out.insert("sort".into(), json!(self.sort));
        out.insert("order".into(), json!(self.order));
        out.insert("limit".into(), json!(self.limit));
        Value::Object(out).to_string()
    }

    fn from_stored(raw: &str) -> Result<Self, ApiError> {
        let value: Value = serde_json::from_str(raw)?;
        let list = |key: &str| value.get(key).and_then(Value::as_array).cloned();
        Ok(Self {
            all: list("all"),
            any: list("any"),
            sort: value
                .get("sort")
                .and_then(Value::as_str)
                .unwrap_or("title")
                .to_string(),
            order: value
                .get("order")
                .and_then(Value::as_str)
                .unwrap_or("asc")
                .to_string(),
            limit: value.get("limit").and_then(Value::as_i64).unwrap_or(200),
        })
    }
}

// ---------------------------------------------------------------------------------------------
// Pydantic-style body validation
// ---------------------------------------------------------------------------------------------

fn verr(kind: &str, loc: &[Value], msg: &str, input: Value, ctx: Option<Value>) -> Value {
    let mut entry = json!({ "type": kind, "loc": loc, "msg": msg, "input": input });
    if let Some(ctx) = ctx {
        entry["ctx"] = ctx;
    }
    entry
}

fn loc(path: &[&str]) -> Vec<Value> {
    let mut out = vec![json!("body")];
    out.extend(path.iter().map(|p| json!(p)));
    out
}

struct Fields<'a> {
    map: &'a Map<String, Value>,
    path: Vec<&'a str>,
    seen: HashSet<&'static str>,
}

impl<'a> Fields<'a> {
    fn new(map: &'a Map<String, Value>, path: Vec<&'a str>) -> Self {
        Self {
            map,
            path,
            seen: HashSet::new(),
        }
    }

    fn loc_of(&self, field: &str) -> Vec<Value> {
        let mut path = self.path.clone();
        path.push(field);
        loc(&path)
    }

    fn missing(&self, field: &str, errors: &mut Vec<Value>) {
        errors.push(verr(
            "missing",
            &self.loc_of(field),
            "Field required",
            Value::Object(self.map.clone()),
            None,
        ));
    }

    fn string(
        &mut self,
        field: &'static str,
        min: usize,
        max: usize,
        strip: bool,
        errors: &mut Vec<Value>,
    ) -> Option<String> {
        self.seen.insert(field);
        let Some(raw) = self.map.get(field) else {
            self.missing(field, errors);
            return None;
        };
        let Value::String(text) = raw else {
            errors.push(verr(
                "string_type",
                &self.loc_of(field),
                "Input should be a valid string",
                raw.clone(),
                None,
            ));
            return None;
        };
        let value = if strip { text.trim() } else { text.as_str() };
        let length = value.chars().count();
        if length < min {
            errors.push(verr(
                "string_too_short",
                &self.loc_of(field),
                &format!(
                    "String should have at least {min} character{}",
                    if min == 1 { "" } else { "s" }
                ),
                raw.clone(),
                Some(json!({ "min_length": min })),
            ));
            return None;
        }
        if length > max {
            errors.push(verr(
                "string_too_long",
                &self.loc_of(field),
                &format!("String should have at most {max} characters"),
                raw.clone(),
                Some(json!({ "max_length": max })),
            ));
            return None;
        }
        Some(value.to_string())
    }

    fn strict_int(
        &mut self,
        field: &'static str,
        ge: Option<i64>,
        le: Option<i64>,
        errors: &mut Vec<Value>,
    ) -> Option<i64> {
        self.seen.insert(field);
        let Some(raw) = self.map.get(field) else {
            self.missing(field, errors);
            return None;
        };
        let Some(value) = raw.as_i64().filter(|_| !raw.is_boolean()) else {
            errors.push(verr(
                "int_type",
                &self.loc_of(field),
                "Input should be a valid integer",
                raw.clone(),
                None,
            ));
            return None;
        };
        if let Some(ge) = ge.filter(|ge| value < *ge) {
            errors.push(verr(
                "greater_than_equal",
                &self.loc_of(field),
                &format!("Input should be greater than or equal to {ge}"),
                raw.clone(),
                Some(json!({ "ge": ge })),
            ));
            return None;
        }
        if let Some(le) = le.filter(|le| value > *le) {
            errors.push(verr(
                "less_than_equal",
                &self.loc_of(field),
                &format!("Input should be less than or equal to {le}"),
                raw.clone(),
                Some(json!({ "le": le })),
            ));
            return None;
        }
        Some(value)
    }

    fn literal(
        &mut self,
        field: &'static str,
        allowed: &[&str],
        errors: &mut Vec<Value>,
    ) -> Option<Option<String>> {
        self.seen.insert(field);
        let Some(raw) = self.map.get(field) else {
            return Some(None);
        };
        if let Value::String(text) = raw {
            if allowed.contains(&text.as_str()) {
                return Some(Some(text.clone()));
            }
        }
        let quoted: Vec<String> = allowed.iter().map(|a| format!("'{a}'")).collect();
        let expected = format!(
            "{} or {}",
            quoted[..quoted.len() - 1].join(", "),
            quoted[quoted.len() - 1]
        );
        errors.push(verr(
            "literal_error",
            &self.loc_of(field),
            &format!("Input should be {expected}"),
            raw.clone(),
            Some(json!({ "expected": expected })),
        ));
        None
    }

    /// `extra="forbid"`: every key that is not a declared field.
    fn forbid_extra(&self, declared: &[&str], errors: &mut Vec<Value>) {
        for (key, value) in self.map {
            if !declared.contains(&key.as_str()) {
                errors.push(verr(
                    "extra_forbidden",
                    &self.loc_of(key),
                    "Extra inputs are not permitted",
                    value.clone(),
                    None,
                ));
            }
        }
    }
}

fn parse_object(raw: &Bytes) -> RouteResult<Map<String, Value>> {
    if raw.is_empty() {
        return Err(RouteError::Validation(vec![verr(
            "missing",
            &loc(&[]),
            "Field required",
            Value::Null,
            None,
        )]));
    }
    let value: Value = serde_json::from_slice(raw).map_err(|err| {
        RouteError::Validation(vec![verr(
            "json_invalid",
            &[json!("body"), json!(err.column().saturating_sub(1))],
            "JSON decode error",
            json!({}),
            Some(json!({ "error": err.to_string() })),
        )])
    })?;
    match value {
        Value::Object(map) => Ok(map),
        other => Err(RouteError::Validation(vec![verr(
            "model_attributes_type",
            &loc(&[]),
            "Input should be a valid dictionary or object to extract fields from",
            other,
            None,
        )])),
    }
}

fn finish(errors: Vec<Value>) -> RouteResult<()> {
    if errors.is_empty() {
        Ok(())
    } else {
        Err(RouteError::Validation(errors))
    }
}

/// Python `SmartDefinition` (`extra="forbid"` plus the rule validator).
fn parse_definition(raw: &Value, errors: &mut Vec<Value>) -> Option<Definition> {
    let Value::Object(map) = raw else {
        errors.push(verr(
            "model_type",
            &loc(&["definition"]),
            "Input should be a valid dictionary or instance of SmartDefinition",
            raw.clone(),
            Some(json!({ "class_name": "SmartDefinition" })),
        ));
        return None;
    };
    let before = errors.len();
    let mut fields = Fields::new(map, vec!["definition"]);
    let mut groups: [Option<Vec<Value>>; 2] = [None, None];
    for (idx, name) in ["all", "any"].into_iter().enumerate() {
        match map.get(name) {
            None | Some(Value::Null) => {}
            Some(Value::Array(items)) => {
                for (i, item) in items.iter().enumerate() {
                    if !item.is_object() {
                        let mut at = fields.loc_of(name);
                        at.push(json!(i));
                        errors.push(verr(
                            "dict_type",
                            &at,
                            "Input should be a valid dictionary",
                            item.clone(),
                            None,
                        ));
                    }
                }
                groups[idx] = Some(items.clone());
            }
            Some(other) => errors.push(verr(
                "list_type",
                &fields.loc_of(name),
                "Input should be a valid list",
                other.clone(),
                None,
            )),
        }
    }
    let sort = fields.literal("sort", &SORTS, errors);
    let order = fields.literal("order", &["asc", "desc"], errors);
    let limit = if map.contains_key("limit") {
        fields.strict_int("limit", Some(1), Some(5000), errors)
    } else {
        Some(200)
    };
    fields.forbid_extra(&["all", "any", "sort", "order", "limit"], errors);
    if errors.len() > before {
        return None;
    }
    let [all, any] = groups;
    let definition = Definition {
        all,
        any,
        sort: sort.flatten().unwrap_or_else(|| "title".into()),
        order: order.flatten().unwrap_or_else(|| "asc".into()),
        limit: limit.unwrap_or(200),
    };
    let rule_error = if definition.all.is_some() == definition.any.is_some() {
        Some("Specify exactly one of all or any".to_string())
    } else {
        compile_rules(&definition.root()).err()
    };
    if let Some(message) = rule_error {
        errors.push(verr(
            "value_error",
            &loc(&["definition"]),
            &format!("Value error, {message}"),
            raw.clone(),
            Some(json!({ "error": {} })),
        ));
        return None;
    }
    Some(definition)
}

struct PlaylistBody {
    name: String,
    kind: String,
    definition: Option<Definition>,
    version: Option<i64>,
}

/// `PlaylistCreate` (and `PlaylistUpdate` when `with_version`).
fn parse_playlist(raw: &Bytes, with_version: bool) -> RouteResult<PlaylistBody> {
    let map = parse_object(raw)?;
    let mut errors = Vec::new();
    let mut fields = Fields::new(&map, vec![]);
    let name = fields.string("name", 1, 100, true, &mut errors);
    let kind = fields.literal("kind", &["manual", "smart"], &mut errors);
    fields.seen.insert("definition");
    let definition = match map.get("definition") {
        None | Some(Value::Null) => None,
        Some(raw_definition) => parse_definition(raw_definition, &mut errors),
    };
    let definition_present = !matches!(map.get("definition"), None | Some(Value::Null));
    let version = if with_version {
        fields.strict_int("version", Some(1), None, &mut errors)
    } else {
        None
    };
    let declared: &[&str] = if with_version {
        &["name", "kind", "definition", "version"]
    } else {
        &["name", "kind", "definition"]
    };
    fields.forbid_extra(declared, &mut errors);
    finish(errors)?;
    let kind = kind.flatten().unwrap_or_else(|| "manual".into());
    if (kind == "smart") != definition_present {
        return Err(RouteError::Validation(vec![verr(
            "value_error",
            &loc(&[]),
            "Value error, Only smart playlists have a definition",
            Value::Object(map.clone()),
            Some(json!({ "error": {} })),
        )]));
    }
    Ok(PlaylistBody {
        name: name.unwrap_or_default(),
        kind,
        definition,
        version,
    })
}

/// `PlaylistTracks` / `PlaylistOrder` (`allow_empty`).
fn parse_tracks(raw: &Bytes, allow_empty: bool) -> RouteResult<(i64, Vec<String>)> {
    let map = parse_object(raw)?;
    let mut errors = Vec::new();
    let mut fields = Fields::new(&map, vec![]);
    let version = fields.strict_int("version", Some(1), None, &mut errors);
    fields.seen.insert("track_ids");
    let mut ids = Vec::new();
    match map.get("track_ids") {
        None => fields.missing("track_ids", &mut errors),
        Some(Value::Array(items)) => {
            let before = errors.len();
            for (i, item) in items.iter().enumerate() {
                match item {
                    Value::String(s) => ids.push(s.clone()),
                    other => {
                        let mut at = fields.loc_of("track_ids");
                        at.push(json!(i));
                        errors.push(verr(
                            "string_type",
                            &at,
                            "Input should be a valid string",
                            other.clone(),
                            None,
                        ));
                    }
                }
            }
            if errors.len() == before {
                if !allow_empty && items.is_empty() {
                    errors.push(verr(
                        "too_short",
                        &fields.loc_of("track_ids"),
                        "List should have at least 1 item after validation, not 0",
                        json!([]),
                        Some(json!({ "field_type": "List", "min_length": 1, "actual_length": 0 })),
                    ));
                } else if items.len() > 5000 {
                    errors.push(verr(
                        "too_long",
                        &fields.loc_of("track_ids"),
                        &format!(
                            "List should have at most 5000 items after validation, not {}",
                            items.len()
                        ),
                        Value::Array(items.clone()),
                        Some(json!({
                            "field_type": "List",
                            "max_length": 5000,
                            "actual_length": items.len()
                        })),
                    ));
                }
            }
        }
        Some(other) => errors.push(verr(
            "list_type",
            &fields.loc_of("track_ids"),
            "Input should be a valid list",
            other.clone(),
            None,
        )),
    }
    fields.forbid_extra(&["version", "track_ids"], &mut errors);
    finish(errors)?;
    Ok((version.unwrap_or(1), ids))
}

fn parse_move(raw: &Bytes) -> RouteResult<(i64, String, i64)> {
    let map = parse_object(raw)?;
    let mut errors = Vec::new();
    let mut fields = Fields::new(&map, vec![]);
    let version = fields.strict_int("version", Some(1), None, &mut errors);
    let track_id = fields.string("track_id", 1, 128, false, &mut errors);
    fields.seen.insert("direction");
    let direction = match map.get("direction") {
        None => {
            fields.missing("direction", &mut errors);
            None
        }
        Some(raw_direction) => match raw_direction.as_i64() {
            Some(d @ (-1 | 1)) if !raw_direction.is_boolean() => Some(d),
            _ => {
                errors.push(verr(
                    "literal_error",
                    &fields.loc_of("direction"),
                    "Input should be -1 or 1",
                    raw_direction.clone(),
                    Some(json!({ "expected": "-1 or 1" })),
                ));
                None
            }
        },
    };
    fields.forbid_extra(&["version", "track_id", "direction"], &mut errors);
    finish(errors)?;
    Ok((
        version.unwrap_or(1),
        track_id.unwrap_or_default(),
        direction.unwrap_or(1),
    ))
}

// ---------------------------------------------------------------------------------------------
// Store
// ---------------------------------------------------------------------------------------------

#[derive(Debug)]
struct Record {
    id: String,
    name: String,
    kind: String,
    definition: Option<String>,
    version: i64,
    created_at: String,
    updated_at: String,
}

fn ensure_default(state: &AppState, user: &AuthUser) -> Result<(), ApiError> {
    let count: i64 = state.db.read(|conn| {
        Ok(conn.query_row(
            "SELECT count(*) FROM playlists WHERE user_id = ?1 AND kind = 'favorites'",
            params![user.id],
            |r| r.get(0),
        )?)
    })?;
    if count == 1 {
        return Ok(());
    }
    state.db.write(|conn| {
        let tx = conn.transaction()?;
        let ids: Vec<String> = tx
            .prepare(
                "SELECT id FROM playlists WHERE user_id = ?1 AND kind = 'favorites' \
                 ORDER BY created_at ASC, id ASC",
            )?
            .query_map(params![user.id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        if ids.is_empty() {
            let stamp = now();
            tx.execute(
                "INSERT OR IGNORE INTO playlists \
                 (id, library_id, name, kind, created_at, updated_at, user_id) \
                 VALUES (?1, NULL, '♥ 我喜欢', 'favorites', ?2, ?2, ?3)",
                params![format!("favorites-{}", user.id), stamp, user.id],
            )?;
        } else {
            for extra in &ids[1..] {
                tx.execute("DELETE FROM playlists WHERE id = ?1", params![extra])?;
            }
        }
        tx.commit()?;
        Ok(())
    })
}

fn record_from_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<Record> {
    Ok(Record {
        id: row.get("id")?,
        name: row.get("name")?,
        kind: row.get("kind")?,
        definition: row.get("definition")?,
        version: row.get("version")?,
        created_at: row.get("created_at")?,
        updated_at: row.get("updated_at")?,
    })
}

/// Python `PlaylistStore._record`.
fn load_record(
    conn: &Connection,
    user_id: &str,
    playlist_id: &str,
    version: Option<i64>,
    editable: bool,
) -> Result<Record, ApiError> {
    let mut stmt = conn.prepare_cached("SELECT * FROM playlists WHERE id = ?1 AND user_id = ?2")?;
    let mut rows = stmt.query_map(params![playlist_id, user_id], record_from_row)?;
    let record = rows
        .next()
        .transpose()?
        .ok_or_else(|| ApiError::not_found("playlist_not_found"))?;
    if editable && record.kind == "favorites" {
        return Err(ApiError::conflict("favorites_playlist_readonly"));
    }
    if version.is_some_and(|v| v != record.version) {
        return Err(ApiError::conflict("playlist_version_conflict"));
    }
    Ok(record)
}

struct Selection {
    sql: String,
    binds: Bind,
}

/// Python `PlaylistStore._selection`.
fn selection(
    record: &Record,
    query: &str,
    include_unavailable: bool,
) -> Result<Selection, ApiError> {
    let mut filter = "library_visible(t.library_id) AND t.status = 'available'".to_string();
    if include_unavailable && matches!(record.kind.as_str(), "manual" | "favorites") {
        filter =
            "library_visible(t.library_id) AND t.status IN ('available', 'missing', 'unreadable')"
                .to_string();
    }
    let mut binds: Bind = vec![(":playlist_id".into(), SqlValue::Text(record.id.clone()))];
    let mut cap = 2_147_483_647i64;
    let order;
    match record.kind.as_str() {
        "manual" => {
            filter.push_str(
                " AND t.id IN (SELECT track_id FROM playlist_tracks WHERE playlist_id = :playlist_id)",
            );
            order = "(SELECT position FROM playlist_tracks WHERE playlist_id = :playlist_id AND track_id = t.id)".to_string();
        }
        "favorites" => {
            filter.push_str(" AND t.loved = 1");
            order = "t.loved_at DESC, t.id".to_string();
        }
        _ => {
            let raw = record
                .definition
                .as_deref()
                .ok_or_else(|| ApiError::internal("playlist_definition_missing"))?;
            let definition = Definition::from_stored(raw)?;
            let (condition, values) = compile_rules(&definition.root())
                .map_err(|_| ApiError::internal("playlist_definition_invalid"))?;
            filter.push_str(" AND ");
            filter.push_str(&condition);
            binds.extend(values);
            let direction = if definition.order == "desc" {
                "DESC"
            } else {
                "ASC"
            };
            order = format!("{} {direction}, t.id", sort_column(&definition.sort));
            cap = definition.limit;
        }
    }
    let normalized = like_escape(&normalize(query));
    binds.push((":cap".into(), SqlValue::Integer(cap)));
    binds.push((":query".into(), SqlValue::Text(normalized.clone())));
    binds.push((":pattern".into(), SqlValue::Text(format!("%{normalized}%"))));
    Ok(Selection {
        sql: format!(
            "SELECT t.* FROM personal_tracks t WHERE {filter} ORDER BY {order} LIMIT :cap"
        ),
        binds,
    })
}

/// Python `PlaylistStore._public`.
fn public(
    conn: &Connection,
    record: &Record,
    include_unavailable: bool,
) -> Result<Value, ApiError> {
    let selection = selection(record, "", include_unavailable)?;
    let sql = format!(
        "SELECT count(*) AS track_count, COALESCE(sum(duration_ms), 0) AS duration_ms, \
         COALESCE(min(CASE WHEN has_cover THEN id END), min(id)) AS cover_track_id FROM ({})",
        selection.sql
    );
    let (track_count, duration_ms, cover_track_id) =
        run_query(conn, &sql, &selection.binds, |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, Option<String>>(2)?,
            ))
        })?
        .pop()
        .unwrap_or((0, 0, None));
    let definition = match &record.definition {
        Some(raw) if !raw.is_empty() => serde_json::from_str(raw)?,
        _ => Value::Null,
    };
    Ok(json!({
        "id": record.id,
        "name": record.name,
        "kind": record.kind,
        "definition": definition,
        "version": record.version,
        "created_at": record.created_at,
        "updated_at": record.updated_at,
        "track_count": track_count,
        "duration_ms": duration_ms,
        "cover_track_id": cover_track_id,
    }))
}

fn get_public(
    conn: &Connection,
    user_id: &str,
    playlist_id: &str,
    include_unavailable: bool,
) -> Result<Value, ApiError> {
    let record = load_record(conn, user_id, playlist_id, None, false)?;
    public(conn, &record, include_unavailable)
}

// ---------------------------------------------------------------------------------------------
// Handlers
// ---------------------------------------------------------------------------------------------

fn pairs(raw: Option<String>) -> Vec<(String, String)> {
    url::form_urlencoded::parse(raw.unwrap_or_default().as_bytes())
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect()
}

async fn listing(
    State(state): State<AppState>,
    user: AuthUser,
    RawQuery(raw): RawQuery,
) -> RouteResult<Response> {
    ensure_default(&state, &user)?;
    let mut qp = QueryParams::new(pairs(raw));
    let q = qp.string("q", "", Some(256));
    let limit = qp.int("limit", 50, Some(1), Some(100));
    let offset = qp.int("offset", 0, Some(0), None);
    let include_unavailable = qp.boolean("include_unavailable", false);
    qp.finish()?;
    let query = like_escape(&normalize(&q));
    let pattern = format!("%{query}%");
    let out = state.db.read_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        let total: i64 = conn.query_row(
            "SELECT count(*) FROM playlists WHERE user_id = ?1 \
             AND (?2 = '' OR normalized(name) LIKE ?3 ESCAPE '\\')",
            params![user.id, query, pattern],
            |r| r.get(0),
        )?;
        let mut stmt = conn.prepare(
            "SELECT * FROM playlists WHERE user_id = ?1 \
             AND (?2 = '' OR normalized(name) LIKE ?3 ESCAPE '\\') \
             ORDER BY kind = 'favorites' DESC, updated_at DESC, id LIMIT ?4 OFFSET ?5",
        )?;
        let records = stmt
            .query_map(
                params![user.id, query, pattern, limit, offset],
                record_from_row,
            )?
            .collect::<Result<Vec<_>, _>>()?;
        let mut items = Vec::with_capacity(records.len());
        for record in &records {
            items.push(public(conn, record, include_unavailable)?);
        }
        Ok(json!({ "items": items, "total": total, "limit": limit, "offset": offset }))
    })?;
    Ok(Json(out).into_response())
}

async fn create(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    body: Bytes,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let body = parse_playlist(&body, false)?;
    let id = Uuid::new_v4().simple().to_string();
    let stamp = now();
    let out = state.db.write_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        conn.execute(
            "INSERT INTO playlists(id, library_id, name, kind, definition, created_at, updated_at, user_id) \
             VALUES (?1, NULL, ?2, ?3, ?4, ?5, ?5, ?6)",
            params![
                id,
                body.name,
                body.kind,
                body.definition.as_ref().map(Definition::dump),
                stamp,
                user.id
            ],
        )?;
        get_public(conn, &user.id, &id, false)
    })?;
    Ok((StatusCode::CREATED, Json(out)).into_response())
}

async fn detail(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    RawQuery(raw): RawQuery,
) -> RouteResult<Response> {
    ensure_default(&state, &user)?;
    let mut qp = QueryParams::new(pairs(raw));
    let include_unavailable = qp.boolean("include_unavailable", false);
    qp.finish()?;
    let out = state.db.read_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        get_public(conn, &user.id, &playlist_id, include_unavailable)
    })?;
    Ok(Json(out).into_response())
}

async fn update(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(playlist_id): AxumPath<String>,
    body: Bytes,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let body = parse_playlist(&body, true)?;
    let out = state.db.write_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        let record = load_record(conn, &user.id, &playlist_id, body.version, true)?;
        if body.kind != record.kind {
            return Err(ApiError::conflict("playlist_kind_immutable"));
        }
        conn.execute(
            "UPDATE playlists SET name = ?1, definition = ?2, version = version + 1, updated_at = ?3 WHERE id = ?4",
            params![
                body.name,
                body.definition.as_ref().map(Definition::dump),
                now(),
                playlist_id
            ],
        )?;
        get_public(conn, &user.id, &playlist_id, false)
    })?;
    Ok(Json(out).into_response())
}

fn required_version(qp: &mut QueryParams) -> i64 {
    if qp.raw("version").is_none() {
        qp.push_error(json!({
            "type": "missing",
            "loc": ["query", "version"],
            "msg": "Field required",
            "input": Value::Null,
        }));
        return 1;
    }
    qp.int("version", 1, Some(1), None)
}

async fn delete(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(playlist_id): AxumPath<String>,
    RawQuery(raw): RawQuery,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let mut qp = QueryParams::new(pairs(raw));
    let version = required_version(&mut qp);
    qp.finish()?;
    state.db.write_scoped(&user.sql_scope(), |conn| {
        load_record(conn, &user.id, &playlist_id, Some(version), true)?;
        conn.execute("DELETE FROM playlists WHERE id = ?1", params![playlist_id])?;
        Ok(())
    })?;
    Ok(StatusCode::NO_CONTENT.into_response())
}

async fn tracks(
    State(state): State<AppState>,
    user: AuthUser,
    AxumPath(playlist_id): AxumPath<String>,
    RawQuery(raw): RawQuery,
) -> RouteResult<Response> {
    ensure_default(&state, &user)?;
    let mut qp = QueryParams::new(pairs(raw));
    let q = qp.string("q", "", Some(256));
    let limit = qp.int("limit", 50, Some(1), Some(200));
    let offset = qp.int("offset", 0, Some(0), None);
    let include_unavailable = qp.boolean("include_unavailable", false);
    qp.finish()?;
    let out = state.db.read_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        let record = load_record(conn, &user.id, &playlist_id, None, false)?;
        let mut selection = selection(&record, &q, include_unavailable)?;
        let filtered = format!(
            "SELECT * FROM ({}) WHERE :query = '' OR search_text LIKE :pattern ESCAPE '\\'",
            selection.sql
        );
        let total = run_query(
            conn,
            &format!("SELECT count(*) FROM ({filtered})"),
            &selection.binds,
            |r| r.get::<_, i64>(0),
        )?
        .pop()
        .unwrap_or(0);
        selection
            .binds
            .push((":page_limit".into(), SqlValue::Integer(limit)));
        selection
            .binds
            .push((":offset".into(), SqlValue::Integer(offset)));
        let ids = run_query(
            conn,
            &format!("SELECT id FROM ({filtered}) LIMIT :page_limit OFFSET :offset"),
            &selection.binds,
            |r| r.get::<_, String>(0),
        )?;
        let mut found = fetch_tracks_filtered(
            conn,
            &ids,
            include_unavailable && matches!(record.kind.as_str(), "manual" | "favorites"),
        )?;
        let items: Vec<Value> = ids.iter().filter_map(|id| found.remove(id)).collect();
        Ok(json!({ "items": items, "total": total, "limit": limit, "offset": offset }))
    })?;
    Ok(Json(out).into_response())
}

enum Edit {
    Append(Vec<String>),
    Remove(String),
    Reorder(Vec<String>),
    Move(String, i64),
}

/// Python `PlaylistStore.edit_tracks`.
fn edit_tracks(
    state: &AppState,
    user: &AuthUser,
    playlist_id: &str,
    version: i64,
    edit: Edit,
) -> Result<Value, ApiError> {
    state.db.write_scoped(&user.sql_scope(), |conn| {
        register_udfs(conn)?;
        let tx = conn.transaction()?;
        let record = load_record(&tx, &user.id, playlist_id, Some(version), true)?;
        if record.kind != "manual" {
            return Err(ApiError::conflict("smart_playlist_tracks_readonly"));
        }
        let mut ids: Vec<String> = tx
            .prepare("SELECT track_id FROM playlist_tracks WHERE playlist_id = ?1 ORDER BY position")?
            .query_map(params![playlist_id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        match edit {
            Edit::Append(append) => {
                for track_id in &append {
                    let found = track_id.chars().count() <= 128
                        && tx
                            .query_row(
                                "SELECT 1 FROM tracks WHERE id = ?1 AND library_visible(library_id) \
                                 AND status = 'available'",
                                params![track_id],
                                |_| Ok(()),
                            )
                            .is_ok();
                    if !found {
                        return Err(ApiError::not_found("track_not_found"));
                    }
                }
                let mut seen: HashSet<String> = HashSet::new();
                ids = ids
                    .into_iter()
                    .chain(append)
                    .filter(|id| seen.insert(id.clone()))
                    .collect();
                if ids.len() > 5000 {
                    return Err(ApiError::unprocessable("playlist_track_limit"));
                }
            }
            Edit::Remove(track_id) => {
                let Some(at) = ids.iter().position(|id| *id == track_id) else {
                    return Err(ApiError::not_found("playlist_track_not_found"));
                };
                ids.remove(at);
            }
            Edit::Reorder(reorder) => {
                let requested: HashSet<&String> = reorder.iter().collect();
                if reorder.len() != requested.len() {
                    return Err(ApiError::conflict("playlist_order_conflict"));
                }
                let current: HashSet<&String> = ids.iter().collect();
                if requested == current {
                    ids = reorder.clone();
                } else {
                    let payload = serde_json::to_string(&ids)?;
                    let visible: HashMap<String, String> = tx
                        .prepare(
                            "SELECT id, status FROM tracks WHERE library_visible(library_id) \
                             AND status IN ('available', 'missing', 'unreadable') \
                             AND id IN (SELECT value FROM json_each(?1))",
                        )?
                        .query_map(params![payload], |r| Ok((r.get(0)?, r.get(1)?)))?
                        .collect::<Result<_, _>>()?;
                    let available: HashSet<&String> = visible
                        .iter()
                        .filter(|(_, status)| status.as_str() == "available")
                        .map(|(id, _)| id)
                        .collect();
                    let everything: HashSet<&String> = visible.keys().collect();
                    if requested != available && requested != everything {
                        return Err(ApiError::conflict("playlist_order_conflict"));
                    }
                    // Hidden references keep their slot; visible slots take the new order.
                    let mut replacements = reorder.iter();
                    ids = ids
                        .iter()
                        .map(|id| {
                            if requested.contains(id) {
                                replacements.next().cloned().unwrap_or_else(|| id.clone())
                            } else {
                                id.clone()
                            }
                        })
                        .collect();
                }
            }
            Edit::Move(track_id, direction) => {
                let Some(start) = ids.iter().position(|id| *id == track_id) else {
                    return Err(ApiError::not_found("playlist_track_not_found"));
                };
                let target = (start as i64 + direction).clamp(0, ids.len() as i64 - 1) as usize;
                let item = ids.remove(start);
                ids.insert(target, item);
            }
        }
        tx.execute(
            "DELETE FROM playlist_tracks WHERE playlist_id = ?1",
            params![playlist_id],
        )?;
        {
            let mut insert = tx.prepare(
                "INSERT INTO playlist_tracks(playlist_id, track_id, position) VALUES (?1, ?2, ?3)",
            )?;
            for (position, track_id) in ids.iter().enumerate() {
                insert.execute(params![playlist_id, track_id, position as i64])?;
            }
        }
        tx.execute(
            "UPDATE playlists SET version = version + 1, updated_at = ?1 WHERE id = ?2",
            params![now(), playlist_id],
        )?;
        tx.commit()?;
        get_public(conn, &user.id, playlist_id, false)
    })
}

async fn append(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(playlist_id): AxumPath<String>,
    body: Bytes,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let (version, ids) = parse_tracks(&body, false)?;
    let out = edit_tracks(&state, &user, &playlist_id, version, Edit::Append(ids))?;
    Ok(Json(out).into_response())
}

async fn remove(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath((playlist_id, track_id)): AxumPath<(String, String)>,
    RawQuery(raw): RawQuery,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let mut qp = QueryParams::new(pairs(raw));
    let version = required_version(&mut qp);
    qp.finish()?;
    let out = edit_tracks(&state, &user, &playlist_id, version, Edit::Remove(track_id))?;
    Ok(Json(out).into_response())
}

async fn reorder(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(playlist_id): AxumPath<String>,
    body: Bytes,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let (version, ids) = parse_tracks(&body, true)?;
    let out = edit_tracks(&state, &user, &playlist_id, version, Edit::Reorder(ids))?;
    Ok(Json(out).into_response())
}

async fn move_track(
    State(state): State<AppState>,
    user: AuthUser,
    headers: HeaderMap,
    AxumPath(playlist_id): AxumPath<String>,
    body: Bytes,
) -> RouteResult<Response> {
    require_client(&headers)?;
    ensure_default(&state, &user)?;
    let (version, track_id, direction) = parse_move(&body)?;
    let out = edit_tracks(
        &state,
        &user,
        &playlist_id,
        version,
        Edit::Move(track_id, direction),
    )?;
    Ok(Json(out).into_response())
}

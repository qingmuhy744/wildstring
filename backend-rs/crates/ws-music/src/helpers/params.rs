//! FastAPI-compatible query-parameter parsing.
//!
//! Python declares bounds with `Query(ge=.., le=..)`; violations return HTTP 422 with a
//! pydantic error list under `detail`, not a plain string. [`QueryParams`] collects every
//! violation in declaration order so one request reports all of them, like FastAPI does.

use axum::{
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use serde_json::{json, Value};
use ws_core::error::ApiError;

/// Handler error that can be either a plain `{"detail": "code"}` error or a pydantic
/// validation list (`422 {"detail": [{type, loc, msg, input}, ...]}`).
#[derive(Debug)]
pub enum RouteError {
    Api(ApiError),
    Validation(Vec<Value>),
}

pub type RouteResult<T> = Result<T, RouteError>;

impl From<ApiError> for RouteError {
    fn from(err: ApiError) -> Self {
        Self::Api(err)
    }
}

impl From<rusqlite::Error> for RouteError {
    fn from(err: rusqlite::Error) -> Self {
        Self::Api(err.into())
    }
}

impl IntoResponse for RouteError {
    fn into_response(self) -> Response {
        match self {
            Self::Api(err) => err.into_response(),
            Self::Validation(errors) => (
                StatusCode::UNPROCESSABLE_ENTITY,
                Json(json!({ "detail": errors })),
            )
                .into_response(),
        }
    }
}

/// Build a pydantic-style validation error entry for a query parameter.
pub fn query_error(name: &str, kind: &str, msg: &str, input: Value, ctx: Option<Value>) -> Value {
    let mut entry = json!({
        "type": kind,
        "loc": ["query", name],
        "msg": msg,
        "input": input,
    });
    if let Some(ctx) = ctx {
        entry["ctx"] = ctx;
    }
    entry
}

/// Collects query parameters and the validation errors found while reading them.
pub struct QueryParams {
    pairs: Vec<(String, String)>,
    errors: Vec<Value>,
}

impl QueryParams {
    pub fn new(pairs: Vec<(String, String)>) -> Self {
        Self {
            pairs,
            errors: Vec::new(),
        }
    }

    /// Last occurrence wins, matching Starlette's `QueryParams.get`.
    pub fn raw(&self, name: &str) -> Option<&str> {
        self.pairs
            .iter()
            .rev()
            .find(|(k, _)| k == name)
            .map(|(_, v)| v.as_str())
    }

    pub fn push_error(&mut self, error: Value) {
        self.errors.push(error);
    }

    fn parse_int(
        &mut self,
        name: &str,
        raw: &str,
        ge: Option<i64>,
        le: Option<i64>,
    ) -> Option<i64> {
        let text = raw.trim();
        let parsed = text.parse::<i64>().ok().or_else(|| {
            text.parse::<f64>()
                .ok()
                .filter(|f| f.is_finite() && f.fract() == 0.0 && f.abs() < 9.0e18)
                .map(|f| f as i64)
        });
        let Some(value) = parsed else {
            self.errors.push(query_error(
                name,
                "int_parsing",
                "Input should be a valid integer, unable to parse string as an integer",
                json!(raw),
                None,
            ));
            return None;
        };
        if let Some(ge) = ge {
            if value < ge {
                self.errors.push(query_error(
                    name,
                    "greater_than_equal",
                    &format!("Input should be greater than or equal to {ge}"),
                    json!(raw),
                    Some(json!({ "ge": ge })),
                ));
                return None;
            }
        }
        if let Some(le) = le {
            if value > le {
                self.errors.push(query_error(
                    name,
                    "less_than_equal",
                    &format!("Input should be less than or equal to {le}"),
                    json!(raw),
                    Some(json!({ "le": le })),
                ));
                return None;
            }
        }
        Some(value)
    }

    /// `name: int = default` with optional `ge`/`le` bounds.
    pub fn int(&mut self, name: &str, default: i64, ge: Option<i64>, le: Option<i64>) -> i64 {
        match self.raw(name).map(str::to_string) {
            None => default,
            Some(raw) => self.parse_int(name, &raw, ge, le).unwrap_or(default),
        }
    }

    /// `name: int | None = None`.
    pub fn opt_int(&mut self, name: &str, ge: Option<i64>, le: Option<i64>) -> Option<i64> {
        let raw = self.raw(name).map(str::to_string)?;
        self.parse_int(name, &raw, ge, le)
    }

    /// `name: str = default` with optional `max_length` (characters).
    pub fn string(&mut self, name: &str, default: &str, max_len: Option<usize>) -> String {
        self.opt_string(name, max_len)
            .unwrap_or_else(|| default.to_string())
    }

    /// `name: str | None = None` with optional `max_length` (characters).
    pub fn opt_string(&mut self, name: &str, max_len: Option<usize>) -> Option<String> {
        let raw = self.raw(name)?.to_string();
        if let Some(max) = max_len {
            if raw.chars().count() > max {
                self.errors.push(query_error(
                    name,
                    "string_too_long",
                    &format!(
                        "String should have at most {max} character{}",
                        if max == 1 { "" } else { "s" }
                    ),
                    json!(raw),
                    Some(json!({ "max_length": max })),
                ));
                return None;
            }
        }
        Some(raw)
    }

    /// `name: bool = default`.
    pub fn boolean(&mut self, name: &str, default: bool) -> bool {
        let Some(raw) = self.raw(name).map(str::to_string) else {
            return default;
        };
        match raw.trim().to_ascii_lowercase().as_str() {
            "1" | "true" | "t" | "yes" | "y" | "on" => true,
            "0" | "false" | "f" | "no" | "n" | "off" => false,
            _ => {
                self.errors.push(query_error(
                    name,
                    "bool_parsing",
                    "Input should be a valid boolean, unable to interpret input",
                    json!(raw),
                    None,
                ));
                default
            }
        }
    }

    fn literal_error(name: &str, allowed: &[&str], raw: &str) -> Value {
        let quoted: Vec<String> = allowed.iter().map(|a| format!("'{a}'")).collect();
        let expected = match quoted.len() {
            0 => String::new(),
            1 => quoted[0].clone(),
            n => format!("{} or {}", quoted[..n - 1].join(", "), quoted[n - 1]),
        };
        query_error(
            name,
            "literal_error",
            &format!("Input should be {expected}"),
            json!(raw),
            Some(json!({ "expected": expected })),
        )
    }

    /// `name: Literal[...] | None = None`; `Some(value)` only if it is allowed.
    pub fn opt_choice(&mut self, name: &str, allowed: &[&str]) -> Option<String> {
        let raw = self.raw(name)?.to_string();
        if allowed.contains(&raw.as_str()) {
            Some(raw)
        } else {
            self.errors.push(Self::literal_error(name, allowed, &raw));
            None
        }
    }

    /// `name: Literal[...] = default`.
    pub fn choice(&mut self, name: &str, allowed: &[&str], default: &str) -> String {
        self.opt_choice(name, allowed)
            .unwrap_or_else(|| default.to_string())
    }

    /// Required `name: Literal[...]`; adds a `missing` error when absent.
    pub fn required_choice(&mut self, name: &str, allowed: &[&str]) -> Option<String> {
        if self.raw(name).is_none() {
            self.errors.push(query_error(
                name,
                "missing",
                "Field required",
                Value::Null,
                None,
            ));
            return None;
        }
        self.opt_choice(name, allowed)
    }

    /// Finish parsing: returns the accumulated 422 if any parameter was invalid.
    pub fn finish(self) -> RouteResult<()> {
        if self.errors.is_empty() {
            Ok(())
        } else {
            Err(RouteError::Validation(self.errors))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn qp(q: &str) -> QueryParams {
        QueryParams::new(
            q.split('&')
                .filter(|s| !s.is_empty())
                .map(|kv| {
                    let (k, v) = kv.split_once('=').unwrap_or((kv, ""));
                    (k.to_string(), v.to_string())
                })
                .collect(),
        )
    }

    #[test]
    fn int_bounds_report_pydantic_errors() {
        let mut p = qp("limit=500&offset=-1");
        assert_eq!(p.int("limit", 50, Some(1), Some(200)), 50);
        assert_eq!(p.int("offset", 0, Some(0), None), 0);
        let Err(RouteError::Validation(errors)) = p.finish() else {
            panic!("expected validation error");
        };
        assert_eq!(errors.len(), 2);
        assert_eq!(errors[0]["type"], "less_than_equal");
        assert_eq!(errors[0]["loc"], json!(["query", "limit"]));
        assert_eq!(errors[0]["ctx"], json!({"le": 200}));
        assert_eq!(errors[1]["type"], "greater_than_equal");
    }

    #[test]
    fn choice_and_missing() {
        let mut p = qp("sort=bogus");
        assert_eq!(p.choice("sort", &["title", "name"], "title"), "title");
        assert!(p.required_choice("kind", &["tracks"]).is_none());
        let Err(RouteError::Validation(errors)) = p.finish() else {
            panic!("expected validation error");
        };
        assert_eq!(errors[0]["msg"], "Input should be 'title' or 'name'");
        assert_eq!(errors[1]["type"], "missing");
    }
}

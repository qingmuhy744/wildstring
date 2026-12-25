use std::collections::HashMap;
use std::net::IpAddr;
use std::time::{Duration, Instant};

use chrono::Utc;
use futures_util::StreamExt;
use regex::Regex;
use reqwest::header::{HeaderMap, HeaderValue, ACCEPT, AUTHORIZATION, CONTENT_TYPE};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};
use url::Url;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::Actor;
use crate::secrets::read_secret;

const MAX_SSE_TOTAL_BYTES: usize = 4 * 1024 * 1024;
const MAX_SSE_LINE_BYTES: usize = 65_536;

#[derive(Debug, Clone)]
pub struct ConnectionConfig {
    pub id: String,
    pub user_id: String,
    #[allow(dead_code)]
    pub name: String,
    pub scope: String,
    pub base_url: String,
    pub model: String,
    pub timeout: i64,
    pub secret_ref: Option<String>,
    pub shared: bool,
    pub background_allowed: bool,
    pub daily_call_budget: i64,
    pub enabled: bool,
    pub version: i64,
    pub options: Value,
}

impl ConnectionConfig {
    pub fn protocol(&self) -> &str {
        if let Some(p) = self.options.get("protocol").and_then(Value::as_str) {
            return normalize_protocol(p);
        }
        normalize_protocol(&self.scope)
    }

    pub fn provider(&self) -> &str {
        self.options
            .get("provider")
            .and_then(Value::as_str)
            .unwrap_or_else(|| match self.protocol() {
                "gemini" => "gemini",
                "anthropic" => "anthropic",
                _ => "generic",
            })
    }

    pub fn reasoning_effort(&self) -> &str {
        self.options
            .get("reasoning_effort")
            .and_then(Value::as_str)
            .unwrap_or("low")
    }

    pub fn max_output_tokens(&self) -> i64 {
        self.options
            .get("max_output_tokens")
            .and_then(Value::as_i64)
            .unwrap_or(2048)
            .clamp(128, 32768)
    }

    pub fn native_search(&self) -> bool {
        self.options
            .get("native_search")
            .and_then(Value::as_bool)
            .unwrap_or(false)
    }

    pub fn stream_output(&self) -> bool {
        self.options
            .get("stream_output")
            .and_then(Value::as_bool)
            .unwrap_or(true)
    }
}

pub fn normalize_protocol(raw: &str) -> &str {
    match raw {
        "gemini" => "gemini",
        "anthropic" => "anthropic",
        "responses" => "responses",
        _ => "chat_completions",
    }
}

pub fn is_valid_protocol(raw: &str) -> bool {
    matches!(
        raw,
        "chat_completions" | "responses" | "gemini" | "anthropic" | "openai" | "openai_compatible"
    )
}

pub fn gemini_model_id(model: &str) -> ApiResult<String> {
    let trimmed = model.trim().strip_prefix("models/").unwrap_or(model.trim());
    let valid = !trimmed.is_empty()
        && trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_' || b == b'-');
    if !valid {
        return Err(ApiError::unprocessable("invalid_ai_model"));
    }
    Ok(trimmed.to_string())
}

pub fn validate_base_url(raw: &str) -> ApiResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 2048 {
        return Err(ApiError::unprocessable("invalid_ai_endpoint"));
    }
    if trimmed
        .chars()
        .any(|c| c.is_whitespace() || (c as u32) < 32)
    {
        return Err(ApiError::unprocessable("invalid_ai_endpoint"));
    }
    let parsed = Url::parse(trimmed).map_err(|_| ApiError::unprocessable("invalid_ai_endpoint"))?;
    if !matches!(parsed.scheme(), "http" | "https")
        || parsed.host_str().is_none()
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || parsed.query().is_some()
        || parsed.fragment().is_some()
    {
        return Err(ApiError::unprocessable("invalid_ai_endpoint"));
    }
    Ok(trimmed.trim_end_matches('/').to_string())
}

fn is_global_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            !v4.is_private()
                && !v4.is_loopback()
                && !v4.is_link_local()
                && !v4.is_broadcast()
                && !v4.is_documentation()
                && !v4.is_unspecified()
                && !v4.is_multicast()
                // CGNAT 100.64.0.0/10
                && !(v4.octets()[0] == 100 && (64..=127).contains(&v4.octets()[1]))
        }
        IpAddr::V6(v6) => {
            !v6.is_loopback()
                && !v6.is_unspecified()
                && !v6.is_multicast()
                // Unique local fc00::/7
                && (v6.segments()[0] & 0xfe00) != 0xfc00
                // Link local fe80::/10
                && (v6.segments()[0] & 0xffc0) != 0xfe80
        }
    }
}

pub fn check_endpoint(
    state: &AppState,
    actor: &Actor,
    endpoint: &str,
    trusted_shared: bool,
) -> ApiResult<()> {
    let parsed =
        Url::parse(endpoint).map_err(|_| ApiError::unprocessable("invalid_ai_endpoint"))?;
    let host = parsed
        .host_str()
        .ok_or_else(|| ApiError::unprocessable("invalid_ai_endpoint"))?
        .trim_matches(['[', ']'])
        .to_ascii_lowercase();
    if actor.user.role.is_owner() || trusted_shared {
        return Ok(());
    }
    let (allowed_hosts, allow_private) = state.db.read(|conn| {
        let row: Option<(String, i64)> = conn
            .query_row(
                "SELECT allowed_hosts, allow_private FROM agent_policy WHERE id=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        Ok(match row {
            Some((hosts, ap)) => {
                let list: Vec<String> = serde_json::from_str(&hosts).unwrap_or_default();
                (list, ap != 0)
            }
            None => (Vec::new(), false),
        })
    })?;
    if !allowed_hosts.iter().any(|h| h.to_ascii_lowercase() == host) {
        return Err(ApiError::forbidden("ai_endpoint_not_allowed"));
    }
    let addresses: Vec<IpAddr> = if let Ok(ip) = host.parse::<IpAddr>() {
        vec![ip]
    } else {
        use std::net::ToSocketAddrs;
        let port = parsed.port_or_known_default().unwrap_or(443);
        (host.as_str(), port)
            .to_socket_addrs()
            .map_err(|_| crate::common::bad_gateway("ai_endpoint_dns_failed"))?
            .map(|sa| sa.ip())
            .collect()
    };
    if addresses.is_empty() || (!allow_private && addresses.iter().any(|ip| !is_global_ip(*ip))) {
        return Err(ApiError::forbidden("ai_private_endpoint_not_allowed"));
    }
    Ok(())
}

pub fn load_connection(
    state: &AppState,
    actor: &Actor,
    identity: &str,
    background: bool,
) -> ApiResult<ConnectionConfig> {
    let row = state.db.read(|conn| {
        conn.query_row(
            "SELECT c.id, c.user_id, c.name, c.scope, c.base_url, c.model, c.timeout,
                    c.secret_ref, c.shared, c.background_allowed, c.daily_call_budget,
                    c.enabled, c.version, c.options
             FROM agent_connections c
             JOIN users u ON u.id = c.user_id
             WHERE c.id = ?1
               AND u.enabled = 1
               AND (c.user_id = ?2 OR (c.scope = 'instance' AND c.shared = 1 AND u.profile = 'owner') OR c.shared = 1)",
            params![identity, actor.user_id()],
            |r| {
                let opts_raw: String = r.get(13)?;
                Ok(ConnectionConfig {
                    id: r.get(0)?,
                    user_id: r.get(1)?,
                    name: r.get(2)?,
                    scope: r.get(3)?,
                    base_url: r.get(4)?,
                    model: r.get(5)?,
                    timeout: r.get(6)?,
                    secret_ref: r.get(7)?,
                    shared: r.get::<_, i64>(8)? != 0,
                    background_allowed: r.get::<_, i64>(9)? != 0,
                    daily_call_budget: r.get(10)?,
                    enabled: r.get::<_, i64>(11)? != 0,
                    version: r.get(12)?,
                    options: serde_json::from_str(&opts_raw).unwrap_or_else(|_| json!({})),
                })
            },
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some(cfg) = row else {
        return Err(ApiError::not_found("ai_connection_not_found"));
    };
    if !cfg.enabled {
        return Err(ApiError::forbidden("ai_connection_disabled"));
    }
    if background && !cfg.background_allowed {
        return Err(ApiError::forbidden("background_authorization_required"));
    }
    let trusted_shared = cfg.shared && cfg.user_id != actor.user_id();
    check_endpoint(state, actor, &cfg.base_url, trusted_shared)?;
    Ok(cfg)
}

pub fn reserve_call(state: &AppState, user_id: &str, cfg: &ConnectionConfig) -> ApiResult<String> {
    let day = Utc::now().date_naive().format("%Y-%m-%d").to_string();
    state.db.write(|conn| {
        let total: i64 = conn.query_row(
            "SELECT COALESCE(SUM(calls), 0) FROM agent_usage WHERE connection_id=?1 AND day=?2",
            params![cfg.id, day],
            |r| r.get(0),
        )?;
        if total >= cfg.daily_call_budget {
            return Err(ApiError::too_many_requests("ai_daily_budget_exhausted"));
        }
        conn.execute(
            "INSERT INTO agent_usage(connection_id, user_id, day, calls) VALUES (?1, ?2, ?3, 1)
             ON CONFLICT(connection_id, user_id, day) DO UPDATE SET calls = calls + 1",
            params![cfg.id, user_id, day],
        )?;
        Ok(day)
    })
}

fn add_tokens(state: &AppState, user_id: &str, conn_id: &str, day: &str, tokens: i64) {
    if (0..=100_000_000).contains(&tokens) {
        let _ = state.db.write(|conn| {
            conn.execute(
                "UPDATE agent_usage SET tokens = tokens + ?1 WHERE connection_id=?2 AND user_id=?3 AND day=?4",
                params![tokens, conn_id, user_id, day],
            )?;
            Ok(())
        });
    }
}

fn mark_unknown_call(state: &AppState, user_id: &str, conn_id: &str, day: &str) {
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE agent_usage SET unknown_calls = unknown_calls + 1 WHERE connection_id=?1 AND user_id=?2 AND day=?3",
            params![conn_id, user_id, day],
        )?;
        Ok(())
    });
}

pub fn usage_summary(state: &AppState, user_id: &str, conn_id: &str, budget: i64) -> Value {
    let day = Utc::now().date_naive().format("%Y-%m-%d").to_string();
    let (total, own_calls, own_tokens, own_unknown) = state
        .db
        .read(|conn| {
            let total: i64 = conn
                .query_row(
                    "SELECT COALESCE(SUM(calls), 0) FROM agent_usage WHERE connection_id=?1 AND day=?2",
                    params![conn_id, day],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            let mine: Option<(i64, i64, i64)> = conn
                .query_row(
                    "SELECT calls, tokens, unknown_calls FROM agent_usage WHERE connection_id=?1 AND user_id=?2 AND day=?3",
                    params![conn_id, user_id, day],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            let (c, t, u) = mine.unwrap_or((0, 0, 0));
            Ok((total, c, t, u))
        })
        .unwrap_or((0, 0, 0, 0));
    let remaining = (budget - total).max(0);
    json!({
        "daily_calls_used": total,
        "daily_calls_remaining": remaining,
        "my_usage": {
            "calls": own_calls,
            "tokens": own_tokens,
            "unknown_calls": own_unknown,
        },
        "usage": {
            "calls_today": total,
            "remaining_calls": remaining,
            "daily_call_budget": budget,
            "my_calls_today": own_calls,
            "tokens_today": own_tokens,
            "unknown_calls": own_unknown,
        },
    })
}

fn checked_text<'a>(text: &'a str, secret: Option<&str>, final_chunk: bool) -> ApiResult<&'a str> {
    if let Some(s) = secret {
        if s.len() >= 8 {
            if text.contains(s) {
                return Err(crate::common::bad_gateway("ai_sensitive_response"));
            }
            if !final_chunk {
                let keep = text.len().saturating_sub(s.len().saturating_sub(1));
                let mut end = keep;
                while end > 0 && !text.is_char_boundary(end) {
                    end -= 1;
                }
                return Ok(&text[..end]);
            }
        }
    }
    Ok(text)
}

fn sanitize_thought(text: &str, secret: Option<&str>, final_chunk: bool) -> ApiResult<String> {
    let checked = checked_text(text, secret, final_chunk)?;
    let mut safe = if !final_chunk {
        let re = Regex::new(r"\S+$").unwrap();
        re.replace(checked, "").to_string()
    } else {
        checked.to_string()
    };
    let forbidden = Regex::new(
        r"(?i)[/\\{}]|bearer|api[_ -]?key|password|secret|token|sqlite|traceback|[A-Za-z0-9_+=-]{24,}",
    )
    .unwrap();
    if forbidden.is_match(&safe) {
        safe.clear();
    }
    Ok(safe
        .chars()
        .take(1200)
        .collect::<String>()
        .trim()
        .to_string())
}

// --- Request builders ---

pub fn build_request(
    cfg: &ConnectionConfig,
    messages: &[Value],
    tools: Option<&[Value]>,
    tool_choice: &str,
    allow_native_search: bool,
    streaming: bool,
) -> ApiResult<(String, Value)> {
    let protocol = cfg.protocol();
    let provider = cfg.provider();
    let effort = cfg.reasoning_effort();
    let budget = cfg.max_output_tokens();
    let native_search = allow_native_search && cfg.native_search();

    match protocol {
        "gemini" => build_gemini_request(
            cfg,
            messages,
            tools,
            tool_choice,
            effort,
            budget,
            native_search,
            streaming,
        ),
        "anthropic" => {
            build_anthropic_request(cfg, messages, tools, tool_choice, budget, streaming)
        }
        "responses" => build_responses_request(
            cfg,
            messages,
            tools,
            tool_choice,
            provider,
            effort,
            budget,
            native_search,
            streaming,
        ),
        _ => build_chat_completions_request(
            cfg,
            messages,
            tools,
            tool_choice,
            provider,
            effort,
            budget,
            streaming,
        ),
    }
}

#[allow(clippy::too_many_arguments)]
fn build_chat_completions_request(
    cfg: &ConnectionConfig,
    messages: &[Value],
    tools: Option<&[Value]>,
    tool_choice: &str,
    provider: &str,
    effort: &str,
    budget: i64,
    streaming: bool,
) -> ApiResult<(String, Value)> {
    let clean_messages: Vec<Value> = messages
        .iter()
        .map(|m| {
            if let Some(obj) = m.as_object() {
                let filtered: serde_json::Map<String, Value> = obj
                    .iter()
                    .filter(|(k, _)| !k.starts_with('_'))
                    .map(|(k, v)| (k.clone(), v.clone()))
                    .collect();
                Value::Object(filtered)
            } else {
                m.clone()
            }
        })
        .collect();
    let mut body = json!({
        "model": cfg.model,
        "stream": streaming,
        "messages": clean_messages,
    });
    if streaming {
        body["stream_options"] = json!({ "include_usage": true });
    }
    if provider == "openai" {
        body["max_completion_tokens"] = json!(budget);
    } else {
        body["max_tokens"] = json!(budget);
    }
    if let Some(t) = tools {
        if !t.is_empty() {
            body["tools"] = Value::Array(t.to_vec());
            body["tool_choice"] = json!(tool_choice);
        }
    }
    if effort != "auto" {
        if provider == "deepseek" {
            body["thinking"] =
                json!({ "type": if effort == "none" { "disabled" } else { "enabled" } });
            if effort != "none" {
                body["reasoning_effort"] = json!(effort);
            }
        } else if provider == "qwen" {
            body["enable_thinking"] = json!(effort != "none");
        } else {
            body["reasoning_effort"] = json!(effort);
        }
    }
    Ok(("/chat/completions".to_string(), body))
}

#[allow(clippy::too_many_arguments)]
fn build_responses_request(
    cfg: &ConnectionConfig,
    messages: &[Value],
    tools: Option<&[Value]>,
    tool_choice: &str,
    provider: &str,
    effort: &str,
    budget: i64,
    native_search: bool,
    streaming: bool,
) -> ApiResult<(String, Value)> {
    let mut items = Vec::new();
    for m in messages {
        if let Some(resp_items) = m.get("_response_items").and_then(Value::as_array) {
            items.extend(resp_items.clone());
        } else if m.get("role").and_then(Value::as_str) == Some("tool") {
            items.push(json!({
                "type": "function_call_output",
                "call_id": m.get("tool_call_id").cloned().unwrap_or(Value::Null),
                "output": m.get("content").cloned().unwrap_or(json!("")),
            }));
        } else {
            items.push(json!({
                "role": m.get("role").and_then(Value::as_str).unwrap_or("user"),
                "content": m.get("content").and_then(Value::as_str).unwrap_or(""),
            }));
        }
    }
    let mut body = json!({
        "model": cfg.model,
        "stream": streaming,
        "input": items,
        "max_output_tokens": budget,
        "store": false,
    });
    if provider == "openai" {
        body["include"] = json!(["reasoning.encrypted_content"]);
    }
    let mut tool_list = Vec::new();
    if let Some(t) = tools {
        for tool in t {
            if let Some(fn_obj) = tool.get("function").and_then(Value::as_object) {
                let mut item = fn_obj.clone();
                item.insert("type".to_string(), json!("function"));
                if provider == "openai" {
                    item.insert("strict".to_string(), json!(false));
                }
                tool_list.push(Value::Object(item));
            }
        }
        if !tool_list.is_empty() {
            body["tool_choice"] = json!(tool_choice);
        }
    }
    if native_search && tools.is_some_and(|t| !t.is_empty()) && tool_choice != "none" {
        tool_list.push(json!({ "type": "web_search" }));
        if provider == "openai" {
            if let Some(arr) = body.get_mut("include").and_then(Value::as_array_mut) {
                arr.push(json!("web_search_call.action.sources"));
            }
        }
    }
    if !tool_list.is_empty() {
        body["tools"] = Value::Array(tool_list);
    }
    if effort != "auto" {
        body["reasoning"] = json!({ "effort": effort });
    }
    Ok(("/responses".to_string(), body))
}

fn build_anthropic_request(
    cfg: &ConnectionConfig,
    messages: &[Value],
    tools: Option<&[Value]>,
    tool_choice: &str,
    budget: i64,
    streaming: bool,
) -> ApiResult<(String, Value)> {
    let mut system_parts = Vec::new();
    let mut out_messages: Vec<Value> = Vec::new();

    for m in messages {
        let role = m.get("role").and_then(Value::as_str).unwrap_or("user");
        match role {
            "system" => {
                if let Some(text) = m.get("content").and_then(Value::as_str) {
                    if !text.is_empty() {
                        system_parts.push(text.to_string());
                    }
                }
            }
            "assistant" => {
                let content =
                    if let Some(blocks) = m.get("_anthropic_content").and_then(Value::as_array) {
                        blocks.clone()
                    } else {
                        let mut blocks = Vec::new();
                        if let Some(text) = m.get("content").and_then(Value::as_str) {
                            if !text.is_empty() {
                                blocks.push(json!({ "type": "text", "text": text }));
                            }
                        }
                        if let Some(calls) = m.get("tool_calls").and_then(Value::as_array) {
                            for call in calls {
                                let id = call.get("id").and_then(Value::as_str).unwrap_or("");
                                let fn_obj = call.get("function").unwrap_or(&Value::Null);
                                let name = fn_obj.get("name").and_then(Value::as_str).unwrap_or("");
                                let raw_args = fn_obj
                                    .get("arguments")
                                    .and_then(Value::as_str)
                                    .unwrap_or("{}");
                                let input: Value =
                                    serde_json::from_str(raw_args).unwrap_or_else(|_| json!({}));
                                blocks.push(json!({
                                    "type": "tool_use",
                                    "id": id,
                                    "name": name,
                                    "input": input,
                                }));
                            }
                        }
                        blocks
                    };
                if !content.is_empty() {
                    out_messages.push(json!({ "role": "assistant", "content": content }));
                }
            }
            "tool" => {
                let call_id = m.get("tool_call_id").and_then(Value::as_str).unwrap_or("");
                let content = m.get("content").and_then(Value::as_str).unwrap_or("");
                let block = json!({
                    "type": "tool_result",
                    "tool_use_id": call_id,
                    "content": content,
                });
                if let Some(last) = out_messages.last_mut() {
                    if last.get("role").and_then(Value::as_str) == Some("user") {
                        if let Some(arr) = last.get_mut("content").and_then(Value::as_array_mut) {
                            arr.push(block);
                            continue;
                        }
                    }
                }
                out_messages.push(json!({ "role": "user", "content": [block] }));
            }
            _ => {
                let text = m.get("content").and_then(Value::as_str).unwrap_or("");
                out_messages.push(json!({
                    "role": "user",
                    "content": [{ "type": "text", "text": text }],
                }));
            }
        }
    }

    let mut body = json!({
        "model": cfg.model,
        "max_tokens": budget,
        "stream": streaming,
        "messages": out_messages,
    });
    if !system_parts.is_empty() {
        body["system"] = json!(system_parts.join("\n\n"));
    }
    if let Some(t) = tools {
        if !t.is_empty() {
            let anthropic_tools: Vec<Value> = t
                .iter()
                .filter_map(|tool| {
                    let fn_obj = tool.get("function")?;
                    Some(json!({
                        "name": fn_obj.get("name")?.as_str()?,
                        "description": fn_obj.get("description").and_then(Value::as_str).unwrap_or(""),
                        "input_schema": fn_obj.get("parameters").cloned().unwrap_or_else(|| json!({ "type": "object", "properties": {} })),
                    }))
                })
                .collect();
            if !anthropic_tools.is_empty() {
                body["tools"] = Value::Array(anthropic_tools);
                body["tool_choice"] = if tool_choice == "none" {
                    json!({ "type": "none" })
                } else {
                    json!({ "type": "auto" })
                };
            }
        }
    }
    let path = if cfg.base_url.ends_with("/v1") {
        "/messages".to_string()
    } else {
        "/v1/messages".to_string()
    };
    Ok((path, body))
}

#[allow(clippy::too_many_arguments)]
fn build_gemini_request(
    cfg: &ConnectionConfig,
    messages: &[Value],
    tools: Option<&[Value]>,
    tool_choice: &str,
    effort: &str,
    budget: i64,
    native_search: bool,
    streaming: bool,
) -> ApiResult<(String, Value)> {
    let model_id = gemini_model_id(&cfg.model)?;
    let mut system_texts = Vec::new();
    let mut contents: Vec<Value> = Vec::new();
    let mut call_meta: HashMap<String, (String, bool)> = HashMap::new();
    let mut last_was_tool_turn = false;

    for m in messages {
        let role = m.get("role").and_then(Value::as_str).unwrap_or("user");
        if role == "system" {
            if let Some(text) = m.get("content").and_then(Value::as_str) {
                if !text.is_empty() {
                    if contents.is_empty() {
                        system_texts.push(text.to_string());
                    } else if contents
                        .last()
                        .and_then(|c| c.get("role"))
                        .and_then(Value::as_str)
                        == Some("user")
                    {
                        if let Some(parts) = contents
                            .last_mut()
                            .and_then(|c| c.get_mut("parts"))
                            .and_then(Value::as_array_mut)
                        {
                            parts.push(json!({ "text": text }));
                        }
                    } else {
                        contents.push(json!({ "role": "user", "parts": [{ "text": text }] }));
                    }
                }
            }
            continue;
        }
        if role == "assistant" {
            last_was_tool_turn = false;
            let parts = if let Some(raw_parts) = m.get("_gemini_parts").and_then(Value::as_array) {
                let tool_calls = m.get("tool_calls").and_then(Value::as_array);
                let mut fc_index = 0usize;
                for part in raw_parts {
                    if let Some(fc) = part.get("functionCall").and_then(Value::as_object) {
                        let name = fc
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .to_string();
                        if let Some(raw_id) = fc
                            .get("id")
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty())
                        {
                            call_meta.insert(raw_id.to_string(), (name, true));
                        } else if let Some(tc) = tool_calls.and_then(|a| a.get(fc_index)) {
                            if let Some(synth_id) = tc
                                .get("id")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                call_meta.insert(synth_id.to_string(), (name, false));
                            }
                        }
                        fc_index += 1;
                    }
                }
                raw_parts.clone()
            } else {
                let mut p = Vec::new();
                if let Some(text) = m.get("content").and_then(Value::as_str) {
                    if !text.is_empty() {
                        p.push(json!({ "text": text }));
                    }
                }
                if let Some(calls) = m.get("tool_calls").and_then(Value::as_array) {
                    for call in calls {
                        let fn_obj = call.get("function").unwrap_or(&Value::Null);
                        let name = fn_obj.get("name").and_then(Value::as_str).unwrap_or("");
                        let raw_args = fn_obj
                            .get("arguments")
                            .and_then(Value::as_str)
                            .unwrap_or("{}");
                        let args: Value = serde_json::from_str(raw_args)
                            .ok()
                            .filter(Value::is_object)
                            .unwrap_or_else(|| json!({}));
                        if let Some(cid) = call
                            .get("id")
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty())
                        {
                            call_meta.insert(cid.to_string(), (name.to_string(), false));
                        }
                        p.push(json!({ "functionCall": { "name": name, "args": args } }));
                    }
                }
                p
            };
            if !parts.is_empty() {
                contents.push(json!({ "role": "model", "parts": parts }));
            }
            continue;
        }
        if role == "tool" {
            let call_id = m.get("tool_call_id").and_then(Value::as_str).unwrap_or("");
            let (fn_name, had_id) = call_meta.get(call_id).cloned().unwrap_or_else(|| {
                let fallback = m
                    .get("name")
                    .and_then(Value::as_str)
                    .unwrap_or(if call_id.is_empty() { "tool" } else { call_id });
                (fallback.to_string(), false)
            });
            let resp_val = match m.get("content") {
                Some(Value::Object(obj)) => Value::Object(obj.clone()),
                Some(Value::String(s)) => match serde_json::from_str::<Value>(s) {
                    Ok(v @ Value::Object(_)) => v,
                    Ok(v) => json!({ "result": v }),
                    Err(_) => json!({ "result": s }),
                },
                Some(other) => json!({ "result": other }),
                None => json!({ "result": "" }),
            };
            let mut fr = json!({ "name": fn_name, "response": resp_val });
            if had_id && !call_id.is_empty() {
                fr["id"] = json!(call_id);
            }
            let part = json!({ "functionResponse": fr });
            if last_was_tool_turn {
                if let Some(parts) = contents
                    .last_mut()
                    .and_then(|c| c.get_mut("parts"))
                    .and_then(Value::as_array_mut)
                {
                    parts.push(part);
                }
            } else {
                contents.push(json!({ "role": "user", "parts": [part] }));
                last_was_tool_turn = true;
            }
            continue;
        }
        last_was_tool_turn = false;
        contents.push(json!({
            "role": "user",
            "parts": [{ "text": m.get("content").and_then(Value::as_str).unwrap_or("") }],
        }));
    }

    let mut gen_cfg = json!({ "maxOutputTokens": budget });
    if effort != "auto" {
        if model_id.to_ascii_lowercase().contains("gemini-2.5") {
            let tb = match effort {
                "none" => Some(0),
                "low" => Some(1024),
                "medium" => Some(8192),
                "high" | "xhigh" => Some(24576),
                _ => None,
            };
            if let Some(v) = tb {
                gen_cfg["thinkingConfig"] = json!({ "thinkingBudget": v });
            }
        } else if effort == "none" {
            gen_cfg["thinkingConfig"] = json!({ "thinkingBudget": 0 });
        } else if matches!(effort, "low" | "medium" | "high" | "xhigh") {
            gen_cfg["thinkingConfig"] = json!({ "thinkingLevel": effort });
        }
    }
    if effort != "none" && budget >= 2048 {
        if let Some(tc) = gen_cfg
            .get_mut("thinkingConfig")
            .and_then(Value::as_object_mut)
        {
            tc.insert("includeThoughts".to_string(), json!(true));
        } else {
            gen_cfg["thinkingConfig"] = json!({ "includeThoughts": true });
        }
    }

    let mut body = json!({
        "contents": contents,
        "generationConfig": gen_cfg,
    });
    if !system_texts.is_empty() {
        body["systemInstruction"] = json!({
            "parts": [{ "text": system_texts.join("\n\n") }]
        });
    }
    let mut gemini_tools = Vec::new();
    if let Some(t) = tools {
        if !t.is_empty() {
            let decls: Vec<Value> = t
                .iter()
                .filter_map(|tool| {
                    let fn_obj = tool.get("function")?;
                    let mut d = json!({
                        "name": fn_obj.get("name")?.as_str()?,
                        "description": fn_obj.get("description").and_then(Value::as_str).unwrap_or(""),
                    });
                    if let Some(params) = fn_obj.get("parameters") {
                        d["parametersJsonSchema"] = params.clone();
                    }
                    Some(d)
                })
                .collect();
            if !decls.is_empty() {
                gemini_tools.push(json!({ "functionDeclarations": decls }));
                if tool_choice == "none" {
                    body["toolConfig"] = json!({ "functionCallingConfig": { "mode": "NONE" } });
                }
            }
        }
    }
    if native_search && tool_choice != "none" {
        gemini_tools.push(json!({ "googleSearch": {} }));
    }
    if !gemini_tools.is_empty() {
        body["tools"] = Value::Array(gemini_tools);
    }

    let path = if streaming {
        format!("/models/{model_id}:streamGenerateContent?alt=sse")
    } else {
        format!("/models/{model_id}:generateContent")
    };
    Ok((path, body))
}

// --- Response parsers ---

pub fn parse_response(protocol: &str, response: &Value) -> ApiResult<Value> {
    if !response.is_object() || response.get("error").is_some_and(|v| !v.is_null()) {
        return Err(crate::common::bad_gateway("ai_invalid_response"));
    }
    match protocol {
        "gemini" => parse_gemini_response(response),
        "anthropic" => parse_anthropic_response(response),
        "responses" => parse_responses_response(response),
        _ => parse_chat_completions_response(response),
    }
}

fn parse_chat_completions_response(response: &Value) -> ApiResult<Value> {
    let choices = response
        .get("choices")
        .and_then(Value::as_array)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    let choice = choices
        .first()
        .and_then(Value::as_object)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    if let Some(reason) = choice.get("finish_reason").and_then(Value::as_str) {
        match reason {
            "length" => return Err(crate::common::bad_gateway("ai_output_limit")),
            "content_filter" => return Err(crate::common::bad_gateway("ai_content_filtered")),
            "insufficient_system_resource" | "aborted" => {
                return Err(crate::common::bad_gateway("ai_response_failed"))
            }
            _ => {}
        }
    }
    let message = choice
        .get("message")
        .filter(|v| v.is_object())
        .cloned()
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    Ok(message)
}

fn parse_responses_response(response: &Value) -> ApiResult<Value> {
    let status = response.get("status").and_then(Value::as_str).unwrap_or("");
    match status {
        "incomplete" => {
            let reason = response
                .get("incomplete_details")
                .and_then(|v| v.get("reason"))
                .and_then(Value::as_str);
            return Err(crate::common::bad_gateway(match reason {
                Some("max_output_tokens") => "ai_output_limit",
                Some("content_filter") => "ai_content_filtered",
                _ => "ai_output_incomplete",
            }));
        }
        "failed" | "cancelled" => return Err(crate::common::bad_gateway("ai_response_failed")),
        "in_progress" | "queued" => return Err(crate::common::bad_gateway("ai_output_incomplete")),
        _ => {}
    }
    let output = response
        .get("output")
        .and_then(Value::as_array)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    let mut text = Vec::new();
    let mut calls = Vec::new();
    let mut sources = Vec::new();
    for item in output {
        match item.get("type").and_then(Value::as_str) {
            Some("function_call") => {
                calls.push(json!({
                    "id": item.get("call_id").cloned().unwrap_or(Value::Null),
                    "type": "function",
                    "function": {
                        "name": item.get("name").cloned().unwrap_or(json!("")),
                        "arguments": item.get("arguments").cloned().unwrap_or(json!("{}")),
                    }
                }));
            }
            Some("message") => {
                if let Some(parts) = item.get("content").and_then(Value::as_array) {
                    for part in parts {
                        if part.get("type").and_then(Value::as_str) == Some("output_text") {
                            text.push(
                                part.get("text")
                                    .and_then(Value::as_str)
                                    .unwrap_or("")
                                    .to_string(),
                            );
                            if let Some(cites) = part.get("annotations").and_then(Value::as_array) {
                                for c in cites {
                                    if c.get("type").and_then(Value::as_str) == Some("url_citation")
                                    {
                                        sources.push(json!({
                                            "url": c.get("url").cloned().unwrap_or(Value::Null),
                                            "title": c.get("title").and_then(Value::as_str).unwrap_or("网页来源"),
                                        }));
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Some("web_search_call") => {
                if let Some(arr) = item
                    .get("action")
                    .and_then(|a| a.get("sources"))
                    .and_then(Value::as_array)
                {
                    sources.extend(arr.clone());
                }
            }
            _ => {}
        }
    }
    Ok(json!({
        "role": "assistant",
        "content": text.join("\n"),
        "tool_calls": calls,
        "_response_items": output,
        "_sources": sources,
    }))
}

fn parse_anthropic_response(response: &Value) -> ApiResult<Value> {
    if let Some(stop) = response.get("stop_reason").and_then(Value::as_str) {
        if stop == "max_tokens" {
            return Err(crate::common::bad_gateway("ai_output_limit"));
        }
        if stop == "refusal" {
            return Err(crate::common::bad_gateway("ai_content_filtered"));
        }
    }
    let content = response
        .get("content")
        .and_then(Value::as_array)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    let mut text = String::new();
    let mut thinking = String::new();
    let mut calls = Vec::new();
    for block in content {
        match block.get("type").and_then(Value::as_str) {
            Some("text") => {
                if let Some(t) = block.get("text").and_then(Value::as_str) {
                    text.push_str(t);
                }
            }
            Some("thinking") => {
                if let Some(t) = block.get("thinking").and_then(Value::as_str) {
                    thinking.push_str(t);
                }
            }
            Some("tool_use") => {
                let id = block.get("id").and_then(Value::as_str).unwrap_or("");
                let name = block.get("name").and_then(Value::as_str).unwrap_or("");
                let input = block.get("input").cloned().unwrap_or_else(|| json!({}));
                calls.push(json!({
                    "id": id,
                    "type": "function",
                    "function": {
                        "name": name,
                        "arguments": input.to_string(),
                    }
                }));
            }
            _ => {}
        }
    }
    let mut out = json!({
        "role": "assistant",
        "content": text,
        "tool_calls": calls,
        "_anthropic_content": content,
    });
    if !thinking.is_empty() {
        out["reasoning_content"] = json!(thinking);
    }
    Ok(out)
}

fn parse_gemini_response(response: &Value) -> ApiResult<Value> {
    let candidates = response.get("candidates").and_then(Value::as_array);
    if response
        .get("promptFeedback")
        .and_then(|v| v.get("blockReason"))
        .is_some_and(|v| !v.is_null())
        && candidates.is_none_or(|c| c.is_empty())
    {
        return Err(crate::common::bad_gateway("ai_content_filtered"));
    }
    let candidate = candidates
        .and_then(|c| c.first())
        .and_then(Value::as_object)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    if let Some(reason) = candidate.get("finishReason").and_then(Value::as_str) {
        match reason {
            "MAX_TOKENS" => return Err(crate::common::bad_gateway("ai_output_limit")),
            "SAFETY" | "RECITATION" | "BLOCKLIST" | "PROHIBITED_CONTENT" | "SPII"
            | "IMAGE_SAFETY" => return Err(crate::common::bad_gateway("ai_content_filtered")),
            "MALFORMED_FUNCTION_CALL" | "UNEXPECTED_TOOL_CALL" | "OTHER" | "LANGUAGE" => {
                return Err(crate::common::bad_gateway("ai_response_failed"))
            }
            _ => {}
        }
    }
    let parts = candidate
        .get("content")
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)
        .ok_or_else(|| crate::common::bad_gateway("ai_invalid_response"))?;
    let mut text = String::new();
    let mut thinking = String::new();
    let mut calls = Vec::new();
    for (idx, part) in parts.iter().enumerate() {
        if let Some(t) = part.get("text").and_then(Value::as_str) {
            if part
                .get("thought")
                .and_then(Value::as_bool)
                .unwrap_or(false)
            {
                thinking.push_str(t);
            } else {
                text.push_str(t);
            }
        }
        if let Some(fc) = part.get("functionCall").and_then(Value::as_object) {
            let cid = fc
                .get("id")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(String::from)
                .unwrap_or_else(|| format!("gemini-call-{idx}"));
            let name = fc.get("name").and_then(Value::as_str).unwrap_or("");
            let args = fc
                .get("args")
                .filter(|v| v.is_object())
                .cloned()
                .unwrap_or_else(|| json!({}));
            calls.push(json!({
                "id": cid,
                "type": "function",
                "function": {
                    "name": name,
                    "arguments": args.to_string(),
                }
            }));
        }
    }
    let mut sources = Vec::new();
    if let Some(chunks) = candidate
        .get("groundingMetadata")
        .and_then(|g| g.get("groundingChunks"))
        .and_then(Value::as_array)
    {
        for chunk in chunks {
            if let Some(web) = chunk.get("web").and_then(Value::as_object) {
                if let Some(uri) = web.get("uri").and_then(Value::as_str) {
                    sources.push(json!({
                        "url": uri,
                        "title": web.get("title").and_then(Value::as_str).unwrap_or("网页来源"),
                    }));
                }
            }
        }
    }
    let mut out = json!({
        "role": "assistant",
        "content": text,
        "tool_calls": calls,
        "_gemini_parts": parts,
        "_sources": sources,
    });
    if !thinking.is_empty() {
        out["reasoning_content"] = json!(thinking);
    }
    Ok(out)
}

pub fn continuation(message: &Value) -> serde_json::Map<String, Value> {
    let mut out = serde_json::Map::new();
    if let Some(obj) = message.as_object() {
        for key in [
            "reasoning_content",
            "extra_content",
            "_response_items",
            "_gemini_parts",
            "_anthropic_content",
        ] {
            if let Some(val) = obj.get(key) {
                out.insert(key.to_string(), val.clone());
            }
        }
    }
    out
}

fn extract_tokens(response: &Value) -> Option<i64> {
    if let Some(usage) = response.get("usage").and_then(Value::as_object) {
        if let Some(t) = usage.get("total_tokens").and_then(Value::as_i64) {
            return Some(t);
        }
        if let (Some(i), Some(o)) = (
            usage.get("input_tokens").and_then(Value::as_i64),
            usage.get("output_tokens").and_then(Value::as_i64),
        ) {
            return Some(i + o);
        }
    }
    if let Some(meta) = response.get("usageMetadata").and_then(Value::as_object) {
        if let Some(t) = meta.get("totalTokenCount").and_then(Value::as_i64) {
            return Some(t);
        }
        if let (Some(p), Some(c)) = (
            meta.get("promptTokenCount").and_then(Value::as_i64),
            meta.get("candidatesTokenCount").and_then(Value::as_i64),
        ) {
            return Some(p + c);
        }
    }
    None
}

// --- SSE Streaming collector ---

type FallibleTextCallback<'a> = dyn FnMut(&str) -> ApiResult<()> + Send + 'a;

struct SseCallbacks<'a> {
    on_text: &'a mut FallibleTextCallback<'a>,
    on_thought: Option<&'a mut FallibleTextCallback<'a>>,
}

async fn collect_sse_response(
    resp: reqwest::Response,
    protocol: &str,
    deadline: Instant,
    callbacks: &mut SseCallbacks<'_>,
) -> ApiResult<Value> {
    let ct = resp
        .headers()
        .get(CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    if !ct.contains("text/event-stream") {
        let bytes = resp.bytes().await.map_err(|e| {
            if e.is_timeout() {
                crate::common::bad_gateway("timeout")
            } else {
                crate::common::bad_gateway("network_unavailable")
            }
        })?;
        if bytes.len() > MAX_SSE_TOTAL_BYTES {
            return Err(crate::common::bad_gateway("response_too_large"));
        }
        return serde_json::from_slice(&bytes)
            .map_err(|_| crate::common::bad_gateway("invalid_response"));
    }

    let mut total_bytes = 0usize;
    let mut line_buf = Vec::<u8>::new();
    let mut pending_data = Vec::<String>::new();

    // Protocol accumulators
    let mut text = String::new();
    let mut thought = String::new();
    let mut usage: Option<Value> = None;
    let mut finish_reason: Option<String> = None;
    let mut extra_content: Option<Value> = None;
    let mut chat_calls: HashMap<usize, Value> = HashMap::new();
    let mut completed_response: Option<Value> = None;

    // Gemini accumulators
    let mut gemini_parts: Vec<Value> = Vec::new();
    let mut gemini_grounding: Option<Value> = None;
    let mut gemini_usage: Option<Value> = None;
    let mut gemini_blocked = false;

    // Anthropic accumulators
    let mut anth_blocks: HashMap<usize, Value> = HashMap::new();
    let mut anth_partial_json: HashMap<usize, String> = HashMap::new();
    let mut anth_input_tokens: Option<i64> = None;
    let mut anth_output_tokens: Option<i64> = None;

    let mut stream = resp.bytes_stream();
    let mut process_event = |raw: &str, cb: &mut SseCallbacks<'_>| -> ApiResult<bool> {
        if raw == "[DONE]" {
            return Ok(true);
        }
        let event: Value = serde_json::from_str(raw)
            .map_err(|_| crate::common::bad_gateway("ai_invalid_response"))?;
        if !event.is_object()
            || event.get("error").is_some_and(|v| !v.is_null())
            || event.get("type").and_then(Value::as_str) == Some("error")
        {
            return Err(crate::common::bad_gateway("ai_response_failed"));
        }
        match protocol {
            "gemini" => {
                if let Some(um) = event.get("usageMetadata").filter(|v| v.is_object()) {
                    gemini_usage = Some(um.clone());
                }
                let candidates = event.get("candidates").and_then(Value::as_array);
                if event
                    .get("promptFeedback")
                    .and_then(|v| v.get("blockReason"))
                    .is_some_and(|v| !v.is_null())
                    && candidates.is_none_or(|c| c.is_empty())
                {
                    gemini_blocked = true;
                    return Ok(false);
                }
                let Some(cand) = candidates
                    .and_then(|c| c.first())
                    .and_then(Value::as_object)
                else {
                    return Ok(false);
                };
                if let Some(parts) = cand
                    .get("content")
                    .and_then(|c| c.get("parts"))
                    .and_then(Value::as_array)
                {
                    for part in parts {
                        if !part.is_object() {
                            continue;
                        }
                        gemini_parts.push(part.clone());
                        if let Some(t) = part.get("text").and_then(Value::as_str) {
                            if part
                                .get("thought")
                                .and_then(Value::as_bool)
                                .unwrap_or(false)
                            {
                                thought.push_str(t);
                                if !t.is_empty() {
                                    if let Some(ot) = cb.on_thought.as_deref_mut() {
                                        ot(&thought)?;
                                    }
                                }
                            } else {
                                text.push_str(t);
                                if !t.is_empty() {
                                    (cb.on_text)(&text)?;
                                }
                            }
                        }
                    }
                }
                if let Some(g) = cand.get("groundingMetadata").filter(|v| v.is_object()) {
                    if let Some(prev) = gemini_grounding.as_mut().and_then(Value::as_object_mut) {
                        let mut merged_chunks = prev
                            .get("groundingChunks")
                            .and_then(Value::as_array)
                            .cloned()
                            .unwrap_or_default();
                        if let Some(new_chunks) = g.get("groundingChunks").and_then(Value::as_array)
                        {
                            merged_chunks.extend(new_chunks.clone());
                        }
                        if let Some(gobj) = g.as_object() {
                            for (k, v) in gobj {
                                prev.insert(k.clone(), v.clone());
                            }
                        }
                        if !merged_chunks.is_empty() {
                            prev.insert("groundingChunks".to_string(), Value::Array(merged_chunks));
                        }
                    } else {
                        gemini_grounding = Some(g.clone());
                    }
                }
                if let Some(fr) = cand.get("finishReason").and_then(Value::as_str) {
                    finish_reason = Some(fr.to_string());
                }
            }
            "anthropic" => match event.get("type").and_then(Value::as_str).unwrap_or("") {
                "message_start" => {
                    if let Some(it) = event
                        .get("message")
                        .and_then(|m| m.get("usage"))
                        .and_then(|u| u.get("input_tokens"))
                        .and_then(Value::as_i64)
                    {
                        anth_input_tokens = Some(it);
                    }
                }
                "content_block_start" => {
                    let idx = event.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                    if let Some(block) = event.get("content_block").cloned() {
                        anth_blocks.insert(idx, block);
                    }
                }
                "content_block_delta" => {
                    let idx = event.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                    let delta = event.get("delta").unwrap_or(&Value::Null);
                    match delta.get("type").and_then(Value::as_str).unwrap_or("") {
                        "text_delta" => {
                            if let Some(t) = delta.get("text").and_then(Value::as_str) {
                                text.push_str(t);
                                if !t.is_empty() {
                                    (cb.on_text)(&text)?;
                                }
                                let entry = anth_blocks
                                    .entry(idx)
                                    .or_insert_with(|| json!({ "type": "text", "text": "" }));
                                let prev = entry.get("text").and_then(Value::as_str).unwrap_or("");
                                entry["text"] = json!(format!("{prev}{t}"));
                            }
                        }
                        "thinking_delta" => {
                            if let Some(t) = delta.get("thinking").and_then(Value::as_str) {
                                thought.push_str(t);
                                if !t.is_empty() {
                                    if let Some(ot) = cb.on_thought.as_deref_mut() {
                                        ot(&thought)?;
                                    }
                                }
                                let entry = anth_blocks.entry(idx).or_insert_with(
                                    || json!({ "type": "thinking", "thinking": "" }),
                                );
                                let prev =
                                    entry.get("thinking").and_then(Value::as_str).unwrap_or("");
                                entry["thinking"] = json!(format!("{prev}{t}"));
                            }
                        }
                        "input_json_delta" => {
                            if let Some(pj) = delta.get("partial_json").and_then(Value::as_str) {
                                anth_partial_json.entry(idx).or_default().push_str(pj);
                            }
                        }
                        _ => {}
                    }
                }
                "content_block_stop" => {
                    let idx = event.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
                    if let Some(raw_json) = anth_partial_json.remove(&idx) {
                        if let Some(entry) = anth_blocks.get_mut(&idx) {
                            if entry.get("type").and_then(Value::as_str) == Some("tool_use") {
                                let parsed: Value =
                                    serde_json::from_str(&raw_json).unwrap_or_else(|_| json!({}));
                                entry["input"] = parsed;
                            }
                        }
                    }
                }
                "message_delta" => {
                    if let Some(sr) = event
                        .get("delta")
                        .and_then(|d| d.get("stop_reason"))
                        .and_then(Value::as_str)
                    {
                        finish_reason = Some(sr.to_string());
                    }
                    if let Some(ot) = event
                        .get("usage")
                        .and_then(|u| u.get("output_tokens"))
                        .and_then(Value::as_i64)
                    {
                        anth_output_tokens = Some(ot);
                    }
                }
                "message_stop" => return Ok(true),
                _ => {}
            },
            "responses" => match event.get("type").and_then(Value::as_str).unwrap_or("") {
                "response.output_text.delta" => {
                    if let Some(d) = event.get("delta").and_then(Value::as_str) {
                        text.push_str(d);
                        if !d.is_empty() {
                            (cb.on_text)(&text)?;
                        }
                    }
                }
                "response.completed" | "response.incomplete" | "response.failed" => {
                    completed_response = event.get("response").cloned();
                }
                _ => {}
            },
            _ => {
                if let Some(u) = event.get("usage").filter(|v| v.is_object()) {
                    usage = Some(u.clone());
                }
                let Some(choices) = event.get("choices").and_then(Value::as_array) else {
                    return Ok(false);
                };
                let Some(choice) = choices
                    .iter()
                    .find(|c| c.get("index").and_then(Value::as_i64).unwrap_or(0) == 0)
                else {
                    return Ok(false);
                };
                if let Some(delta) = choice.get("delta").and_then(Value::as_object) {
                    if let Some(c) = delta.get("content").and_then(Value::as_str) {
                        text.push_str(c);
                        if !c.is_empty() {
                            (cb.on_text)(&text)?;
                        }
                    }
                    if let Some(rc) = delta.get("reasoning_content").and_then(Value::as_str) {
                        thought.push_str(rc);
                        if !rc.is_empty() {
                            if let Some(ot) = cb.on_thought.as_deref_mut() {
                                ot(&thought)?;
                            }
                        }
                    }
                    if let Some(ec) = delta.get("extra_content").filter(|v| v.is_object()) {
                        extra_content = Some(ec.clone());
                    }
                    if let Some(tcs) = delta.get("tool_calls").and_then(Value::as_array) {
                        for part in tcs {
                            let idx = part
                                .get("index")
                                .and_then(Value::as_u64)
                                .ok_or_else(|| crate::common::bad_gateway("ai_tool_limit"))?
                                as usize;
                            if idx >= 8 {
                                return Err(crate::common::bad_gateway("ai_tool_limit"));
                            }
                            let entry = chat_calls.entry(idx).or_insert_with(|| {
                                json!({ "type": "function", "function": { "name": "", "arguments": "" } })
                            });
                            if let Some(id) = part.get("id").and_then(Value::as_str) {
                                entry["id"] = json!(id);
                            }
                            if let Some(ec) = part.get("extra_content").filter(|v| v.is_object()) {
                                entry["extra_content"] = ec.clone();
                            }
                            if let Some(fn_obj) = part.get("function").and_then(Value::as_object) {
                                if let Some(name) = fn_obj.get("name").and_then(Value::as_str) {
                                    let prev = entry["function"]["name"].as_str().unwrap_or("");
                                    entry["function"]["name"] = json!(format!("{prev}{name}"));
                                }
                                if let Some(args) = fn_obj.get("arguments").and_then(Value::as_str)
                                {
                                    let prev =
                                        entry["function"]["arguments"].as_str().unwrap_or("");
                                    entry["function"]["arguments"] = json!(format!("{prev}{args}"));
                                }
                            }
                        }
                    }
                }
                if let Some(fr) = choice.get("finish_reason").and_then(Value::as_str) {
                    finish_reason = Some(fr.to_string());
                }
            }
        }
        Ok(false)
    };

    let mut done = false;
    while !done {
        let now = Instant::now();
        if now >= deadline {
            return Err(crate::common::bad_gateway("timeout"));
        }
        let next = tokio::time::timeout(deadline - now, stream.next())
            .await
            .map_err(|_| crate::common::bad_gateway("timeout"))?;
        let Some(chunk_res) = next else {
            break;
        };
        let chunk = chunk_res.map_err(|_| crate::common::bad_gateway("network_unavailable"))?;
        total_bytes += chunk.len();
        if total_bytes > MAX_SSE_TOTAL_BYTES {
            return Err(crate::common::bad_gateway("response_too_large"));
        }
        for byte in chunk {
            if byte == b'\n' {
                if line_buf.last() == Some(&b'\r') {
                    line_buf.pop();
                }
                let line = std::str::from_utf8(&line_buf)
                    .map_err(|_| crate::common::bad_gateway("ai_invalid_response"))?
                    .to_string();
                line_buf.clear();
                if let Some(rest) = line.strip_prefix("data:") {
                    pending_data.push(rest.trim_start_matches(' ').to_string());
                } else if line.is_empty() && !pending_data.is_empty() {
                    let payload = pending_data.join("\n");
                    pending_data.clear();
                    if process_event(&payload, callbacks)? {
                        done = true;
                        break;
                    }
                }
            } else {
                line_buf.push(byte);
                if line_buf.len() > MAX_SSE_LINE_BYTES {
                    return Err(crate::common::bad_gateway("response_too_large"));
                }
            }
        }
    }
    if !done && !line_buf.is_empty() {
        if line_buf.last() == Some(&b'\r') {
            line_buf.pop();
        }
        let line = std::str::from_utf8(&line_buf)
            .map_err(|_| crate::common::bad_gateway("ai_invalid_response"))?;
        if let Some(rest) = line.strip_prefix("data:") {
            pending_data.push(rest.trim_start_matches(' ').to_string());
        }
    }
    if !done && !pending_data.is_empty() {
        let payload = pending_data.join("\n");
        let _ = process_event(&payload, callbacks)?;
    }

    match protocol {
        "gemini" => {
            if gemini_blocked && gemini_parts.is_empty() {
                return Err(crate::common::bad_gateway("ai_content_filtered"));
            }
            let Some(fr) = finish_reason else {
                return Err(crate::common::bad_gateway("ai_output_incomplete"));
            };
            let mut cand = json!({
                "content": { "role": "model", "parts": gemini_parts },
                "finishReason": fr,
            });
            if let Some(g) = gemini_grounding {
                cand["groundingMetadata"] = g;
            }
            let mut out = json!({ "candidates": [cand] });
            if let Some(u) = gemini_usage {
                out["usageMetadata"] = u;
            }
            Ok(out)
        }
        "anthropic" => {
            let mut keys: Vec<usize> = anth_blocks.keys().copied().collect();
            keys.sort_unstable();
            let mut blocks = Vec::with_capacity(keys.len());
            for k in keys {
                if let Some(mut b) = anth_blocks.remove(&k) {
                    if let Some(raw_json) = anth_partial_json.remove(&k) {
                        if b.get("type").and_then(Value::as_str) == Some("tool_use") {
                            b["input"] =
                                serde_json::from_str(&raw_json).unwrap_or_else(|_| json!({}));
                        }
                    }
                    blocks.push(b);
                }
            }
            let mut out = json!({
                "role": "assistant",
                "content": blocks,
                "stop_reason": finish_reason.unwrap_or_else(|| "end_turn".to_string()),
            });
            if anth_input_tokens.is_some() || anth_output_tokens.is_some() {
                out["usage"] = json!({
                    "input_tokens": anth_input_tokens.unwrap_or(0),
                    "output_tokens": anth_output_tokens.unwrap_or(0),
                });
            }
            Ok(out)
        }
        "responses" => completed_response
            .filter(Value::is_object)
            .ok_or_else(|| crate::common::bad_gateway("ai_output_incomplete")),
        _ => {
            let Some(fr) = finish_reason else {
                return Err(crate::common::bad_gateway("ai_output_incomplete"));
            };
            let mut message = json!({ "role": "assistant", "content": text });
            if !thought.is_empty() {
                message["reasoning_content"] = json!(thought);
            }
            if let Some(ec) = extra_content {
                message["extra_content"] = ec;
            }
            if !chat_calls.is_empty() {
                let mut keys: Vec<usize> = chat_calls.keys().copied().collect();
                keys.sort_unstable();
                let ordered: Vec<Value> = keys
                    .into_iter()
                    .filter_map(|k| chat_calls.remove(&k))
                    .collect();
                message["tool_calls"] = Value::Array(ordered);
            }
            let mut out = json!({
                "choices": [{ "message": message, "finish_reason": fr }],
            });
            if let Some(u) = usage {
                out["usage"] = u;
            }
            Ok(out)
        }
    }
}

pub struct ModelRequestParams<'a> {
    pub background: bool,
    pub allow_native_search: bool,
    pub timeout_limit: Option<Duration>,
    pub tools: Option<&'a [Value]>,
    pub tool_choice: &'a str,
    pub on_delta: Option<&'a mut (dyn FnMut(&str) + Send)>,
    pub on_thought: Option<&'a mut (dyn FnMut(&str) + Send)>,
    pub on_retry: Option<&'a mut (dyn FnMut(u16, Duration) + Send)>,
}

impl<'a> Default for ModelRequestParams<'a> {
    fn default() -> Self {
        Self {
            background: false,
            allow_native_search: true,
            timeout_limit: None,
            tools: None,
            tool_choice: "auto",
            on_delta: None,
            on_thought: None,
            on_retry: None,
        }
    }
}

fn map_http_status_error(status: u16) -> &'static str {
    match status {
        401 | 403 => "credentials_rejected",
        429 => "rate_limited",
        _ => "http_error",
    }
}

fn parse_retry_after(headers: &HeaderMap) -> Option<Duration> {
    headers
        .get("retry-after")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<f64>().ok())
        .map(|s| Duration::from_secs_f64(s.clamp(0.05, 2.0)))
}

pub async fn execute_model_request(
    state: &AppState,
    actor: &Actor,
    cfg: &ConnectionConfig,
    messages: &[Value],
    mut opts: ModelRequestParams<'_>,
) -> ApiResult<Value> {
    let latest = load_connection(state, actor, &cfg.id, opts.background)?;
    if latest.version != cfg.version {
        return Err(ApiError::conflict("ai_connection_version_changed"));
    }
    let day = reserve_call(state, actor.user_id(), cfg)?;
    let api_key = read_secret(&state.config.data_dir, cfg.secret_ref.as_deref())?;
    let protocol = cfg.protocol();
    let streaming = cfg.stream_output() && (opts.on_delta.is_some() || opts.on_thought.is_some());

    let (path, payload) = build_request(
        cfg,
        messages,
        opts.tools,
        opts.tool_choice,
        !opts.background && opts.allow_native_search,
        streaming,
    )?;
    let url = format!("{}{}", cfg.base_url.trim_end_matches('/'), path);

    let mut req_headers = HeaderMap::new();
    req_headers.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
    if streaming {
        req_headers.insert(ACCEPT, HeaderValue::from_static("text/event-stream"));
    }
    if !api_key.is_empty() {
        match protocol {
            "gemini" => {
                if let Ok(v) = HeaderValue::from_str(&api_key) {
                    req_headers.insert("x-goog-api-key", v);
                }
            }
            "anthropic" => {
                if let Ok(v) = HeaderValue::from_str(&api_key) {
                    req_headers.insert("x-api-key", v);
                }
                req_headers.insert("anthropic-version", HeaderValue::from_static("2023-06-01"));
            }
            _ => {
                if let Ok(v) = HeaderValue::from_str(&format!("Bearer {api_key}")) {
                    req_headers.insert(AUTHORIZATION, v);
                }
            }
        }
    } else if protocol == "anthropic" {
        req_headers.insert("anthropic-version", HeaderValue::from_static("2023-06-01"));
    }

    let base_timeout = Duration::from_secs(cfg.timeout.clamp(1, 120) as u64);
    let total_timeout = match opts.timeout_limit {
        Some(lim) => base_timeout.min(lim),
        None => base_timeout,
    };
    let secret_opt = if api_key.len() >= 8 {
        Some(api_key.as_str())
    } else {
        None
    };

    let started = Instant::now();
    let mut attempt = 0u8;
    let response_json = loop {
        attempt += 1;
        let remaining = total_timeout.saturating_sub(started.elapsed());
        if remaining.is_zero() {
            mark_unknown_call(state, actor.user_id(), &cfg.id, &day);
            return Err(crate::common::bad_gateway("timeout"));
        }
        let send_res = state
            .http
            .post(&url)
            .headers(req_headers.clone())
            .json(&payload)
            .timeout(remaining)
            .send()
            .await;
        let resp = match send_res {
            Ok(r) => r,
            Err(e) => {
                mark_unknown_call(state, actor.user_id(), &cfg.id, &day);
                return Err(crate::common::bad_gateway(if e.is_timeout() {
                    "timeout"
                } else {
                    "network_unavailable"
                }));
            }
        };
        let status = resp.status().as_u16();
        if status >= 400 {
            let can_retry = attempt == 1
                && (status == 429 || status == 503)
                && total_timeout.saturating_sub(started.elapsed()) > Duration::from_secs(5);
            if can_retry {
                let delay =
                    parse_retry_after(resp.headers()).unwrap_or(Duration::from_millis(1200));
                if let Some(cb) = opts.on_retry.as_deref_mut() {
                    cb(status, delay);
                }
                tokio::time::sleep(delay).await;
                continue;
            }
            mark_unknown_call(state, actor.user_id(), &cfg.id, &day);
            return Err(crate::common::bad_gateway(map_http_status_error(status)));
        }

        let deadline = started + total_timeout;
        let parse_res = if streaming {
            let mut emitted_text = String::new();
            let mut emitted_thought = String::new();
            let mut text_cb = |acc: &str| -> ApiResult<()> {
                let safe = checked_text(acc, secret_opt, false)?;
                let capped: String = safe.chars().take(16000).collect();
                if capped != emitted_text {
                    emitted_text = capped.clone();
                    if let Some(od) = opts.on_delta.as_deref_mut() {
                        od(&emitted_text);
                    }
                }
                Ok(())
            };
            let has_thought = opts.on_thought.is_some();
            let mut on_thought_ref = opts.on_thought.as_deref_mut();
            let mut thought_cb = |acc: &str| -> ApiResult<()> {
                let safe = sanitize_thought(acc, secret_opt, false)?;
                if safe != emitted_thought {
                    emitted_thought = safe.clone();
                    if let Some(ot) = on_thought_ref.as_deref_mut() {
                        ot(&emitted_thought);
                    }
                }
                Ok(())
            };
            let mut cbs = SseCallbacks {
                on_text: &mut text_cb,
                on_thought: if has_thought {
                    Some(&mut thought_cb)
                } else {
                    None
                },
            };
            collect_sse_response(resp, protocol, deadline, &mut cbs).await
        } else {
            let bytes = resp.bytes().await.map_err(|e| {
                if e.is_timeout() {
                    crate::common::bad_gateway("timeout")
                } else {
                    crate::common::bad_gateway("network_unavailable")
                }
            })?;
            if bytes.len() > MAX_SSE_TOTAL_BYTES {
                Err(crate::common::bad_gateway("response_too_large"))
            } else {
                serde_json::from_slice(&bytes)
                    .map_err(|_| crate::common::bad_gateway("invalid_response"))
            }
        };

        match parse_res {
            Ok(v) => break v,
            Err(err) => {
                mark_unknown_call(state, actor.user_id(), &cfg.id, &day);
                return Err(err);
            }
        }
    };

    if let Some(s) = secret_opt {
        if response_json.to_string().contains(s) {
            return Err(crate::common::bad_gateway("ai_sensitive_response"));
        }
    }
    if let Some(tokens) = extract_tokens(&response_json) {
        add_tokens(state, actor.user_id(), &cfg.id, &day, tokens);
    }

    let parsed = parse_response(protocol, &response_json)?;
    if let Some(ot) = opts.on_thought.as_deref_mut() {
        if let Some(rc) = parsed.get("reasoning_content").and_then(Value::as_str) {
            if !rc.is_empty() {
                if let Ok(safe) = sanitize_thought(rc, secret_opt, true) {
                    if !safe.is_empty() {
                        ot(&safe);
                    }
                }
            }
        }
    }
    if let Some(od) = opts.on_delta.as_deref_mut() {
        if let Some(content) = parsed.get("content").and_then(Value::as_str) {
            let capped: String = content.chars().take(16000).collect();
            od(&capped);
        }
    }
    Ok(parsed)
}

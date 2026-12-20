use axum::{
    extract::State,
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde_json::{json, Value};
use uuid::Uuid;
use ws_core::auth::authenticate_request;
use ws_core::state::AppState;

use crate::common::{normalized_authority, server_origin, Actor};
use crate::tools::{execute_tool, tool_allowed, tool_catalog};

pub fn router() -> Router<AppState> {
    Router::new().route("/mcp", get(mcp_get).post(mcp_post).delete(mcp_delete))
}

fn check_origin(headers: &HeaderMap) -> Result<(), Response> {
    let Some(origin) = headers.get(header::ORIGIN).and_then(|v| v.to_str().ok()) else {
        return Ok(());
    };
    let Ok(parsed) = url::Url::parse(origin) else {
        return Err((
            StatusCode::FORBIDDEN,
            Json(json!({ "detail": "mcp_origin_forbidden" })),
        )
            .into_response());
    };
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err((
            StatusCode::FORBIDDEN,
            Json(json!({ "detail": "mcp_origin_forbidden" })),
        )
            .into_response());
    }
    let host_header = headers
        .get(header::HOST)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let origin_netloc = match parsed.port() {
        Some(p) => format!("{}:{}", parsed.host_str().unwrap_or(""), p),
        None => parsed.host_str().unwrap_or("").to_string(),
    };
    if normalized_authority(scheme, &origin_netloc) != normalized_authority(scheme, host_header)
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || parsed.query().is_some()
        || parsed.fragment().is_some()
        || (parsed.path() != "" && parsed.path() != "/")
    {
        return Err((
            StatusCode::FORBIDDEN,
            Json(json!({ "detail": "mcp_origin_forbidden" })),
        )
            .into_response());
    }
    Ok(())
}

fn unauthorized_mcp(headers: &HeaderMap, detail: &str) -> Response {
    let meta = format!(
        "{}/.well-known/oauth-protected-resource/mcp",
        server_origin(headers)
    );
    let mut res = (StatusCode::UNAUTHORIZED, Json(json!({ "detail": detail }))).into_response();
    if let Ok(val) = HeaderValue::from_str(&format!("Bearer resource_metadata=\"{meta}\"")) {
        res.headers_mut().insert(header::WWW_AUTHENTICATE, val);
    }
    res
}

fn auth_mcp(state: &AppState, headers: &HeaderMap) -> Result<Actor, Response> {
    check_origin(headers)?;
    let auth_header = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if !auth_header.starts_with("Bearer ws_") {
        return Err(unauthorized_mcp(headers, "agent_credential_required"));
    }
    let user = authenticate_request(state, headers, None)
        .map_err(|_| unauthorized_mcp(headers, "agent_credential_invalid"))?;
    let actor = Actor::from_auth(state, user, false)
        .map_err(|_| unauthorized_mcp(headers, "agent_credential_invalid"))?;
    if actor.credential_id.is_none() {
        return Err(unauthorized_mcp(headers, "agent_credential_required"));
    }
    Ok(actor)
}

async fn mcp_get(State(state): State<AppState>, headers: HeaderMap) -> Response {
    if let Err(res) = auth_mcp(&state, &headers) {
        return res;
    }
    (
        StatusCode::METHOD_NOT_ALLOWED,
        [(header::ALLOW, "POST, DELETE")],
        Json(json!({ "detail": "sse_stream_not_supported_stateless" })),
    )
        .into_response()
}

async fn mcp_delete(State(state): State<AppState>, headers: HeaderMap) -> Response {
    if let Err(res) = auth_mcp(&state, &headers) {
        return res;
    }
    StatusCode::NO_CONTENT.into_response()
}

fn rpc_result(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result,
    })
}

fn rpc_error(id: Value, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message,
        }
    })
}

async fn mcp_post(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let actor = match auth_mcp(&state, &headers) {
        Ok(a) => a,
        Err(res) => return res,
    };
    if body.len() > 128 * 1024 {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(rpc_error(Value::Null, -32600, "request_too_large")),
        )
            .into_response();
    }
    let req: Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(rpc_error(Value::Null, -32700, "parse_error")),
            )
                .into_response();
        }
    };

    let session_id = headers
        .get("mcp-session-id")
        .and_then(|v| v.to_str().ok())
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| Uuid::new_v4().to_string());

    let method = req.get("method").and_then(Value::as_str).unwrap_or("");
    let id = req.get("id").cloned().unwrap_or(Value::Null);
    let params = req.get("params").cloned().unwrap_or_else(|| json!({}));

    // Notifications (no id or notifications/*)
    if method == "notifications/initialized" || method.starts_with("notifications/") {
        let mut res = StatusCode::ACCEPTED.into_response();
        if let Ok(val) = HeaderValue::from_str(&session_id) {
            res.headers_mut().insert("mcp-session-id", val);
        }
        return res;
    }

    let response_body = match method {
        "initialize" => rpc_result(
            id,
            json!({
                "protocolVersion": "2025-03-26",
                "capabilities": {
                    "tools": { "listChanged": false },
                    "resources": { "listChanged": false, "subscribe": false },
                    "prompts": { "listChanged": false },
                },
                "serverInfo": {
                    "name": "WildString",
                    "version": ws_core::APP_VERSION,
                    "icons": [
                        {
                            "src": "data:image/png;base64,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",
                            "mimeType": "image/png",
                            "sizes": ["64x64"],
                        },
                        {
                            "src": "data:image/svg+xml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCA2NCA2NCIgZmlsbD0ibm9uZSI+CiAgPGcgdHJhbnNmb3JtPSJyb3RhdGUoLTE2IDMyIDMyKSIgc3Ryb2tlPSIjZTk4YTZkIiBzdHJva2Utd2lkdGg9IjYiIHN0cm9rZS1saW5lY2FwPSJyb3VuZCI+CiAgICA8cGF0aCBkPSJNMTIgMjNjMTMtMTQgMjcgMTQgNDAgMCIgLz4KICAgIDxwYXRoIGQ9Ik0xMiAzM2MxMy0xNCAyNyAxNCA0MCAwIiAvPgogICAgPHBhdGggZD0iTTEyIDQzYzEzLTE0IDI3IDE0IDQwIDAiIC8+CiAgPC9nPgo8L3N2Zz4K",
                            "mimeType": "image/svg+xml",
                            "sizes": ["any"],
                        },
                    ],
                },
                "instructions": "WildString AI-native music, podcast, and bookshelf MCP server. Respect user scopes and confirm drafts before applying.",
            }),
        ),
        "ping" => rpc_result(id, json!({})),
        "tools/list" => {
            static PY_SCHEMAS: std::sync::OnceLock<serde_json::Map<String, Value>> =
                std::sync::OnceLock::new();
            let schemas = PY_SCHEMAS.get_or_init(|| {
                serde_json::from_str::<Value>(include_str!("mcp_schemas.json"))
                    .ok()
                    .and_then(|v| v.as_object().cloned())
                    .unwrap_or_default()
            });
            let mut tools: Vec<Value> = Vec::new();
            let mut seen = std::collections::HashSet::new();
            for t in tool_catalog(&actor) {
                let name = t["name"].as_str().unwrap_or_default().to_string();
                seen.insert(name.clone());
                if let Some(py_spec) = schemas.get(&name).and_then(Value::as_object) {
                    let mut entry = py_spec.clone();
                    entry.insert("name".into(), json!(name));
                    tools.push(Value::Object(entry));
                } else {
                    let read_only = t.get("read_only").and_then(Value::as_bool).unwrap_or(true);
                    tools.push(json!({
                        "name": name,
                        "description": t["description"],
                        "inputSchema": t["input_schema"],
                        "annotations": {
                            "readOnlyHint": read_only,
                            "destructiveHint": !read_only,
                            "idempotentHint": read_only,
                            "openWorldHint": false,
                        },
                    }));
                }
            }
            if actor.user.role.is_owner() {
                for (name, spec) in schemas {
                    if !seen.contains(name) {
                        if let Some(mut entry) = spec.as_object().cloned() {
                            entry.insert("name".into(), json!(name));
                            tools.push(Value::Object(entry));
                        }
                    }
                }
            }
            rpc_result(id, json!({ "tools": tools }))
        }
        "tools/call" => {
            let name = params.get("name").and_then(Value::as_str).unwrap_or("");
            let args = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));
            if !tool_allowed(&actor, name) {
                rpc_error(id, -32602, "unknown_or_forbidden_tool")
            } else {
                match execute_tool(&state, &actor, name, &args) {
                    Ok(result) => {
                        let trace_id = Uuid::new_v4().simple().to_string();
                        rpc_result(
                            id,
                            json!({
                                "content": [{
                                    "type": "text",
                                    "text": serde_json::to_string(&result).unwrap_or_default(),
                                }],
                                "structuredContent": {
                                    "result": result,
                                    "trace_id": trace_id,
                                },
                                "isError": false,
                            }),
                        )
                    }
                    Err(e) => rpc_result(
                        id,
                        json!({
                            "content": [{
                                "type": "text",
                                "text": e.detail(),
                            }],
                            "isError": true,
                        }),
                    ),
                }
            }
        }
        "resources/list" => rpc_result(id, json!({ "resources": [] })),
        "prompts/list" => rpc_result(id, json!({ "prompts": [] })),
        _ => rpc_error(id, -32601, "method_not_found"),
    };

    let mut res = (StatusCode::OK, Json(response_body)).into_response();
    if let Ok(val) = HeaderValue::from_str(&session_id) {
        res.headers_mut().insert("mcp-session-id", val);
    }
    res
}

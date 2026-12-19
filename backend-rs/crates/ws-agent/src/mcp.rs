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
    Router::new().route(
        "/mcp",
        get(mcp_get).post(mcp_post).delete(mcp_delete),
    )
}

fn check_origin(headers: &HeaderMap) -> Result<(), Response> {
    let Some(origin) = headers.get(header::ORIGIN).and_then(|v| v.to_str().ok()) else {
        return Ok(());
    };
    let Ok(parsed) = url::Url::parse(origin) else {
        return Err((StatusCode::FORBIDDEN, Json(json!({ "detail": "mcp_origin_forbidden" }))).into_response());
    };
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err((StatusCode::FORBIDDEN, Json(json!({ "detail": "mcp_origin_forbidden" }))).into_response());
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
        return Err((StatusCode::FORBIDDEN, Json(json!({ "detail": "mcp_origin_forbidden" }))).into_response());
    }
    Ok(())
}

fn unauthorized_mcp(headers: &HeaderMap, detail: &str) -> Response {
    let meta = format!("{}/.well-known/oauth-protected-resource/mcp", server_origin(headers));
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
                    "resources": { "listChanged": false },
                    "prompts": { "listChanged": false },
                },
                "serverInfo": {
                    "name": "WildString",
                    "version": ws_core::APP_VERSION,
                },
            }),
        ),
        "ping" => rpc_result(id, json!({})),
        "tools/list" => {
            let tools: Vec<Value> = tool_catalog(&actor)
                .into_iter()
                .map(|t| {
                    json!({
                        "name": t["name"],
                        "description": t["description"],
                        "inputSchema": t["input_schema"],
                    })
                })
                .collect();
            rpc_result(id, json!({ "tools": tools }))
        }
        "tools/call" => {
            let name = params.get("name").and_then(Value::as_str).unwrap_or("");
            let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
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

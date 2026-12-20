use axum::{
    body::Body,
    http::{header, Request, StatusCode},
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use http_body_util::BodyExt;
use rusqlite::params;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tower::ServiceExt;
use ws_core::auth::{bootstrap_admin, new_session_token, now_unix, token_hash, SESSION_SECONDS};
use ws_core::config::Config;
use ws_core::db::Db;
use ws_core::state::AppState;

fn setup_app() -> (axum::Router, AppState, String, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let cfg = Config::for_test(dir.path().join("data"), dir.path().join("music"));
    cfg.ensure_dirs().unwrap();
    let db = Db::open(cfg.db_path()).unwrap();
    bootstrap_admin(&db, "test-admin-password-123").unwrap();
    let token = new_session_token();
    let th = token_hash(&token);
    let now = now_unix();
    db.write(|conn| {
        conn.execute(
            "INSERT INTO sessions (token_hash, expires_at, user_id, transport) VALUES (?1, ?2, 'admin', 'cookie')",
            params![th, now + SESSION_SECONDS],
        )?;
        Ok(())
    })
    .unwrap();
    let state = AppState::new(cfg, db);
    let app = ws_agent::router().with_state(state.clone());
    (app, state, token, dir)
}

async fn send_json(
    app: &axum::Router,
    method: &str,
    uri: &str,
    cookie: Option<&str>,
    bearer: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, http::HeaderMap, Value) {
    let mut builder = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::HOST, "localhost:8000");
    if let Some(c) = cookie {
        builder = builder.header(header::COOKIE, format!("wildstring_session={c}"));
    }
    if let Some(b) = bearer {
        builder = builder.header(header::AUTHORIZATION, format!("Bearer {b}"));
    }
    let req = if let Some(b) = body {
        builder
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(b.to_string()))
            .unwrap()
    } else {
        builder.body(Body::empty()).unwrap()
    };
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let headers = resp.headers().clone();
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    let json_val: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    (status, headers, json_val)
}

#[tokio::test]
async fn conversations_and_drafts_lifecycle() {
    let (app, _state, cookie, _dir) = setup_app();

    // Create conversation & message requires a configured model connection (422 without one)
    let (st, _, conv) = send_json(
        &app,
        "POST",
        "/api/v1/agent/conversations",
        Some(&cookie),
        None,
        Some(json!({ "title": "测试对话" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let conv_id = conv["id"].as_str().unwrap();

    let (st, _, msg) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/conversations/{conv_id}/messages"),
        Some(&cookie),
        None,
        Some(json!({ "content": "帮我看看曲库" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNPROCESSABLE_ENTITY);
    assert_eq!(msg["detail"], "ai_connection_required");

    // Draft create -> patch -> approve -> apply -> revert
    let (st, _, draft) = send_json(
        &app,
        "POST",
        "/api/v1/agent/drafts",
        Some(&cookie),
        None,
        Some(json!({ "kind": "metadata", "title": "修正标题", "payload": { "title": "New" } })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let did = draft["id"].as_str().unwrap();
    let v1 = draft["version"].as_i64().unwrap();

    let (st, _, patched) = send_json(
        &app,
        "PATCH",
        &format!("/api/v1/agent/drafts/{did}"),
        Some(&cookie),
        None,
        Some(json!({ "version": v1, "title": "修正标题 v2" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let v2 = patched["version"].as_i64().unwrap();
    assert_eq!(patched["title"], "修正标题 v2");

    let (st, _, approved) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/drafts/{did}/approve"),
        Some(&cookie),
        None,
        Some(json!({ "version": v2 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(approved["status"], "approved");
    let v3 = approved["version"].as_i64().unwrap();

    let (st, _, applied) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/drafts/{did}/apply"),
        Some(&cookie),
        None,
        Some(json!({ "version": v3 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(applied["status"], "applied");
    let v4 = applied["version"].as_i64().unwrap();

    let (st, _, reverted) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/drafts/{did}/revert"),
        Some(&cookie),
        None,
        Some(json!({ "version": v4 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(reverted["status"], "reverted");
}

#[tokio::test]
async fn scoped_credential_and_mcp_protocol() {
    let (app, _state, cookie, _dir) = setup_app();

    // Unauthenticated MCP request should return 401 with WWW-Authenticate
    let (st, headers, _) = send_json(
        &app,
        "POST",
        "/mcp",
        None,
        None,
        Some(json!({ "jsonrpc": "2.0", "id": 1, "method": "initialize" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    assert!(headers.contains_key(header::WWW_AUTHENTICATE));

    // Create personal scoped token with only library:read
    let (st, _, cred) = send_json(
        &app,
        "POST",
        "/api/v1/agent/credentials",
        Some(&cookie),
        None,
        Some(json!({ "name": "test-mcp", "scopes": ["library:read"] })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let pat = cred["token"].as_str().unwrap();
    let cred_id = cred["id"].as_str().unwrap();
    assert!(pat.starts_with("ws_"));

    // MCP initialize
    let (st, headers, init) = send_json(
        &app,
        "POST",
        "/mcp",
        None,
        Some(pat),
        Some(json!({ "jsonrpc": "2.0", "id": 1, "method": "initialize" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(headers.contains_key("mcp-session-id"));
    assert_eq!(init["result"]["serverInfo"]["name"], "WildString");

    // MCP tools/list respects scope (should include search_tracks, exclude get_diagnostics)
    let (st, _, list) = send_json(
        &app,
        "POST",
        "/mcp",
        None,
        Some(pat),
        Some(json!({ "jsonrpc": "2.0", "id": 2, "method": "tools/list" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let names: Vec<&str> = list["result"]["tools"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|t| t["name"].as_str())
        .collect();
    assert!(names.contains(&"search_tracks"));
    assert!(!names.contains(&"get_diagnostics"));

    // Revoke token -> MCP rejects
    let (st, _, _) = send_json(
        &app,
        "DELETE",
        &format!("/api/v1/agent/credentials/{cred_id}"),
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, _, _) = send_json(
        &app,
        "POST",
        "/mcp",
        None,
        Some(pat),
        Some(json!({ "jsonrpc": "2.0", "id": 3, "method": "ping" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
}

#[tokio::test]
async fn oauth_discovery_and_pkce_flow() {
    let (app, _state, cookie, _dir) = setup_app();

    // Discovery
    let (st, _, meta) = send_json(
        &app,
        "GET",
        "/.well-known/oauth-authorization-server",
        None,
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(meta["code_challenge_methods_supported"][0], "S256");

    let (st, _, prm) = send_json(
        &app,
        "GET",
        "/.well-known/oauth-protected-resource/mcp",
        None,
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(prm["resource"].as_str().unwrap().ends_with("/mcp"));

    // Dynamic client registration
    let (st, _, client) = send_json(
        &app,
        "POST",
        "/oauth/register",
        None,
        None,
        Some(json!({
            "client_name": "Claude Desktop",
            "redirect_uris": ["http://127.0.0.1:43210/callback"],
            "token_endpoint_auth_method": "none"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let client_id = client["client_id"].as_str().unwrap();

    // PKCE S256 challenge
    let verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~";
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()));

    let (st, _, dec) = send_json(
        &app,
        "POST",
        "/api/v1/oauth/authorize/decision",
        Some(&cookie),
        None,
        Some(json!({
            "approve": true,
            "client_id": client_id,
            "redirect_uri": "http://127.0.0.1:43210/callback",
            "scopes": ["library:read"],
            "code_challenge": challenge,
            "code_challenge_method": "S256",
            "state": "xyz"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let redir = url::Url::parse(dec["redirect_url"].as_str().unwrap()).unwrap();
    let code = redir
        .query_pairs()
        .find(|(k, _)| k == "code")
        .map(|(_, v)| v.to_string())
        .unwrap();

    // Exchange code for token
    let (st, _, tok) = send_json(
        &app,
        "POST",
        "/oauth/token",
        None,
        None,
        Some(json!({
            "grant_type": "authorization_code",
            "code": code,
            "client_id": client_id,
            "redirect_uri": "http://127.0.0.1:43210/callback",
            "code_verifier": verifier
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(tok["access_token"].as_str().unwrap().starts_with("ws_"));
    let rt = tok["refresh_token"].as_str().unwrap().to_string();

    // Rotate refresh token
    let (st, _, tok2) = send_json(
        &app,
        "POST",
        "/oauth/token",
        None,
        None,
        Some(json!({
            "grant_type": "refresh_token",
            "refresh_token": rt
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(tok2["access_token"].as_str().unwrap().starts_with("ws_"));
}

#[tokio::test]
async fn cast_nodes_devices_commands_and_events_sse() {
    let (app, _state, cookie, _dir) = setup_app();

    // Create node
    let (st, _, node) = send_json(
        &app,
        "POST",
        "/api/v1/cast/nodes",
        Some(&cookie),
        None,
        Some(json!({ "name": "客厅网关" })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let node_id = node["id"].as_str().unwrap();
    assert!(node["token"].as_str().unwrap().starts_with("wsc_"));

    // List nodes & devices
    let (st, _, nodes) =
        send_json(&app, "GET", "/api/v1/cast/nodes", Some(&cookie), None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(nodes["total"], 1);

    let (st, _, devs) = send_json(
        &app,
        "GET",
        "/api/v1/cast/devices",
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(devs["devices"].as_array().unwrap().len(), 0);
    assert_eq!(devs["nodes"].as_array().unwrap().len(), 1);
    assert!(devs["states"].is_object());

    // Command to offline node returns 404
    let (st, _, _) = send_json(
        &app,
        "POST",
        "/api/v1/cast/commands",
        Some(&cookie),
        None,
        Some(json!({ "node_id": node_id, "device_id": "dev1", "action": "pause" })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);

    // Delete node
    let (st, _, _) = send_json(
        &app,
        "DELETE",
        &format!("/api/v1/cast/nodes/{node_id}"),
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // SSE /api/v1/events returns text/event-stream
    let req = Request::builder()
        .method("GET")
        .uri("/api/v1/events")
        .header(header::COOKIE, format!("wildstring_session={cookie}"))
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let ct = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    assert!(ct.contains("text/event-stream"));
}

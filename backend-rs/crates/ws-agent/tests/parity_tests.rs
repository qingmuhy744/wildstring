use std::sync::Arc;
use std::time::Duration;

use axum::{
    body::Body,
    extract::State as AxumState,
    http::{header, HeaderMap, Request, StatusCode},
    response::{
        sse::{Event, Sse},
        IntoResponse, Response,
    },
    routing::post,
    Json, Router,
};
use http_body_util::BodyExt;
use parking_lot::Mutex;
use rusqlite::params;
use serde_json::{json, Value};
use tower::ServiceExt;
use ws_core::auth::{bootstrap_admin, new_session_token, now_unix, token_hash, SESSION_SECONDS};
use ws_core::config::Config;
use ws_core::db::Db;
use ws_core::state::AppState;

fn setup_app() -> (axum::Router, AppState, String, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let cfg = Config::for_test(dir.path().join("data"), dir.path().join("music"));
    std::fs::create_dir_all(&cfg.data_dir).unwrap();
    std::fs::create_dir_all(&cfg.music_dir).unwrap();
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
        conn.execute(
            "INSERT OR IGNORE INTO libraries (id, name, root, enabled, default_access)
             VALUES ('lib-1', 'Test Lib', ?1, 1, 'all')",
            params![dir.path().join("music").to_string_lossy().to_string()],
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
) -> (StatusCode, HeaderMap, Value) {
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
    let val: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    (status, headers, val)
}

async fn send_sse_text(
    app: &axum::Router,
    method: &str,
    uri: &str,
    cookie: &str,
    body: Option<Value>,
) -> (StatusCode, String) {
    let builder = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::HOST, "localhost:8000")
        .header(header::ACCEPT, "text/event-stream")
        .header(header::COOKIE, format!("wildstring_session={cookie}"));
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
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    (status, String::from_utf8_lossy(&bytes).to_string())
}

async fn spawn_server(router: Router) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });
    format!("http://127.0.0.1:{}", addr.port())
}

fn seed_track(
    state: &AppState,
    id: &str,
    title: &str,
    artist: &str,
    album: &str,
    lyrics: Option<&str>,
) {
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT OR IGNORE INTO scan_runs (id, library_id, started_at, status, counts)
                 VALUES ('scan-1', 'lib-1', '2026-01-01T00:00:00Z', 'completed', '{}')",
                [],
            )?;
            let artists_json = if artist.trim().is_empty() {
                "[]".to_string()
            } else {
                json!([artist]).to_string()
            };
            conn.execute(
                "INSERT OR IGNORE INTO tracks (
                    id, library_id, path, title, title_source, artists, album, album_artists,
                    duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run,
                    search_text, added_at, extra
                 ) VALUES (?1, 'lib-1', ?2, ?3, 'tag', ?4, ?5, ?4, 180000, 'flac', 0, 1024, 0, 'available', 'scan-1', ?6, '2026-01-01T00:00:00Z', '{}')",
                params![
                    id,
                    format!("{id}.flac"),
                    title,
                    artists_json,
                    album,
                    format!("{title} {artist} {album}").to_lowercase(),
                ],
            )?;
            if let Some(lrc) = lyrics {
                conn.execute(
                    "INSERT OR REPLACE INTO track_lyrics (track_id, text, version) VALUES (?1, ?2, 1)",
                    params![id, lrc],
                )?;
            }
            Ok(())
        })
        .unwrap();
}

// --- OpenAI mock (tool call -> draft -> final answer, plus connection test) ---

#[derive(Default)]
struct MockLog {
    requests: Mutex<Vec<Value>>,
    auth_headers: Mutex<Vec<String>>,
    telegram_texts: Mutex<Vec<String>>,
}

async fn mock_openai_chat(
    AxumState(log): AxumState<Arc<MockLog>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    if let Some(auth) = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    {
        log.auth_headers.lock().push(auth.to_string());
    }
    log.requests.lock().push(body.clone());

    let stream = body.get("stream").and_then(Value::as_bool).unwrap_or(false);
    let msgs = body
        .get("messages")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let last_user = msgs
        .iter()
        .rev()
        .find(|m| m.get("role").and_then(Value::as_str) == Some("user"))
        .and_then(|m| m.get("content").and_then(Value::as_str))
        .unwrap_or("");
    let has_tool_result = msgs
        .iter()
        .any(|m| m.get("role").and_then(Value::as_str) == Some("tool"));

    // Discover prompt
    if last_user.contains("\"candidates\"") {
        let resp = json!({
            "choices": [{
                "finish_reason": "stop",
                "message": {
                    "role": "assistant",
                    "content": json!({
                        "title": "夜行摇滚清单",
                        "items": [{ "track_id": "track-rock-1" }]
                    }).to_string()
                }
            }],
            "usage": { "total_tokens": 42 }
        });
        return Json(resp).into_response();
    }

    // Streaming conversation -> tool call (create_draft) -> final answer
    if stream {
        let events: Vec<String> = if !has_tool_result {
            vec![
                json!({
                    "choices": [{
                        "index": 0,
                        "delta": {
                            "tool_calls": [{
                                "index": 0,
                                "id": "call_draft_1",
                                "type": "function",
                                "function": {
                                    "name": "create_draft",
                                    "arguments": json!({
                                        "kind": "metadata",
                                        "title": "修正摇滚标题",
                                        "payload": { "track_id": "track-rock-1", "title": "夜行摇滚" }
                                    }).to_string()
                                }
                            }]
                        }
                    }]
                })
                .to_string(),
                json!({
                    "choices": [{ "index": 0, "delta": {}, "finish_reason": "tool_calls" }],
                    "usage": { "total_tokens": 55 }
                })
                .to_string(),
                "[DONE]".to_string(),
            ]
        } else {
            vec![
                json!({
                    "choices": [{ "index": 0, "delta": { "reasoning_content": "Draft created safely" } }]
                })
                .to_string(),
                json!({
                    "choices": [{ "index": 0, "delta": { "content": "已为你创建" } }]
                })
                .to_string(),
                json!({
                    "choices": [{ "index": 0, "delta": { "content": "待确认草案。" } }]
                })
                .to_string(),
                json!({
                    "choices": [{ "index": 0, "delta": {}, "finish_reason": "stop" }],
                    "usage": { "total_tokens": 60 }
                })
                .to_string(),
                "[DONE]".to_string(),
            ]
        };
        let s = async_stream::stream! {
            for data in events {
                yield Ok::<Event, std::convert::Infallible>(Event::default().data(data));
            }
        };
        return Sse::new(s).into_response();
    }

    // Connection probe requests
    let content = if last_user.contains("Reply OK") {
        json!({ "role": "assistant", "content": "OK" })
    } else if last_user.contains("fixture-track-1") {
        json!({ "role": "assistant", "content": "{\"track_ids\":[\"fixture-track-1\"]}" })
    } else if has_tool_result {
        json!({ "role": "assistant", "content": "probe result: wildstring-probe" })
    } else if body.get("tools").is_some() {
        json!({
            "role": "assistant",
            "content": Value::Null,
            "tool_calls": [{
                "id": "probe-1",
                "type": "function",
                "function": { "name": "probe_connection", "arguments": "{\"marker\":\"wildstring-probe\"}" }
            }]
        })
    } else {
        json!({ "role": "assistant", "content": "hello" })
    };
    Json(json!({
        "choices": [{ "finish_reason": "stop", "message": content }],
        "usage": { "total_tokens": 10 }
    }))
    .into_response()
}

async fn mock_anthropic_messages(
    AxumState(log): AxumState<Arc<MockLog>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    if let Some(k) = headers.get("x-api-key").and_then(|v| v.to_str().ok()) {
        log.auth_headers.lock().push(format!("x-api-key:{k}"));
    }
    log.requests.lock().push(body.clone());

    let stream = body.get("stream").and_then(Value::as_bool).unwrap_or(false);
    if stream {
        let events = vec![
            json!({ "type": "message_start", "message": { "usage": { "input_tokens": 12 } } }),
            json!({ "type": "content_block_start", "index": 0, "content_block": { "type": "text", "text": "" } }),
            json!({ "type": "content_block_delta", "index": 0, "delta": { "type": "text_delta", "text": "Anthropic " } }),
            json!({ "type": "content_block_delta", "index": 0, "delta": { "type": "text_delta", "text": "streaming ok" } }),
            json!({ "type": "content_block_stop", "index": 0 }),
            json!({ "type": "message_delta", "delta": { "stop_reason": "end_turn" }, "usage": { "output_tokens": 8 } }),
            json!({ "type": "message_stop" }),
        ];
        let s = async_stream::stream! {
            for ev in events {
                yield Ok::<Event, std::convert::Infallible>(Event::default().data(ev.to_string()));
            }
        };
        return Sse::new(s).into_response();
    }

    Json(json!({
        "role": "assistant",
        "stop_reason": "end_turn",
        "content": [{ "type": "text", "text": "Anthropic ok" }],
        "usage": { "input_tokens": 5, "output_tokens": 3 }
    }))
    .into_response()
}

async fn mock_gemini_stream(
    AxumState(log): AxumState<Arc<MockLog>>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    if let Some(k) = headers.get("x-goog-api-key").and_then(|v| v.to_str().ok()) {
        log.auth_headers.lock().push(format!("x-goog-api-key:{k}"));
    }
    log.requests.lock().push(body);
    let events = vec![
        json!({
            "candidates": [{
                "content": { "role": "model", "parts": [{ "text": "thinking step", "thought": true }] }
            }]
        }),
        json!({
            "candidates": [{
                "content": { "role": "model", "parts": [{ "text": "Gemini " }] }
            }]
        }),
        json!({
            "candidates": [{
                "content": { "role": "model", "parts": [{ "text": "native ok" }] },
                "finishReason": "STOP",
                "groundingMetadata": {
                    "groundingChunks": [{ "web": { "uri": "https://example.org/info", "title": "Example" } }]
                }
            }],
            "usageMetadata": { "totalTokenCount": 33 }
        }),
    ];
    let s = async_stream::stream! {
        for ev in events {
            yield Ok::<Event, std::convert::Infallible>(Event::default().data(ev.to_string()));
        }
    };
    Sse::new(s).into_response()
}

async fn mock_telegram_send(
    AxumState(log): AxumState<Arc<MockLog>>,
    Json(body): Json<Value>,
) -> Json<Value> {
    let text = body
        .get("text")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    log.telegram_texts.lock().push(text);
    Json(json!({ "ok": true, "result": { "message_id": 98765 } }))
}

#[tokio::test]
async fn openai_tool_loop_draft_and_sse_replay() {
    let (app, state, cookie, dir) = setup_app();
    let log = Arc::new(MockLog::default());
    let mock_url = spawn_server(
        Router::new()
            .route("/chat/completions", post(mock_openai_chat))
            .with_state(log.clone()),
    )
    .await;

    // Create connection with secret stored under agent-secrets/
    let (st, _, conn) = send_json(
        &app,
        "POST",
        "/api/v1/agent/connections",
        Some(&cookie),
        None,
        Some(json!({
            "name": "Local OpenAI",
            "scope": "personal",
            "protocol": "chat_completions",
            "base_url": mock_url,
            "model": "gpt-test",
            "api_key": "sk-test-secret-12345",
            "daily_call_budget": 10
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(conn["has_api_key"], true);
    assert!(conn.get("secret_ref").is_none());
    let conn_id = conn["id"].as_str().unwrap().to_string();

    // Verify Python-compatible secret file on disk
    let secret_ref: String = state
        .db
        .read(|c| {
            c.query_row(
                "SELECT secret_ref FROM agent_connections WHERE id=?1",
                params![conn_id],
                |r| r.get(0),
            )
            .map_err(ws_core::error::ApiError::from)
        })
        .unwrap();
    let secret_file = dir
        .path()
        .join("data")
        .join("agent-secrets")
        .join(&secret_ref);
    assert_eq!(
        std::fs::read_to_string(secret_file).unwrap(),
        "sk-test-secret-12345"
    );

    // Full connection test (text + tools + structured + roundtrip)
    let (st, _, probe) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/connections/{conn_id}/test"),
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(probe["text"], true);
    assert_eq!(probe["tools"], true);
    assert_eq!(probe["structured"], true);
    assert_eq!(probe["tools_roundtrip"], true);

    // Conversation -> streaming run -> create_draft tool call -> final answer
    let (st, _, conv) = send_json(
        &app,
        "POST",
        "/api/v1/agent/conversations",
        Some(&cookie),
        None,
        Some(json!({ "title": "新对话", "connection_id": conn_id })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let conv_id = conv["id"].as_str().unwrap().to_string();

    let (st, sse_body) = send_sse_text(
        &app,
        "POST",
        &format!("/api/v1/agent/conversations/{conv_id}/messages?stream=1"),
        &cookie,
        Some(json!({ "content": "帮我创建一个修正标题草案" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(sse_body.contains("event: run.started"));
    assert!(sse_body.contains("event: step"));
    assert!(sse_body.contains("event: delta"));
    assert!(sse_body.contains("event: run.finished"));
    assert!(sse_body.contains("已为你创建待确认草案。"));

    // Verify draft was actually persisted by tool call
    let (st, _, drafts) = send_json(
        &app,
        "GET",
        "/api/v1/agent/drafts",
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(drafts["total"], 1);
    assert_eq!(drafts["items"][0]["title"], "修正摇滚标题");

    // Verify Authorization header used the stored secret
    assert!(log
        .auth_headers
        .lock()
        .iter()
        .all(|h| h == "Bearer sk-test-secret-12345"));

    // Replay run events via GET /runs/{run_id}/events
    let (st, _, conv_detail) = send_json(
        &app,
        "GET",
        &format!("/api/v1/agent/conversations/{conv_id}"),
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let run_id = conv_detail["runs"][0]["id"].as_str().unwrap();
    let (st, replay_body) = send_sse_text(
        &app,
        "GET",
        &format!("/api/v1/agent/conversations/{conv_id}/runs/{run_id}/events?after_seq=0"),
        &cookie,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(replay_body.contains("run.finished"));
}

#[tokio::test]
async fn anthropic_and_gemini_streaming_and_budget() {
    let (app, _state, cookie, _dir) = setup_app();
    let log = Arc::new(MockLog::default());
    let mock_url = spawn_server(
        Router::new()
            .route("/v1/messages", post(mock_anthropic_messages))
            .route(
                "/models/gemini-2.5-flash:streamGenerateContent",
                post(mock_gemini_stream),
            )
            .with_state(log.clone()),
    )
    .await;

    // Anthropic connection with daily_call_budget=1
    let (st, _, anth) = send_json(
        &app,
        "POST",
        "/api/v1/agent/connections",
        Some(&cookie),
        None,
        Some(json!({
            "name": "Local Anthropic",
            "protocol": "anthropic",
            "base_url": mock_url,
            "model": "claude-test",
            "api_key": "ant-key-99999",
            "daily_call_budget": 1
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let anth_id = anth["id"].as_str().unwrap();

    let (st, _, conv) = send_json(
        &app,
        "POST",
        "/api/v1/agent/conversations",
        Some(&cookie),
        None,
        Some(json!({ "title": "Anthropic 测试", "connection_id": anth_id })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let conv_id = conv["id"].as_str().unwrap();

    // First call succeeds via streaming SSE
    let (st, body) = send_sse_text(
        &app,
        "POST",
        &format!("/api/v1/agent/conversations/{conv_id}/messages?stream=1"),
        &cookie,
        Some(json!({ "content": "hi" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(body.contains("Anthropic streaming ok"));

    // Second call hits daily_call_budget exhaustion
    let (st, _, err_conv) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/conversations/{conv_id}/messages"),
        Some(&cookie),
        None,
        Some(json!({ "content": "again" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let last_run = err_conv["runs"].as_array().unwrap().last().unwrap();
    assert_eq!(last_run["status"], "failed");
    assert_eq!(last_run["error_code"], "ai_daily_budget_exhausted");

    // Gemini native streamGenerateContent
    let (st, _, gem) = send_json(
        &app,
        "POST",
        "/api/v1/agent/connections",
        Some(&cookie),
        None,
        Some(json!({
            "name": "Local Gemini",
            "protocol": "gemini",
            "provider": "gemini",
            "base_url": mock_url,
            "model": "gemini-2.5-flash",
            "api_key": "gem-key-88888",
            "daily_call_budget": 5
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let gem_id = gem["id"].as_str().unwrap();

    let (st, _, conv2) = send_json(
        &app,
        "POST",
        "/api/v1/agent/conversations",
        Some(&cookie),
        None,
        Some(json!({ "title": "Gemini 测试", "connection_id": gem_id })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let conv2_id = conv2["id"].as_str().unwrap();

    let (st, gem_sse) = send_sse_text(
        &app,
        "POST",
        &format!("/api/v1/agent/conversations/{conv2_id}/messages?stream=1"),
        &cookie,
        Some(json!({ "content": "hello gemini" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert!(gem_sse.contains("Gemini native ok"));
    assert!(gem_sse.contains("https://example.org/info"));
}

#[tokio::test]
async fn discover_local_ai_and_fallback() {
    let (app, state, cookie, _dir) = setup_app();
    seed_track(
        &state,
        "track-rock-1",
        "Night Rock",
        "The Band",
        "Night Album",
        None,
    );

    let log = Arc::new(MockLog::default());
    let mock_url = spawn_server(
        Router::new()
            .route("/chat/completions", post(mock_openai_chat))
            .with_state(log),
    )
    .await;

    // Local discover
    let (st, _, local_res) = send_json(
        &app,
        "POST",
        "/api/v1/ai/discover",
        Some(&cookie),
        None,
        Some(json!({ "prompt": "推荐 1 首摇滚", "limit": 5 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(local_res["mode"], "local");
    assert_eq!(local_res["items"].as_array().unwrap().len(), 1);

    // AI discover
    let (st, _, conn) = send_json(
        &app,
        "POST",
        "/api/v1/agent/connections",
        Some(&cookie),
        None,
        Some(json!({
            "name": "Discover OpenAI",
            "protocol": "chat_completions",
            "base_url": mock_url,
            "model": "gpt-test"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let conn_id = conn["id"].as_str().unwrap();

    let (st, _, ai_res) = send_json(
        &app,
        "POST",
        "/api/v1/ai/discover",
        Some(&cookie),
        None,
        Some(json!({ "prompt": "夜行摇滚", "limit": 5, "connection_id": conn_id })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(ai_res["mode"], "ai");
    assert_eq!(ai_res["title"], "夜行摇滚清单");
    assert_eq!(ai_res["items"][0]["track"]["id"], "track-rock-1");
}

#[tokio::test]
async fn telegram_verify_delivery_and_run_recovery() {
    let (app, state, cookie, _dir) = setup_app();
    seed_track(&state, "track-missing-1", "Unfinished", "", "", None);

    let log = Arc::new(MockLog::default());
    let tg_url = spawn_server(
        Router::new()
            .route(
                "/bot123456:mock_bot_token_abcdef/sendMessage",
                post(mock_telegram_send),
            )
            .with_state(log.clone()),
    )
    .await;
    std::env::set_var("WILDSTRING_TELEGRAM_API_BASE", &tg_url);

    // Stale running run (recent conversation so retention doesn't prune it) should recover to interrupted on spawn_background
    let recent_ts = chrono::Utc::now().to_rfc3339();
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO agent_conversations (id, user_id, title, created_at, updated_at)
                 VALUES ('conv-stale', 'admin', 'Stale', ?1, ?1)",
                params![recent_ts],
            )?;
            conn.execute(
                "INSERT INTO agent_runs (id, conversation_id, status, trace_id, created_at, updated_at, lease_until)
                 VALUES ('run-stale', 'conv-stale', 'running', 'trace-stale', ?1, ?1, '2020-01-01T00:00:00Z')",
                params![recent_ts],
            )?;
            Ok(())
        })
        .unwrap();

    // Create Telegram target, verify-send, verify
    let (st, _, target) = send_json(
        &app,
        "POST",
        "/api/v1/agent/telegram-targets",
        Some(&cookie),
        None,
        Some(json!({
            "name": "Ops Chat",
            "chat_id": "12345",
            "bot_token": "123456:mock_bot_token_abcdef"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let tid = target["id"].as_str().unwrap();

    let (st, _, vs) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/telegram-targets/{tid}/verify-send"),
        Some(&cookie),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(vs["sent"], true);

    let sent_text = log.telegram_texts.lock()[0].clone();
    let code: String = sent_text
        .chars()
        .filter(|c| c.is_ascii_digit())
        .take(6)
        .collect();
    assert_eq!(code.len(), 6);

    let (st, _, ver) = send_json(
        &app,
        "POST",
        &format!("/api/v1/agent/telegram-targets/{tid}/verify"),
        Some(&cookie),
        None,
        Some(json!({ "code": code })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(ver["verified"], true);

    // Enable telegram notifications
    let (st, _, _) = send_json(
        &app,
        "PUT",
        "/api/v1/agent/notification-preferences",
        Some(&cookie),
        None,
        Some(json!({ "telegram_enabled": true, "min_severity": "info" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // Submit inspection task; background worker executes it, emits event, delivers Telegram
    let (st, _, _task) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tasks",
        Some(&cookie),
        None,
        Some(json!({ "max_tracks": 10 })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);

    ws_agent::spawn_background(state.clone());

    // Wait up to 8s for startup recovery + task execution + telegram delivery
    let mut delivered = false;
    for _ in 0..40 {
        if log.telegram_texts.lock().len() >= 2 {
            delivered = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    let _ = state.shutdown.send(true);
    assert!(
        delivered,
        "expected inspection notification delivered to mock Telegram"
    );

    let (recovered_status, recovered_err): (String, Option<String>) = state
        .db
        .read(|conn| {
            conn.query_row(
                "SELECT status, error_code FROM agent_runs WHERE id='run-stale'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(ws_core::error::ApiError::from)
        })
        .unwrap();
    assert_eq!(recovered_status, "interrupted");
    assert_eq!(recovered_err.as_deref(), Some("model_outcome_unknown"));
}

#[tokio::test]
async fn review_tools_and_scope_enforcement() {
    let (app, state, cookie, _dir) = setup_app();
    seed_track(
        &state,
        "track-lrc-1",
        "Lyric Song",
        "Singer",
        "Album",
        Some("[00:00.00]Hello\n[00:05.00]World"),
    );

    // Podcast transcript + book transcript fixtures
    state
        .db
        .write(|conn| {
            conn.execute(
                "INSERT INTO podcasts (id, title, feed_url, description, created_at)
                 VALUES ('pod-1', 'Show', 'https://example.com/rss', 'Desc', '2026-01-01')",
                [],
            )?;
            conn.execute(
                "INSERT INTO podcast_episodes (id, podcast_id, guid, title, audio_url, description, created_at)
                 VALUES ('ep-1', 'pod-1', 'g1', 'Ep 1', 'https://example.com/a.mp3', 'Ep desc', '2026-01-01')",
                [],
            )?;
            conn.execute(
                "INSERT INTO podcast_episode_transcripts (episode_id, status, segment_count, raw_segments_json, updated_at, transcript_version, review_scope)
                 VALUES ('ep-1', 'ready', 1, '[{\"start\":0,\"end\":5,\"speaker\":\"spk_0\",\"text\":\"Podcast line\"}]', '2026-01-01', 1, 'none')",
                [],
            )?;
            conn.execute(
                "INSERT INTO book_libraries (id, name, managed_root, created_at, updated_at)
                 VALUES ('blib-1', 'Books', '/tmp/books-test', 0, 0)",
                [],
            )?;
            conn.execute(
                "INSERT INTO books (id, library_id, managed_dir, title, sort_title, has_audiobook, created_at, updated_at)
                 VALUES ('book-1', 'blib-1', '/tmp/books-test/b1', 'Book One', 'book one', 1, 0, 0)",
                [],
            )?;
            conn.execute(
                "INSERT INTO book_audiobooks (id, book_id, is_multi_file, total_duration_ms, chapter_count, total_bytes, created_at)
                 VALUES ('ab-1', 'book-1', 0, 10000, 1, 1024, 0)",
                [],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_files (book_id, file_index, managed_path, relative_name, duration_ms, file_size, sha256, start_book_ms)
                 VALUES ('book-1', 0, '/tmp/books-test/b1/ch0.mp3', 'ch0.mp3', 10000, 1024, '0000000000000000000000000000000000000000000000000000000000000000', 0)",
                [],
            )?;
            conn.execute(
                "INSERT INTO book_audiobook_chapters (book_id, chapter_index, file_index, title, start_file_ms, end_file_ms, start_book_ms, duration_ms)
                 VALUES ('book-1', 0, 0, 'Chapter 1', 0, 10000, 0, 10000)",
                [],
            )?;
            conn.execute(
                "INSERT INTO compute_jobs (id, book_id, chapter_index, job_type, status, version, result_json, created_at, updated_at)
                 VALUES ('job-book-1', 'book-1', 0, 'transcribe', 'completed', 1, '{\"raw\":[{\"text\":\"Book segment\"}]}', '2026-01-01', '2026-01-01')",
                [],
            )?;
            Ok(())
        })
        .unwrap();

    // Lyrics review tool
    let (st, _, lrc) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tools/get_lyrics_for_review",
        Some(&cookie),
        None,
        Some(json!({ "track_id": "track-lrc-1" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(lrc["result"]["total"], 2);

    // Podcast review tools
    let (st, _, pods) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tools/list_podcast_transcripts",
        Some(&cookie),
        None,
        Some(json!({})),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(pods["result"]["total"], 1);

    let (st, _, pod_tx) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tools/get_podcast_transcript",
        Some(&cookie),
        None,
        Some(json!({ "episode_id": "ep-1" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(pod_tx["result"]["items"][0]["text"], "Podcast line");

    // Book detail + transcript chapter
    let (st, _, bd) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tools/get_book_detail",
        Some(&cookie),
        None,
        Some(json!({ "book_id": "book-1", "transcript_chapter": 0 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(
        bd["result"]["transcript"]["items"][0]["text"],
        "Book segment"
    );

    // Scoped PAT lacking lyrics:review gets 403
    let (st, _, cred) = send_json(
        &app,
        "POST",
        "/api/v1/agent/credentials",
        Some(&cookie),
        None,
        Some(json!({ "name": "readonly", "scopes": ["library:read"] })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let pat = cred["token"].as_str().unwrap();

    let (st, _, _) = send_json(
        &app,
        "POST",
        "/api/v1/agent/tools/get_lyrics_for_review",
        None,
        Some(pat),
        Some(json!({ "track_id": "track-lrc-1" })),
    )
    .await;
    assert_eq!(st, StatusCode::FORBIDDEN);
}

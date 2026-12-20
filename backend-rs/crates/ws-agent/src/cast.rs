use std::convert::Infallible;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use axum::{
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        Path, Query, State,
    },
    http::{HeaderMap, StatusCode},
    response::{
        sse::{Event, KeepAlive, Sse},
        IntoResponse,
    },
    routing::{delete, get, post},
    Json, Router,
};
use dashmap::DashMap;
use futures_util::{SinkExt, Stream, StreamExt};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use tokio::sync::{mpsc, oneshot};
use uuid::Uuid;
use ws_core::auth::AuthUser;
use ws_core::error::{ApiError, ApiResult};
use ws_core::state::AppState;

use crate::common::{now_iso, random_token, sha256_hex};

struct ConnectedNode {
    node_id: String,
    owner_user_id: String,
    node_name: String,
    lan_ip: String,
    version: String,
    protocols: parking_lot::RwLock<Vec<String>>,
    capabilities: parking_lot::RwLock<Vec<String>>,
    devices: parking_lot::RwLock<Vec<Value>>,
    states: parking_lot::RwLock<serde_json::Map<String, Value>>,
    tx: mpsc::Sender<String>,
    pending_acks: DashMap<i64, oneshot::Sender<(bool, Option<String>)>>,
    next_seq: AtomicI64,
}

fn hub() -> &'static DashMap<String, Arc<ConnectedNode>> {
    static HUB: OnceLock<DashMap<String, Arc<ConnectedNode>>> = OnceLock::new();
    HUB.get_or_init(DashMap::new)
}

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/events", get(events_sse))
        .route("/api/v1/cast/devices", get(list_devices))
        .route("/api/v1/cast/nodes", get(list_nodes).post(create_node))
        .route("/api/v1/cast/nodes/{node_id}", delete(delete_node))
        .route("/api/v1/cast/commands", post(send_command))
        .route("/api/v1/cast/ws", get(cast_ws))
}

async fn events_sse(
    State(state): State<AppState>,
    user: AuthUser,
) -> Sse<impl Stream<Item = Result<Event, Infallible>>> {
    let mut rx = state.events.subscribe();
    let uid = user.id.clone();
    let stream = async_stream::stream! {
        // Initial connected event
        yield Ok(Event::default().event("ready").data(json!({ "ok": true }).to_string()));
        loop {
            match rx.recv().await {
                Ok(ev) => {
                    if let Some(ref target_uid) = ev.user_id {
                        if target_uid != &uid {
                            continue;
                        }
                    }
                    let data = ev.data.to_string();
                    yield Ok(Event::default().event(ev.event).data(data));
                }
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {
                    yield Ok(Event::default().event("lagged").data(json!({ "resync": true }).to_string()));
                }
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
        }
    };
    Sse::new(stream).keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(15))
            .text("keepalive"),
    )
}

async fn list_devices(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let online_ids: std::collections::HashSet<String> = hub()
        .iter()
        .filter(|e| e.value().owner_user_id == user.id)
        .map(|e| e.key().clone())
        .collect();
    let nodes = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, token_prefix, lan_ip, version, protocols_json, capabilities_json, created_at, last_seen_at
             FROM cast_nodes WHERE owner_user_id=?1 AND revoked_at IS NULL ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            let id: String = r.get(0)?;
            let protocols: Value =
                serde_json::from_str(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!([]));
            let capabilities: Value =
                serde_json::from_str(&r.get::<_, String>(6)?).unwrap_or_else(|_| json!([]));
            let online = online_ids.contains(&id);
            Ok(json!({
                "id": id,
                "name": r.get::<_, String>(1)?,
                "token_prefix": r.get::<_, String>(2)?,
                "lan_ip": r.get::<_, String>(3)?,
                "version": r.get::<_, String>(4)?,
                "protocols": protocols,
                "capabilities": capabilities,
                "online": online,
                "created_at": r.get::<_, String>(7)?,
                "last_seen_at": r.get::<_, Option<String>>(8)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    let mut devices = Vec::new();
    let mut states = serde_json::Map::new();
    for entry in hub().iter() {
        let node = entry.value();
        if node.owner_user_id != user.id {
            continue;
        }
        let devs = node.devices.read().clone();
        let node_states = node.states.read().clone();
        for mut dev in devs {
            if let Some(obj) = dev.as_object_mut() {
                let dev_id = obj
                    .get("id")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let target_id = format!("{}:{dev_id}", node.node_id);
                obj.insert("node_id".into(), json!(node.node_id));
                obj.insert("node_name".into(), json!(node.node_name));
                obj.insert("target_id".into(), json!(target_id));
                obj.insert("online".into(), json!(true));
            }
            devices.push(dev);
        }
        for (dev_id, st) in node_states {
            states.insert(format!("{}:{dev_id}", node.node_id), st);
        }
    }
    Ok(Json(json!({
        "nodes": nodes,
        "devices": devices,
        "states": states,
    })))
}

async fn list_nodes(State(state): State<AppState>, user: AuthUser) -> ApiResult<Json<Value>> {
    let online_ids: std::collections::HashSet<String> = hub()
        .iter()
        .filter(|e| e.value().owner_user_id == user.id)
        .map(|e| e.key().clone())
        .collect();
    let items = state.db.read(|conn| {
        let mut stmt = conn.prepare(
            "SELECT id, name, token_prefix, lan_ip, version, protocols_json, capabilities_json, created_at, last_seen_at, revoked_at
             FROM cast_nodes WHERE owner_user_id=?1 AND revoked_at IS NULL ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            let id: String = r.get(0)?;
            let protocols: Value =
                serde_json::from_str(&r.get::<_, String>(5)?).unwrap_or_else(|_| json!([]));
            let capabilities: Value =
                serde_json::from_str(&r.get::<_, String>(6)?).unwrap_or_else(|_| json!([]));
            let online = online_ids.contains(&id);
            Ok(json!({
                "id": id,
                "name": r.get::<_, String>(1)?,
                "token_prefix": r.get::<_, String>(2)?,
                "lan_ip": r.get::<_, String>(3)?,
                "version": r.get::<_, String>(4)?,
                "protocols": protocols,
                "capabilities": capabilities,
                "online": online,
                "created_at": r.get::<_, String>(7)?,
                "last_seen_at": r.get::<_, Option<String>>(8)?,
            }))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    })?;
    Ok(Json(json!({ "items": items, "total": items.len() })))
}

#[derive(Deserialize)]
struct CreateNodeBody {
    name: String,
}

async fn create_node(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateNodeBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 64 {
        return Err(ApiError::unprocessable("invalid_node_name"));
    }
    let id = Uuid::new_v4().to_string();
    let token = random_token("wsc_", 24);
    let prefix = token.chars().take(12).collect::<String>();
    let hash = sha256_hex(&token);
    let now = now_iso();
    state.db.write(|conn| {
        conn.execute(
            "INSERT INTO cast_nodes (id, owner_user_id, name, token_prefix, token_hash, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![id, user.id, name, prefix, hash, now],
        )?;
        Ok(())
    })?;
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "id": id,
            "name": name,
            "token": token,
            "token_prefix": prefix,
            "created_at": now,
        })),
    ))
}

async fn delete_node(
    State(state): State<AppState>,
    user: AuthUser,
    Path(node_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let now = now_iso();
    let updated = state.db.write(|conn| {
        let n = conn.execute(
            "UPDATE cast_nodes SET revoked_at=?1 WHERE id=?2 AND owner_user_id=?3 AND revoked_at IS NULL",
            params![now, node_id, user.id],
        )?;
        Ok(n)
    })?;
    if updated == 0 {
        return Err(ApiError::not_found("cast_node_not_found"));
    }
    hub().remove(&node_id);
    state.events.publish_for_user(
        &user.id,
        "cast.nodes.changed",
        json!({ "node_id": node_id }),
    );
    Ok(Json(json!({ "ok": true, "id": node_id })))
}

#[derive(Deserialize)]
struct CastCommandBody {
    node_id: String,
    device_id: String,
    action: String,
    #[serde(default)]
    track_ids: Vec<String>,
    #[serde(default)]
    start_index: usize,
    #[serde(default)]
    position_ms: Option<i64>,
    #[serde(default)]
    volume: Option<i64>,
    #[serde(default)]
    muted: Option<bool>,
}

const VALID_ACTIONS: &[&str] = &[
    "play_queue",
    "seek",
    "pause",
    "resume",
    "next",
    "previous",
    "set_volume",
    "set_mute",
    "stop",
    "refresh_devices",
];

async fn send_command(
    State(_state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CastCommandBody>,
) -> ApiResult<Json<Value>> {
    if !VALID_ACTIONS.contains(&body.action.as_str()) {
        return Err(ApiError::unprocessable("invalid_cast_action"));
    }
    if body.device_id.trim().is_empty() || body.node_id.trim().is_empty() {
        return Err(ApiError::unprocessable("invalid_cast_target"));
    }
    let Some(node) = hub().get(&body.node_id).map(|e| Arc::clone(e.value())) else {
        return Err(ApiError::not_found("cast_node_offline"));
    };
    if node.owner_user_id != user.id {
        return Err(ApiError::not_found("cast_node_offline"));
    }
    let seq = node.next_seq.fetch_add(1, Ordering::Relaxed) + 1;
    let (ack_tx, ack_rx) = oneshot::channel();
    node.pending_acks.insert(seq, ack_tx);
    let msg = json!({
        "type": "command",
        "seq": seq,
        "device_id": body.device_id,
        "action": body.action,
        "track_ids": body.track_ids,
        "start_index": body.start_index,
        "position_ms": body.position_ms,
        "volume": body.volume,
        "muted": body.muted,
    })
    .to_string();
    if node.tx.send(msg).await.is_err() {
        node.pending_acks.remove(&seq);
        return Err(ApiError::service_unavailable("cast_node_disconnected"));
    }
    match tokio::time::timeout(Duration::from_secs(10), ack_rx).await {
        Ok(Ok((true, _))) => Ok(Json(json!({ "ok": true, "seq": seq }))),
        Ok(Ok((false, err))) => Err(ApiError::BadGateway(
            err.unwrap_or_else(|| "cast_command_failed".to_string()),
        )),
        _ => {
            node.pending_acks.remove(&seq);
            Err(ApiError::service_unavailable("cast_command_timeout"))
        }
    }
}

#[derive(Deserialize)]
struct WsQuery {
    token: Option<String>,
}

async fn cast_ws(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<WsQuery>,
    ws: WebSocketUpgrade,
) -> Result<impl IntoResponse, ApiError> {
    let raw_token = headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .map(|s| s.trim().to_string())
        .or_else(|| query.token.clone())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ApiError::unauthorized("cast_node_token_required"))?;
    let hash = sha256_hex(&raw_token);
    let node_row: Option<(String, String, String)> = state.db.read(|conn| {
        conn.query_row(
            "SELECT id, owner_user_id, name FROM cast_nodes WHERE token_hash=?1 AND revoked_at IS NULL",
            params![hash],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()
        .map_err(ApiError::from)
    })?;
    let Some((node_id, owner_user_id, node_name)) = node_row else {
        return Err(ApiError::unauthorized("cast_node_token_invalid"));
    };
    Ok(ws.on_upgrade(move |socket| {
        handle_node_socket(socket, state, node_id, owner_user_id, node_name)
    }))
}

async fn handle_node_socket(
    socket: WebSocket,
    state: AppState,
    node_id: String,
    owner_user_id: String,
    node_name: String,
) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = mpsc::channel::<String>(64);
    let node = Arc::new(ConnectedNode {
        node_id: node_id.clone(),
        owner_user_id: owner_user_id.clone(),
        node_name: node_name.clone(),
        lan_ip: String::new(),
        version: String::new(),
        protocols: parking_lot::RwLock::new(Vec::new()),
        capabilities: parking_lot::RwLock::new(Vec::new()),
        devices: parking_lot::RwLock::new(Vec::new()),
        states: parking_lot::RwLock::new(serde_json::Map::new()),
        tx,
        pending_acks: DashMap::new(),
        next_seq: AtomicI64::new(0),
    });
    hub().insert(node_id.clone(), Arc::clone(&node));
    let _ = state.db.write(|conn| {
        conn.execute(
            "UPDATE cast_nodes SET last_seen_at=?1 WHERE id=?2",
            params![now_iso(), node_id],
        )?;
        Ok(())
    });
    state.events.publish_for_user(
        &owner_user_id,
        "cast.nodes.changed",
        json!({ "node_id": node_id, "online": true }),
    );

    let writer = tokio::spawn(async move {
        while let Some(text) = rx.recv().await {
            if sink.send(Message::Text(text.into())).await.is_err() {
                break;
            }
        }
    });

    while let Some(Ok(msg)) = stream.next().await {
        match msg {
            Message::Text(text) => {
                if let Ok(val) = serde_json::from_str::<Value>(&text) {
                    let msg_type = val.get("type").and_then(Value::as_str).unwrap_or("");
                    match msg_type {
                        "hello" => {
                            let lan_ip = val
                                .get("lan_ip")
                                .and_then(Value::as_str)
                                .unwrap_or("")
                                .to_string();
                            let version = val
                                .get("version")
                                .and_then(Value::as_str)
                                .unwrap_or("")
                                .to_string();
                            let protocols: Vec<String> = val
                                .get("protocols")
                                .and_then(Value::as_array)
                                .map(|a| {
                                    a.iter()
                                        .filter_map(|x| x.as_str().map(String::from))
                                        .collect()
                                })
                                .unwrap_or_default();
                            let capabilities: Vec<String> = val
                                .get("capabilities")
                                .and_then(Value::as_array)
                                .map(|a| {
                                    a.iter()
                                        .filter_map(|x| x.as_str().map(String::from))
                                        .collect()
                                })
                                .unwrap_or_default();
                            *node.protocols.write() = protocols.clone();
                            *node.capabilities.write() = capabilities.clone();
                            let p_json =
                                serde_json::to_string(&protocols).unwrap_or_else(|_| "[]".into());
                            let c_json = serde_json::to_string(&capabilities)
                                .unwrap_or_else(|_| "[]".into());
                            let _ = state.db.write(|conn| {
                                conn.execute(
                                    "UPDATE cast_nodes SET lan_ip=?1, version=?2, protocols_json=?3, capabilities_json=?4, last_seen_at=?5 WHERE id=?6",
                                    params![lan_ip, version, p_json, c_json, now_iso(), node.node_id],
                                )?;
                                Ok(())
                            });
                            let _ = node.lan_ip.len();
                            let _ = node.version.len();
                        }
                        "devices" => {
                            if let Some(arr) = val.get("devices").and_then(Value::as_array) {
                                *node.devices.write() = arr.clone();
                                state.events.publish_for_user(
                                    &owner_user_id,
                                    "cast.devices.changed",
                                    json!({ "node_id": node_id, "count": arr.len() }),
                                );
                            }
                        }
                        "state" => {
                            if let Some(dev_id) = val.get("device_id").and_then(Value::as_str) {
                                if let Some(st) = val.get("state") {
                                    node.states.write().insert(dev_id.to_string(), st.clone());
                                    state.events.publish_for_user(
                                        &owner_user_id,
                                        "cast.state",
                                        json!({ "node_id": node_id, "device_id": dev_id, "state": st }),
                                    );
                                }
                            }
                        }
                        "ack" => {
                            if let Some(seq) = val.get("seq").and_then(Value::as_i64) {
                                if let Some((_, waiter)) = node.pending_acks.remove(&seq) {
                                    let ok =
                                        val.get("ok").and_then(Value::as_bool).unwrap_or(false);
                                    let err =
                                        val.get("error").and_then(Value::as_str).map(String::from);
                                    let _ = waiter.send((ok, err));
                                }
                            }
                        }
                        "ping" => {
                            let _ = node.tx.try_send(json!({ "type": "pong" }).to_string());
                        }
                        _ => {}
                    }
                }
            }
            Message::Close(_) => break,
            _ => {}
        }
    }

    writer.abort();
    hub().remove(&node_id);
    state.events.publish_for_user(
        &owner_user_id,
        "cast.nodes.changed",
        json!({ "node_id": node_id, "online": false }),
    );
}

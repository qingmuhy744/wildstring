use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use http::HeaderValue;
use tokio::sync::{watch, Notify};
use tokio::time::{interval, Instant, MissedTickBehavior};
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;

use crate::idempotency::CommandDeduplicator;
use crate::protocol::{CastDevice, NodeMessage, ServerCommand, ServerMessage};
use crate::upstream::ensure_rustls_provider;
use crate::CastError;

pub trait CommandHandler: Send + Sync {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>>;
    fn after_ack(&self, _device_id: &str) {}
}

const MAX_PENDING_DEVICES: usize = 256;

/// Latest replaceable report for each device. Producers never wait for the socket.
#[derive(Default)]
pub struct PlaybackReports {
    pending: Mutex<HashMap<String, (Instant, NodeMessage)>>,
    wake: Notify,
}

impl PlaybackReports {
    pub fn publish(&self, report: NodeMessage) {
        let NodeMessage::PlaybackStateUpdate { device_id, .. } = &report else {
            unreachable!("only playback state can be coalesced");
        };
        let mut pending = self
            .pending
            .lock()
            .expect("playback reports mutex poisoned");
        if pending.len() == MAX_PENDING_DEVICES && !pending.contains_key(device_id) {
            let oldest = pending
                .iter()
                .min_by_key(|(_, (time, _))| *time)
                .map(|(id, _)| id.clone())
                .unwrap();
            pending.remove(&oldest);
        }
        pending.insert(device_id.clone(), (Instant::now(), report));
        self.wake.notify_one();
    }

    fn take_next(&self) -> Option<NodeMessage> {
        let mut pending = self
            .pending
            .lock()
            .expect("playback reports mutex poisoned");
        let id = pending
            .iter()
            .min_by_key(|(_, (time, _))| *time)
            .map(|(id, _)| id.clone())?;
        let (_, report) = pending.remove(&id).unwrap();
        if !pending.is_empty() {
            self.wake.notify_one();
        }
        Some(report)
    }
}

#[derive(Debug, Clone)]
pub struct WsClientOptions {
    pub ws_url: String,
    pub token: String,
    pub hello: NodeMessage,
    pub heartbeat_interval: Duration,
    pub pong_timeout: Duration,
    pub initial_backoff: Duration,
    pub max_backoff: Duration,
    pub dedup_capacity: usize,
}

impl WsClientOptions {
    pub fn new(ws_url: impl Into<String>, token: impl Into<String>, hello: NodeMessage) -> Self {
        Self {
            ws_url: ws_url.into(),
            token: token.into(),
            hello,
            heartbeat_interval: Duration::from_secs(15),
            pong_timeout: Duration::from_secs(45),
            initial_backoff: Duration::from_secs(1),
            max_backoff: Duration::from_secs(30),
            dedup_capacity: 512,
        }
    }
}

pub async fn run_ws_loop(
    options: WsClientOptions,
    handler: Arc<dyn CommandHandler>,
    mut devices_rx: watch::Receiver<Vec<CastDevice>>,
    reports: Arc<PlaybackReports>,
    mut shutdown_rx: watch::Receiver<bool>,
) -> Result<(), CastError> {
    ensure_rustls_provider();
    let mut dedup = CommandDeduplicator::new(options.dedup_capacity);
    let mut backoff = options.initial_backoff.max(Duration::from_millis(50));

    while !*shutdown_rx.borrow() {
        let connect_res = connect_once(
            &options,
            &handler,
            &mut dedup,
            &mut devices_rx,
            &reports,
            &mut shutdown_rx,
        )
        .await;

        if *shutdown_rx.borrow() {
            break;
        }

        match connect_res {
            Ok(true) => {
                // Connected cleanly previously; reset backoff before reconnecting.
                backoff = options.initial_backoff.max(Duration::from_millis(50));
            }
            Ok(false) => {}
            Err(err) => {
                tracing::warn!("cast websocket session ended: {err}");
            }
        }

        tokio::select! {
            _ = tokio::time::sleep(backoff) => {
                backoff = (backoff.saturating_mul(2)).min(options.max_backoff);
            }
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
        }
    }

    Ok(())
}

async fn connect_once(
    options: &WsClientOptions,
    handler: &Arc<dyn CommandHandler>,
    dedup: &mut CommandDeduplicator,
    devices_rx: &mut watch::Receiver<Vec<CastDevice>>,
    reports: &PlaybackReports,
    shutdown_rx: &mut watch::Receiver<bool>,
) -> Result<bool, CastError> {
    let mut req = options
        .ws_url
        .as_str()
        .into_client_request()
        .map_err(|err| CastError::Config(format!("invalid websocket URL: {err}")))?;
    let auth_header = format!("Bearer {}", options.token);
    let header_val = HeaderValue::from_str(&auth_header)
        .map_err(|err| CastError::Config(format!("invalid token header value: {err}")))?;
    req.headers_mut().insert("Authorization", header_val);
    req.headers_mut().insert(
        "User-Agent",
        HeaderValue::from_static(concat!("wildstring-cast/", env!("CARGO_PKG_VERSION"))),
    );

    let (ws_stream, _) = connect_async(req)
        .await
        .map_err(|err| CastError::Upstream(format!("websocket connect failed: {err}")))?;
    tracing::info!("connected to server cast hub");

    let (mut write, mut read) = ws_stream.split();
    send_json_message(&mut write, &options.hello).await?;
    let devices = devices_rx.borrow_and_update().clone();
    send_json_message(&mut write, &NodeMessage::DeviceSnapshot { devices }).await?;

    let mut heartbeat_tick = interval(options.heartbeat_interval.max(Duration::from_millis(50)));
    heartbeat_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    heartbeat_tick.tick().await;
    let mut last_activity = Instant::now();

    loop {
        tokio::select! {
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    let _ = write.send(Message::Close(None)).await;
                    return Ok(true);
                }
            }
            changed = devices_rx.changed() => {
                if changed.is_err() {
                    let _ = write.send(Message::Close(None)).await;
                    return Ok(true);
                }
                let devices = devices_rx.borrow_and_update().clone();
                send_json_message(&mut write, &NodeMessage::DeviceSnapshot { devices }).await?;
            }
            _ = reports.wake.notified() => {
                if let Some(report) = reports.take_next() {
                    send_json_message(&mut write, &report).await?;
                }
            }
            _ = heartbeat_tick.tick() => {
                if last_activity.elapsed() > options.pong_timeout {
                    return Err(CastError::Upstream("websocket heartbeat timed out".into()));
                }
                write.send(Message::Ping(Vec::new().into())).await
                    .map_err(|err| CastError::Upstream(format!("ws ping error: {err}")))?;
                send_json_message(&mut write, &NodeMessage::Heartbeat).await?;
            }
            incoming = read.next() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        last_activity = Instant::now();
                        match serde_json::from_str::<ServerMessage>(&text) {
                            Ok(ServerMessage::Command(cmd)) => {
                                let command_id = cmd.command_id;
                                let device_id = cmd.device_id.clone();
                                let result = match dedup.get(command_id) {
                                    Some(result) => result.clone(),
                                    None => {
                                        let result = handler.handle_command(cmd).await;
                                        dedup.record(command_id, result.clone());
                                        result
                                    }
                                };
                                let ok = result.is_ok();
                                let ack = NodeMessage::CommandAck {
                                    command_id,
                                    ok,
                                    error: result.err(),
                                };
                                send_json_message(&mut write, &ack).await?;
                                if ok {
                                    handler.after_ack(&device_id);
                                }
                            }
                            Ok(ServerMessage::HeartbeatAck) => {}
                            Ok(ServerMessage::NodeError { code, message }) => {
                                tracing::warn!("server reported node error ({code}): {message}");
                            }
                            Err(err) => {
                                tracing::warn!("ignoring unrecognized server websocket frame: {err}");
                            }
                        }
                    }
                    Some(Ok(Message::Pong(_))) => {
                        last_activity = Instant::now();
                    }
                    Some(Ok(Message::Ping(payload))) => {
                        last_activity = Instant::now();
                        write.send(Message::Pong(payload)).await
                            .map_err(|err| CastError::Upstream(format!("ws pong error: {err}")))?;
                    }
                    Some(Ok(Message::Close(_))) | None => {
                        return Ok(true);
                    }
                    Some(Ok(_)) => {
                        last_activity = Instant::now();
                    }
                    Some(Err(err)) => {
                        return Err(CastError::Upstream(format!("websocket read error: {err}")));
                    }
                }
            }
        }
    }
}

async fn send_json_message<S>(write: &mut S, msg: &NodeMessage) -> Result<(), CastError>
where
    S: futures_util::Sink<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    let text = serde_json::to_string(msg)
        .map_err(|err| CastError::Internal(format!("serialize node message failed: {err}")))?;
    write
        .send(Message::Text(text.into()))
        .await
        .map_err(|err| CastError::Upstream(format!("websocket send error: {err}")))
}

use std::collections::{HashMap, HashSet, VecDeque};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::stream::FuturesUnordered;
use futures_util::{SinkExt, StreamExt};
use http::HeaderValue;
use tokio::sync::{watch, Notify};
use tokio::time::{interval, sleep_until, Instant, MissedTickBehavior};
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;

use crate::idempotency::CommandDeduplicator;
use crate::protocol::{
    CastDevice, CommandAction, NodeMessage, ReportSequence, ServerCommand, ServerMessage,
};
use crate::upstream::ensure_rustls_provider;
use crate::CastError;

pub trait CommandHandler: Send + Sync {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
        deadline: Instant,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>>;
    fn after_ack(&self, _device_id: &str) {}
}

const MAX_PENDING_DEVICES: usize = 256;
// Leave time for the ACK to reach the Hub before its 10-second deadline.
const COMMAND_BUDGET: Duration = Duration::from_secs(9);

struct QueuedCommand {
    command: ServerCommand,
    deadline: Instant,
    startup: Option<CancellationToken>,
}

#[derive(Default)]
struct DeviceQueue {
    pending: VecDeque<QueuedCommand>,
    airplay_startups: CancellationToken,
}

fn starts_track(action: &CommandAction) -> bool {
    matches!(
        action,
        CommandAction::PlayQueue { .. } | CommandAction::Next | CommandAction::Previous
    )
}

struct CommandOutcome {
    command_id: u64,
    device_id: String,
    result: Result<(), String>,
}

impl QueuedCommand {
    async fn run(self, handler: &dyn CommandHandler) -> CommandOutcome {
        let command_id = self.command.command_id;
        let device_id = self.command.device_id.clone();
        let result = if Instant::now() >= self.deadline {
            Err("cast_command_timeout".into())
        } else if let Some(startup) = self.startup {
            tokio::select! {
                biased;
                _ = startup.cancelled() => Err("airplay_start_cancelled".into()),
                result = handler.handle_command(self.command, self.deadline) => result,
            }
        } else if device_id.starts_with("dlna:")
            && !starts_track(&self.command.action)
            // Resume can reload the URI. Only the controller knows whether Play
            // succeeded before the remaining Seek budget expired.
            && !matches!(self.command.action, CommandAction::Resume)
        {
            tokio::select! {
                biased;
                _ = sleep_until(self.deadline) => Err("dlna_command_timeout".into()),
                result = handler.handle_command(self.command, self.deadline) => result,
            }
        } else {
            handler.handle_command(self.command, self.deadline).await
        };
        CommandOutcome {
            command_id,
            device_id,
            result,
        }
    }
}

#[derive(Default)]
struct ReportState {
    active: Option<HashSet<String>>,
    pending: HashMap<String, (Instant, NodeMessage)>,
    latest: HashMap<String, ReportSequence>,
}

/// Latest replaceable report for each device. Producers never wait for the socket.
#[derive(Default)]
pub struct PlaybackReports {
    state: Mutex<ReportState>,
    wake: Notify,
}

impl PlaybackReports {
    pub fn publish(&self, report: NodeMessage) {
        let NodeMessage::PlaybackStateUpdate {
            device_id,
            report_seq,
            ..
        } = &report
        else {
            unreachable!("only playback state can be coalesced");
        };
        let mut state = self.state.lock().expect("playback reports mutex poisoned");
        if state
            .active
            .as_ref()
            .is_some_and(|ids| !ids.contains(device_id))
        {
            return;
        }
        if state
            .latest
            .get(device_id)
            .is_some_and(|seq| seq >= report_seq)
        {
            return;
        }
        // Keep the watermark after taking a pending report for the socket.
        state.latest.insert(device_id.clone(), *report_seq);
        let pending = &mut state.pending;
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

    pub fn update_devices(&self, devices: &[CastDevice]) {
        let active: HashSet<_> = devices.iter().map(|device| device.id.clone()).collect();
        let mut state = self.state.lock().expect("playback reports mutex poisoned");
        state.pending.retain(|id, _| active.contains(id));
        state.latest.retain(|id, _| active.contains(id));
        state.active = Some(active);
    }

    fn take_next(&self) -> Option<NodeMessage> {
        let mut state = self.state.lock().expect("playback reports mutex poisoned");
        let pending = &mut state.pending;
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
    let mut advertised: HashSet<_> = devices.iter().map(|device| device.id.clone()).collect();
    send_json_message(&mut write, &NodeMessage::DeviceSnapshot { devices }).await?;

    let mut heartbeat_tick = interval(options.heartbeat_interval.max(Duration::from_millis(50)));
    heartbeat_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    heartbeat_tick.tick().await;
    let mut last_activity = Instant::now();
    let mut running = FuturesUnordered::new();
    let mut queues = HashMap::<String, DeviceQueue>::new();
    let mut pending_acks = HashMap::<u64, usize>::new();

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
                advertised = devices.iter().map(|device| device.id.clone()).collect();
                send_json_message(&mut write, &NodeMessage::DeviceSnapshot { devices }).await?;
            }
            _ = reports.wake.notified() => {
                if let Some(report @ NodeMessage::PlaybackStateUpdate { device_id, .. }) =
                    reports.take_next().as_ref()
                {
                    if advertised.contains(device_id) {
                        send_json_message(&mut write, report).await?;
                    }
                }
            }
            Some(CommandOutcome { command_id, device_id, result }) = running.next(), if !running.is_empty() => {
                dedup.record(command_id, result.clone());
                let ack = NodeMessage::CommandAck {
                    command_id,
                    ok: result.is_ok(),
                    error: result.err(),
                };
                for _ in 0..pending_acks.remove(&command_id).expect("running command") {
                    send_json_message(&mut write, &ack).await?;
                }
                if matches!(ack, NodeMessage::CommandAck { ok: true, .. }) {
                    handler.after_ack(&device_id);
                }
                if let Some(next) = queues.get_mut(&device_id).and_then(|queue| queue.pending.pop_front()) {
                    running.push(next.run(handler.as_ref()));
                } else {
                    queues.remove(&device_id);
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
                                if let Some(result) = dedup.get(command_id) {
                                    send_json_message(&mut write, &NodeMessage::CommandAck {
                                        command_id,
                                        ok: result.is_ok(),
                                        error: result.clone().err(),
                                    }).await?;
                                } else if let Some(acks) = pending_acks.get_mut(&command_id) {
                                    *acks += 1;
                                } else {
                                    pending_acks.insert(command_id, 1);
                                    let device_id = cmd.device_id.clone();
                                    let already_running = queues.contains_key(&device_id);
                                    let queue = queues.entry(device_id.clone()).or_default();
                                    let startup = if device_id.starts_with("airplay2:") {
                                        if matches!(cmd.action, CommandAction::Stop) {
                                            queue.airplay_startups.cancel();
                                            queue.airplay_startups = CancellationToken::new();
                                        }
                                        (starts_track(&cmd.action) || matches!(cmd.action, CommandAction::Seek { .. }))
                                            .then(|| queue.airplay_startups.clone())
                                    } else {
                                        None
                                    };
                                    let queued = QueuedCommand {
                                        command: cmd,
                                        deadline: last_activity + COMMAND_BUDGET,
                                        startup,
                                    };
                                    if already_running {
                                        queue.pending.push_back(queued);
                                    } else {
                                        running.push(queued.run(handler.as_ref()));
                                    }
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::PlaybackState;

    #[test]
    fn late_poll_batch_cannot_publish_playing_after_newer_stop() {
        let reports = PlaybackReports::default();
        let snapshot = |device_id: &str, state| NodeMessage::PlaybackStateUpdate {
            device_id: device_id.into(),
            report_seq: ReportSequence::next(),
            state,
            track_id: None,
            queue_index: None,
            stop_reason: None,
            position_ms: 0,
            duration_ms: None,
            volume: None,
            muted: None,
            error: None,
        };
        // A's sample is held while the poll batch waits for speaker B.
        let stale = snapshot("dlna:a", PlaybackState::Playing);
        let stopped = snapshot("dlna:a", PlaybackState::Stopped);
        reports.publish(stopped.clone());
        reports.publish(stale.clone());
        assert_eq!(reports.take_next(), Some(stopped));

        // Also reject an older report after the newer report has left the queue.
        reports.publish(stale);
        let other = snapshot("dlna:b", PlaybackState::Playing);
        assert!(serde_json::to_value(&other)
            .unwrap()
            .get("report_seq")
            .is_none());
        reports.publish(other.clone());
        assert_eq!(reports.take_next(), Some(other));
        assert_eq!(reports.take_next(), None);
    }

    #[tokio::test]
    async fn dlna_resume_leaves_initial_seek_deadline_to_the_controller() {
        struct Reloaded;
        impl CommandHandler for Reloaded {
            fn handle_command(
                &self,
                _cmd: ServerCommand,
                deadline: Instant,
            ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
                Box::pin(async move {
                    sleep_until(deadline).await;
                    Err("dlna_initial_seek_timeout".into())
                })
            }
        }

        let outcome = QueuedCommand {
            command: ServerCommand {
                command_id: 1,
                device_id: "dlna:speaker".into(),
                action: CommandAction::Resume,
            },
            deadline: Instant::now() + Duration::from_millis(50),
            startup: None,
        }
        .run(&Reloaded)
        .await;
        assert_eq!(outcome.result, Err("dlna_initial_seek_timeout".into()));
    }

    struct Renderer;

    impl CommandHandler for Renderer {
        fn handle_command(
            &self,
            _cmd: ServerCommand,
            _deadline: Instant,
        ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
            panic!("expired command reached the renderer");
        }
    }

    #[tokio::test]
    async fn queued_command_that_has_spent_its_budget_never_calls_renderer() {
        let mut same_speaker_queue = VecDeque::from([QueuedCommand {
            command: ServerCommand {
                command_id: 2,
                device_id: "dlna:speaker".into(),
                action: CommandAction::PlayQueue {
                    tracks: Vec::new(),
                    start_index: 0,
                    position_ms: None,
                },
            },
            deadline: Instant::now(),
            startup: None,
        }]);
        let completed = same_speaker_queue.pop_front().unwrap().run(&Renderer).await;
        assert_eq!(completed.result, Err("cast_command_timeout".into()));
    }
}

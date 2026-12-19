use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use cast_core::proxy::ProxyTrack;
use cast_core::{
    BoundedAudioCache, CastDevice, CommandAction, LanProxy, NodeMessage, PlaybackState, QueueTrack,
    ReportSequence, ServerCommand, WildStringClient,
};
use tokio::sync::Mutex;
use tokio::time::{timeout, timeout_at, Duration, Instant};

use crate::description::{dlna_features_for_mime, DlnaDevice};
use crate::didl::DidlMetadata;
use crate::soap::{DlnaClient, TransportState};

const STARTUP_TIMEOUT: Duration = Duration::from_secs(9);
const POSITION_TIMEOUT: Duration = Duration::from_millis(750);
const READY_WINDOWS: [Duration; 2] = [Duration::from_millis(2_500), Duration::from_secs(1)];
const SETTLE_INTERVAL: Duration = Duration::from_millis(150);
const VERIFY_FROM_MS: u64 = 3_000;
const RESET_POSITION_MS: u64 = 2_000;
const PODCAST_SEEK_TOLERANCE_MS: u64 = 2_000;
const DISCOVERY_MISS_LIMIT: u8 = 3;
const END_TOLERANCE_MS: u64 = 4_000;
const BACKWARD_SEEK_TOLERANCE_MS: u64 = 2_000;

struct TrackSession {
    proxy: Arc<LanProxy>,
    token: String,
    meta: DidlMetadata,
}

impl Drop for TrackSession {
    fn drop(&mut self) {
        self.proxy.revoke_session(&self.token);
    }
}

struct DevicePlaybackSession {
    queue: Vec<QueueTrack>,
    current_index: usize,
    current_track: Option<TrackSession>,
    preloaded_next: Option<(usize, TrackSession)>,
    preload_attempted: bool,
    last_transport: Option<TransportState>,
    transport_generation: u64,
    paused_by_controller: bool,
    state: PlaybackState,
    ended: bool,
    position_ms: u64,
    max_position_ms: u64,
    duration_ms: Option<u64>,
    volume: Option<u8>,
    muted: Option<bool>,
}

impl DevicePlaybackSession {
    fn new_stopped() -> Self {
        Self {
            queue: Vec::new(),
            current_index: 0,
            current_track: None,
            preloaded_next: None,
            preload_attempted: false,
            last_transport: None,
            transport_generation: 0,
            paused_by_controller: false,
            state: PlaybackState::Stopped,
            ended: false,
            position_ms: 0,
            max_position_ms: 0,
            duration_ms: None,
            volume: None,
            muted: None,
        }
    }

    fn mark_playing(&mut self, reloaded: bool) {
        self.transport_generation += 1;
        self.paused_by_controller = false;
        self.state = PlaybackState::Playing;
        self.ended = false;
        self.last_transport = Some(TransportState::Playing);
        if reloaded {
            self.preloaded_next = None;
            self.preload_attempted = false;
            self.position_ms = 0;
            self.max_position_ms = 0;
        }
    }

    fn record_reported_position(&mut self, rel: u64) {
        self.position_ms = rel;
        if rel.saturating_add(BACKWARD_SEEK_TOLERANCE_MS) < self.max_position_ms {
            // Reset high watermark on backward seek so later stops do not report false EOF.
            self.max_position_ms = rel;
        } else {
            self.max_position_ms = self.max_position_ms.max(rel);
        }
    }

    fn finish(&mut self, ended: bool) {
        self.state = PlaybackState::Stopped;
        self.ended = ended;
        self.current_track = None;
        self.preloaded_next = None;
        if ended {
            self.position_ms = self
                .duration_ms
                .filter(|&d| d > 0)
                .unwrap_or(self.position_ms.max(self.max_position_ms));
        }
        self.max_position_ms = 0;
    }

    fn transport_marker(&self) -> (Option<&str>, u64) {
        (
            self.current_track
                .as_ref()
                .map(|track| track.token.as_str()),
            self.transport_generation,
        )
    }

    fn is_active(&self) -> bool {
        matches!(
            self.state,
            PlaybackState::Playing | PlaybackState::Paused | PlaybackState::Buffering
        )
    }

    fn file_position_ms(&self, position_ms: u64) -> u64 {
        self.queue
            .get(self.current_index)
            .map_or(position_ms, |track| track.file_position_ms(position_ms))
    }

    fn relative_position_ms(&self, file_ms: u64) -> u64 {
        self.queue
            .get(self.current_index)
            .map_or(file_ms, |track| track.relative_position_ms(file_ms))
    }

    fn current_track_id(&self) -> Option<String> {
        self.queue
            .get(self.current_index)
            .map(|t| t.track_id.clone())
    }

    fn state_message(&self, device_id: &str, error: Option<String>) -> NodeMessage {
        NodeMessage::PlaybackStateUpdate {
            device_id: device_id.to_string(),
            report_seq: ReportSequence::next(),
            state: self.state,
            stop_reason: (self.state == PlaybackState::Stopped && self.ended)
                .then(|| "ended".into()),
            track_id: self.current_track_id(),
            queue_index: self.is_active().then_some(self.current_index),
            position_ms: self.position_ms,
            duration_ms: self.duration_ms.or_else(|| {
                self.queue
                    .get(self.current_index)
                    .and_then(|t| t.duration_ms)
            }),
            volume: self.volume,
            muted: self.muted,
            error,
        }
    }
}

#[derive(Clone)]
struct DiscoveredDevice {
    device: DlnaDevice,
    controls: Arc<Mutex<()>>,
    discovery_misses: u8,
}

#[derive(Clone)]
pub struct DlnaPlaybackController {
    dlna: DlnaClient,
    proxy: Arc<LanProxy>,
    cache: BoundedAudioCache,
    upstream: Option<WildStringClient>,
    devices: Arc<Mutex<HashMap<String, DiscoveredDevice>>>,
    sessions: Arc<Mutex<HashMap<String, DevicePlaybackSession>>>,
    next_uri_unsupported: Arc<Mutex<HashSet<String>>>,
}

impl DlnaPlaybackController {
    pub fn new(
        dlna: DlnaClient,
        proxy: Arc<LanProxy>,
        cache: BoundedAudioCache,
        upstream: Option<WildStringClient>,
    ) -> Self {
        Self {
            dlna,
            proxy,
            cache,
            upstream,
            devices: Arc::new(Mutex::new(HashMap::new())),
            sessions: Arc::new(Mutex::new(HashMap::new())),
            next_uri_unsupported: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    pub async fn update_devices(&self, found: Vec<DlnaDevice>) -> Vec<CastDevice> {
        let mut map = self.devices.lock().await;
        for known in map.values_mut() {
            known.discovery_misses += 1;
        }
        let mut out = Vec::with_capacity(found.len());
        for device in found {
            let cast_dev = device.to_cast_device();
            let controls = map
                .remove(&cast_dev.id)
                .map(|known| known.controls)
                .unwrap_or_default();
            map.insert(
                cast_dev.id.clone(),
                DiscoveredDevice {
                    device,
                    controls,
                    discovery_misses: 0,
                },
            );
            out.push(cast_dev);
        }
        map.retain(|_, known| known.discovery_misses < DISCOVERY_MISS_LIMIT);
        self.sessions
            .lock()
            .await
            .retain(|id, _| map.contains_key(id));
        self.next_uri_unsupported
            .lock()
            .await
            .retain(|id| map.get(id).is_some_and(|known| known.discovery_misses == 0));
        out
    }

    pub async fn list_cast_devices(&self) -> Vec<CastDevice> {
        let map = self.devices.lock().await;
        let mut out: Vec<CastDevice> = map
            .values()
            .filter(|known| known.discovery_misses == 0)
            .map(|known| known.device.to_cast_device())
            .collect();
        out.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
        out
    }

    pub async fn execute_command(&self, cmd: ServerCommand) -> Result<Vec<NodeMessage>, String> {
        self.execute_command_until(cmd, Instant::now() + STARTUP_TIMEOUT)
            .await
    }

    pub async fn execute_command_until(
        &self,
        cmd: ServerCommand,
        deadline: Instant,
    ) -> Result<Vec<NodeMessage>, String> {
        if matches!(cmd.action, CommandAction::RefreshDevices) {
            return Ok(Vec::new());
        }

        let known = {
            let map = self.devices.lock().await;
            map.get(&cmd.device_id)
                .filter(|known| known.discovery_misses == 0)
                .cloned()
        }
        .ok_or_else(|| format!("unknown DLNA device '{}'", cmd.device_id))?;

        let _control = timeout_at(deadline, known.controls.lock())
            .await
            .map_err(|_| "cast_command_timeout".to_string())?;
        if Instant::now() >= deadline {
            return Err("cast_command_timeout".into());
        }
        let device = &known.device;
        match cmd.action {
            CommandAction::PlayQueue {
                tracks,
                start_index,
                position_ms,
            } => {
                if tracks.is_empty() {
                    return Err("play_queue requires at least one track".into());
                }
                if start_index >= tracks.len() {
                    return Err(format!(
                        "start_index ({start_index}) out of bounds for queue of {} track(s)",
                        tracks.len()
                    ));
                }
                let mut msg = self
                    .load_and_play(
                        &known,
                        &cmd.device_id,
                        tracks,
                        start_index,
                        position_ms,
                        (deadline, None),
                    )
                    .await?;
                if let (Some(rc), Some(NodeMessage::PlaybackStateUpdate { volume, muted, .. })) =
                    (&device.rendering_control_url, &mut msg)
                {
                    // A slow or missing control must not turn successful playback into a timeout.
                    let until = deadline.min(Instant::now() + Duration::from_millis(750));
                    let (level, mute) = tokio::join!(
                        timeout_at(until, self.dlna.get_volume(rc)),
                        timeout_at(until, self.dlna.get_mute(rc)),
                    );
                    if let Some(sess) = self.sessions.lock().await.get_mut(&cmd.device_id) {
                        if let Ok(Ok(value)) = level {
                            sess.volume = Some(value);
                        }
                        if let Ok(Ok(value)) = mute {
                            sess.muted = Some(value);
                        }
                        *volume = sess.volume;
                        *muted = sess.muted;
                    }
                }
                Ok(msg.into_iter().collect())
            }
            CommandAction::Seek { position_ms } => {
                let file_ms = self
                    .sessions
                    .lock()
                    .await
                    .get(&cmd.device_id)
                    .map_or(position_ms, |session| session.file_position_ms(position_ms));
                self.dlna
                    .seek_rel_time(&device.av_transport_control_url, file_ms)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.transport_generation += 1;
                sess.position_ms = sess.relative_position_ms(file_ms);
                sess.max_position_ms = sess.position_ms;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Pause => {
                // Some renderers drop the position as soon as they acknowledge Pause.
                let url = &device.av_transport_control_url;
                let until = deadline.min(Instant::now() + POSITION_TIMEOUT);
                let sample = timeout_at(until, self.dlna.get_position_info(url))
                    .await
                    .ok()
                    .and_then(Result::ok)
                    .and_then(|info| info.rel_time_ms);
                self.dlna.pause(url).await.map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                if let Some(rel) = sample
                    .map(|ms| sess.relative_position_ms(ms))
                    .filter(|&pos| pos > 0)
                {
                    sess.record_reported_position(rel);
                }
                sess.transport_generation += 1;
                sess.paused_by_controller = true;
                sess.state = PlaybackState::Paused;
                sess.last_transport = Some(TransportState::PausedPlayback);
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Resume => self.resume(&known, &cmd.device_id, deadline).await,
            CommandAction::Next => {
                let (queue, next_idx) = {
                    let guard = self.sessions.lock().await;
                    let sess = guard
                        .get(&cmd.device_id)
                        .ok_or_else(|| "no active queue for device".to_string())?;
                    let next_idx = sess.current_index + 1;
                    if next_idx >= sess.queue.len() {
                        return Err("already at the end of the queue".into());
                    }
                    (sess.queue.clone(), next_idx)
                };
                let msg = self
                    .load_and_play(
                        &known,
                        &cmd.device_id,
                        queue,
                        next_idx,
                        None,
                        (deadline, None),
                    )
                    .await?;
                Ok(msg.into_iter().collect())
            }
            CommandAction::Previous => {
                let (queue, prev_idx) = {
                    let guard = self.sessions.lock().await;
                    let sess = guard
                        .get(&cmd.device_id)
                        .ok_or_else(|| "no active queue for device".to_string())?;
                    if sess.current_index == 0 {
                        return Err("already at the start of the queue".into());
                    }
                    (sess.queue.clone(), sess.current_index - 1)
                };
                let msg = self
                    .load_and_play(
                        &known,
                        &cmd.device_id,
                        queue,
                        prev_idx,
                        None,
                        (deadline, None),
                    )
                    .await?;
                Ok(msg.into_iter().collect())
            }
            CommandAction::SetVolume { volume } => {
                let rc = device
                    .rendering_control_url
                    .as_ref()
                    .ok_or_else(|| "device does not expose RenderingControl".to_string())?;
                let clamped = volume.min(100);
                self.dlna
                    .set_volume(rc, clamped)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.volume = Some(clamped);
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::SetMute { muted } => {
                let rc = device
                    .rendering_control_url
                    .as_ref()
                    .ok_or_else(|| "device does not expose RenderingControl".to_string())?;
                self.dlna
                    .set_mute(rc, muted)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.muted = Some(muted);
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Stop => {
                self.dlna
                    .stop(&device.av_transport_control_url)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.transport_generation += 1;
                sess.finish(false);
                sess.paused_by_controller = false;
                sess.last_transport = Some(TransportState::Stopped);
                sess.position_ms = 0;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::RefreshDevices => Ok(Vec::new()),
        }
    }

    async fn resume(
        &self,
        known: &DiscoveredDevice,
        device_id: &str,
        deadline: Instant,
    ) -> Result<Vec<NodeMessage>, String> {
        let device = &known.device;
        let url = &device.av_transport_control_url;
        let (mut stopped, paused, position) = self
            .sessions
            .lock()
            .await
            .get(device_id)
            .map(|sess| {
                (
                    matches!(
                        sess.last_transport,
                        Some(TransportState::Stopped | TransportState::NoMediaPresent)
                    ),
                    sess.paused_by_controller,
                    sess.position_ms,
                )
            })
            .unwrap_or_default();
        if paused && !stopped {
            // A quick Resume can beat the first poll after Pause.
            let until = deadline.min(Instant::now() + Duration::from_secs(1));
            if let Ok(Ok(info)) = timeout_at(until, self.dlna.get_transport_info(url)).await {
                stopped = matches!(
                    info.state,
                    TransportState::Stopped | TransportState::NoMediaPresent
                );
            }
        }
        let until = deadline.min(Instant::now() + Duration::from_secs(3));
        let resumed =
            !stopped && matches!(timeout_at(until, self.dlna.play(url)).await, Ok(Ok(())));
        if !resumed {
            // S12 drops the transport on Pause. Reuse the live proxy lease.
            let guard = self.sessions.lock().await;
            let sess = guard.get(device_id).ok_or("no active queue for device")?;
            let Some(track) = &sess.current_track else {
                // Stop releases the lease but leaves the queue available for Resume.
                let (queue, index) = (sess.queue.clone(), sess.current_index);
                drop(guard);
                let msg = self
                    .load_and_play(
                        known,
                        device_id,
                        queue,
                        index,
                        Some(position),
                        (deadline, None),
                    )
                    .await?;
                return Ok(msg.into_iter().collect());
            };
            let meta = track.meta.clone();
            drop(guard);
            timeout_at(deadline, self.set_uri_and_play(device, &meta))
                .await
                .map_err(|_| "dlna_command_timeout")??;
        }
        self.sessions
            .lock()
            .await
            .entry(device_id.to_string())
            .or_insert_with(DevicePlaybackSession::new_stopped)
            .mark_playing(!resumed);
        Ok(vec![
            self.initial_seek(device, device_id, position, deadline, resumed)
                .await?,
        ])
    }

    async fn set_uri_and_play(
        &self,
        device: &DlnaDevice,
        meta: &DidlMetadata,
    ) -> Result<(), String> {
        self.dlna
            .set_av_transport_uri(&device.av_transport_control_url, meta)
            .await
            .map_err(|err| err.to_string())?;
        self.dlna
            .play(&device.av_transport_control_url)
            .await
            .map_err(|err| err.to_string())
    }

    async fn load_and_play(
        &self,
        known: &DiscoveredDevice,
        device_id: &str,
        queue: Vec<QueueTrack>,
        index: usize,
        position_ms: Option<u64>,
        (deadline, auto_advance): (Instant, Option<(&str, u64)>),
    ) -> Result<Option<NodeMessage>, String> {
        let track = queue
            .get(index)
            .cloned()
            .ok_or_else(|| "track index out of range".to_string())?;
        let upstream = self
            .upstream
            .as_ref()
            .ok_or_else(|| "server upstream client is not configured".to_string())?;

        let device = &known.device;
        let Some((primary, _control)) = timeout_at(deadline, async {
            let primary = self.stage_track(upstream, &track).await?;
            // Manual commands already hold the device's control lock. Auto-advance
            // stages outside it so stop/replacement can invalidate the staged track.
            let control = if let Some((token, generation)) = auto_advance {
                let control = known.controls.lock().await;
                if !self
                    .transport_is_current(device_id, (Some(token), generation))
                    .await
                {
                    return Ok(None);
                }
                Some(control)
            } else {
                None
            };
            self.set_uri_and_play(device, &primary.meta).await?;
            Ok::<_, String>(Some((primary, control)))
        })
        .await
        .map_err(|_| "dlna_start_timeout".to_string())??
        else {
            return Ok(None);
        };

        let mut guard = self.sessions.lock().await;
        let sess = guard
            .entry(device_id.to_string())
            .or_insert_with(DevicePlaybackSession::new_stopped);
        sess.mark_playing(true);
        sess.current_track = Some(primary);
        sess.queue = queue;
        sess.current_index = index;
        sess.duration_ms = track.duration_ms;
        drop(guard);
        self.initial_seek(
            device,
            device_id,
            position_ms.unwrap_or_default(),
            deadline,
            false,
        )
        .await
        .map(Some)
    }

    // Some renderers accept Seek even when they never report PLAYING.
    // An inconclusive readiness probe must not consume the whole command.
    async fn wait_for_playing(
        &self,
        device: &DlnaDevice,
        device_id: &str,
        marker: (Option<&str>, u64),
        until: Instant,
    ) -> Result<(), &'static str> {
        while self.transport_is_current(device_id, marker).await {
            if Instant::now() >= until {
                return Ok(());
            }
            let probe = self
                .dlna
                .get_transport_info(&device.av_transport_control_url);
            let Ok(Ok(info)) = timeout_at(until, probe).await else {
                return Ok(());
            };
            if matches!(
                info.state,
                TransportState::Playing | TransportState::Unknown
            ) {
                return Ok(());
            }
            tokio::time::sleep_until(until.min(Instant::now() + SETTLE_INTERVAL)).await;
        }
        Err("dlna_command_superseded")
    }

    async fn initial_seek(
        &self,
        device: &DlnaDevice,
        device_id: &str,
        position_ms: u64,
        deadline: Instant,
        resumed: bool,
    ) -> Result<NodeMessage, String> {
        let url = &device.av_transport_control_url;
        let (token, generation, file_ms, podcast) = {
            let guard = self.sessions.lock().await;
            let sess = guard.get(device_id).ok_or("dlna_command_superseded")?;
            let file_ms = sess.file_position_ms(position_ms);
            if file_ms == 0 || (resumed && file_ms < VERIFY_FROM_MS) {
                return Ok(sess.state_message(device_id, None));
            }
            let (token, generation) = sess.transport_marker();
            let podcast = sess
                .queue
                .get(sess.current_index)
                .is_some_and(QueueTrack::is_podcast);
            (token.map(str::to_owned), generation, file_ms, podcast)
        };
        let marker = (token.as_deref(), generation);
        let observed_position = || async {
            timeout(POSITION_TIMEOUT, self.dlna.get_position_info(url))
                .await
                .ok()
                .and_then(Result::ok)
                .and_then(|pos| pos.rel_time_ms)
        };
        let probes = if podcast { 4 } else { 1 };
        // Bare Play is sufficient unless we actually observe a restart near zero.
        let mut needs_seek = !resumed;
        let seek = async {
            for (attempt, window) in READY_WINDOWS.into_iter().enumerate() {
                let ready_until = deadline.min(Instant::now() + window);
                self.wait_for_playing(device, device_id, marker, ready_until)
                    .await?;
                if !needs_seek {
                    if Instant::now() >= deadline
                        || observed_position()
                            .await
                            .is_none_or(|pos| pos > RESET_POSITION_MS)
                    {
                        return Ok(());
                    }
                    needs_seek = true;
                }
                if !self.transport_is_current(device_id, marker).await {
                    return Err("dlna_command_superseded");
                }
                if Instant::now() >= deadline {
                    return Err("dlna_initial_seek_timeout");
                }
                match self.dlna.seek_rel_time(url, file_ms).await {
                    Ok(()) => {
                        if file_ms < VERIFY_FROM_MS {
                            return Ok(());
                        }
                        // Podcast streams can advance from zero while a successful Seek is still pending.
                        for probe in 1..=probes {
                            tokio::time::sleep(SETTLE_INTERVAL * probe).await;
                            if !self.transport_is_current(device_id, marker).await {
                                return Err("dlna_command_superseded");
                            }
                            let position = observed_position().await;
                            if podcast && Instant::now() >= deadline {
                                return Err("dlna_initial_seek_timeout");
                            }
                            let Some(pos) = position else {
                                if probe == 1 {
                                    return Ok(()); // No position feedback. Trust the Seek response.
                                }
                                continue;
                            };
                            if pos > RESET_POSITION_MS
                                && (!podcast || pos.abs_diff(file_ms) <= PODCAST_SEEK_TOLERANCE_MS)
                            {
                                return Ok(());
                            }
                        }
                    }
                    Err(err) => {
                        tracing::debug!("initial DLNA seek failed: {err}");
                        if attempt == 0 {
                            tokio::time::sleep(SETTLE_INTERVAL).await;
                        }
                    }
                }
            }
            Err("dlna_initial_seek_failed")
        };
        let result = timeout_at(deadline, seek)
            .await
            .unwrap_or(Err("dlna_initial_seek_timeout"));
        let mut guard = self.sessions.lock().await;
        let sess = guard
            .get_mut(device_id)
            .filter(|s| s.transport_marker() == marker)
            .ok_or("dlna_command_superseded")?;
        if !needs_seek {
            return Ok(sess.state_message(device_id, None));
        }
        sess.transport_generation += 1;
        sess.position_ms = if result.is_ok() {
            sess.relative_position_ms(file_ms)
        } else {
            0
        };
        sess.max_position_ms = sess.position_ms;
        Ok(sess.state_message(device_id, result.err().map(str::to_owned)))
    }

    async fn transport_is_current(&self, device_id: &str, marker: (Option<&str>, u64)) -> bool {
        self.sessions
            .lock()
            .await
            .get(device_id)
            .is_some_and(|session| session.transport_marker() == marker)
    }

    async fn is_current_track(&self, device_id: &str, token: &str) -> bool {
        self.sessions
            .lock()
            .await
            .get(device_id)
            .and_then(|session| session.current_track.as_ref())
            .is_some_and(|track| track.token == token)
    }

    pub fn spawn_preload(&self, device_id: String) {
        let controller = self.clone();
        tokio::spawn(async move { controller.preload_next(&device_id).await });
    }

    pub async fn preload_next(&self, device_id: &str) {
        let Some(upstream) = &self.upstream else {
            return;
        };
        let Some(DiscoveredDevice {
            device, controls, ..
        }) = self
            .devices
            .lock()
            .await
            .get(device_id)
            .filter(|known| known.discovery_misses == 0)
            .cloned()
        else {
            return;
        };
        if self.next_uri_unsupported.lock().await.contains(device_id) {
            return;
        }
        let (token, index, track) = {
            let mut sessions = self.sessions.lock().await;
            let Some(session) = sessions.get_mut(device_id) else {
                return;
            };
            if session.preload_attempted {
                return;
            }
            let Some(index) = QueueTrack::automatic_next(&session.queue, session.current_index)
            else {
                return;
            };
            let Some(current) = &session.current_track else {
                return;
            };
            session.preload_attempted = true;
            (current.token.clone(), index, session.queue[index].clone())
        };
        let Ok(Ok(next)) = timeout(STARTUP_TIMEOUT, self.stage_track(upstream, &track)).await
        else {
            return;
        };

        let _control = controls.lock().await;
        if !self.is_current_track(device_id, &token).await {
            return;
        }

        let set_next = self
            .dlna
            .set_next_av_transport_uri(&device.av_transport_control_url, &next.meta);
        match timeout(Duration::from_secs(2), set_next).await {
            Ok(Ok(())) => {
                if let Some(session) = self.sessions.lock().await.get_mut(device_id) {
                    session.preloaded_next = Some((index, next));
                }
            }
            Ok(Err(_)) => {
                self.next_uri_unsupported
                    .lock()
                    .await
                    .insert(device_id.to_string());
            }
            Err(_) => tracing::debug!(device_id, "DLNA SetNextAVTransportURI timed out"),
        }
    }

    async fn stage_track(
        &self,
        upstream: &WildStringClient,
        track: &QueueTrack,
    ) -> Result<TrackSession, String> {
        let source = ProxyTrack::prepare(&self.cache, upstream, track)
            .await
            .map_err(|err| err.to_string())?;
        let mime_type = track
            .mime_type
            .as_deref()
            .filter(|m| !m.is_empty())
            .unwrap_or(source.content_type())
            .to_string();
        let dlna_features = dlna_features_for_mime(&mime_type);
        let cover = timeout(Duration::from_secs(1), upstream.fetch_cover(track, 512))
            .await
            .ok()
            .and_then(Result::ok)
            .flatten();
        let has_cover = cover.is_some();
        let token = self
            .proxy
            .register_track_session(source, dlna_features, cover)
            .map_err(|err| err.to_string())?;
        let stream_url = self.proxy.stream_url(&token);
        let cover_url = has_cover.then(|| self.proxy.cover_url(&token));
        let meta = DidlMetadata {
            id: track.track_id.clone(),
            title: track.title.clone(),
            artist: track.artist.clone(),
            album: track.album.clone(),
            duration_ms: track.duration_ms,
            mime_type,
            stream_url,
            cover_url,
        };
        Ok(TrackSession {
            proxy: self.proxy.clone(),
            token,
            meta,
        })
    }

    pub async fn poll_states(&self) -> Vec<NodeMessage> {
        let tracked: Vec<_> = {
            let devs = self.devices.lock().await;
            let sess_map = self.sessions.lock().await;
            sess_map
                .iter()
                .filter(|(_, session)| session.is_active())
                .filter_map(|(id, session)| {
                    let device = devs.get(id).filter(|known| known.discovery_misses == 0)?;
                    let token = session
                        .current_track
                        .as_ref()
                        .map(|track| track.token.clone());
                    Some((
                        id.clone(),
                        device.clone(),
                        token,
                        session.transport_generation,
                    ))
                })
                .collect()
        };

        let mut updates = Vec::new();
        for (device_id, known, track_token, generation) in tracked {
            let DiscoveredDevice {
                device, controls, ..
            } = &known;
            let marker = (track_token.as_deref(), generation);
            let Ok(info) = self
                .dlna
                .get_transport_info(&device.av_transport_control_url)
                .await
            else {
                continue;
            };
            let pos = self
                .dlna
                .get_position_info(&device.av_transport_control_url)
                .await
                .ok();
            let vol = if let Some(rc) = &device.rendering_control_url {
                self.dlna.get_volume(rc).await.ok()
            } else {
                None
            };
            let muted = if let Some(rc) = &device.rendering_control_url {
                self.dlna.get_mute(rc).await.ok()
            } else {
                None
            };

            let mut advance_queue: Option<(Vec<QueueTrack>, usize)> = None;
            let mut stop_at_end = false;
            let mut promoted_preload = false;
            {
                let _control = controls.lock().await;
                let mut guard = self.sessions.lock().await;
                let Some(sess) = guard.get_mut(&device_id) else {
                    continue;
                };
                if sess.transport_marker() != marker {
                    continue;
                }
                let was_playing = sess.last_transport == Some(TransportState::Playing);
                sess.last_transport = Some(info.state);
                let track = sess.queue.get(sess.current_index);
                let file_ms = pos.as_ref().and_then(|p| p.rel_time_ms);
                let reported_rel = file_ms.map(|ms| sess.relative_position_ms(ms));
                let clip_end = track.and_then(|t| t.clip_end_ms);
                // The renderer reports the whole file duration even for a single chapter.
                let reported_dur = pos
                    .as_ref()
                    .and_then(|p| p.duration_ms)
                    .filter(|&d| d > 0 && clip_end.is_none());
                if let Some(d) = reported_dur {
                    sess.duration_ms = Some(d);
                }
                if vol.is_some() {
                    sess.volume = vol;
                }
                if muted.is_some() {
                    sess.muted = muted;
                }

                match info.state {
                    TransportState::Playing => {
                        sess.paused_by_controller = false;
                        sess.state = PlaybackState::Playing;
                        if sess.preloaded_next.as_ref().is_some_and(|(_, next)| {
                            pos.as_ref().is_some_and(|p| {
                                let no_uri = p.track_uri.is_empty()
                                    || p.track_uri.eq_ignore_ascii_case("NOT_IMPLEMENTED");
                                p.track_uri == self.proxy.stream_url(&next.token)
                                    || (no_uri && p.track > (sess.current_index as u32 + 1))
                            })
                        }) {
                            let (next_idx, next) = sess.preloaded_next.take().unwrap();
                            sess.current_index = next_idx;
                            sess.current_track = Some(next);
                            sess.preload_attempted = false;
                            promoted_preload = true;
                            sess.duration_ms = sess.queue.get(next_idx).and_then(|t| t.duration_ms);
                            sess.position_ms = 0;
                            sess.max_position_ms = 0;
                        }

                        if sess.preloaded_next.is_none() {
                            if let Some(rel) = reported_rel {
                                let effective_duration =
                                    reported_dur.or(sess.duration_ms).or_else(|| {
                                        sess.queue
                                            .get(sess.current_index)
                                            .and_then(|t| t.duration_ms)
                                    });
                                let prev_max = sess.max_position_ms;
                                let wrapped_eof = prev_max >= 3_000
                                    && effective_duration.is_some_and(|dur| {
                                        dur >= 3_000
                                            && prev_max.saturating_add(END_TOLERANCE_MS) >= dur
                                    })
                                    && rel.saturating_add(2_500) < prev_max
                                    && rel <= 3_000;
                                if file_ms
                                    .zip(clip_end)
                                    .is_some_and(|(ms, end)| ms >= end.saturating_sub(500))
                                {
                                    stop_at_end = true;
                                } else if wrapped_eof {
                                    if let Some(next_idx) =
                                        QueueTrack::automatic_next(&sess.queue, sess.current_index)
                                    {
                                        advance_queue = Some((sess.queue.clone(), next_idx));
                                    } else {
                                        stop_at_end = true;
                                    }
                                } else {
                                    sess.record_reported_position(rel);
                                    updates.push(sess.state_message(&device_id, None));
                                }
                            } else {
                                updates.push(sess.state_message(&device_id, None));
                            }
                        } else {
                            if let Some(rel) = reported_rel {
                                sess.record_reported_position(rel);
                            }
                            updates.push(sess.state_message(&device_id, None));
                        }
                    }
                    TransportState::PausedPlayback | TransportState::Transitioning => {
                        let transitioning = info.state == TransportState::Transitioning;
                        let ignore_zero = sess.paused_by_controller || transitioning;
                        if let Some(rel) = reported_rel.filter(|&r| !ignore_zero || r > 0) {
                            sess.record_reported_position(rel);
                        }
                        sess.state = if transitioning && !sess.paused_by_controller {
                            PlaybackState::Buffering
                        } else {
                            PlaybackState::Paused
                        };
                        updates.push(sess.state_message(&device_id, None));
                    }
                    TransportState::Stopped | TransportState::NoMediaPresent => {
                        if let Some(rel) = reported_rel.filter(|&r| r > 0) {
                            sess.record_reported_position(rel);
                        }
                        if sess.paused_by_controller {
                            sess.state = PlaybackState::Paused;
                            updates.push(sess.state_message(&device_id, None));
                        } else if let Some(next_idx) =
                            QueueTrack::automatic_next(&sess.queue, sess.current_index)
                                .filter(|_| was_playing)
                        {
                            advance_queue = Some((sess.queue.clone(), next_idx));
                        } else {
                            // STOPPED can also mean a button on the speaker or a lost stream.
                            // Only confirm EOF when the recent valid position approached the end.
                            let reached = sess.position_ms;
                            let ended = was_playing
                                && reached > 0
                                && sess.duration_ms.is_some_and(|duration| {
                                    duration > 0
                                        && reached.saturating_add(END_TOLERANCE_MS) >= duration
                                });
                            sess.finish(ended);
                            updates.push(sess.state_message(&device_id, None));
                        }
                    }
                    TransportState::Unknown => {}
                }
            }

            if stop_at_end {
                let _control = controls.lock().await;
                if !self.transport_is_current(&device_id, marker).await {
                    continue;
                }
                if let Err(err) = self.dlna.stop(&device.av_transport_control_url).await {
                    tracing::debug!(
                        device = %device.friendly_name,
                        "stop at track end failed: {err}"
                    );
                }
                let mut guard = self.sessions.lock().await;
                if let Some(sess) = guard.get_mut(&device_id) {
                    sess.finish(true);
                    sess.paused_by_controller = false;
                    sess.last_transport = Some(TransportState::Stopped);
                    updates.push(sess.state_message(&device_id, None));
                }
            } else if let (Some((queue, next_idx)), Some(token)) = (advance_queue, track_token) {
                match self
                    .load_and_play(
                        &known,
                        &device_id,
                        queue,
                        next_idx,
                        None,
                        (Instant::now() + STARTUP_TIMEOUT, Some((&token, generation))),
                    )
                    .await
                {
                    Ok(Some(msg)) => {
                        self.spawn_preload(device_id);
                        updates.push(msg);
                    }
                    Ok(None) => {}
                    Err(err) => {
                        let _control = controls.lock().await;
                        let mut guard = self.sessions.lock().await;
                        if let Some(sess) = guard.get_mut(&device_id).filter(|session| {
                            session.transport_marker() == (Some(&token), generation)
                        }) {
                            sess.current_track = None;
                            sess.preloaded_next = None;
                            sess.state = PlaybackState::Error;
                            updates.push(sess.state_message(&device_id, Some(err)));
                        }
                    }
                }
            } else if promoted_preload {
                self.spawn_preload(device_id);
            }
        }
        updates
    }
}

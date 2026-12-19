use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use cast_core::{
    BoundedAudioCache, CastDevice, CommandAction, CommandHandler, NodeMessage, PlaybackState,
    QueueTrack, ReportSequence, ServerCommand, WildStringClient,
};
use tokio::sync::{Mutex, Notify};
use tokio::time::{sleep_until, Duration, Instant};

use crate::audio::{AudioSource, TrackMetadata};
use crate::discovery::AirPlayDevice;
use crate::{AirPlaySender, StartTrackRequest};

const DISCOVERY_MISS_LIMIT: u8 = 3;
const COMMAND_TIMEOUT: Duration = Duration::from_secs(9);

struct DiscoveredDevice {
    device: AirPlayDevice,
    controls: Arc<Mutex<()>>,
    stop_requested: Arc<Notify>,
    discovery_misses: u8,
}

#[derive(Debug)]
struct AirPlayPlaybackSession {
    queue: Vec<QueueTrack>,
    current_index: usize,
    state: PlaybackState,
    ended: bool,
    position_ms: u64,
    duration_ms: Option<u64>,
    volume: Option<u8>,
    muted: Option<bool>,
}

impl AirPlayPlaybackSession {
    fn new_stopped() -> Self {
        Self {
            queue: Vec::new(),
            current_index: 0,
            state: PlaybackState::Stopped,
            ended: false,
            position_ms: 0,
            duration_ms: None,
            volume: Some(25),
            muted: Some(false),
        }
    }

    fn is_active(&self) -> bool {
        matches!(
            self.state,
            PlaybackState::Playing | PlaybackState::Paused | PlaybackState::Buffering
        )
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

pub struct AirPlayPlaybackController {
    sender: Arc<dyn AirPlaySender>,
    cache: BoundedAudioCache,
    upstream: Option<WildStringClient>,
    devices: Arc<Mutex<HashMap<String, DiscoveredDevice>>>,
    sessions: Arc<Mutex<HashMap<String, AirPlayPlaybackSession>>>,
}

impl AirPlayPlaybackController {
    pub fn new(
        sender: Arc<dyn AirPlaySender>,
        cache: BoundedAudioCache,
        upstream: Option<WildStringClient>,
    ) -> Self {
        Self {
            sender,
            cache,
            upstream,
            devices: Arc::new(Mutex::new(HashMap::new())),
            sessions: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub async fn update_devices(&self, found: Vec<AirPlayDevice>) -> Vec<CastDevice> {
        let mut devices = self.devices.lock().await;
        let mut out = Vec::with_capacity(found.len());
        for known in devices.values_mut() {
            known.discovery_misses += 1;
        }
        for device in found {
            let cast_dev = device.to_cast_device();
            let known = devices
                .entry(cast_dev.id.clone())
                .or_insert_with(|| DiscoveredDevice {
                    device: device.clone(),
                    controls: Arc::default(),
                    stop_requested: Arc::default(),
                    discovery_misses: 0,
                });
            known.device = device;
            known.discovery_misses = 0;
            out.push(cast_dev);
        }

        let mut expired = Vec::new();
        devices.retain(|id, known| {
            if known.discovery_misses >= DISCOVERY_MISS_LIMIT {
                expired.push((id.clone(), known.controls.clone()));
                false
            } else {
                true
            }
        });
        drop(devices);
        for (id, controls) in expired {
            let _control = controls.lock().await;
            if self.sessions.lock().await.remove(&id).is_some() {
                if let Err(err) = self.sender.stop(&id).await {
                    tracing::debug!(
                        device_id = id,
                        "AirPlay discovery expiry teardown failed: {err}"
                    );
                }
            }
        }
        out
    }

    pub async fn list_cast_devices(&self) -> Vec<CastDevice> {
        let map = self.devices.lock().await;
        let mut out: Vec<_> = map
            .values()
            .filter(|known| known.discovery_misses == 0)
            .map(|known| known.device.to_cast_device())
            .collect();
        out.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
        out
    }

    pub async fn execute_command(&self, cmd: ServerCommand) -> Result<Vec<NodeMessage>, String> {
        self.execute_command_until(cmd, Instant::now() + COMMAND_TIMEOUT)
            .await
    }

    pub async fn execute_command_until(
        &self,
        cmd: ServerCommand,
        deadline: Instant,
    ) -> Result<Vec<NodeMessage>, String> {
        tokio::select! {
            biased;
            _ = sleep_until(deadline) => Err("airplay_command_timeout".into()),
            result = self.run_command(cmd) => result,
        }
    }

    async fn run_command(&self, cmd: ServerCommand) -> Result<Vec<NodeMessage>, String> {
        if matches!(cmd.action, CommandAction::RefreshDevices) {
            return Ok(Vec::new());
        }

        let unknown_device = |id: &str| format!("unknown AirPlay 2 device '{id}'");
        let (controls, stop_requested) = self
            .devices
            .lock()
            .await
            .get(&cmd.device_id)
            .map(|known| (known.controls.clone(), known.stop_requested.clone()))
            .ok_or_else(|| unknown_device(&cmd.device_id))?;
        let cancelled = stop_requested.notified();
        if matches!(cmd.action, CommandAction::Stop) {
            stop_requested.notify_waiters();
        }
        let can_be_interrupted = matches!(
            cmd.action,
            CommandAction::PlayQueue { .. }
                | CommandAction::Next
                | CommandAction::Previous
                | CommandAction::Seek { .. }
        );
        let execute = async {
            let _control = controls.lock().await;
            let device = self
                .devices
                .lock()
                .await
                .get(&cmd.device_id)
                .filter(|known| known.discovery_misses == 0)
                .map(|known| known.device.clone())
                .ok_or_else(|| unknown_device(&cmd.device_id))?;
            self.apply_command(cmd, device).await
        };
        if can_be_interrupted {
            tokio::select! {
                biased;
                _ = cancelled => Err("airplay_start_cancelled".into()),
                result = execute => result,
            }
        } else {
            execute.await
        }
    }

    async fn apply_command(
        &self,
        cmd: ServerCommand,
        device: AirPlayDevice,
    ) -> Result<Vec<NodeMessage>, String> {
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
                let msg = self
                    .load_and_play(&device, &cmd.device_id, tracks, start_index, position_ms)
                    .await?;
                Ok(vec![msg])
            }
            CommandAction::Seek { position_ms } => {
                let file_ms = self
                    .sessions
                    .lock()
                    .await
                    .get(&cmd.device_id)
                    .and_then(|sess| sess.queue.get(sess.current_index))
                    .map_or(position_ms, |track| track.file_position_ms(position_ms));
                self.sender
                    .seek(&cmd.device_id, file_ms)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(AirPlayPlaybackSession::new_stopped);
                sess.position_ms = sess
                    .queue
                    .get(sess.current_index)
                    .map_or(position_ms, |track| track.relative_position_ms(file_ms));
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Pause => {
                self.sender
                    .pause(&cmd.device_id)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(AirPlayPlaybackSession::new_stopped);
                sess.state = PlaybackState::Paused;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Resume => {
                self.sender
                    .resume(&cmd.device_id)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(AirPlayPlaybackSession::new_stopped);
                sess.state = PlaybackState::Playing;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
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
                    .load_and_play(&device, &cmd.device_id, queue, next_idx, None)
                    .await?;
                Ok(vec![msg])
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
                    .load_and_play(&device, &cmd.device_id, queue, prev_idx, None)
                    .await?;
                Ok(vec![msg])
            }
            CommandAction::SetVolume { volume } => {
                let clamped = volume.min(100);
                let normalized = (clamped as f32) / 100.0;
                {
                    let mut guard = self.sessions.lock().await;
                    let sess = guard
                        .entry(cmd.device_id.clone())
                        .or_insert_with(AirPlayPlaybackSession::new_stopped);
                    sess.volume = Some(clamped);
                }
                if self.sender.status(&cmd.device_id).await.is_some() {
                    self.sender
                        .set_volume(&cmd.device_id, normalized)
                        .await
                        .map_err(|err| err.to_string())?;
                }
                let guard = self.sessions.lock().await;
                let sess = guard.get(&cmd.device_id).unwrap();
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::SetMute { muted } => {
                {
                    let mut guard = self.sessions.lock().await;
                    let sess = guard
                        .entry(cmd.device_id.clone())
                        .or_insert_with(AirPlayPlaybackSession::new_stopped);
                    sess.muted = Some(muted);
                }
                if self.sender.status(&cmd.device_id).await.is_some() {
                    self.sender
                        .set_mute(&cmd.device_id, muted)
                        .await
                        .map_err(|err| err.to_string())?;
                }
                let guard = self.sessions.lock().await;
                let sess = guard.get(&cmd.device_id).unwrap();
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Stop => {
                self.sender
                    .stop(&cmd.device_id)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(AirPlayPlaybackSession::new_stopped);
                sess.state = PlaybackState::Stopped;
                sess.ended = false;
                sess.position_ms = 0;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::RefreshDevices => Ok(Vec::new()),
        }
    }

    async fn load_and_play(
        &self,
        device: &AirPlayDevice,
        device_id: &str,
        queue: Vec<QueueTrack>,
        index: usize,
        position_ms: Option<u64>,
    ) -> Result<NodeMessage, String> {
        let track = queue
            .get(index)
            .cloned()
            .ok_or_else(|| "track index out of range".to_string())?;
        let upstream = self
            .upstream
            .as_ref()
            .ok_or_else(|| "server upstream client is not configured".to_string())?;

        // Symphonia 0.5 does not include an Opus decoder; request server AAC transcode for Opus.
        let needs_aac_transcode = !track.is_client_managed()
            && track
                .mime_type
                .as_deref()
                .map(|m| m.to_ascii_lowercase().contains("opus"))
                .unwrap_or(false);
        let (transcode, bitrate, cache_key) = if needs_aac_transcode {
            (
                Some("aac"),
                Some(256u32),
                format!("track:{}:aac", track.track_id),
            )
        } else {
            (
                None,
                None,
                format!(
                    "track:{}",
                    track.stream_path.as_deref().unwrap_or(&track.track_id)
                ),
            )
        };

        let (volume_pct, muted) = {
            let guard = self.sessions.lock().await;
            guard
                .get(device_id)
                .map(|s| (s.volume.unwrap_or(25), s.muted.unwrap_or(false)))
                .unwrap_or((25, false))
        };
        self.sender
            .stop(device_id)
            .await
            .map_err(|err| err.to_string())?;

        let lease = upstream
            .fetch_track_into_cache(&track, transcode, bitrate, &self.cache, &cache_key)
            .await
            .map_err(|err| err.to_string())?;

        let mime_type = lease.entry().meta.content_type.clone();
        let source = AudioSource::Cached {
            lease: Arc::new(lease),
            clip_end_ms: track.clip_end_ms,
        };

        let start_pos = track.file_position_ms(position_ms.unwrap_or_default());
        self.sender
            .start_track(StartTrackRequest {
                device: device.clone(),
                source,
                mime_type: Some(mime_type),
                metadata: TrackMetadata {
                    title: track.title.clone(),
                    artist: track.artist.clone(),
                    album: track.album.clone(),
                    duration_ms: track.duration_ms,
                },
                start_position_ms: start_pos,
                volume: (volume_pct as f32) / 100.0,
                muted,
            })
            .await
            .map_err(|err| err.to_string())?;

        let mut guard = self.sessions.lock().await;
        let sess = guard
            .entry(device_id.to_string())
            .or_insert_with(AirPlayPlaybackSession::new_stopped);
        sess.queue = queue;
        sess.current_index = index;
        sess.state = PlaybackState::Playing;
        sess.ended = false;
        sess.position_ms = track.relative_position_ms(start_pos);
        sess.duration_ms = track.duration_ms;

        Ok(sess.state_message(device_id, None))
    }

    pub async fn poll_states(&self) -> Vec<NodeMessage> {
        let tracked: Vec<_> = {
            let devs = self.devices.lock().await;
            let sess_map = self.sessions.lock().await;
            sess_map
                .iter()
                .filter(|(_, session)| session.is_active())
                .filter_map(|(id, _)| {
                    let known = devs.get(id)?;
                    let device = (known.discovery_misses == 0).then(|| known.device.clone());
                    Some((
                        id.clone(),
                        device,
                        known.controls.clone(),
                        known.stop_requested.clone(),
                    ))
                })
                .collect()
        };

        let mut updates = Vec::new();
        for (device_id, device, controls, stop_requested) in tracked {
            let stopping = stop_requested.notified();
            let Ok(_control) = controls.try_lock() else {
                continue;
            };
            let Some(status) = self.sender.status(&device_id).await else {
                // Replacement (or seek restart) can stop the sender before a
                // download or handshake fails. Publish the resulting stop once.
                let mut sessions = self.sessions.lock().await;
                if let Some(session) = sessions.get_mut(&device_id).filter(|s| s.is_active()) {
                    session.state = PlaybackState::Stopped;
                    session.ended = false;
                    session.position_ms = 0;
                    updates.push(session.state_message(&device_id, None));
                }
                continue;
            };

            let mut advance_queue = None;
            let mut stop_last = false;
            let mut stop_error: Option<Option<String>> = None;
            {
                let mut guard = self.sessions.lock().await;
                let Some(sess) = guard.get_mut(&device_id) else {
                    continue;
                };
                let failed = status.error.is_some() || status.state == PlaybackState::Error;
                let track = sess.queue.get(sess.current_index);
                if status.position_ms > 0 || (!status.eof_reached && !failed) {
                    sess.position_ms = track.map_or(status.position_ms, |t| {
                        t.relative_position_ms(status.position_ms)
                    });
                }
                if let Some(dur) = status
                    .duration_ms
                    .filter(|&d| d > 0 && track.and_then(|t| t.clip_end_ms).is_none())
                {
                    sess.duration_ms = Some(dur);
                }

                if failed {
                    stop_error = Some(status.error);
                } else if status.eof_reached {
                    match (
                        device,
                        QueueTrack::automatic_next(&sess.queue, sess.current_index),
                    ) {
                        (Some(device), Some(next_idx)) => {
                            advance_queue = Some((device, sess.queue.clone(), next_idx));
                        }
                        _ => stop_last = true,
                    }
                } else {
                    sess.state = status.state;
                    updates.push(sess.state_message(&device_id, status.error));
                }
            }

            if let Some(err) = stop_error {
                let _ = self.sender.stop(&device_id).await;
                let mut guard = self.sessions.lock().await;
                if let Some(sess) = guard.get_mut(&device_id) {
                    sess.state = PlaybackState::Error;
                    sess.ended = false;
                    updates.push(sess.state_message(&device_id, err));
                }
            } else if stop_last {
                let _ = self.sender.stop(&device_id).await;
                let mut guard = self.sessions.lock().await;
                if let Some(sess) = guard.get_mut(&device_id) {
                    sess.state = PlaybackState::Stopped;
                    sess.ended = true;
                    if let Some(duration) = sess.duration_ms.filter(|&d| d > 0) {
                        sess.position_ms = duration;
                    }
                    updates.push(sess.state_message(&device_id, None));
                }
            } else if let Some((device, queue, next_idx)) = advance_queue {
                let deadline = Instant::now() + COMMAND_TIMEOUT;
                let result = tokio::select! {
                    biased;
                    _ = stopping => continue,
                    _ = sleep_until(deadline) => Err("airplay_command_timeout".into()),
                    result = self.load_and_play(&device, &device_id, queue, next_idx, None) => result,
                };
                match result {
                    Ok(msg) => updates.push(msg),
                    Err(err) => {
                        let mut guard = self.sessions.lock().await;
                        if let Some(sess) = guard.get_mut(&device_id) {
                            sess.state = PlaybackState::Error;
                            sess.ended = false;
                            updates.push(sess.state_message(&device_id, Some(err)));
                        }
                    }
                }
            }
        }
        updates
    }
}

impl CommandHandler for AirPlayPlaybackController {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
        deadline: Instant,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>> {
        Box::pin(async move {
            let _ = self.execute_command_until(cmd, deadline).await?;
            Ok(())
        })
    }
}

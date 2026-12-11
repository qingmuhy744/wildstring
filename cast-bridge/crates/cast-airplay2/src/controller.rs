use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use cast_core::{
    BoundedAudioCache, CachePayload, CastDevice, CommandAction, CommandHandler, NodeMessage,
    PlaybackState, QueueTrack, ServerCommand, WildStringClient,
};
use tokio::sync::Mutex;

use crate::audio::{AudioSource, TrackMetadata};
use crate::discovery::AirPlayDevice;
use crate::{AirPlaySender, StartTrackRequest};

#[derive(Debug)]
struct AirPlayPlaybackSession {
    queue: Vec<QueueTrack>,
    current_index: usize,
    state: PlaybackState,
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
            position_ms: 0,
            duration_ms: None,
            volume: Some(25),
            muted: Some(false),
        }
    }

    fn current_track_id(&self) -> Option<String> {
        self.queue
            .get(self.current_index)
            .map(|t| t.track_id.clone())
    }

    fn state_message(&self, device_id: &str, error: Option<String>) -> NodeMessage {
        NodeMessage::PlaybackStateUpdate {
            device_id: device_id.to_string(),
            state: self.state,
            track_id: self.current_track_id(),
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
    devices: Arc<Mutex<HashMap<String, AirPlayDevice>>>,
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
        let mut map = self.devices.lock().await;
        map.clear();
        let mut out = Vec::with_capacity(found.len());
        for dev in found {
            let cast_dev = dev.to_cast_device();
            map.insert(cast_dev.id.clone(), dev);
            out.push(cast_dev);
        }
        out
    }

    pub async fn list_cast_devices(&self) -> Vec<CastDevice> {
        let map = self.devices.lock().await;
        let mut out: Vec<CastDevice> = map.values().map(AirPlayDevice::to_cast_device).collect();
        out.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
        out
    }

    pub async fn execute_command(&self, cmd: ServerCommand) -> Result<Vec<NodeMessage>, String> {
        if matches!(cmd.action, CommandAction::RefreshDevices) {
            return Ok(Vec::new());
        }

        let device = {
            let map = self.devices.lock().await;
            map.get(&cmd.device_id).cloned()
        }
        .ok_or_else(|| format!("unknown AirPlay 2 device '{}'", cmd.device_id))?;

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
                self.sender
                    .seek(&cmd.device_id, position_ms)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(AirPlayPlaybackSession::new_stopped);
                sess.position_ms = position_ms;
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
        let needs_aac_transcode = track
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
            (None, None, format!("track:{}", track.track_id))
        };

        let entry = upstream
            .fetch_track_into_cache(&track.track_id, transcode, bitrate, &self.cache, &cache_key)
            .await
            .map_err(|err| err.to_string())?;

        let source = match entry.payload {
            CachePayload::File { path, .. } => AudioSource::File(path),
            CachePayload::Memory(bytes) => AudioSource::Memory(bytes.to_vec()),
        };

        let (volume_pct, muted) = {
            let guard = self.sessions.lock().await;
            guard
                .get(device_id)
                .map(|s| (s.volume.unwrap_or(25), s.muted.unwrap_or(false)))
                .unwrap_or((25, false))
        };

        let start_pos = position_ms.unwrap_or(0);
        self.sender
            .start_track(StartTrackRequest {
                device: device.clone(),
                source,
                mime_type: Some(entry.meta.content_type),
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
        sess.position_ms = start_pos;
        sess.duration_ms = track.duration_ms;

        Ok(sess.state_message(device_id, None))
    }

    pub async fn poll_states(&self) -> Vec<NodeMessage> {
        let tracked: Vec<(String, AirPlayDevice)> = {
            let devs = self.devices.lock().await;
            let sess_map = self.sessions.lock().await;
            sess_map
                .iter()
                .filter(|(_, s)| {
                    matches!(
                        s.state,
                        PlaybackState::Playing | PlaybackState::Paused | PlaybackState::Buffering
                    )
                })
                .filter_map(|(id, _)| devs.get(id).map(|d| (id.clone(), d.clone())))
                .collect()
        };

        let mut updates = Vec::new();
        for (device_id, device) in tracked {
            let Some(status) = self.sender.status(&device_id).await else {
                continue;
            };

            let mut advance_queue: Option<(Vec<QueueTrack>, usize)> = None;
            let mut stop_last = false;
            {
                let mut guard = self.sessions.lock().await;
                let Some(sess) = guard.get_mut(&device_id) else {
                    continue;
                };
                sess.position_ms = status.position_ms;
                if let Some(dur) = status.duration_ms.filter(|&d| d > 0) {
                    sess.duration_ms = Some(dur);
                }

                if status.eof_reached {
                    let next_idx = sess.current_index + 1;
                    if next_idx < sess.queue.len() {
                        advance_queue = Some((sess.queue.clone(), next_idx));
                    } else {
                        stop_last = true;
                    }
                } else {
                    sess.state = status.state;
                    updates.push(sess.state_message(&device_id, status.error));
                }
            }

            if stop_last {
                let _ = self.sender.stop(&device_id).await;
                let mut guard = self.sessions.lock().await;
                if let Some(sess) = guard.get_mut(&device_id) {
                    sess.state = PlaybackState::Stopped;
                    sess.position_ms = 0;
                    updates.push(sess.state_message(&device_id, None));
                }
            } else if let Some((queue, next_idx)) = advance_queue {
                match self
                    .load_and_play(&device, &device_id, queue, next_idx, None)
                    .await
                {
                    Ok(msg) => updates.push(msg),
                    Err(err) => {
                        let mut guard = self.sessions.lock().await;
                        if let Some(sess) = guard.get_mut(&device_id) {
                            sess.state = PlaybackState::Error;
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
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>> {
        Box::pin(async move {
            let _ = self.execute_command(cmd).await?;
            Ok(())
        })
    }
}

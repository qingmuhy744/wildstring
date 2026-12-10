use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use cast_core::{
    BoundedAudioCache, CastDevice, CommandAction, CommandHandler, LanProxy, NodeMessage,
    PlaybackState, ProxySession, QueueTrack, ServerCommand, WildStringClient,
};
use tokio::sync::{mpsc, Mutex};

use crate::description::{dlna_features_for_mime, DlnaDevice};
use crate::didl::DidlMetadata;
use crate::soap::{DlnaClient, TransportState};

#[derive(Debug)]
struct DevicePlaybackSession {
    queue: Vec<QueueTrack>,
    current_index: usize,
    preloaded_next_index: Option<usize>,
    active_tokens: Vec<String>,
    last_transport: Option<TransportState>,
    state: PlaybackState,
    position_ms: u64,
    duration_ms: Option<u64>,
    volume: Option<u8>,
    muted: Option<bool>,
}

impl DevicePlaybackSession {
    fn new_stopped() -> Self {
        Self {
            queue: Vec::new(),
            current_index: 0,
            preloaded_next_index: None,
            active_tokens: Vec::new(),
            last_transport: None,
            state: PlaybackState::Stopped,
            position_ms: 0,
            duration_ms: None,
            volume: None,
            muted: None,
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

pub struct DlnaPlaybackController {
    dlna: DlnaClient,
    proxy: Arc<LanProxy>,
    cache: BoundedAudioCache,
    upstream: Option<WildStringClient>,
    outbound: Option<mpsc::Sender<NodeMessage>>,
    devices: Arc<Mutex<HashMap<String, DlnaDevice>>>,
    sessions: Arc<Mutex<HashMap<String, DevicePlaybackSession>>>,
}

impl DlnaPlaybackController {
    pub fn new(
        dlna: DlnaClient,
        proxy: Arc<LanProxy>,
        cache: BoundedAudioCache,
        upstream: Option<WildStringClient>,
        outbound: Option<mpsc::Sender<NodeMessage>>,
    ) -> Self {
        Self {
            dlna,
            proxy,
            cache,
            upstream,
            outbound,
            devices: Arc::new(Mutex::new(HashMap::new())),
            sessions: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub async fn update_devices(&self, found: Vec<DlnaDevice>) -> Vec<CastDevice> {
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
        let mut out: Vec<CastDevice> = map.values().map(DlnaDevice::to_cast_device).collect();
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
        .ok_or_else(|| format!("unknown DLNA device '{}'", cmd.device_id))?;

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
                self.dlna
                    .seek_rel_time(&device.av_transport_control_url, position_ms)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.position_ms = position_ms;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Pause => {
                self.dlna
                    .pause(&device.av_transport_control_url)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.state = PlaybackState::Paused;
                sess.last_transport = Some(TransportState::PausedPlayback);
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::Resume => {
                self.dlna
                    .play(&device.av_transport_control_url)
                    .await
                    .map_err(|err| err.to_string())?;
                let mut guard = self.sessions.lock().await;
                let sess = guard
                    .entry(cmd.device_id.clone())
                    .or_insert_with(DevicePlaybackSession::new_stopped);
                sess.state = PlaybackState::Playing;
                sess.last_transport = Some(TransportState::Playing);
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
                for tok in sess.active_tokens.drain(..) {
                    self.proxy.revoke_session(&tok);
                }
                sess.preloaded_next_index = None;
                sess.state = PlaybackState::Stopped;
                sess.last_transport = Some(TransportState::Stopped);
                sess.position_ms = 0;
                Ok(vec![sess.state_message(&cmd.device_id, None)])
            }
            CommandAction::RefreshDevices => Ok(Vec::new()),
        }
    }

    async fn load_and_play(
        &self,
        device: &DlnaDevice,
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

        let (primary_token, primary_meta) = self.stage_track(upstream, &track).await?;

        self.dlna
            .set_av_transport_uri(&device.av_transport_control_url, &primary_meta)
            .await
            .map_err(|err| err.to_string())?;
        self.dlna
            .play(&device.av_transport_control_url)
            .await
            .map_err(|err| err.to_string())?;
        if let Some(pos) = position_ms.filter(|p| *p > 0) {
            if let Err(err) = self
                .dlna
                .seek_rel_time(&device.av_transport_control_url, pos)
                .await
            {
                tracing::debug!(device = %device.friendly_name, "initial seek skipped: {err}");
            }
        }

        let mut tokens = vec![primary_token];
        let mut preloaded_next_index = None;
        if let Some(next_track) = queue.get(index + 1) {
            if let Ok((next_tok, next_meta)) = self.stage_track(upstream, next_track).await {
                if self
                    .dlna
                    .set_next_av_transport_uri(&device.av_transport_control_url, &next_meta)
                    .await
                    .is_ok()
                {
                    preloaded_next_index = Some(index + 1);
                    tokens.push(next_tok);
                } else {
                    self.proxy.revoke_session(&next_tok);
                }
            }
        }

        let mut guard = self.sessions.lock().await;
        let sess = guard
            .entry(device_id.to_string())
            .or_insert_with(DevicePlaybackSession::new_stopped);
        for old_tok in sess.active_tokens.drain(..) {
            self.proxy.revoke_session(&old_tok);
        }
        sess.active_tokens = tokens;
        sess.queue = queue;
        sess.current_index = index;
        sess.preloaded_next_index = preloaded_next_index;
        sess.state = PlaybackState::Playing;
        sess.last_transport = Some(TransportState::Playing);
        sess.position_ms = position_ms.unwrap_or(0);
        sess.duration_ms = track.duration_ms;

        Ok(sess.state_message(device_id, None))
    }

    async fn stage_track(
        &self,
        upstream: &WildStringClient,
        track: &QueueTrack,
    ) -> Result<(String, DidlMetadata), String> {
        let cache_key = format!("track:{}", track.track_id);
        let entry = upstream
            .fetch_track_into_cache(&track.track_id, None, None, &self.cache, &cache_key)
            .await
            .map_err(|err| err.to_string())?;
        let mime_type = track
            .mime_type
            .as_deref()
            .filter(|m| !m.is_empty())
            .unwrap_or(&entry.meta.content_type)
            .to_string();
        let dlna_features = dlna_features_for_mime(&mime_type);
        let cover = upstream
            .fetch_cover(&track.track_id, 512)
            .await
            .ok()
            .flatten();
        let has_cover = cover.is_some();
        let token = self
            .proxy
            .register_session(ProxySession {
                cache_key,
                dlna_features,
                cover,
            })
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
        Ok((token, meta))
    }

    pub async fn poll_states(&self) -> Vec<NodeMessage> {
        let tracked: Vec<(String, DlnaDevice)> = {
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
            {
                let mut guard = self.sessions.lock().await;
                let Some(sess) = guard.get_mut(&device_id) else {
                    continue;
                };
                let was_playing = sess.last_transport == Some(TransportState::Playing);
                sess.last_transport = Some(info.state);
                if let Some(p) = &pos {
                    if let Some(rel) = p.rel_time_ms {
                        sess.position_ms = rel;
                    }
                    if p.duration_ms.is_some() {
                        sess.duration_ms = p.duration_ms;
                    }
                }
                if vol.is_some() {
                    sess.volume = vol;
                }
                if muted.is_some() {
                    sess.muted = muted;
                }

                match info.state {
                    TransportState::Playing => {
                        sess.state = PlaybackState::Playing;
                        if let Some(next_idx) = sess.preloaded_next_index {
                            if let Some(p) = &pos {
                                if let Some(next_track) = sess.queue.get(next_idx) {
                                    if p.track_uri.contains(&next_track.track_id)
                                        || p.track > (sess.current_index as u32 + 1)
                                    {
                                        sess.current_index = next_idx;
                                        sess.preloaded_next_index = None;
                                    }
                                }
                            }
                        }
                        updates.push(sess.state_message(&device_id, None));
                    }
                    TransportState::PausedPlayback => {
                        sess.state = PlaybackState::Paused;
                        updates.push(sess.state_message(&device_id, None));
                    }
                    TransportState::Transitioning => {
                        sess.state = PlaybackState::Buffering;
                        updates.push(sess.state_message(&device_id, None));
                    }
                    TransportState::Stopped | TransportState::NoMediaPresent => {
                        let next_idx = sess.current_index + 1;
                        if was_playing && next_idx < sess.queue.len() {
                            advance_queue = Some((sess.queue.clone(), next_idx));
                        } else {
                            sess.state = PlaybackState::Stopped;
                            sess.preloaded_next_index = None;
                            updates.push(sess.state_message(&device_id, None));
                        }
                    }
                    TransportState::Unknown => {}
                }
            }

            if let Some((queue, next_idx)) = advance_queue {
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

impl CommandHandler for DlnaPlaybackController {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>> {
        Box::pin(async move {
            let messages = self.execute_command(cmd).await?;
            if let Some(tx) = &self.outbound {
                for msg in messages {
                    let _ = tx.send(msg).await;
                }
            }
            Ok(())
        })
    }
}

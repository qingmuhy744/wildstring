use std::sync::Mutex;

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CastProtocol {
    Dlna,
    #[serde(rename = "airplay2")]
    AirPlay2,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct DeviceCapabilities {
    #[serde(default)]
    pub can_seek: bool,
    #[serde(default)]
    pub can_pause: bool,
    #[serde(default)]
    pub can_set_volume: bool,
    #[serde(default)]
    pub can_mute: bool,
    #[serde(default)]
    pub can_next_uri: bool,
    #[serde(default)]
    pub codecs: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CastDevice {
    pub id: String,
    pub protocol: CastProtocol,
    pub name: String,
    #[serde(default)]
    pub manufacturer: String,
    #[serde(default)]
    pub model: String,
    pub host: String,
    pub port: u16,
    #[serde(default)]
    pub capabilities: DeviceCapabilities,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlaybackState {
    Playing,
    Paused,
    Buffering,
    Stopped,
    Error,
}

/// Local order of state snapshots, including across device session replacements.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, PartialOrd, Ord)]
pub struct ReportSequence(u64);

impl ReportSequence {
    pub fn next() -> Self {
        static SEQUENCE: Mutex<u64> = Mutex::new(0);
        let mut sequence = SEQUENCE.lock().expect("report sequence mutex poisoned");
        *sequence += 1;
        Self(*sequence)
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct QueueTrack {
    pub track_id: String,
    pub title: String,
    #[serde(default)]
    pub artist: String,
    #[serde(default)]
    pub album: String,
    #[serde(default)]
    pub duration_ms: Option<u64>,
    #[serde(default)]
    pub mime_type: Option<String>,
    #[serde(default)]
    pub cover_url: Option<String>,
    #[serde(default)]
    pub stream_path: Option<String>,
    #[serde(default)]
    pub clip_start_ms: Option<u64>,
    #[serde(default)]
    pub clip_end_ms: Option<u64>,
}

impl QueueTrack {
    pub fn is_podcast(&self) -> bool {
        self.track_id.starts_with("podcast_ep_")
    }

    pub fn is_audiobook(&self) -> bool {
        self.track_id.starts_with("book_ch_")
    }

    pub fn is_client_managed(&self) -> bool {
        self.is_podcast() || self.is_audiobook()
    }

    pub fn file_position_ms(&self, position_ms: u64) -> u64 {
        self.clip_start_ms
            .unwrap_or_default()
            .saturating_add(position_ms)
            .min(self.clip_end_ms.unwrap_or(u64::MAX))
    }

    pub fn relative_position_ms(&self, file_ms: u64) -> u64 {
        file_ms
            .min(self.clip_end_ms.unwrap_or(u64::MAX))
            .saturating_sub(self.clip_start_ms.unwrap_or_default())
    }

    /// Chapter and episode completion and the next starting position belong to the client.
    pub fn automatic_next(queue: &[Self], current: usize) -> Option<usize> {
        let current_track = queue.get(current)?;
        let next_index = current + 1;
        let next_track = queue.get(next_index)?;
        (!current_track.is_client_managed() && !next_track.is_client_managed())
            .then_some(next_index)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum NodeMessage {
    NodeHello {
        node_name: String,
        version: String,
        protocols: Vec<CastProtocol>,
        lan_ip: String,
        #[serde(default)]
        capabilities: Vec<String>,
    },
    DeviceSnapshot {
        devices: Vec<CastDevice>,
    },
    PlaybackStateUpdate {
        device_id: String,
        #[serde(skip)]
        report_seq: ReportSequence,
        state: PlaybackState,
        #[serde(default)]
        track_id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        queue_index: Option<usize>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        stop_reason: Option<String>,
        #[serde(default)]
        position_ms: u64,
        #[serde(default)]
        duration_ms: Option<u64>,
        #[serde(default)]
        volume: Option<u8>,
        #[serde(default)]
        muted: Option<bool>,
        #[serde(default)]
        error: Option<String>,
    },
    CommandAck {
        command_id: u64,
        ok: bool,
        #[serde(default)]
        error: Option<String>,
    },
    Heartbeat,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ServerCommand {
    pub command_id: u64,
    pub device_id: String,
    #[serde(flatten)]
    pub action: CommandAction,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum CommandAction {
    PlayQueue {
        tracks: Vec<QueueTrack>,
        #[serde(default)]
        start_index: usize,
        #[serde(default)]
        position_ms: Option<u64>,
    },
    Seek {
        position_ms: u64,
    },
    Pause,
    Resume,
    Next,
    Previous,
    SetVolume {
        volume: u8,
    },
    SetMute {
        muted: bool,
    },
    Stop,
    RefreshDevices,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ServerMessage {
    Command(ServerCommand),
    HeartbeatAck,
    NodeError { code: String, message: String },
}

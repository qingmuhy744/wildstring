pub mod audio;
pub mod controller;
pub mod crypto;
pub mod discovery;
pub mod ptp;
pub mod rtsp;
pub mod sender;
pub mod tlv8;

use std::future::Future;
use std::pin::Pin;

use cast_core::PlaybackState;
use thiserror::Error;

pub use audio::{AudioSource, DecoupledAudioPipeline, TrackMetadata};
pub use controller::AirPlayPlaybackController;
pub use discovery::{
    detect_local_ipv4_for_target, discover_airplay_devices, parse_airplay_features_u64,
    probe_airplay_devices, summarize_airplay_features, AirPlayDevice, AirPlayInfoResponse,
    AirPlayProbeDevice, AIRPLAY_SERVICE_TYPE, RAOP_SERVICE_TYPE,
};
pub use sender::{AirPlayHandshakeProbe, NativeAirPlaySender};

pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

pub fn version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[derive(Debug, Error)]
pub enum AirPlayError {
    #[error("network I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("HTTP request error: {0}")]
    Http(#[from] reqwest::Error),
    #[error("mDNS discovery error: {0}")]
    Discovery(String),
    #[error("pairing error: {0}")]
    Pairing(String),
    #[error("crypto error: {0}")]
    Crypto(String),
    #[error("RTSP protocol error: {0}")]
    Rtsp(String),
    #[error("plist codec error: {0}")]
    Plist(String),
    #[error("PTP timing error: {0}")]
    Timing(String),
    #[error("audio decode/encode error: {0}")]
    Audio(String),
    #[error("invalid AirPlay device: {0}")]
    InvalidDevice(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AirPlayPlaybackStatus {
    pub state: PlaybackState,
    pub position_ms: u64,
    pub duration_ms: Option<u64>,
    pub eof_reached: bool,
    pub packets_sent: u64,
    pub max_encode_us: u64,
    pub error: Option<String>,
}

impl Default for AirPlayPlaybackStatus {
    fn default() -> Self {
        Self {
            state: PlaybackState::Stopped,
            position_ms: 0,
            duration_ms: None,
            eof_reached: false,
            packets_sent: 0,
            max_encode_us: 0,
            error: None,
        }
    }
}

#[derive(Debug, Clone)]
pub struct StartTrackRequest {
    pub device: AirPlayDevice,
    pub source: AudioSource,
    pub mime_type: Option<String>,
    pub metadata: TrackMetadata,
    pub start_position_ms: u64,
    pub volume: f32,
    pub muted: bool,
}

pub trait AirPlaySender: Send + Sync {
    fn start_track(&self, request: StartTrackRequest) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn pause(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn resume(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn seek(&self, device_id: &str, position_ms: u64) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn set_volume(&self, device_id: &str, volume: f32) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn set_mute(&self, device_id: &str, muted: bool) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn stop(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>>;
    fn status(&self, device_id: &str) -> BoxFuture<'_, Option<AirPlayPlaybackStatus>>;
}

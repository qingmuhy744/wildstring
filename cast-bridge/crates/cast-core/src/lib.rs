pub mod cache;
pub mod config;
pub mod idempotency;
pub mod network;
pub mod protocol;
pub mod proxy;
pub mod upstream;
pub mod ws_client;

use thiserror::Error;

pub use cache::{BoundedAudioCache, CacheLease, CachePayload, CachedEntry, CachedMeta};
pub use config::{redact_token, CacheMode, Config};
pub use idempotency::CommandDeduplicator;
pub use network::{
    is_ephemeral_fs_type, list_ipv4_interfaces, mount_fs_type_for_path, parse_mount_fs_type,
    resolve_lan_interface, select_lan_interface, LanInterface,
};
pub use protocol::{
    CastDevice, CastProtocol, CommandAction, DeviceCapabilities, NodeMessage, PlaybackState,
    QueueTrack, ReportSequence, ServerCommand, ServerMessage,
};
pub use proxy::{generate_session_token, parse_range_header, ByteRange, LanProxy, ProxySession};
pub use upstream::{ensure_rustls_provider, WildStringClient};
pub use ws_client::{run_ws_loop, CommandHandler, PlaybackReports, WsClientOptions};

#[derive(Debug, Error)]
pub enum CastError {
    #[error("configuration error: {0}")]
    Config(String),
    #[error("network error: {0}")]
    Network(String),
    #[error("cache error: {0}")]
    Cache(String),
    #[error("upstream error: {0}")]
    Upstream(String),
    #[error("internal error: {0}")]
    Internal(String),
}

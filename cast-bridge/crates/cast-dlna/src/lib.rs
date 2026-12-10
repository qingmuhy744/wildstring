pub mod controller;
pub mod description;
pub mod didl;
pub mod soap;
pub mod ssdp;

use std::collections::{BTreeMap, HashSet};
use std::net::Ipv4Addr;
use std::time::Duration;

use cast_core::ensure_rustls_provider;
use thiserror::Error;

pub use controller::DlnaPlaybackController;
pub use description::{
    dlna_features_for_mime, fetch_device_description, parse_device_description,
    parse_protocol_info_codecs, DlnaDevice,
};
pub use didl::{
    build_didl_lite, escape_xml, format_upnp_duration, parse_upnp_duration, DidlMetadata,
};
pub use soap::{
    build_soap_envelope, parse_soap_response, DlnaClient, PositionInfo, TransportInfo,
    TransportState, AV_TRANSPORT_SERVICE, CONNECTION_MANAGER_SERVICE, RENDERING_CONTROL_SERVICE,
};
pub use ssdp::{
    build_msearch_packet, discover_ssdp, parse_ssdp_response, SsdpAnnouncement,
    SSDP_MULTICAST_ADDR, SSDP_PORT, ST_AV_TRANSPORT, ST_MEDIA_RENDERER,
};

pub fn version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[derive(Debug, Error)]
pub enum DlnaError {
    #[error("network I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("HTTP request error: {0}")]
    Http(#[from] reqwest::Error),
    #[error("invalid URL: {0}")]
    Url(#[from] url::ParseError),
    #[error("XML parse error: {0}")]
    Xml(String),
    #[error("UPnP SOAP fault {code}: {description}")]
    Soap { code: String, description: String },
    #[error("invalid DLNA device description: {0}")]
    InvalidDevice(String),
    #[error("network interface error: {0}")]
    Network(String),
}

pub async fn discover_dlna_devices(
    bind_ip: Ipv4Addr,
    timeout: Duration,
) -> Result<Vec<DlnaDevice>, DlnaError> {
    ensure_rustls_provider();
    let announcements = discover_ssdp(bind_ip, timeout).await?;
    if announcements.is_empty() {
        return Ok(Vec::new());
    }

    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(6))
        .user_agent(concat!("wildstring-cast/", env!("CARGO_PKG_VERSION")))
        .build()?;
    let soap_client = DlnaClient::with_http_client(http.clone());

    let mut seen_locations = HashSet::new();
    let mut devices_by_id: BTreeMap<String, DlnaDevice> = BTreeMap::new();

    for ann in announcements {
        if !seen_locations.insert(ann.location.as_str().to_string()) {
            continue;
        }
        match fetch_device_description(&http, &ann.location).await {
            Ok(mut dev) => {
                if let Err(err) = soap_client.probe_capabilities(&mut dev).await {
                    tracing::debug!(
                        device = %dev.friendly_name,
                        "DLNA capability probe incomplete: {err}"
                    );
                }
                devices_by_id.insert(dev.udn.clone(), dev);
            }
            Err(err) => {
                tracing::debug!(
                    location = %ann.location,
                    "ignoring SSDP responder without valid MediaRenderer AVTransport XML: {err}"
                );
            }
        }
    }

    let mut devices: Vec<DlnaDevice> = devices_by_id.into_values().collect();
    devices.sort_by(|a, b| {
        a.friendly_name
            .to_lowercase()
            .cmp(&b.friendly_name.to_lowercase())
            .then_with(|| a.host.cmp(&b.host))
            .then_with(|| a.port.cmp(&b.port))
    });
    Ok(devices)
}

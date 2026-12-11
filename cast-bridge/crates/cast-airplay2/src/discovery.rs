use std::collections::{BTreeMap, HashMap};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::time::Duration;

use cast_core::{CastDevice, CastProtocol, DeviceCapabilities};
use mdns_sd::{IfKind, ServiceDaemon, ServiceEvent};
use serde::{Deserialize, Serialize};
use tokio::time::Instant;

use crate::AirPlayError;

pub const AIRPLAY_SERVICE_TYPE: &str = "_airplay._tcp.local.";
pub const RAOP_SERVICE_TYPE: &str = "_raop._tcp.local.";

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct AirPlayProbeDevice {
    pub service_type: String,
    pub instance_name: String,
    pub fullname: String,
    pub hostname: String,
    pub ipv4: Vec<String>,
    pub port: u16,
    pub model: Option<String>,
    pub device_id: Option<String>,
    pub features_raw: Option<String>,
    pub features_hex: Option<String>,
    pub feature_flags: Vec<String>,
    pub flags: Option<String>,
    pub pk: Option<String>,
    pub requires_password: Option<bool>,
    pub srcvers: Option<String>,
    pub protovers: Option<String>,
    pub codecs: Option<String>,
    pub encryption_types: Option<String>,
    pub transport: Option<String>,
    pub txt: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AirPlayInfoResponse {
    pub name: Option<String>,
    pub manufacturer: Option<String>,
    pub model: Option<String>,
    #[serde(rename = "deviceID")]
    pub device_id: Option<String>,
    pub features: Option<u64>,
    #[serde(rename = "statusFlags")]
    pub status_flags: Option<u32>,
    #[serde(rename = "sourceVersion")]
    pub source_version: Option<String>,
    #[serde(rename = "protocolVersion")]
    pub protocol_version: Option<String>,
    #[serde(rename = "firmwareRevision")]
    pub firmware_revision: Option<String>,
    #[serde(rename = "firmwareBuildDate")]
    pub firmware_build_date: Option<String>,
    #[serde(rename = "hardwareRevision")]
    pub hardware_revision: Option<String>,
    pub sdk: Option<String>,
    #[serde(rename = "PTPInfo")]
    pub ptp_info: Option<String>,
    #[serde(rename = "volumeControlType")]
    pub volume_control_type: Option<u32>,
    #[serde(rename = "supportedAudioFormatsExtended")]
    pub supported_audio_formats_extended: Option<BTreeMap<String, Vec<u32>>>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AirPlayDevice {
    pub id: String,
    pub name: String,
    pub manufacturer: String,
    pub model: String,
    pub host: String,
    pub port: u16,
    pub device_id: Option<String>,
    pub features: u64,
    pub requires_password: bool,
    pub supports_ptp: bool,
    pub supports_transient_pairing: bool,
    pub volume_control_type: Option<u32>,
}

impl AirPlayDevice {
    pub fn direct(host: &str, port: u16, name: Option<&str>) -> Self {
        let display = name
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(host)
            .to_string();
        Self {
            id: format!("airplay2:{host}:{port}"),
            name: display,
            manufacturer: String::new(),
            model: "AirPlay 2 Receiver".to_string(),
            host: host.to_string(),
            port,
            device_id: None,
            features: 0x0801_c340_445f_8a00,
            requires_password: false,
            supports_ptp: true,
            supports_transient_pairing: true,
            volume_control_type: None,
        }
    }

    pub fn to_cast_device(&self) -> CastDevice {
        CastDevice {
            id: self.id.clone(),
            protocol: CastProtocol::AirPlay2,
            name: self.name.clone(),
            manufacturer: self.manufacturer.clone(),
            model: self.model.clone(),
            host: self.host.clone(),
            port: self.port,
            capabilities: DeviceCapabilities {
                can_seek: true,
                can_pause: true,
                can_set_volume: true,
                can_mute: true,
                can_next_uri: false,
                codecs: vec![
                    "aac".into(),
                    "alac".into(),
                    "flac".into(),
                    "mp3".into(),
                    "ogg".into(),
                    "wav".into(),
                ],
            },
        }
    }
}

pub fn parse_airplay_features_u64(raw: &str) -> Option<u64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some((lo_s, hi_s)) = trimmed.split_once(',') {
        let lo = parse_hex_or_dec_u32(lo_s)?;
        let hi = parse_hex_or_dec_u32(hi_s)?;
        return Some(((hi as u64) << 32) | (lo as u64));
    }
    let clean = trimmed
        .strip_prefix("0x")
        .or_else(|| trimmed.strip_prefix("0X"));
    if let Some(hex) = clean {
        u64::from_str_radix(hex, 16).ok()
    } else {
        trimmed.parse::<u64>().ok()
    }
}

fn parse_hex_or_dec_u32(raw: &str) -> Option<u32> {
    let trimmed = raw.trim();
    if let Some(hex) = trimmed
        .strip_prefix("0x")
        .or_else(|| trimmed.strip_prefix("0X"))
    {
        u32::from_str_radix(hex, 16).ok()
    } else {
        trimmed.parse::<u32>().ok()
    }
}

pub fn summarize_airplay_features(mask: u64) -> Vec<String> {
    const KNOWN_BITS: &[(u8, &str)] = &[
        (9, "audio"),
        (10, "audio_redundant"),
        (11, "fairplay_sapv25"),
        (12, "metadata_artwork"),
        (13, "metadata_progress"),
        (14, "metadata_text"),
        (16, "audio_aac_lc"),
        (17, "audio_aac_eld"),
        (18, "audio_aes_128"),
        (19, "audio_alac"),
        (20, "audio_pcm"),
        (23, "mfi_auth_supported"),
        (26, "audio_unencrypted_allowed"),
        (27, "legacy_pairing"),
        (30, "unified_media_control"),
        (38, "coreutils_pairing_auth"),
        (40, "buffered_audio"),
        (41, "ptp_clock"),
        (46, "homekit_pairing"),
        (48, "transient_pairing"),
        (51, "unified_sender_info"),
    ];
    let mut flags = Vec::new();
    for &(bit, label) in KNOWN_BITS {
        if (mask >> bit) & 1 == 1 {
            flags.push(format!("bit{bit}:{label}"));
        }
    }
    flags
}

pub async fn probe_airplay_devices(
    bind_ip: Option<Ipv4Addr>,
    timeout: Duration,
) -> Result<Vec<AirPlayProbeDevice>, String> {
    let daemon =
        ServiceDaemon::new().map_err(|err| format!("failed to start mDNS daemon: {err}"))?;
    if let Some(ip) = bind_ip {
        let _ = daemon.disable_interface(IfKind::All);
        if let Err(err) = daemon.enable_interface(IpAddr::V4(ip)) {
            tracing::debug!("unable to pin mDNS interface {ip}: {err}");
        }
    }

    let airplay_rx = daemon
        .browse(AIRPLAY_SERVICE_TYPE)
        .map_err(|err| format!("failed to browse {AIRPLAY_SERVICE_TYPE}: {err}"))?;
    let raop_rx = daemon
        .browse(RAOP_SERVICE_TYPE)
        .map_err(|err| format!("failed to browse {RAOP_SERVICE_TYPE}: {err}"))?;

    let mut found: BTreeMap<(String, String), AirPlayProbeDevice> = BTreeMap::new();
    let deadline = Instant::now() + timeout.max(Duration::from_millis(250));

    loop {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        let remaining = deadline - now;
        tokio::select! {
            _ = tokio::time::sleep(remaining) => break,
            ev = airplay_rx.recv_async() => {
                if let Ok(ServiceEvent::ServiceResolved(info)) = ev {
                    let dev = build_probe_record(AIRPLAY_SERVICE_TYPE, info);
                    found.insert((dev.service_type.clone(), dev.fullname.clone()), dev);
                }
            }
            ev = raop_rx.recv_async() => {
                if let Ok(ServiceEvent::ServiceResolved(info)) = ev {
                    let dev = build_probe_record(RAOP_SERVICE_TYPE, info);
                    found.insert((dev.service_type.clone(), dev.fullname.clone()), dev);
                }
            }
        }
    }

    let _ = daemon.stop_browse(AIRPLAY_SERVICE_TYPE);
    let _ = daemon.stop_browse(RAOP_SERVICE_TYPE);
    if let Ok(status_rx) = daemon.shutdown() {
        let _ = tokio::time::timeout(Duration::from_millis(750), status_rx.recv_async()).await;
    }

    let mut out: Vec<AirPlayProbeDevice> = found.into_values().collect();
    out.sort_by(|a, b| {
        a.instance_name
            .to_lowercase()
            .cmp(&b.instance_name.to_lowercase())
            .then_with(|| a.service_type.cmp(&b.service_type))
            .then_with(|| a.port.cmp(&b.port))
    });
    Ok(out)
}

pub async fn discover_airplay_devices(
    bind_ip: Option<Ipv4Addr>,
    timeout: Duration,
) -> Result<Vec<AirPlayDevice>, AirPlayError> {
    let records = probe_airplay_devices(bind_ip, timeout)
        .await
        .map_err(AirPlayError::Discovery)?;

    let mut by_endpoint: HashMap<(String, u16), AirPlayProbeDevice> = HashMap::new();
    for rec in records {
        let Some(host) = rec.ipv4.first().cloned() else {
            continue;
        };
        let key = (host, rec.port);
        let replace = match by_endpoint.get(&key) {
            None => true,
            Some(existing) => {
                existing.service_type != AIRPLAY_SERVICE_TYPE
                    && rec.service_type == AIRPLAY_SERVICE_TYPE
            }
        };
        if replace {
            by_endpoint.insert(key, rec);
        }
    }

    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_millis(800))
        .timeout(Duration::from_millis(1200))
        .build()?;

    let mut out = Vec::new();
    for ((host, port), rec) in by_endpoint {
        let mask = rec
            .features_raw
            .as_deref()
            .and_then(parse_airplay_features_u64)
            .unwrap_or(0);
        let supports_transient_pairing =
            ((mask >> 48) & 1 == 1) || rec.requires_password == Some(false);
        let supports_ptp = ((mask >> 41) & 1 == 1) || ((mask >> 40) & 1 == 1);
        let requires_password = rec.requires_password.unwrap_or(false);

        let info = fetch_device_info(&http, &host, port).await.ok();
        let name = info
            .as_ref()
            .and_then(|i| i.name.clone())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| rec.instance_name.clone());
        let manufacturer = info
            .as_ref()
            .and_then(|i| i.manufacturer.clone())
            .or_else(|| lookup_txt(&rec.txt, &["manufacturer"]))
            .unwrap_or_default();
        let model = info
            .as_ref()
            .and_then(|i| i.model.clone())
            .or_else(|| rec.model.clone())
            .unwrap_or_else(|| "AirPlay".to_string());
        let device_id = info
            .as_ref()
            .and_then(|i| i.device_id.clone())
            .or_else(|| rec.device_id.clone());
        let merged_features = info
            .as_ref()
            .and_then(|i| i.features)
            .filter(|_| mask == 0)
            .unwrap_or(mask);
        let volume_control_type = info.as_ref().and_then(|i| i.volume_control_type);

        let canonical_id = device_id
            .as_deref()
            .map(|d| d.trim().to_ascii_lowercase())
            .filter(|d| !d.is_empty())
            .map(|d| format!("airplay2:{d}"))
            .unwrap_or_else(|| format!("airplay2:{host}:{port}"));

        // Keep only receivers capable of AirPlay 2 transient pairing / PTP or modern buffered audio.
        if (merged_features >> 48) & 1 == 0 && (merged_features >> 41) & 1 == 0 {
            tracing::debug!(
                name = %name,
                host = %host,
                port = port,
                features = format!("0x{merged_features:x}"),
                "skipping legacy RAOP-only target without AirPlay 2 flags"
            );
            continue;
        }

        out.push(AirPlayDevice {
            id: canonical_id,
            name,
            manufacturer,
            model,
            host,
            port,
            device_id,
            features: merged_features,
            requires_password,
            supports_ptp,
            supports_transient_pairing,
            volume_control_type,
        });
    }

    out.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.host.cmp(&b.host))
            .then_with(|| a.port.cmp(&b.port))
    });
    Ok(out)
}

pub async fn fetch_device_info(
    http: &reqwest::Client,
    host: &str,
    port: u16,
) -> Result<AirPlayInfoResponse, AirPlayError> {
    let url = format!("http://{host}:{port}/info");
    let resp = http.get(url).send().await?.error_for_status()?;
    let bytes = resp.bytes().await?;
    plist::from_bytes(&bytes).map_err(|err| AirPlayError::Plist(err.to_string()))
}

pub fn detect_local_ipv4_for_target(dest_ip: Ipv4Addr, port: u16) -> Option<Ipv4Addr> {
    let sock = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    sock.connect(SocketAddr::new(IpAddr::V4(dest_ip), port))
        .ok()?;
    match sock.local_addr().ok()?.ip() {
        IpAddr::V4(v4) if !v4.is_unspecified() => Some(v4),
        _ => None,
    }
}

fn build_probe_record(service_type: &str, info: mdns_sd::ServiceInfo) -> AirPlayProbeDevice {
    let fullname = info.get_fullname().to_string();
    let instance_name = clean_instance_name(&fullname, service_type);
    let hostname = info.get_hostname().trim_end_matches('.').to_string();
    let port = info.get_port();
    let mut ipv4: Vec<String> = info
        .get_addresses_v4()
        .into_iter()
        .map(|ip| ip.to_string())
        .collect();
    ipv4.sort();
    ipv4.dedup();

    let props = info.get_properties().clone().into_property_map_str();
    let txt: BTreeMap<String, String> = props.into_iter().collect();

    let features_raw = lookup_txt(&txt, &["features", "ft"]);
    let parsed_features = features_raw.as_deref().and_then(parse_airplay_features_u64);
    let features_hex = parsed_features.map(|m| format!("0x{m:016x}"));
    let feature_flags = parsed_features
        .map(summarize_airplay_features)
        .unwrap_or_default();

    let pw = lookup_txt(&txt, &["pw"])
        .map(|v| matches!(v.trim().to_ascii_lowercase().as_str(), "true" | "1" | "yes"));

    AirPlayProbeDevice {
        service_type: service_type.to_string(),
        instance_name,
        fullname,
        hostname,
        ipv4,
        port,
        model: lookup_txt(&txt, &["model", "am"]),
        device_id: lookup_txt(&txt, &["deviceid"]),
        features_raw,
        features_hex,
        feature_flags,
        flags: lookup_txt(&txt, &["flags", "sf"]),
        pk: lookup_txt(&txt, &["pk"]),
        requires_password: pw,
        srcvers: lookup_txt(&txt, &["srcvers", "vs"]),
        protovers: lookup_txt(&txt, &["protovers", "pv"]),
        codecs: lookup_txt(&txt, &["cn"]),
        encryption_types: lookup_txt(&txt, &["et"]),
        transport: lookup_txt(&txt, &["tp"]),
        txt,
    }
}

fn lookup_txt(txt: &BTreeMap<String, String>, keys: &[&str]) -> Option<String> {
    for want in keys {
        for (k, v) in txt {
            if k.eq_ignore_ascii_case(want) {
                return Some(v.clone());
            }
        }
    }
    None
}

pub fn clean_instance_name(fullname: &str, service_type: &str) -> String {
    let suffix = format!(".{service_type}");
    let base = fullname.strip_suffix(&suffix).unwrap_or(fullname);
    if let Some((_, friendly)) = base.split_once('@') {
        if !friendly.trim().is_empty() {
            return friendly.trim().to_string();
        }
    }
    base.trim().to_string()
}

use std::collections::BTreeMap;
use std::net::{IpAddr, Ipv4Addr};
use std::time::Duration;

use mdns_sd::{IfKind, ServiceDaemon, ServiceEvent};
use serde::Serialize;
use tokio::time::Instant;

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

fn clean_instance_name(fullname: &str, service_type: &str) -> String {
    let suffix = format!(".{service_type}");
    let base = fullname.strip_suffix(&suffix).unwrap_or(fullname);
    // RAOP instances typically look like "AABBCCDDEEFF@Living Room Speaker"
    if let Some((_, friendly)) = base.split_once('@') {
        if !friendly.trim().is_empty() {
            return friendly.trim().to_string();
        }
    }
    base.trim().to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_split_airplay2_feature_masks_and_names() {
        let mask = parse_airplay_features_u64("0x445F8A00,0x1C340").unwrap();
        assert_eq!(mask, 0x0001_C340_445F_8A00);
        let flags = summarize_airplay_features(mask);
        assert!(flags.iter().any(|f| f == "bit9:audio"));
        assert!(flags.iter().any(|f| f == "bit48:transient_pairing"));

        assert_eq!(
            clean_instance_name(
                "001122334455@Edifier S260._raop._tcp.local.",
                RAOP_SERVICE_TYPE
            ),
            "Edifier S260"
        );
    }
}

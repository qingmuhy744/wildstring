use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::time::Duration;

use socket2::{Domain, Protocol, Socket, Type};
use tokio::net::UdpSocket;
use tokio::time::{Instant, MissedTickBehavior};
use url::Url;

use crate::DlnaError;

pub const SSDP_MULTICAST_ADDR: Ipv4Addr = Ipv4Addr::new(239, 255, 255, 250);
pub const SSDP_PORT: u16 = 1900;
pub const ST_MEDIA_RENDERER: &str = "urn:schemas-upnp-org:device:MediaRenderer:1";
pub const ST_AV_TRANSPORT: &str = "urn:schemas-upnp-org:service:AVTransport:1";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SsdpAnnouncement {
    pub location: Url,
    pub usn: String,
    pub st: String,
    pub server: String,
    pub cache_control: Option<String>,
    pub source_ip: Ipv4Addr,
}

pub fn build_msearch_packet(st: &str, mx_secs: u8) -> String {
    let mx = mx_secs.clamp(1, 5);
    format!(
        "M-SEARCH * HTTP/1.1\r\n\
         HOST: {SSDP_MULTICAST_ADDR}:{SSDP_PORT}\r\n\
         MAN: \"ssdp:discover\"\r\n\
         MX: {mx}\r\n\
         ST: {st}\r\n\
         USER-AGENT: WildString-Cast/{} UPnP/1.1\r\n\
         \r\n",
        env!("CARGO_PKG_VERSION")
    )
}

pub fn parse_ssdp_response(raw: &str, source_ip: Ipv4Addr) -> Option<SsdpAnnouncement> {
    let mut lines = raw.split("\r\n");
    let first_line = lines.next().or_else(|| raw.lines().next())?.trim();
    if !(first_line.starts_with("HTTP/1.") && first_line.contains("200")
        || first_line.starts_with("NOTIFY *"))
    {
        return None;
    }

    let mut headers: HashMap<String, String> = HashMap::new();
    for line in raw.lines().skip(1) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Some((name, val)) = trimmed.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), val.trim().to_string());
        }
    }

    let raw_location = headers.get("location")?.trim();
    let location = Url::parse(raw_location).ok()?;
    if !matches!(location.scheme(), "http" | "https") || location.host_str().is_none() {
        return None;
    }

    let usn = headers.get("usn").cloned().unwrap_or_default();
    let st = headers
        .get("st")
        .or_else(|| headers.get("nt"))
        .cloned()
        .unwrap_or_default();
    let server = headers.get("server").cloned().unwrap_or_default();
    let cache_control = headers.get("cache-control").cloned();

    Some(SsdpAnnouncement {
        location,
        usn,
        st,
        server,
        cache_control,
        source_ip,
    })
}

fn discovery_probes(mx_secs: u8) -> [String; 4] {
    [
        ST_MEDIA_RENDERER,
        ST_AV_TRANSPORT,
        "upnp:rootdevice",
        "ssdp:all",
    ]
    .map(|target| build_msearch_packet(target, mx_secs))
}

pub async fn discover_ssdp(
    bind_ip: Ipv4Addr,
    timeout: Duration,
) -> Result<Vec<SsdpAnnouncement>, DlnaError> {
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    sock.set_multicast_if_v4(&bind_ip)?;
    sock.set_multicast_ttl_v4(2)?;
    sock.set_nonblocking(true)?;
    let local_addr = SocketAddrV4::new(bind_ip, 0);
    sock.bind(&local_addr.into())?;

    let std_sock: std::net::UdpSocket = sock.into();
    let udp = UdpSocket::from_std(std_sock)?;
    let mcast_target = SocketAddr::V4(SocketAddrV4::new(SSDP_MULTICAST_ADDR, SSDP_PORT));

    let mx_secs = timeout.as_secs().clamp(1, 5) as u8;
    let probes = discovery_probes(mx_secs);
    for probe in &probes {
        udp.send_to(probe.as_bytes(), mcast_target).await?;
    }

    let mut by_location: HashMap<String, SsdpAnnouncement> = HashMap::new();
    let start = Instant::now();
    let effective_timeout = timeout.max(Duration::from_millis(200));
    let deadline = start + effective_timeout;

    let mut second_burst_sent = effective_timeout < Duration::from_millis(500);
    let mut burst_timer = tokio::time::interval(Duration::from_millis(250));
    burst_timer.set_missed_tick_behavior(MissedTickBehavior::Delay);
    burst_timer.tick().await;

    let mut buf = vec![0u8; 8192];
    loop {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        let remaining = deadline - now;
        tokio::select! {
            _ = tokio::time::sleep(remaining) => break,
            _ = burst_timer.tick(), if !second_burst_sent => {
                second_burst_sent = true;
                for probe in &probes {
                    let _ = udp.send_to(probe.as_bytes(), mcast_target).await;
                }
            }
            recv_res = udp.recv_from(&mut buf) => {
                match recv_res {
                    Ok((len, peer)) => {
                        let source_ip = match peer {
                            SocketAddr::V4(v4) => *v4.ip(),
                            SocketAddr::V6(_) => bind_ip,
                        };
                        let text = String::from_utf8_lossy(&buf[..len]);
                        if let Some(ann) = parse_ssdp_response(&text, source_ip) {
                            by_location
                                .entry(ann.location.as_str().to_string())
                                .or_insert(ann);
                        }
                    }
                    Err(err) => {
                        return Err(DlnaError::Io(err));
                    }
                }
            }
        }
    }

    let mut out: Vec<SsdpAnnouncement> = by_location.into_values().collect();
    out.sort_by(|a, b| a.location.as_str().cmp(b.location.as_str()));
    Ok(out)
}

#[test]
fn discovery_includes_renderer_service_and_broad_probes() {
    let packets = discovery_probes(2);
    for target in [
        ST_MEDIA_RENDERER,
        ST_AV_TRANSPORT,
        "upnp:rootdevice",
        "ssdp:all",
    ] {
        assert!(packets
            .iter()
            .any(|packet| packet.contains(&format!("\r\nST: {target}\r\n"))));
    }
}

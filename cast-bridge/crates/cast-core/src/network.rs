use std::net::Ipv4Addr;
use std::path::Path;

use if_addrs::{get_if_addrs, IfAddr};

use crate::CastError;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LanInterface {
    pub name: String,
    pub ip: Ipv4Addr,
    pub netmask: Ipv4Addr,
}

pub fn list_ipv4_interfaces() -> Result<Vec<LanInterface>, CastError> {
    let addrs = get_if_addrs()
        .map_err(|err| CastError::Network(format!("failed to enumerate interfaces: {err}")))?;
    let mut out = Vec::new();
    for iface in addrs {
        if let IfAddr::V4(v4) = iface.addr {
            if v4.ip.is_loopback() || v4.ip.is_unspecified() {
                continue;
            }
            out.push(LanInterface {
                name: iface.name,
                ip: v4.ip,
                netmask: v4.netmask,
            });
        }
    }
    Ok(out)
}

pub fn select_lan_interface(
    interfaces: &[LanInterface],
    preferred: Option<&str>,
) -> Result<LanInterface, CastError> {
    if let Some(wanted) = preferred.map(str::trim).filter(|s| !s.is_empty()) {
        return interfaces
            .iter()
            .find(|iface| iface.name == wanted)
            .cloned()
            .ok_or_else(|| {
                let names = interfaces
                    .iter()
                    .map(|i| format!("{} ({})", i.name, i.ip))
                    .collect::<Vec<_>>()
                    .join(", ");
                CastError::Network(format!(
                    "interface '{wanted}' not found with a usable IPv4 address (available: {names})"
                ))
            });
    }

    interfaces
        .iter()
        .max_by_key(|iface| interface_priority(iface))
        .cloned()
        .ok_or_else(|| CastError::Network("no non-loopback IPv4 LAN interface detected".into()))
}

pub fn resolve_lan_interface(preferred: Option<&str>) -> Result<LanInterface, CastError> {
    let interfaces = list_ipv4_interfaces()?;
    select_lan_interface(&interfaces, preferred)
}

fn interface_priority(iface: &LanInterface) -> (u8, u8, u8, String) {
    let name = iface.name.as_str();
    let virtual_penalty = u8::from(!is_virtual_interface_name(name));
    let bridge_bonus = u8::from(name == "br-lan");
    let rfc1918_bonus = u8::from(is_rfc1918(iface.ip) && !iface.ip.is_link_local());
    (
        virtual_penalty,
        rfc1918_bonus,
        bridge_bonus,
        iface.name.clone(),
    )
}

fn is_virtual_interface_name(name: &str) -> bool {
    const PREFIXES: &[&str] = &[
        "docker",
        "veth",
        "virbr",
        "tailscale",
        "wg",
        "tun",
        "utun",
        "vpn",
        "tap",
        "zt",
        "cni",
        "flannel",
        "kube",
    ];
    if name == "br-lan" {
        return false;
    }
    name.starts_with("br-") || PREFIXES.iter().any(|p| name.starts_with(p))
}

fn is_rfc1918(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 10 || (a == 172 && (16..=31).contains(&b)) || (a == 192 && b == 168)
}

/// Returns `Some(fs_type)` matched from Linux `/proc/mounts` (or `None` on non-Linux).
pub fn mount_fs_type_for_path(path: &Path) -> Option<String> {
    let content = std::fs::read_to_string("/proc/mounts").ok()?;
    let target = existing_ancestor(path);
    parse_mount_fs_type(&content, &target)
}

pub fn parse_mount_fs_type(mounts_content: &str, target: &Path) -> Option<String> {
    let mut best: Option<(usize, String)> = None;
    for line in mounts_content.lines() {
        let mut parts = line.split_whitespace();
        let _dev = parts.next();
        let mount_point = parts.next();
        let fs_type = parts.next();
        let (Some(raw_mp), Some(fs)) = (mount_point, fs_type) else {
            continue;
        };
        let decoded_mp = unescape_octal(raw_mp);
        let mp = Path::new(&decoded_mp);
        if target.starts_with(mp) {
            let depth = mp.components().count();
            if best
                .as_ref()
                .is_none_or(|(best_depth, _)| depth >= *best_depth)
            {
                best = Some((depth, fs.to_string()));
            }
        }
    }
    best.map(|(_, fs)| fs)
}

pub fn is_ephemeral_fs_type(fs_type: &str) -> bool {
    matches!(fs_type, "tmpfs" | "ramfs")
}

fn existing_ancestor(path: &Path) -> std::path::PathBuf {
    let mut cur = path.to_path_buf();
    loop {
        if cur.exists() {
            return std::fs::canonicalize(&cur).unwrap_or(cur);
        }
        if !cur.pop() {
            return path.to_path_buf();
        }
    }
}

fn unescape_octal(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\\' && i + 3 < bytes.len() {
            if let Ok(oct) = std::str::from_utf8(&bytes[i + 1..i + 4]) {
                if let Ok(val) = u8::from_str_radix(oct, 8) {
                    out.push(val as char);
                    i += 4;
                    continue;
                }
            }
        }
        out.push(bytes[i] as char);
        i += 1;
    }
    out
}

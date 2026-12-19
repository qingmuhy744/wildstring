mod airplay_probe;
mod diag;

use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use cast_airplay2::audio::{AudioSource, TrackMetadata};
use cast_airplay2::{
    discover_airplay_devices, AirPlayDevice, AirPlayPlaybackController, AirPlaySender,
    NativeAirPlaySender, StartTrackRequest,
};
use cast_core::config::{default_config_path, DEFAULT_CACHE_DIR, DEFAULT_MAX_CACHE_MB};
use cast_core::{
    ensure_rustls_provider, is_ephemeral_fs_type, list_ipv4_interfaces, mount_fs_type_for_path,
    protocol::CastProtocol, redact_token, resolve_lan_interface, run_ws_loop, BoundedAudioCache,
    CacheMode, CastDevice, CommandAction, CommandHandler, Config, LanInterface, LanProxy,
    NodeMessage, ProxySession, ServerCommand, WildStringClient, WsClientOptions,
};
use cast_dlna::{
    discover_dlna_devices, dlna_features_for_mime, fetch_device_description, DidlMetadata,
    DlnaClient, DlnaDevice, DlnaPlaybackController,
};
use clap::{Parser, Subcommand, ValueEnum};
use serde::Serialize;
use socket2::{Domain, Protocol, Socket, Type};
use tokio::sync::watch;
use tokio::time::{Instant, MissedTickBehavior};
use tracing_subscriber::EnvFilter;
use url::Url;

use airplay_probe::{probe_airplay_devices, AirPlayProbeDevice};

#[derive(Debug, Parser)]
#[command(
    name = "wildstring-cast",
    version,
    about = "Lightweight LAN DLNA & AirPlay 2 edge bridge for WildString"
)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Debug, Clone, Copy, ValueEnum)]
enum CliCacheMode {
    Memory,
    #[value(name = "temp_dir", alias = "temp-dir")]
    TempDir,
}

impl From<CliCacheMode> for CacheMode {
    fn from(value: CliCacheMode) -> Self {
        match value {
            CliCacheMode::Memory => Self::Memory,
            CliCacheMode::TempDir => Self::TempDir,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, ValueEnum)]
pub(crate) enum CliProtocol {
    Auto,
    Dlna,
    #[value(name = "airplay2", alias = "airplay")]
    Airplay2,
}

#[derive(Debug, Subcommand)]
enum Commands {
    /// Print version and runtime capability metadata
    Version,
    /// Discover DLNA MediaRenderer and AirPlay 2 / RAOP speakers on the LAN
    Discover {
        /// Explicit LAN interface name (e.g. br-lan, eth0, wlan0)
        #[arg(long)]
        interface: Option<String>,
        /// Discovery wait timeout in seconds
        #[arg(long, default_value_t = 4)]
        timeout: u64,
        /// Output machine-readable JSON
        #[arg(long)]
        json: bool,
        /// Only probe DLNA devices
        #[arg(long)]
        dlna_only: bool,
        /// Only probe AirPlay 2 / RAOP mDNS advertisements
        #[arg(long)]
        airplay_only: bool,
    },
    /// Run interface, multicast, cache mount, and server connectivity checks
    Doctor {
        /// Path to wildstring-cast TOML config
        #[arg(long)]
        config: Option<PathBuf>,
        /// Explicit LAN interface name override
        #[arg(long)]
        interface: Option<String>,
        /// Cache directory override to inspect
        #[arg(long)]
        cache_dir: Option<PathBuf>,
        /// Output machine-readable JSON
        #[arg(long)]
        json: bool,
    },
    /// Save node pairing configuration (0600 permissions)
    Pair {
        #[arg(long)]
        server: String,
        #[arg(long)]
        token: String,
        #[arg(long)]
        name: String,
        #[arg(long)]
        interface: Option<String>,
        #[arg(long, default_value_t = 0)]
        listen_port: u16,
        #[arg(long, value_enum, default_value_t = CliCacheMode::TempDir)]
        cache_mode: CliCacheMode,
        #[arg(long, default_value = DEFAULT_CACHE_DIR)]
        cache_dir: PathBuf,
        #[arg(long, default_value_t = DEFAULT_MAX_CACHE_MB)]
        max_cache_mb: usize,
        #[arg(long)]
        allow_persistent_cache: bool,
        /// Path to write the wildstring-cast TOML config
        #[arg(long, alias = "output")]
        config: Option<PathBuf>,
        /// Skip upstream /health/ready verification
        #[arg(long)]
        skip_check: bool,
    },
    /// Directly play a local audio file or HTTP URL to a DLNA or AirPlay 2 speaker
    PlayUrl {
        /// Substring match of speaker name, IP host, or device ID
        #[arg(long)]
        device: Option<String>,
        /// Explicit UPnP device description XML URL (skips SSDP when provided)
        #[arg(long)]
        location: Option<Url>,
        /// Explicit AirPlay 2 receiver host[:port] (default port 7000)
        #[arg(long)]
        airplay: Option<String>,
        /// Protocol preference when discovering by --device
        #[arg(long, value_enum, default_value_t = CliProtocol::Auto)]
        protocol: CliProtocol,
        /// Optional initial speaker volume (0..=100)
        #[arg(long)]
        volume: Option<u8>,
        /// Audio source: local file path or http(s):// audio URL
        #[arg(long)]
        url: String,
        #[arg(long, default_value = "WildString Test Audio")]
        title: String,
        #[arg(long, default_value = "WildString")]
        artist: String,
        #[arg(long, default_value = "Phase 0 Smoke")]
        album: String,
        /// Optional MIME type override (e.g. audio/flac, audio/mpeg)
        #[arg(long)]
        mime: Option<String>,
        #[arg(long)]
        interface: Option<String>,
        #[arg(long, default_value_t = 4)]
        timeout: u64,
        /// Seconds to monitor playback status
        #[arg(long, default_value_t = 20)]
        wait: u64,
    },
    /// Inspect speaker protocol details and optionally run control / format matrix diagnostics
    Diag {
        /// Substring match of speaker name, IP host, or device ID
        #[arg(long)]
        device: Option<String>,
        /// Explicit UPnP device description XML URL (skips SSDP when provided)
        #[arg(long)]
        location: Option<Url>,
        /// Explicit AirPlay 2 receiver host[:port] (default port 7000)
        #[arg(long)]
        airplay: Option<String>,
        /// Protocol preference when discovering by --device
        #[arg(long, value_enum, default_value_t = CliProtocol::Auto)]
        protocol: CliProtocol,
        /// LAN interface name (e.g. br-lan, en0)
        #[arg(long)]
        interface: Option<String>,
        /// Discovery timeout in seconds
        #[arg(long, default_value_t = 4)]
        timeout: u64,
        /// Actively probe safe control actions (DLNA Pause/Resume/Seek/SetNextURI, AirPlay handshake/PTP)
        #[arg(long)]
        probe_controls: bool,
        /// Local directory with test audio tracks (uses manifest.json if present)
        #[arg(long)]
        matrix_dir: Option<PathBuf>,
        /// Remote manifest.json URL for downloading and verifying a test audio pack
        #[arg(long)]
        matrix_url: Option<Url>,
        /// Speaker playback volume percentage during matrix test (0..=100)
        #[arg(long, default_value_t = 20)]
        volume: u8,
        /// Seconds to play/monitor each matrix track
        #[arg(long, default_value_t = 8)]
        wait: u64,
        /// Print full diagnostic report as JSON to stdout
        #[arg(long)]
        json: bool,
        /// Save full JSON diagnostic report to a file path
        #[arg(long)]
        output: Option<PathBuf>,
    },
    /// Run the background WebSocket bridge daemon
    Run {
        #[arg(long)]
        config: Option<PathBuf>,
        #[arg(long)]
        interface: Option<String>,
        #[arg(long)]
        listen_port: Option<u16>,
        #[arg(long)]
        cache_dir: Option<PathBuf>,
        #[arg(long)]
        max_cache_mb: Option<usize>,
        #[arg(long, value_enum)]
        cache_mode: Option<CliCacheMode>,
        #[arg(long)]
        allow_persistent_cache: bool,
        #[arg(long, default_value_t = 60)]
        discover_interval_secs: u64,
    },
}

#[derive(Debug, Serialize)]
struct DlnaProbeReport {
    id: String,
    friendly_name: String,
    manufacturer: String,
    model_name: String,
    host: String,
    port: u16,
    location: String,
    av_transport_control_url: String,
    rendering_control_url: Option<String>,
    connection_manager_url: Option<String>,
    codecs: Vec<String>,
    can_seek: bool,
    can_pause: bool,
    can_set_volume: bool,
    can_next_uri: bool,
    protocol_info_sink: Option<String>,
}

impl From<&DlnaDevice> for DlnaProbeReport {
    fn from(dev: &DlnaDevice) -> Self {
        let cast = dev.to_cast_device();
        Self {
            id: cast.id,
            friendly_name: dev.friendly_name.clone(),
            manufacturer: dev.manufacturer.clone(),
            model_name: dev.model_name.clone(),
            host: dev.host.clone(),
            port: dev.port,
            location: dev.location.to_string(),
            av_transport_control_url: dev.av_transport_control_url.to_string(),
            rendering_control_url: dev.rendering_control_url.as_ref().map(ToString::to_string),
            connection_manager_url: dev.connection_manager_url.as_ref().map(ToString::to_string),
            codecs: dev.supported_codecs.clone(),
            can_seek: dev.capabilities.can_seek,
            can_pause: dev.capabilities.can_pause,
            can_set_volume: dev.capabilities.can_set_volume,
            can_next_uri: dev.capabilities.can_next_uri,
            protocol_info_sink: dev.protocol_info_sink.clone(),
        }
    }
}

#[derive(Debug, Serialize)]
struct DiscoverReport {
    interface: String,
    lan_ip: String,
    dlna_devices: Vec<DlnaProbeReport>,
    airplay_devices: Vec<AirPlayProbeDevice>,
}

#[derive(Debug, Serialize)]
struct DoctorCheck {
    name: String,
    status: String,
    detail: String,
}

#[derive(Debug, Serialize)]
struct DoctorReport {
    ok: bool,
    checks: Vec<DoctorCheck>,
}

struct AppHandler {
    dlna_controller: Arc<DlnaPlaybackController>,
    airplay_controller: Arc<AirPlayPlaybackController>,
    refresh_tx: watch::Sender<()>,
    reports: Arc<cast_core::PlaybackReports>,
}

impl CommandHandler for AppHandler {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
        deadline: Instant,
    ) -> std::pin::Pin<Box<dyn std::future::Future<Output = Result<(), String>> + Send + 'a>> {
        Box::pin(async move {
            if matches!(cmd.action, CommandAction::RefreshDevices) {
                return self
                    .refresh_tx
                    .send(())
                    .map_err(|_| "device discovery stopped".to_string());
            }
            let msgs = if cmd.device_id.starts_with("airplay2:") {
                self.airplay_controller
                    .execute_command_until(cmd, deadline)
                    .await?
            } else {
                self.dlna_controller
                    .execute_command_until(cmd, deadline)
                    .await?
            };
            let mut result = Ok(());
            for msg in msgs {
                if let NodeMessage::PlaybackStateUpdate {
                    state: cast_core::PlaybackState::Playing,
                    device_id,
                    error: Some(error),
                    ..
                } = &msg
                {
                    // Play succeeded even though the requested initial Seek failed.
                    self.dlna_controller.spawn_preload(device_id.clone());
                    result = Err(error.clone());
                }
                self.reports.publish(msg);
            }
            result
        })
    }

    fn after_ack(&self, device_id: &str) {
        if device_id.starts_with("dlna:") {
            self.dlna_controller.spawn_preload(device_id.to_string());
        }
    }
}

#[tokio::main]
async fn main() {
    ensure_rustls_provider();
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    tracing_subscriber::fmt().with_env_filter(filter).init();

    let cli = Cli::parse();
    if let Err(err) = dispatch(cli).await {
        eprintln!("error: {err}");
        std::process::exit(1);
    }
}

async fn dispatch(cli: Cli) -> Result<(), String> {
    match cli.command {
        Commands::Version => {
            println!(
                "wildstring-cast {} ({}/{})",
                env!("CARGO_PKG_VERSION"),
                std::env::consts::OS,
                std::env::consts::ARCH
            );
            Ok(())
        }
        Commands::Discover {
            interface,
            timeout,
            json,
            dlna_only,
            airplay_only,
        } => cmd_discover(interface, timeout, json, dlna_only, airplay_only).await,
        Commands::Doctor {
            config,
            interface,
            cache_dir,
            json,
        } => cmd_doctor(config, interface, cache_dir, json).await,
        Commands::Pair {
            server,
            token,
            name,
            interface,
            listen_port,
            cache_mode,
            cache_dir,
            max_cache_mb,
            allow_persistent_cache,
            config,
            skip_check,
        } => {
            cmd_pair(PairArgs {
                server,
                token,
                name,
                interface,
                listen_port,
                cache_mode,
                cache_dir,
                max_cache_mb,
                allow_persistent_cache,
                config,
                skip_check,
            })
            .await
        }
        Commands::PlayUrl {
            device,
            location,
            airplay,
            protocol,
            volume,
            url,
            title,
            artist,
            album,
            mime,
            interface,
            timeout,
            wait,
        } => {
            cmd_play_url(PlayUrlArgs {
                device,
                location,
                airplay,
                protocol,
                volume,
                url,
                title,
                artist,
                album,
                mime,
                interface,
                timeout,
                wait,
            })
            .await
        }
        Commands::Diag {
            device,
            location,
            airplay,
            protocol,
            interface,
            timeout,
            probe_controls,
            matrix_dir,
            matrix_url,
            volume,
            wait,
            json,
            output,
        } => {
            diag::cmd_diag(diag::DiagArgs {
                device,
                location,
                airplay,
                protocol,
                interface,
                timeout,
                probe_controls,
                matrix_dir,
                matrix_url,
                volume,
                wait,
                json,
                output,
            })
            .await
        }
        Commands::Run {
            config,
            interface,
            listen_port,
            cache_dir,
            max_cache_mb,
            cache_mode,
            allow_persistent_cache,
            discover_interval_secs,
        } => {
            cmd_run(RunArgs {
                config,
                interface,
                listen_port,
                cache_dir,
                max_cache_mb,
                cache_mode,
                allow_persistent_cache,
                discover_interval_secs,
            })
            .await
        }
    }
}

pub(crate) fn select_interface_with_report(
    preferred: Option<&str>,
) -> Result<LanInterface, String> {
    let ifaces = list_ipv4_interfaces().map_err(|e| e.to_string())?;
    let chosen = resolve_lan_interface(preferred).map_err(|e| e.to_string())?;
    if preferred.is_none() && ifaces.len() > 1 {
        tracing::info!(
            selected = %chosen.name,
            ip = %chosen.ip,
            available = ifaces.len(),
            "auto-selected LAN interface (use --interface to override)"
        );
    }
    Ok(chosen)
}

async fn cmd_discover(
    interface: Option<String>,
    timeout_secs: u64,
    json: bool,
    dlna_only: bool,
    airplay_only: bool,
) -> Result<(), String> {
    let iface = select_interface_with_report(interface.as_deref())?;
    let wait = Duration::from_secs(timeout_secs.clamp(1, 30));

    let run_dlna = !airplay_only || dlna_only;
    let run_airplay = !dlna_only || airplay_only;

    let dlna_fut = async {
        if run_dlna {
            discover_dlna_devices(iface.ip, wait)
                .await
                .map_err(|e| e.to_string())
        } else {
            Ok(Vec::new())
        }
    };
    let ap_fut = async {
        if run_airplay {
            probe_airplay_devices(Some(iface.ip), wait).await
        } else {
            Ok(Vec::new())
        }
    };

    let (dlna_res, ap_res) = tokio::join!(dlna_fut, ap_fut);
    let dlna_devices = dlna_res?;
    let airplay_devices = ap_res.unwrap_or_else(|err| {
        tracing::warn!("AirPlay mDNS probe failed: {err}");
        Vec::new()
    });

    if json {
        let report = DiscoverReport {
            interface: iface.name,
            lan_ip: iface.ip.to_string(),
            dlna_devices: dlna_devices.iter().map(DlnaProbeReport::from).collect(),
            airplay_devices,
        };
        println!(
            "{}",
            serde_json::to_string_pretty(&report).map_err(|e| e.to_string())?
        );
        return Ok(());
    }

    println!(
        "LAN Interface: {} ({}) | Probe window: {}s",
        iface.name,
        iface.ip,
        wait.as_secs()
    );
    println!("\n=== DLNA MediaRenderer ({}) ===", dlna_devices.len());
    if dlna_devices.is_empty() {
        println!("  (none discovered)");
    } else {
        for dev in &dlna_devices {
            let codecs = if dev.supported_codecs.is_empty() {
                "unknown".to_string()
            } else {
                dev.supported_codecs.join(",")
            };
            println!(
                "  - {} [{} {}] @ {}:{}  (codecs: {} | seek:{} pause:{} vol:{} next_uri:{})",
                dev.friendly_name,
                dev.manufacturer,
                dev.model_name,
                dev.host,
                dev.port,
                codecs,
                dev.capabilities.can_seek,
                dev.capabilities.can_pause,
                dev.capabilities.can_set_volume,
                dev.capabilities.can_next_uri
            );
            println!("      ID: {}", dev.to_cast_device().id);
            println!("      Location: {}", dev.location);
            println!("      AVTransport: {}", dev.av_transport_control_url);
            if let Some(rc) = &dev.rendering_control_url {
                println!("      RenderingControl: {rc}");
            }
            if let Some(sink) = &dev.protocol_info_sink {
                println!("      Sink ProtocolInfo: {sink}");
            }
        }
    }

    println!(
        "\n=== AirPlay 2 / RAOP mDNS ({}) ===",
        airplay_devices.len()
    );
    if airplay_devices.is_empty() {
        println!("  (none discovered)");
    } else {
        for dev in &airplay_devices {
            println!(
                "  - {} ({}) @ [{}]:{} model={:?}",
                dev.instance_name,
                dev.service_type,
                dev.ipv4.join(", "),
                dev.port,
                dev.model.as_deref().unwrap_or("-")
            );
            if let Some(raw) = &dev.features_raw {
                println!(
                    "      features={} ({}) -> [{}]",
                    raw,
                    dev.features_hex.as_deref().unwrap_or("-"),
                    dev.feature_flags.join(", ")
                );
            }
            println!(
                "      flags={:?} pw={:?} pk={} cn={:?} et={:?} tp={:?}",
                dev.flags.as_deref().unwrap_or("-"),
                dev.requires_password,
                dev.pk.as_deref().map(|_| "present").unwrap_or("none"),
                dev.codecs.as_deref().unwrap_or("-"),
                dev.encryption_types.as_deref().unwrap_or("-"),
                dev.transport.as_deref().unwrap_or("-")
            );
        }
    }
    Ok(())
}

async fn cmd_doctor(
    config_path: Option<PathBuf>,
    interface_override: Option<String>,
    cache_dir_override: Option<PathBuf>,
    json: bool,
) -> Result<(), String> {
    let mut checks = Vec::new();
    let mut all_ok = true;

    let cfg_path = config_path.unwrap_or_else(default_config_path);
    let loaded_cfg = if cfg_path.exists() {
        match Config::load(&cfg_path) {
            Ok(cfg) => {
                let perm_ok = check_unix_secret_mode(&cfg_path);
                checks.push(DoctorCheck {
                    name: "config".into(),
                    status: if perm_ok { "pass" } else { "warn" }.into(),
                    detail: format!(
                        "{} valid (node='{}', token={}, perms_0600={})",
                        cfg_path.display(),
                        cfg.node_name,
                        redact_token(&cfg.token),
                        perm_ok
                    ),
                });
                Some(cfg)
            }
            Err(err) => {
                all_ok = false;
                checks.push(DoctorCheck {
                    name: "config".into(),
                    status: "fail".into(),
                    detail: format!("{}: {err}", cfg_path.display()),
                });
                None
            }
        }
    } else {
        checks.push(DoctorCheck {
            name: "config".into(),
            status: "info".into(),
            detail: format!(
                "not found at {} (pair before running daemon)",
                cfg_path.display()
            ),
        });
        None
    };

    let wanted_iface =
        interface_override.or_else(|| loaded_cfg.as_ref().and_then(|c| c.interface.clone()));
    let selected_iface = match select_interface_with_report(wanted_iface.as_deref()) {
        Ok(iface) => {
            checks.push(DoctorCheck {
                name: "lan_interface".into(),
                status: "pass".into(),
                detail: format!("{} ({})", iface.name, iface.ip),
            });
            Some(iface)
        }
        Err(err) => {
            all_ok = false;
            checks.push(DoctorCheck {
                name: "lan_interface".into(),
                status: "fail".into(),
                detail: err,
            });
            None
        }
    };

    if let Some(iface) = &selected_iface {
        match test_multicast_bind(iface.ip) {
            Ok(()) => checks.push(DoctorCheck {
                name: "ssdp_multicast".into(),
                status: "pass".into(),
                detail: format!("UDP multicast outbound socket bound on {}", iface.ip),
            }),
            Err(err) => {
                all_ok = false;
                checks.push(DoctorCheck {
                    name: "ssdp_multicast".into(),
                    status: "fail".into(),
                    detail: err,
                });
            }
        }

        let listen_port = loaded_cfg.as_ref().map_or(0, |c| c.listen_port);
        match tokio::net::TcpListener::bind(SocketAddr::V4(SocketAddrV4::new(
            iface.ip,
            listen_port,
        )))
        .await
        {
            Ok(listener) => {
                let bound = listener
                    .local_addr()
                    .map(|a| a.to_string())
                    .unwrap_or_default();
                drop(listener);
                checks.push(DoctorCheck {
                    name: "lan_proxy_port".into(),
                    status: "pass".into(),
                    detail: format!("TCP bind ok at {bound}"),
                });
            }
            Err(err) => {
                all_ok = false;
                checks.push(DoctorCheck {
                    name: "lan_proxy_port".into(),
                    status: "fail".into(),
                    detail: format!("cannot bind {}:{listen_port}: {err}", iface.ip),
                });
            }
        }
    }

    let inspect_cache_dir = cache_dir_override
        .or_else(|| loaded_cfg.as_ref().map(|c| c.cache_dir.clone()))
        .unwrap_or_else(|| PathBuf::from(DEFAULT_CACHE_DIR));
    let fs_type = mount_fs_type_for_path(&inspect_cache_dir);
    let cache_dir_str = inspect_cache_dir.to_string_lossy().to_string();
    let on_overlay = cache_dir_str == "/overlay" || cache_dir_str.starts_with("/overlay/");
    if on_overlay {
        all_ok = false;
        checks.push(DoctorCheck {
            name: "cache_mount".into(),
            status: "fail".into(),
            detail: format!("{cache_dir_str} targets /overlay flash; use /tmp or memory"),
        });
    } else if let Some(fs) = &fs_type {
        let eph = is_ephemeral_fs_type(fs);
        checks.push(DoctorCheck {
            name: "cache_mount".into(),
            status: if eph { "pass" } else { "warn" }.into(),
            detail: format!("{cache_dir_str} on fs={fs} (ephemeral={eph})"),
        });
    } else {
        checks.push(DoctorCheck {
            name: "cache_mount".into(),
            status: "info".into(),
            detail: format!("{cache_dir_str} mount type unknown (non-Linux or virtual)"),
        });
    }

    if let Some(cfg) = &loaded_cfg {
        let client =
            WildStringClient::new(&cfg.server_url, &cfg.token).map_err(|e| e.to_string())?;
        match client.health_ready().await {
            Ok(()) => checks.push(DoctorCheck {
                name: "server_health".into(),
                status: "pass".into(),
                detail: format!("{} /health/ready reachable", cfg.server_url),
            }),
            Err(err) => {
                all_ok = false;
                checks.push(DoctorCheck {
                    name: "server_health".into(),
                    status: "fail".into(),
                    detail: err.to_string(),
                });
            }
        }
    }

    if let Some(iface) = &selected_iface {
        let probe_wait = Duration::from_secs(2);
        let dlna_count = discover_dlna_devices(iface.ip, probe_wait)
            .await
            .map(|v| v.len())
            .unwrap_or(0);
        let ap_count = probe_airplay_devices(Some(iface.ip), probe_wait)
            .await
            .map(|v| v.len())
            .unwrap_or(0);
        checks.push(DoctorCheck {
            name: "discovery_smoke".into(),
            status: "info".into(),
            detail: format!(
                "2s scan found {dlna_count} DLNA and {ap_count} AirPlay/RAOP endpoint(s)"
            ),
        });
    }

    if json {
        println!(
            "{}",
            serde_json::to_string_pretty(&DoctorReport { ok: all_ok, checks })
                .map_err(|e| e.to_string())?
        );
    } else {
        for chk in &checks {
            println!(
                "[{:^4}] {:<16} {}",
                chk.status.to_uppercase(),
                chk.name,
                chk.detail
            );
        }
    }

    if all_ok {
        Ok(())
    } else {
        Err("one or more doctor checks failed".into())
    }
}

fn test_multicast_bind(bind_ip: Ipv4Addr) -> Result<(), String> {
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))
        .map_err(|e| format!("UDP socket failed: {e}"))?;
    sock.set_reuse_address(true)
        .map_err(|e| format!("SO_REUSEADDR failed: {e}"))?;
    sock.set_multicast_if_v4(&bind_ip)
        .map_err(|e| format!("IP_MULTICAST_IF({bind_ip}) failed: {e}"))?;
    sock.set_multicast_ttl_v4(2)
        .map_err(|e| format!("IP_MULTICAST_TTL failed: {e}"))?;
    sock.bind(&SocketAddrV4::new(bind_ip, 0).into())
        .map_err(|e| format!("bind({bind_ip}:0) failed: {e}"))?;
    Ok(())
}

#[cfg(unix)]
fn check_unix_secret_mode(path: &Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::fs::metadata(path)
        .map(|m| (m.permissions().mode() & 0o077) == 0)
        .unwrap_or(false)
}

#[cfg(not(unix))]
fn check_unix_secret_mode(_path: &Path) -> bool {
    true
}

struct PairArgs {
    server: String,
    token: String,
    name: String,
    interface: Option<String>,
    listen_port: u16,
    cache_mode: CliCacheMode,
    cache_dir: PathBuf,
    max_cache_mb: usize,
    allow_persistent_cache: bool,
    config: Option<PathBuf>,
    skip_check: bool,
}

async fn cmd_pair(args: PairArgs) -> Result<(), String> {
    if let Some(iface) = args.interface.as_deref() {
        let chosen = resolve_lan_interface(Some(iface)).map_err(|e| e.to_string())?;
        println!("Verified interface: {} ({})", chosen.name, chosen.ip);
    }

    let cfg = Config {
        server_url: args.server,
        token: args.token,
        node_name: args.name,
        interface: args.interface,
        listen_port: args.listen_port,
        cache_mode: args.cache_mode.into(),
        cache_dir: args.cache_dir,
        max_cache_mb: args.max_cache_mb,
        allow_persistent_cache: args.allow_persistent_cache,
    };
    cfg.validate().map_err(|e| e.to_string())?;

    if !args.skip_check {
        let client =
            WildStringClient::new(&cfg.server_url, &cfg.token).map_err(|e| e.to_string())?;
        client.health_ready().await.map_err(|e| e.to_string())?;
        println!("Server /health/ready verified.");
    }

    let out_path = args.config.unwrap_or_else(default_config_path);
    cfg.save(&out_path).map_err(|e| e.to_string())?;
    println!(
        "Saved config to {} (mode 0600, node='{}', token={})",
        out_path.display(),
        cfg.node_name,
        redact_token(&cfg.token)
    );
    Ok(())
}

struct PlayUrlArgs {
    device: Option<String>,
    location: Option<Url>,
    airplay: Option<String>,
    protocol: CliProtocol,
    volume: Option<u8>,
    url: String,
    title: String,
    artist: String,
    album: String,
    mime: Option<String>,
    interface: Option<String>,
    timeout: u64,
    wait: u64,
}

enum PlayTarget {
    Dlna(Box<DlnaDevice>),
    AirPlay(AirPlayDevice),
}

async fn cmd_play_url(args: PlayUrlArgs) -> Result<(), String> {
    let iface = select_interface_with_report(args.interface.as_deref())?;
    let dlna = DlnaClient::new();
    let timeout_dur = Duration::from_secs(args.timeout.clamp(1, 30));

    let target = if let Some(addr_raw) = &args.airplay {
        let (host, port) = parse_host_port(addr_raw, 7000)?;
        PlayTarget::AirPlay(AirPlayDevice::direct(&host, port, Some(&host)))
    } else if let Some(loc) = args.location.clone() {
        let mut dev = fetch_device_description(dlna.http(), &loc)
            .await
            .map_err(|e| e.to_string())?;
        let _ = dlna.probe_capabilities(&mut dev).await;
        PlayTarget::Dlna(Box::new(dev))
    } else {
        let want_dlna = matches!(args.protocol, CliProtocol::Auto | CliProtocol::Dlna);
        let want_ap = matches!(args.protocol, CliProtocol::Auto | CliProtocol::Airplay2);
        let (dlna_res, ap_res) = tokio::join!(
            async {
                if want_dlna {
                    discover_dlna_devices(iface.ip, timeout_dur)
                        .await
                        .unwrap_or_default()
                } else {
                    Vec::new()
                }
            },
            async {
                if want_ap {
                    discover_airplay_devices(Some(iface.ip), timeout_dur)
                        .await
                        .unwrap_or_default()
                } else {
                    Vec::new()
                }
            }
        );

        let mut candidates = Vec::new();
        for d in dlna_res {
            candidates.push(PlayTarget::Dlna(Box::new(d)));
        }
        for d in ap_res {
            candidates.push(PlayTarget::AirPlay(d));
        }
        if candidates.is_empty() {
            return Err(
                "no speakers found (pass --location, --airplay <host[:port]>, or --interface)"
                    .into(),
            );
        }
        match args.device.as_deref() {
            None if candidates.len() == 1 => candidates.into_iter().next().unwrap(),
            None => {
                let names: Vec<String> = candidates.iter().map(play_target_label).collect();
                return Err(format!(
                    "multiple speakers found; specify --device: {}",
                    names.join(", ")
                ));
            }
            Some(query) => {
                let needle = query.trim().to_ascii_lowercase();
                candidates
                    .into_iter()
                    .find(|t| match t {
                        PlayTarget::Dlna(d) => {
                            d.friendly_name.to_ascii_lowercase().contains(&needle)
                                || d.host.to_ascii_lowercase().contains(&needle)
                                || d.udn.to_ascii_lowercase().contains(&needle)
                        }
                        PlayTarget::AirPlay(d) => {
                            d.name.to_ascii_lowercase().contains(&needle)
                                || d.host.to_ascii_lowercase().contains(&needle)
                                || d.id.to_ascii_lowercase().contains(&needle)
                        }
                    })
                    .ok_or_else(|| format!("no discovered speaker matched '{query}'"))?
            }
        }
    };

    match target {
        PlayTarget::Dlna(target_dev) => cmd_play_url_dlna(&dlna, iface, *target_dev, args).await,
        PlayTarget::AirPlay(target_dev) => {
            cmd_play_url_airplay(dlna.http(), target_dev, args).await
        }
    }
}

fn play_target_label(target: &PlayTarget) -> String {
    match target {
        PlayTarget::Dlna(d) => format!("[dlna] {} ({})", d.friendly_name, d.host),
        PlayTarget::AirPlay(d) => format!("[airplay2] {} ({}:{})", d.name, d.host, d.port),
    }
}

pub(crate) fn parse_host_port(raw: &str, default_port: u16) -> Result<(String, u16), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("--airplay target cannot be empty".into());
    }
    if let Some((h, p)) = trimmed.rsplit_once(':') {
        if !h.is_empty() && !h.contains('[') {
            if let Ok(port) = p.parse::<u16>() {
                return Ok((h.to_string(), port));
            }
        }
    }
    Ok((trimmed.to_string(), default_port))
}

async fn cmd_play_url_airplay(
    http: &reqwest::Client,
    target_dev: AirPlayDevice,
    args: PlayUrlArgs,
) -> Result<(), String> {
    let (source, mime_type) = if args.url.starts_with("http://") || args.url.starts_with("https://")
    {
        let resp = http
            .get(&args.url)
            .send()
            .await
            .map_err(|e| format!("failed to fetch source URL: {e}"))?
            .error_for_status()
            .map_err(|e| format!("source URL returned HTTP error: {e}"))?;
        let detected = args.mime.clone().unwrap_or_else(|| {
            resp.headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.split(';').next().unwrap_or(s).trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| infer_mime_from_path(&args.url))
        });
        let data = resp
            .bytes()
            .await
            .map_err(|e| format!("failed to buffer source URL: {e}"))?;
        (AudioSource::Memory(data.to_vec()), Some(detected))
    } else {
        let path = PathBuf::from(&args.url);
        let detected = args
            .mime
            .clone()
            .unwrap_or_else(|| infer_mime_from_path(&args.url));
        (AudioSource::File(path), Some(detected))
    };

    let vol_pct = args.volume.unwrap_or(25).min(100);
    let sender = NativeAirPlaySender::new();
    println!(
        "Casting to '{}' ({}:{}) via pure-Rust AirPlay 2 (volume={}%)",
        target_dev.name, target_dev.host, target_dev.port, vol_pct
    );
    sender
        .start_track(StartTrackRequest {
            device: target_dev.clone(),
            source,
            mime_type,
            metadata: TrackMetadata {
                title: args.title,
                artist: args.artist,
                album: args.album,
                duration_ms: None,
            },
            start_position_ms: 0,
            volume: (vol_pct as f32) / 100.0,
            muted: false,
        })
        .await
        .map_err(|e| e.to_string())?;
    println!(
        "AirPlay 2 streaming started. Monitoring for up to {}s (Ctrl-C to stop)...",
        args.wait
    );

    let deadline = tokio::time::Instant::now() + Duration::from_secs(args.wait);
    loop {
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                println!("\nInterrupted; stopping AirPlay 2...");
                break;
            }
            _ = tokio::time::sleep(Duration::from_secs(1)) => {
                if let Some(st) = sender.status(&target_dev.id).await {
                    println!(
                        "  state={:?} pos_ms={} duration_ms={:?} eof={} error={:?}",
                        st.state, st.position_ms, st.duration_ms, st.eof_reached, st.error
                    );
                    if st.eof_reached || st.error.is_some() {
                        break;
                    }
                }
                if tokio::time::Instant::now() >= deadline {
                    break;
                }
            }
        }
    }
    let _ = sender.stop(&target_dev.id).await;
    Ok(())
}

async fn cmd_play_url_dlna(
    dlna: &DlnaClient,
    iface: LanInterface,
    target_dev: DlnaDevice,
    args: PlayUrlArgs,
) -> Result<(), String> {
    if let Some(vol) = args.volume {
        if let Some(rc) = &target_dev.rendering_control_url {
            let clamped = vol.min(100);
            dlna.set_mute(rc, false).await.map_err(|e| e.to_string())?;
            dlna.set_volume(rc, clamped)
                .await
                .map_err(|e| e.to_string())?;
        }
    }

    let cache = BoundedAudioCache::new(
        CacheMode::TempDir,
        PathBuf::from(DEFAULT_CACHE_DIR),
        DEFAULT_MAX_CACHE_MB * 1024 * 1024,
        false,
    )
    .map_err(|e| e.to_string())?;
    let proxy = Arc::new(
        LanProxy::start(iface.ip, 0, cache.clone())
            .await
            .map_err(|e| e.to_string())?,
    );

    let cache_key = "smoke:track".to_string();
    let (mime_type, lease) = if args.url.starts_with("http://") || args.url.starts_with("https://")
    {
        let resp = dlna
            .http()
            .get(&args.url)
            .send()
            .await
            .map_err(|e| format!("failed to fetch source URL: {e}"))?
            .error_for_status()
            .map_err(|e| format!("source URL returned HTTP error: {e}"))?;
        let detected = args.mime.clone().unwrap_or_else(|| {
            resp.headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.split(';').next().unwrap_or(s).trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| infer_mime_from_path(&args.url))
        });
        let lease = cache
            .lease_stream(
                &cache_key,
                &detected,
                resp.content_length(),
                resp.bytes_stream(),
            )
            .await
            .map_err(|e| e.to_string())?;
        (detected, Some(lease))
    } else {
        let data = tokio::fs::read(&args.url)
            .await
            .map_err(|e| format!("failed to read local audio '{}': {e}", args.url))?;
        let detected = args
            .mime
            .clone()
            .unwrap_or_else(|| infer_mime_from_path(&args.url));
        cache
            .put_bytes(&cache_key, &detected, Bytes::from(data))
            .map_err(|e| e.to_string())?;
        (detected, None)
    };

    let token = proxy
        .register_session(ProxySession {
            cache_key,
            dlna_features: dlna_features_for_mime(&mime_type),
            cover: None,
        })
        .map_err(|e| e.to_string())?;
    drop(lease);
    let stream_url = proxy.stream_url(&token);
    println!(
        "Casting to '{}' ({}) via LAN proxy {}",
        target_dev.friendly_name, target_dev.host, stream_url
    );

    let meta = DidlMetadata {
        id: "phase0-smoke".into(),
        title: args.title,
        artist: args.artist,
        album: args.album,
        duration_ms: None,
        mime_type,
        stream_url,
        cover_url: None,
    };

    dlna.set_av_transport_uri(&target_dev.av_transport_control_url, &meta)
        .await
        .map_err(|e| e.to_string())?;
    dlna.play(&target_dev.av_transport_control_url)
        .await
        .map_err(|e| e.to_string())?;
    println!(
        "Play sent. Polling status for up to {}s (Ctrl-C to stop)...",
        args.wait
    );

    let deadline = tokio::time::Instant::now() + Duration::from_secs(args.wait);
    loop {
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                println!("\nInterrupted; sending Stop...");
                let _ = dlna.stop(&target_dev.av_transport_control_url).await;
                break;
            }
            _ = tokio::time::sleep(Duration::from_secs(2)) => {
                let info = dlna.get_transport_info(&target_dev.av_transport_control_url).await.ok();
                let pos = dlna.get_position_info(&target_dev.av_transport_control_url).await.ok();
                println!(
                    "  state={:?} pos_ms={:?} duration_ms={:?}",
                    info.as_ref().map(|i| i.state),
                    pos.as_ref().and_then(|p| p.rel_time_ms),
                    pos.as_ref().and_then(|p| p.duration_ms),
                );
                if tokio::time::Instant::now() >= deadline {
                    break;
                }
            }
        }
    }

    proxy.revoke_session(&token);
    if let Ok(inner) = Arc::try_unwrap(proxy) {
        inner.shutdown().await;
    }
    Ok(())
}

pub(crate) fn infer_mime_from_path(path_or_url: &str) -> String {
    let lower = path_or_url
        .split('?')
        .next()
        .unwrap_or(path_or_url)
        .to_ascii_lowercase();
    if lower.ends_with(".flac") {
        "audio/flac".into()
    } else if lower.ends_with(".m4a") || lower.ends_with(".mp4") {
        "audio/mp4".into()
    } else if lower.ends_with(".aac") {
        "audio/aac".into()
    } else if lower.ends_with(".wav") {
        "audio/wav".into()
    } else if lower.ends_with(".ogg") {
        "audio/ogg".into()
    } else if lower.ends_with(".opus") {
        "audio/opus".into()
    } else {
        "audio/mpeg".into()
    }
}

struct RunArgs {
    config: Option<PathBuf>,
    interface: Option<String>,
    listen_port: Option<u16>,
    cache_dir: Option<PathBuf>,
    max_cache_mb: Option<usize>,
    cache_mode: Option<CliCacheMode>,
    allow_persistent_cache: bool,
    discover_interval_secs: u64,
}

async fn cmd_run(args: RunArgs) -> Result<(), String> {
    let cfg_path = args.config.unwrap_or_else(default_config_path);
    let mut cfg = Config::load(&cfg_path).map_err(|e| e.to_string())?;
    if let Some(iface) = args.interface {
        cfg.interface = Some(iface);
    }
    if let Some(port) = args.listen_port {
        cfg.listen_port = port;
    }
    if let Some(dir) = args.cache_dir {
        cfg.cache_dir = dir;
    }
    if let Some(mb) = args.max_cache_mb {
        cfg.max_cache_mb = mb;
    }
    if let Some(mode) = args.cache_mode {
        cfg.cache_mode = mode.into();
    }
    if args.allow_persistent_cache {
        cfg.allow_persistent_cache = true;
    }
    cfg.validate().map_err(|e| e.to_string())?;

    let iface = select_interface_with_report(cfg.interface.as_deref())?;
    tracing::info!(
        node = %cfg.node_name,
        interface = %iface.name,
        lan_ip = %iface.ip,
        token = %redact_token(&cfg.token),
        "starting wildstring-cast daemon"
    );

    let cache = BoundedAudioCache::new(
        cfg.cache_mode,
        &cfg.cache_dir,
        cfg.max_cache_bytes(),
        cfg.allow_persistent_cache,
    )
    .map_err(|e| e.to_string())?;
    let proxy = Arc::new(
        LanProxy::start(iface.ip, cfg.listen_port, cache.clone())
            .await
            .map_err(|e| e.to_string())?,
    );
    let upstream = WildStringClient::new(&cfg.server_url, &cfg.token).map_err(|e| e.to_string())?;
    let ws_url = upstream.ws_url().map_err(|e| e.to_string())?;

    let reports = Arc::new(cast_core::PlaybackReports::default());
    let (refresh_tx, mut refresh_rx) = watch::channel(());
    let dlna_controller = Arc::new(DlnaPlaybackController::new(
        DlnaClient::new(),
        proxy.clone(),
        cache.clone(),
        Some(upstream.clone()),
    ));
    let airplay_controller = Arc::new(AirPlayPlaybackController::new(
        Arc::new(NativeAirPlaySender::new()),
        cache.clone(),
        Some(upstream),
    ));
    let handler: Arc<dyn CommandHandler> = Arc::new(AppHandler {
        dlna_controller: dlna_controller.clone(),
        airplay_controller: airplay_controller.clone(),
        refresh_tx,
        reports: reports.clone(),
    });

    let initial_devices =
        discover_merged_devices(iface.ip, &dlna_controller, &airplay_controller).await;
    reports.update_devices(&initial_devices);
    let (devices_tx, devices_rx) = watch::channel(initial_devices);

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let discover_period = Duration::from_secs(args.discover_interval_secs.max(10));
    let bg_dlna = dlna_controller.clone();
    let bg_airplay = airplay_controller.clone();
    let bg_reports = reports.clone();
    let mut bg_shutdown = shutdown_rx.clone();
    let lan_ip = iface.ip;
    let bg_task = tokio::spawn(async move {
        let mut poll_tick = tokio::time::interval(Duration::from_secs(2));
        poll_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        let mut disc_tick = tokio::time::interval(discover_period);
        disc_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        disc_tick.tick().await;

        loop {
            tokio::select! {
                _ = bg_shutdown.changed() => {
                    if *bg_shutdown.borrow() {
                        break;
                    }
                }
                _ = poll_tick.tick() => {
                    // A command can publish while these batches wait for other renderers.
                    // PlaybackReports compares the original snapshot sequences.
                    for msg in bg_dlna.poll_states().await {
                        bg_reports.publish(msg);
                    }
                    for msg in bg_airplay.poll_states().await {
                        bg_reports.publish(msg);
                    }
                }
                refresh = refresh_rx.changed() => {
                    if refresh.is_err() {
                        break;
                    }
                    let devices = discover_merged_devices(lan_ip, &bg_dlna, &bg_airplay).await;
                    bg_reports.update_devices(&devices);
                    devices_tx.send_replace(devices);
                }
                _ = disc_tick.tick() => {
                    let devices = discover_merged_devices(lan_ip, &bg_dlna, &bg_airplay).await;
                    bg_reports.update_devices(&devices);
                    devices_tx.send_if_modified(|previous| {
                        if *previous == devices {
                            return false;
                        }
                        *previous = devices;
                        true
                    });
                }
            }
        }
    });

    let hello = NodeMessage::NodeHello {
        node_name: cfg.node_name.clone(),
        version: env!("CARGO_PKG_VERSION").to_string(),
        protocols: vec![CastProtocol::Dlna, CastProtocol::AirPlay2],
        lan_ip: iface.ip.to_string(),
        capabilities: vec!["dlna".to_string(), "airplay2".to_string()],
    };
    let options = WsClientOptions::new(ws_url.as_str(), cfg.token.clone(), hello);

    let ws_handle = tokio::spawn(run_ws_loop(
        options,
        handler,
        devices_rx,
        reports,
        shutdown_rx,
    ));

    wait_for_shutdown_signal().await;
    tracing::info!("shutdown signal received, stopping daemon...");
    let _ = shutdown_tx.send(true);
    let _ = ws_handle.await;
    let _ = bg_task.await;
    cache.clear();
    if let Ok(inner) = Arc::try_unwrap(proxy) {
        inner.shutdown().await;
    }
    Ok(())
}

async fn discover_merged_devices(
    lan_ip: Ipv4Addr,
    dlna_controller: &DlnaPlaybackController,
    airplay_controller: &AirPlayPlaybackController,
) -> Vec<CastDevice> {
    let window = Duration::from_secs(3);
    let (dlna_res, ap_res) = tokio::join!(
        discover_dlna_devices(lan_ip, window),
        discover_airplay_devices(Some(lan_ip), window),
    );
    let mut merged = match dlna_res {
        Ok(found) => dlna_controller.update_devices(found).await,
        Err(err) => {
            tracing::debug!("DLNA discovery skipped: {err}");
            dlna_controller.list_cast_devices().await
        }
    };
    let ap_devices = match ap_res {
        Ok(found) => airplay_controller.update_devices(found).await,
        Err(err) => {
            tracing::debug!("AirPlay 2 discovery skipped: {err}");
            airplay_controller.list_cast_devices().await
        }
    };
    merged.extend(ap_devices);
    merged.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.id.cmp(&b.id))
    });
    merged
}

async fn wait_for_shutdown_signal() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut sigterm = signal(SignalKind::terminate()).expect("SIGTERM handler");
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = sigterm.recv() => {}
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

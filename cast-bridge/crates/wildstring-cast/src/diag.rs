use std::fmt::Write as _;
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use bytes::Bytes;
use cast_airplay2::audio::{AudioSource, TrackMetadata};
use cast_airplay2::discovery::{fetch_device_info, summarize_airplay_features};
use cast_airplay2::{
    discover_airplay_devices, probe_airplay_devices, AirPlayDevice, AirPlayHandshakeProbe,
    AirPlayInfoResponse, AirPlayProbeDevice, AirPlaySender, NativeAirPlaySender, StartTrackRequest,
};
use cast_core::cache::CachePayload;
use cast_core::config::{DEFAULT_CACHE_DIR, DEFAULT_MAX_CACHE_MB};
use cast_core::{
    BoundedAudioCache, CacheMode, CastProtocol, DeviceCapabilities, LanInterface, LanProxy,
    ProxySession,
};
use cast_dlna::{
    discover_dlna_devices, dlna_features_for_mime, fetch_device_description, DidlMetadata,
    DlnaClient, DlnaDevice, TransportState,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use url::Url;

use crate::{infer_mime_from_path, parse_host_port, select_interface_with_report, CliProtocol};

pub(crate) struct DiagArgs {
    pub device: Option<String>,
    pub location: Option<Url>,
    pub airplay: Option<String>,
    pub protocol: CliProtocol,
    pub interface: Option<String>,
    pub timeout: u64,
    pub probe_controls: bool,
    pub matrix_dir: Option<PathBuf>,
    pub matrix_url: Option<Url>,
    pub volume: u8,
    pub wait: u64,
    pub json: bool,
    pub output: Option<PathBuf>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiagManifest {
    pub version: u32,
    #[serde(default)]
    pub description: Option<String>,
    pub tracks: Vec<DiagManifestItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiagManifestItem {
    pub id: String,
    pub label: String,
    pub filename: String,
    #[serde(default)]
    pub url: Option<String>,
    pub mime: String,
    #[serde(default)]
    pub codec: Option<String>,
    #[serde(default)]
    pub sample_rate_hz: Option<u32>,
    #[serde(default)]
    pub bit_depth: Option<u16>,
    #[serde(default)]
    pub duration_ms: Option<u64>,
    #[serde(default)]
    pub sha256: Option<String>,
    #[serde(default)]
    pub size_bytes: Option<u64>,
}

#[derive(Debug, Clone, Serialize)]
pub struct DiagReport {
    pub protocol: CastProtocol,
    pub interface: String,
    pub local_ip: String,
    pub dlna: Option<DlnaDiagDetail>,
    pub airplay: Option<AirPlayDiagDetail>,
    pub matrix: Vec<MatrixTrackResult>,
}

#[derive(Debug, Clone, Serialize)]
pub struct DlnaDiagDetail {
    pub udn: String,
    pub friendly_name: String,
    pub manufacturer: String,
    pub model_name: String,
    pub model_description: String,
    pub host: String,
    pub port: u16,
    pub location: String,
    pub protocol_info_sink: Option<String>,
    pub supported_codecs: Vec<String>,
    pub capabilities: DeviceCapabilities,
    pub initial_volume: Option<u8>,
    pub initial_mute: Option<bool>,
    pub transport_state: Option<TransportState>,
    pub transport_actions: Vec<String>,
    pub control_probe: Option<DlnaControlProbe>,
}

#[derive(Debug, Clone, Serialize)]
pub struct DlnaControlProbe {
    pub set_uri_ok: bool,
    pub play_ok: bool,
    pub pause_ok: bool,
    pub pause_observed_state: Option<TransportState>,
    pub resume_after_pause_ok: bool,
    pub resume_error: Option<String>,
    pub seek_ok: bool,
    pub seek_error: Option<String>,
    pub set_next_uri_ok: bool,
    pub set_next_uri_error: Option<String>,
    pub stop_ok: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct AirPlayDiagDetail {
    pub id: String,
    pub name: String,
    pub manufacturer: String,
    pub model: String,
    pub host: String,
    pub port: u16,
    pub device_id: Option<String>,
    pub features_hex: String,
    pub feature_flags: Vec<String>,
    pub volume_control_type: Option<u32>,
    pub mdns: Vec<AirPlayProbeDevice>,
    pub info: Option<AirPlayInfoResponse>,
    pub info_error: Option<String>,
    pub handshake: Option<AirPlayHandshakeProbe>,
    pub handshake_error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct MatrixTrackResult {
    pub id: String,
    pub label: String,
    pub filename: String,
    pub mime: String,
    pub size_bytes: usize,
    pub sha256: String,
    pub ok: bool,
    pub elapsed_ms: u64,
    pub max_position_ms: Option<u64>,
    pub duration_ms: Option<u64>,
    pub packets_sent: Option<u64>,
    pub max_encode_us: Option<u64>,
    pub eof_reached: Option<bool>,
    pub observed_states: Vec<String>,
    pub error: Option<String>,
}

enum DiagTarget {
    Dlna(Box<DlnaDevice>),
    AirPlay(AirPlayDevice),
}

enum LoadedSource {
    File(PathBuf),
    Bytes(Vec<u8>),
}

struct LoadedMatrixTrack {
    item: DiagManifestItem,
    sha256: String,
    size_bytes: usize,
    source: LoadedSource,
}

pub(crate) async fn cmd_diag(args: DiagArgs) -> Result<(), String> {
    if args.matrix_dir.is_some() && args.matrix_url.is_some() {
        return Err("specify either --matrix-dir or --matrix-url, not both".into());
    }

    let iface = select_interface_with_report(args.interface.as_deref())?;
    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(5))
        .timeout(Duration::from_secs(30))
        .build()
        .map_err(|e| format!("failed to build HTTP client: {e}"))?;
    let dlna = DlnaClient::with_http_client(http.clone());

    let target = resolve_diag_target(&dlna, &http, &iface, &args).await?;

    let mut report = match &target {
        DiagTarget::Dlna(dev) => {
            let detail =
                inspect_dlna(&dlna, &iface, dev.as_ref().clone(), args.probe_controls).await?;
            DiagReport {
                protocol: CastProtocol::Dlna,
                interface: iface.name.clone(),
                local_ip: iface.ip.to_string(),
                dlna: Some(detail),
                airplay: None,
                matrix: Vec::new(),
            }
        }
        DiagTarget::AirPlay(dev) => {
            let detail = inspect_airplay(&http, &iface, dev, args.probe_controls).await;
            DiagReport {
                protocol: CastProtocol::AirPlay2,
                interface: iface.name.clone(),
                local_ip: iface.ip.to_string(),
                dlna: None,
                airplay: Some(detail),
                matrix: Vec::new(),
            }
        }
    };

    if args.matrix_dir.is_some() || args.matrix_url.is_some() {
        let matrix_cache = BoundedAudioCache::new(
            CacheMode::TempDir,
            PathBuf::from(DEFAULT_CACHE_DIR),
            DEFAULT_MAX_CACHE_MB * 1024 * 1024,
            false,
        )
        .map_err(|e| format!("failed to initialize diag cache in /tmp: {e}"))?;

        let tracks = load_matrix_tracks(
            &http,
            &matrix_cache,
            args.matrix_dir.as_deref(),
            args.matrix_url.as_ref(),
        )
        .await?;

        report.matrix = match &target {
            DiagTarget::Dlna(dev) => {
                run_dlna_matrix(
                    &dlna,
                    &iface,
                    dev,
                    &matrix_cache,
                    &tracks,
                    args.volume,
                    args.wait,
                )
                .await?
            }
            DiagTarget::AirPlay(dev) => {
                run_airplay_matrix(dev, &tracks, args.volume, args.wait).await
            }
        };
    }

    if let Some(output_path) = &args.output {
        let payload = serde_json::to_string_pretty(&report).map_err(|e| e.to_string())?;
        std::fs::write(output_path, payload)
            .map_err(|e| format!("failed to write report '{}': {e}", output_path.display()))?;
        eprintln!("Saved diagnostic JSON report to {}", output_path.display());
    }

    if args.json {
        println!(
            "{}",
            serde_json::to_string_pretty(&report).map_err(|e| e.to_string())?
        );
    } else {
        print!("{}", format_markdown_report(&report));
    }

    Ok(())
}

async fn resolve_diag_target(
    dlna: &DlnaClient,
    http: &reqwest::Client,
    iface: &LanInterface,
    args: &DiagArgs,
) -> Result<DiagTarget, String> {
    if let Some(location) = &args.location {
        let mut dev = fetch_device_description(http, location)
            .await
            .map_err(|e| e.to_string())?;
        let _ = dlna.probe_capabilities(&mut dev).await;
        return Ok(DiagTarget::Dlna(Box::new(dev)));
    }
    if let Some(airplay) = &args.airplay {
        let (host, port) = parse_host_port(airplay, 7000)?;
        return Ok(DiagTarget::AirPlay(AirPlayDevice::direct(
            &host, port, None,
        )));
    }

    let timeout = Duration::from_secs(args.timeout.max(1));
    let mut dlna_devs = match args.protocol {
        CliProtocol::Airplay2 => Vec::new(),
        CliProtocol::Auto | CliProtocol::Dlna => discover_dlna_devices(iface.ip, timeout)
            .await
            .map_err(|e| e.to_string())?,
    };
    let airplay_devs = match args.protocol {
        CliProtocol::Dlna => Vec::new(),
        CliProtocol::Auto | CliProtocol::Airplay2 => {
            discover_airplay_devices(Some(iface.ip), timeout)
                .await
                .map_err(|e| e.to_string())?
        }
    };

    let mut matches: Vec<DiagTarget> = Vec::new();
    let needle = args
        .device
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);

    for dev in dlna_devs.drain(..) {
        let matched = needle.as_ref().is_none_or(|q| {
            dev.friendly_name.to_ascii_lowercase().contains(q)
                || dev.host.to_ascii_lowercase().contains(q)
                || dev.udn.to_ascii_lowercase().contains(q)
        });
        if matched {
            matches.push(DiagTarget::Dlna(Box::new(dev)));
        }
    }
    for dev in airplay_devs {
        let matched = needle.as_ref().is_none_or(|q| {
            dev.name.to_ascii_lowercase().contains(q)
                || dev.host.to_ascii_lowercase().contains(q)
                || dev.id.to_ascii_lowercase().contains(q)
        });
        if matched {
            matches.push(DiagTarget::AirPlay(dev));
        }
    }

    match matches.len() {
        0 => Err(
            "no matching DLNA or AirPlay 2 speaker found; pass --device, --location, or --airplay"
                .into(),
        ),
        1 => Ok(matches.into_iter().next().unwrap()),
        _ => {
            let candidates = matches
                .iter()
                .map(target_summary)
                .collect::<Vec<_>>()
                .join(", ");
            Err(format!(
                "multiple speakers matched ({candidates}); narrow with --device, --protocol, --location, or --airplay"
            ))
        }
    }
}

fn target_summary(target: &DiagTarget) -> String {
    match target {
        DiagTarget::Dlna(d) => format!("[dlna] {} ({})", d.friendly_name, d.host),
        DiagTarget::AirPlay(d) => format!("[airplay2] {} ({}:{})", d.name, d.host, d.port),
    }
}

async fn inspect_dlna(
    dlna: &DlnaClient,
    iface: &LanInterface,
    mut dev: DlnaDevice,
    run_probe: bool,
) -> Result<DlnaDiagDetail, String> {
    let _ = dlna.probe_capabilities(&mut dev).await;
    let initial_volume = if let Some(rc) = &dev.rendering_control_url {
        dlna.get_volume(rc).await.ok()
    } else {
        None
    };
    let initial_mute = if let Some(rc) = &dev.rendering_control_url {
        dlna.get_mute(rc).await.ok()
    } else {
        None
    };
    let transport_state = dlna
        .get_transport_info(&dev.av_transport_control_url)
        .await
        .ok()
        .map(|i| i.state);
    let transport_actions = dlna
        .get_current_transport_actions(&dev.av_transport_control_url)
        .await
        .unwrap_or_default();

    let control_probe = if run_probe {
        Some(probe_dlna_controls(dlna, iface, &dev).await)
    } else {
        None
    };

    Ok(DlnaDiagDetail {
        udn: dev.udn,
        friendly_name: dev.friendly_name,
        manufacturer: dev.manufacturer,
        model_name: dev.model_name,
        model_description: dev.model_description,
        host: dev.host,
        port: dev.port,
        location: dev.location.to_string(),
        protocol_info_sink: dev.protocol_info_sink,
        supported_codecs: dev.supported_codecs,
        capabilities: dev.capabilities,
        initial_volume,
        initial_mute,
        transport_state,
        transport_actions,
        control_probe,
    })
}

async fn probe_dlna_controls(
    dlna: &DlnaClient,
    iface: &LanInterface,
    dev: &DlnaDevice,
) -> DlnaControlProbe {
    let mut probe = DlnaControlProbe {
        set_uri_ok: false,
        play_ok: false,
        pause_ok: false,
        pause_observed_state: None,
        resume_after_pause_ok: false,
        resume_error: None,
        seek_ok: false,
        seek_error: None,
        set_next_uri_ok: false,
        set_next_uri_error: None,
        stop_ok: false,
        error: None,
    };

    let Ok(cache) = BoundedAudioCache::new(
        CacheMode::Memory,
        PathBuf::from(DEFAULT_CACHE_DIR),
        2 * 1024 * 1024,
        false,
    ) else {
        probe.error = Some("failed to create silent probe cache".into());
        return probe;
    };
    let silent_wav = generate_silent_wav_bytes(2_000);
    if let Err(err) = cache.put_bytes("diag:silent-probe", "audio/wav", Bytes::from(silent_wav)) {
        probe.error = Some(err.to_string());
        return probe;
    }

    let Ok(proxy) = LanProxy::start(iface.ip, 0, cache).await else {
        probe.error = Some("failed to start LAN proxy for control probe".into());
        return probe;
    };
    let proxy = Arc::new(proxy);
    let Ok(token) = proxy.register_session(ProxySession {
        cache_key: "diag:silent-probe".into(),
        dlna_features: dlna_features_for_mime("audio/wav"),
        cover: None,
    }) else {
        probe.error = Some("failed to register silent probe session".into());
        if let Ok(inner) = Arc::try_unwrap(proxy) {
            inner.shutdown().await;
        }
        return probe;
    };

    let meta = DidlMetadata {
        id: "diag-silent-probe".into(),
        title: "WildString Control Probe".into(),
        artist: "WildString".into(),
        album: "Diagnostics".into(),
        duration_ms: Some(2_000),
        mime_type: "audio/wav".into(),
        stream_url: proxy.stream_url(&token),
        cover_url: None,
    };
    let avt = &dev.av_transport_control_url;

    match dlna.set_av_transport_uri(avt, &meta).await {
        Ok(()) => probe.set_uri_ok = true,
        Err(err) => {
            probe.error = Some(format!("SetAVTransportURI failed: {err}"));
            proxy.revoke_session(&token);
            if let Ok(inner) = Arc::try_unwrap(proxy) {
                inner.shutdown().await;
            }
            return probe;
        }
    }

    match dlna.play(avt).await {
        Ok(()) => probe.play_ok = true,
        Err(err) => {
            probe.error = Some(format!("Play failed: {err}"));
        }
    }

    if probe.play_ok {
        tokio::time::sleep(Duration::from_millis(600)).await;
        probe.pause_ok = dlna.pause(avt).await.is_ok();
        tokio::time::sleep(Duration::from_millis(350)).await;
        probe.pause_observed_state = dlna.get_transport_info(avt).await.ok().map(|i| i.state);

        match dlna.play(avt).await {
            Ok(()) => probe.resume_after_pause_ok = true,
            Err(err) => probe.resume_error = Some(err.to_string()),
        }
        tokio::time::sleep(Duration::from_millis(300)).await;

        match dlna.seek_rel_time(avt, 500).await {
            Ok(()) => probe.seek_ok = true,
            Err(err) => probe.seek_error = Some(err.to_string()),
        }

        match dlna.set_next_av_transport_uri(avt, &meta).await {
            Ok(()) => probe.set_next_uri_ok = true,
            Err(err) => probe.set_next_uri_error = Some(err.to_string()),
        }
    }

    probe.stop_ok = dlna.stop(avt).await.is_ok();
    proxy.revoke_session(&token);
    if let Ok(inner) = Arc::try_unwrap(proxy) {
        inner.shutdown().await;
    }
    probe
}

async fn inspect_airplay(
    http: &reqwest::Client,
    iface: &LanInterface,
    dev: &AirPlayDevice,
    run_probe: bool,
) -> AirPlayDiagDetail {
    let mdns = probe_airplay_devices(Some(iface.ip), Duration::from_millis(1600))
        .await
        .unwrap_or_default()
        .into_iter()
        .filter(|rec| rec.ipv4.iter().any(|ip| ip == &dev.host) && rec.port == dev.port)
        .collect::<Vec<_>>();

    let mut info = None;
    let mut info_error = None;
    match fetch_device_info(http, &dev.host, dev.port).await {
        Ok(resp) => info = Some(resp),
        Err(err) => info_error = Some(err.to_string()),
    }

    let name = info
        .as_ref()
        .and_then(|i| i.name.clone())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| dev.name.clone());
    let manufacturer = info
        .as_ref()
        .and_then(|i| i.manufacturer.clone())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| dev.manufacturer.clone());
    let model = info
        .as_ref()
        .and_then(|i| i.model.clone())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| dev.model.clone());
    let features = info
        .as_ref()
        .and_then(|i| i.features)
        .unwrap_or(dev.features);

    let (handshake, handshake_error) = if run_probe {
        let sender = NativeAirPlaySender::new();
        match sender.probe_handshake(dev).await {
            Ok(h) => (Some(h), None),
            Err(err) => (None, Some(err.to_string())),
        }
    } else {
        (None, None)
    };

    AirPlayDiagDetail {
        id: dev.id.clone(),
        name,
        manufacturer,
        model,
        host: dev.host.clone(),
        port: dev.port,
        device_id: info
            .as_ref()
            .and_then(|i| i.device_id.clone())
            .or_else(|| dev.device_id.clone()),
        features_hex: format!("0x{features:016x}"),
        feature_flags: summarize_airplay_features(features),
        volume_control_type: info
            .as_ref()
            .and_then(|i| i.volume_control_type)
            .or(dev.volume_control_type),
        mdns,
        info,
        info_error,
        handshake,
        handshake_error,
    }
}

async fn load_matrix_tracks(
    http: &reqwest::Client,
    cache: &BoundedAudioCache,
    matrix_dir: Option<&Path>,
    matrix_url: Option<&Url>,
) -> Result<Vec<LoadedMatrixTrack>, String> {
    if let Some(dir) = matrix_dir {
        return load_local_matrix_tracks(dir);
    }
    if let Some(manifest_url) = matrix_url {
        return load_remote_matrix_tracks(http, cache, manifest_url).await;
    }
    Ok(Vec::new())
}

fn load_local_matrix_tracks(dir: &Path) -> Result<Vec<LoadedMatrixTrack>, String> {
    let manifest_path = dir.join("manifest.json");
    if manifest_path.is_file() {
        let raw = std::fs::read_to_string(&manifest_path)
            .map_err(|e| format!("failed to read manifest '{}': {e}", manifest_path.display()))?;
        let manifest: DiagManifest = serde_json::from_str(&raw)
            .map_err(|e| format!("invalid manifest JSON '{}': {e}", manifest_path.display()))?;
        let mut loaded = Vec::with_capacity(manifest.tracks.len());
        for item in manifest.tracks {
            validate_safe_relative_filename(&item.filename)?;
            let track_path = dir.join(&item.filename);
            let bytes = std::fs::read(&track_path).map_err(|e| {
                format!("failed to read matrix file '{}': {e}", track_path.display())
            })?;
            let sha256 = verify_optional_sha256(&item.id, &bytes, item.sha256.as_deref())?;
            loaded.push(LoadedMatrixTrack {
                size_bytes: bytes.len(),
                sha256,
                source: LoadedSource::File(track_path),
                item,
            });
        }
        return Ok(loaded);
    }

    let mut entries = std::fs::read_dir(dir)
        .map_err(|e| format!("failed to scan matrix dir '{}': {e}", dir.display()))?
        .filter_map(Result::ok)
        .map(|e| e.path())
        .filter(|p| p.is_file() && is_supported_audio_extension(p))
        .collect::<Vec<_>>();
    entries.sort();

    if entries.is_empty() {
        return Err(format!(
            "no audio files found in '{}' (supported: mp3/m4a/aac/flac/wav/opus/ogg)",
            dir.display()
        ));
    }

    let mut loaded = Vec::with_capacity(entries.len());
    for (idx, path) in entries.into_iter().enumerate() {
        let filename = path
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| format!("non-UTF-8 filename in '{}'", path.display()))?
            .to_string();
        let bytes = std::fs::read(&path)
            .map_err(|e| format!("failed to read '{}': {e}", path.display()))?;
        let sha256 = compute_sha256_hex(&bytes);
        let id = path
            .file_stem()
            .and_then(|s| s.to_str())
            .map(str::to_string)
            .unwrap_or_else(|| format!("track_{}", idx + 1));
        let mime = infer_mime_from_path(&filename);
        let size_bytes = bytes.len();
        loaded.push(LoadedMatrixTrack {
            item: DiagManifestItem {
                id: id.clone(),
                label: filename.clone(),
                filename,
                url: None,
                mime,
                codec: None,
                sample_rate_hz: None,
                bit_depth: None,
                duration_ms: None,
                sha256: Some(sha256.clone()),
                size_bytes: Some(size_bytes as u64),
            },
            sha256,
            size_bytes,
            source: LoadedSource::File(path),
        });
    }
    Ok(loaded)
}

async fn load_remote_matrix_tracks(
    http: &reqwest::Client,
    cache: &BoundedAudioCache,
    manifest_url: &Url,
) -> Result<Vec<LoadedMatrixTrack>, String> {
    eprintln!("Downloading diagnostic manifest from {manifest_url} ...");
    let manifest: DiagManifest = http
        .get(manifest_url.clone())
        .send()
        .await
        .map_err(|e| format!("failed to fetch manifest URL {manifest_url}: {e}"))?
        .error_for_status()
        .map_err(|e| format!("manifest URL returned HTTP error: {e}"))?
        .json()
        .await
        .map_err(|e| format!("failed to parse manifest JSON from {manifest_url}: {e}"))?;

    let mut loaded = Vec::with_capacity(manifest.tracks.len());
    for item in manifest.tracks {
        let track_url = resolve_manifest_track_url(manifest_url, &item)?;
        eprintln!("  Fetching {} ({}) ...", item.id, track_url);
        let resp = http
            .get(track_url.clone())
            .send()
            .await
            .map_err(|e| format!("failed to download '{}': {e}", item.id))?
            .error_for_status()
            .map_err(|e| format!("download HTTP error for '{}': {e}", item.id))?;
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| format!("failed reading body for '{}': {e}", item.id))?;
        let sha256 = verify_optional_sha256(&item.id, &bytes, item.sha256.as_deref())?;
        let size_bytes = bytes.len();

        let cache_key = format!("diag:remote:{}", item.id);
        let entry = cache
            .put_bytes(&cache_key, &item.mime, bytes.clone())
            .map_err(|e| e.to_string())?;
        let source = match entry.payload {
            CachePayload::File { path, .. } => LoadedSource::File(path),
            CachePayload::Memory(b) => LoadedSource::Bytes(b.to_vec()),
        };

        loaded.push(LoadedMatrixTrack {
            item,
            sha256,
            size_bytes,
            source,
        });
    }
    Ok(loaded)
}

pub(crate) fn resolve_manifest_track_url(
    manifest_url: &Url,
    item: &DiagManifestItem,
) -> Result<Url, String> {
    let raw = item
        .url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(item.filename.trim());
    if let Ok(abs) = Url::parse(raw) {
        if abs.scheme() == "http" || abs.scheme() == "https" {
            return Ok(abs);
        }
    }
    manifest_url.join(raw).map_err(|e| {
        format!(
            "invalid track URL '{raw}' in manifest item '{}': {e}",
            item.id
        )
    })
}

pub(crate) fn compute_sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for byte in digest {
        let _ = write!(&mut out, "{byte:02x}");
    }
    out
}

pub(crate) fn verify_optional_sha256(
    label: &str,
    bytes: &[u8],
    expected: Option<&str>,
) -> Result<String, String> {
    let actual = compute_sha256_hex(bytes);
    if let Some(exp) = expected.map(str::trim).filter(|s| !s.is_empty()) {
        if !actual.eq_ignore_ascii_case(exp) {
            return Err(format!(
                "SHA-256 mismatch for '{label}': expected {exp}, got {actual}"
            ));
        }
    }
    Ok(actual)
}

fn validate_safe_relative_filename(filename: &str) -> Result<(), String> {
    let p = Path::new(filename);
    if p.is_absolute()
        || p.components().any(|c| {
            matches!(
                c,
                Component::ParentDir | Component::RootDir | Component::Prefix(_)
            )
        })
    {
        return Err(format!(
            "unsafe manifest filename '{filename}': must stay relative to matrix directory"
        ));
    }
    Ok(())
}

fn is_supported_audio_extension(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|e| e.to_str())
            .map(str::to_ascii_lowercase)
            .as_deref(),
        Some("mp3" | "m4a" | "mp4" | "aac" | "flac" | "wav" | "opus" | "ogg")
    )
}

async fn run_dlna_matrix(
    dlna: &DlnaClient,
    iface: &LanInterface,
    dev: &DlnaDevice,
    cache: &BoundedAudioCache,
    tracks: &[LoadedMatrixTrack],
    volume: u8,
    wait_secs: u64,
) -> Result<Vec<MatrixTrackResult>, String> {
    if let Some(rc) = &dev.rendering_control_url {
        let _ = dlna.set_mute(rc, false).await;
        let _ = dlna.set_volume(rc, volume.min(100)).await;
    }
    let proxy = Arc::new(
        LanProxy::start(iface.ip, 0, cache.clone())
            .await
            .map_err(|e| e.to_string())?,
    );
    let wait_budget = Duration::from_secs(wait_secs.max(1));
    let mut results = Vec::with_capacity(tracks.len());

    for track in tracks {
        let start = Instant::now();
        let cache_key = format!("diag:dlna:{}", track.item.id);
        let ensure_cached = match &track.source {
            LoadedSource::File(path) => match tokio::fs::read(path).await {
                Ok(data) => cache
                    .put_bytes(&cache_key, &track.item.mime, Bytes::from(data))
                    .map(|_| ()),
                Err(err) => {
                    results.push(failed_matrix_result(
                        track,
                        start.elapsed(),
                        format!("failed reading local track: {err}"),
                    ));
                    continue;
                }
            },
            LoadedSource::Bytes(data) => cache
                .put_bytes(&cache_key, &track.item.mime, Bytes::from(data.clone()))
                .map(|_| ()),
        };
        if let Err(err) = ensure_cached {
            results.push(failed_matrix_result(
                track,
                start.elapsed(),
                format!("cache error: {err}"),
            ));
            continue;
        }

        let token = match proxy.register_session(ProxySession {
            cache_key,
            dlna_features: dlna_features_for_mime(&track.item.mime),
            cover: None,
        }) {
            Ok(t) => t,
            Err(err) => {
                results.push(failed_matrix_result(
                    track,
                    start.elapsed(),
                    format!("proxy error: {err}"),
                ));
                continue;
            }
        };

        let meta = DidlMetadata {
            id: track.item.id.clone(),
            title: track.item.label.clone(),
            artist: "WildString Diag".into(),
            album: "Format Matrix".into(),
            duration_ms: track.item.duration_ms,
            mime_type: track.item.mime.clone(),
            stream_url: proxy.stream_url(&token),
            cover_url: None,
        };
        let avt = &dev.av_transport_control_url;
        let mut observed_states = Vec::new();
        let mut max_position_ms = None;
        let mut duration_ms = track.item.duration_ms;
        let mut error = None;

        if let Err(err) = dlna.set_av_transport_uri(avt, &meta).await {
            error = Some(format!("SetAVTransportURI failed: {err}"));
        } else if let Err(err) = dlna.play(avt).await {
            error = Some(format!("Play failed: {err}"));
        } else {
            let deadline = tokio::time::Instant::now() + wait_budget;
            let mut saw_playing = false;
            loop {
                if tokio::time::Instant::now() >= deadline {
                    break;
                }
                tokio::time::sleep(Duration::from_secs(1)).await;
                if let Ok(info) = dlna.get_transport_info(avt).await {
                    let st = format!("{:?}", info.state);
                    if observed_states.last().is_none_or(|prev| prev != &st) {
                        observed_states.push(st);
                    }
                    if info.state == TransportState::Playing {
                        saw_playing = true;
                    } else if saw_playing && info.state == TransportState::Stopped {
                        break;
                    }
                }
                if let Ok(pos) = dlna.get_position_info(avt).await {
                    if let Some(rel) = pos.rel_time_ms {
                        max_position_ms = Some(max_position_ms.unwrap_or(0).max(rel));
                    }
                    if let Some(dur) = pos.duration_ms.filter(|&d| d > 0) {
                        duration_ms = Some(dur);
                    }
                }
            }
            let _ = dlna.stop(avt).await;
        }

        proxy.revoke_session(&token);
        let ok = error.is_none()
            && observed_states
                .iter()
                .any(|s| s == "Playing" || s == "Transitioning");
        results.push(MatrixTrackResult {
            id: track.item.id.clone(),
            label: track.item.label.clone(),
            filename: track.item.filename.clone(),
            mime: track.item.mime.clone(),
            size_bytes: track.size_bytes,
            sha256: track.sha256.clone(),
            ok,
            elapsed_ms: start.elapsed().as_millis() as u64,
            max_position_ms,
            duration_ms,
            packets_sent: None,
            max_encode_us: None,
            eof_reached: None,
            observed_states,
            error,
        });
        tokio::time::sleep(Duration::from_millis(400)).await;
    }

    if let Ok(inner) = Arc::try_unwrap(proxy) {
        inner.shutdown().await;
    }
    Ok(results)
}

async fn run_airplay_matrix(
    dev: &AirPlayDevice,
    tracks: &[LoadedMatrixTrack],
    volume: u8,
    wait_secs: u64,
) -> Vec<MatrixTrackResult> {
    let sender = NativeAirPlaySender::new();
    let vol_norm = (volume.min(100) as f32) / 100.0;
    let wait_budget = Duration::from_secs(wait_secs.max(1));
    let mut results = Vec::with_capacity(tracks.len());

    for track in tracks {
        let start = Instant::now();
        let source = match &track.source {
            LoadedSource::File(path) => AudioSource::File(path.clone()),
            LoadedSource::Bytes(bytes) => AudioSource::Memory(bytes.clone()),
        };

        let start_res = sender
            .start_track(StartTrackRequest {
                device: dev.clone(),
                source,
                mime_type: Some(track.item.mime.clone()),
                metadata: TrackMetadata {
                    title: track.item.label.clone(),
                    artist: "WildString Diag".into(),
                    album: "Format Matrix".into(),
                    duration_ms: track.item.duration_ms,
                },
                start_position_ms: 0,
                volume: vol_norm,
                muted: false,
            })
            .await;

        if let Err(err) = start_res {
            results.push(failed_matrix_result(
                track,
                start.elapsed(),
                err.to_string(),
            ));
            tokio::time::sleep(Duration::from_millis(300)).await;
            continue;
        }

        let deadline = tokio::time::Instant::now() + wait_budget;
        let mut max_position_ms = 0u64;
        let mut duration_ms = track.item.duration_ms;
        let mut packets_sent = 0u64;
        let mut max_encode_us = 0u64;
        let mut eof_reached = false;
        let mut stream_error = None;
        let mut observed_states = vec!["Playing".to_string()];

        loop {
            if tokio::time::Instant::now() >= deadline {
                break;
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
            if let Some(st) = sender.status(&dev.id).await {
                max_position_ms = max_position_ms.max(st.position_ms);
                if st.duration_ms.is_some() {
                    duration_ms = st.duration_ms;
                }
                packets_sent = packets_sent.max(st.packets_sent);
                max_encode_us = max_encode_us.max(st.max_encode_us);
                let state_str = format!("{:?}", st.state);
                if observed_states.last().is_none_or(|prev| prev != &state_str) {
                    observed_states.push(state_str);
                }
                if let Some(err) = st.error {
                    stream_error = Some(err);
                    break;
                }
                if st.eof_reached {
                    eof_reached = true;
                    // Allow receiver ALAC jitter buffer to drain trailing frames.
                    tokio::time::sleep(Duration::from_millis(400)).await;
                    break;
                }
            }
        }
        let _ = sender.stop(&dev.id).await;

        results.push(MatrixTrackResult {
            id: track.item.id.clone(),
            label: track.item.label.clone(),
            filename: track.item.filename.clone(),
            mime: track.item.mime.clone(),
            size_bytes: track.size_bytes,
            sha256: track.sha256.clone(),
            ok: packets_sent > 0 && stream_error.is_none(),
            elapsed_ms: start.elapsed().as_millis() as u64,
            max_position_ms: Some(max_position_ms),
            duration_ms,
            packets_sent: Some(packets_sent),
            max_encode_us: Some(max_encode_us),
            eof_reached: Some(eof_reached),
            observed_states,
            error: stream_error,
        });
        tokio::time::sleep(Duration::from_millis(450)).await;
    }

    results
}

fn failed_matrix_result(
    track: &LoadedMatrixTrack,
    elapsed: Duration,
    error: String,
) -> MatrixTrackResult {
    MatrixTrackResult {
        id: track.item.id.clone(),
        label: track.item.label.clone(),
        filename: track.item.filename.clone(),
        mime: track.item.mime.clone(),
        size_bytes: track.size_bytes,
        sha256: track.sha256.clone(),
        ok: false,
        elapsed_ms: elapsed.as_millis() as u64,
        max_position_ms: None,
        duration_ms: track.item.duration_ms,
        packets_sent: None,
        max_encode_us: None,
        eof_reached: None,
        observed_states: Vec::new(),
        error: Some(error),
    }
}

/// Generate a valid silent 16-bit 44.1 kHz stereo PCM WAV container for safe probe checks.
pub(crate) fn generate_silent_wav_bytes(duration_ms: u32) -> Vec<u8> {
    let sample_rate: u32 = 44_100;
    let channels: u16 = 2;
    let bits_per_sample: u16 = 16;
    let frames = (sample_rate as u64 * u64::from(duration_ms)) / 1000;
    let data_bytes = (frames as u32) * u32::from(channels) * u32::from(bits_per_sample / 8);
    let riff_size = 36 + data_bytes;
    let byte_rate = sample_rate * u32::from(channels) * u32::from(bits_per_sample / 8);
    let block_align = channels * (bits_per_sample / 8);

    let mut buf = Vec::with_capacity(44 + data_bytes as usize);
    buf.extend_from_slice(b"RIFF");
    buf.extend_from_slice(&riff_size.to_le_bytes());
    buf.extend_from_slice(b"WAVE");
    buf.extend_from_slice(b"fmt ");
    buf.extend_from_slice(&16u32.to_le_bytes());
    buf.extend_from_slice(&1u16.to_le_bytes()); // PCM
    buf.extend_from_slice(&channels.to_le_bytes());
    buf.extend_from_slice(&sample_rate.to_le_bytes());
    buf.extend_from_slice(&byte_rate.to_le_bytes());
    buf.extend_from_slice(&block_align.to_le_bytes());
    buf.extend_from_slice(&bits_per_sample.to_le_bytes());
    buf.extend_from_slice(b"data");
    buf.extend_from_slice(&data_bytes.to_le_bytes());
    buf.resize(44 + data_bytes as usize, 0);
    buf
}

fn format_markdown_report(report: &DiagReport) -> String {
    let mut out = String::new();
    let _ = writeln!(
        out,
        "## WildString Cast Diagnostic ({:?} via {} / {})",
        report.protocol, report.interface, report.local_ip
    );

    if let Some(d) = &report.dlna {
        let _ = writeln!(out, "- **Name**: {} (`{}`)", d.friendly_name, d.udn);
        let _ = writeln!(
            out,
            "- **Model**: {} / {} ({})",
            d.manufacturer, d.model_name, d.model_description
        );
        let _ = writeln!(out, "- **Location**: {}", d.location);
        let _ = writeln!(
            out,
            "- **Volume/Mute**: vol={:?}, mute={:?}, state={:?}, actions=[{}]",
            d.initial_volume,
            d.initial_mute,
            d.transport_state,
            d.transport_actions.join(", ")
        );
        let _ = writeln!(
            out,
            "- **Capabilities**: seek={}, pause={}, volume={}, mute={}, next_uri={}, codecs={}",
            d.capabilities.can_seek,
            d.capabilities.can_pause,
            d.capabilities.can_set_volume,
            d.capabilities.can_mute,
            d.capabilities.can_next_uri,
            d.supported_codecs.join(", ")
        );
        if let Some(p) = &d.control_probe {
            let _ = writeln!(
                out,
                "- **Control Probe**: set_uri={}, play={}, pause={} (observed={:?}), resume={} ({:?}), seek={} ({:?}), set_next={} ({:?}), stop={}",
                p.set_uri_ok,
                p.play_ok,
                p.pause_ok,
                p.pause_observed_state,
                p.resume_after_pause_ok,
                p.resume_error,
                p.seek_ok,
                p.seek_error,
                p.set_next_uri_ok,
                p.set_next_uri_error,
                p.stop_ok
            );
        }
    }

    if let Some(a) = &report.airplay {
        let _ = writeln!(
            out,
            "- **Name**: {} (`{}:{}` id=`{}`)",
            a.name, a.host, a.port, a.id
        );
        let _ = writeln!(out, "- **Model**: {} / {}", a.manufacturer, a.model);
        let _ = writeln!(
            out,
            "- **Features**: `{}` [{}]",
            a.features_hex,
            a.feature_flags.join(", ")
        );
        if let Some(info) = &a.info {
            let _ = writeln!(
                out,
                "- **/info**: fw={:?} hw={:?} srcvers={:?} protovers={:?} ptp={:?} vol_type={:?}",
                info.firmware_revision,
                info.hardware_revision,
                info.source_version,
                info.protocol_version,
                info.ptp_info,
                info.volume_control_type
            );
        } else if let Some(err) = &a.info_error {
            let _ = writeln!(out, "- **/info error**: {err}");
        }
        if let Some(h) = &a.handshake {
            let _ = writeln!(
                out,
                "- **Handshake/PTP Probe**: paired={}, setup={}, clock_id={}, offset_ns={}, ports(data={}, ctrl={}, event={})",
                h.paired_ok,
                h.setup_ok,
                h.ptp_clock_id_hex,
                h.ptp_offset_ns,
                h.data_port,
                h.control_port,
                h.event_port
            );
        } else if let Some(err) = &a.handshake_error {
            let _ = writeln!(out, "- **Handshake Probe error**: {err}");
        }
    }

    if !report.matrix.is_empty() {
        let _ = writeln!(
            out,
            "\n| ID | MIME | Size (KB) | Result | Pos / Dur (ms) | Packets | MaxEnc (us) | Notes |"
        );
        let _ = writeln!(out, "|---|---|---:|---|---|---:|---:|---|");
        for row in &report.matrix {
            let kb = (row.size_bytes as f64) / 1024.0;
            let status = if row.ok { "PASS" } else { "FAIL" };
            let pos = row
                .max_position_ms
                .map_or_else(|| "-".into(), |v| v.to_string());
            let dur = row
                .duration_ms
                .map_or_else(|| "-".into(), |v| v.to_string());
            let pkts = row
                .packets_sent
                .map_or_else(|| "-".into(), |v| v.to_string());
            let enc = row
                .max_encode_us
                .map_or_else(|| "-".into(), |v| v.to_string());
            let note = row
                .error
                .clone()
                .unwrap_or_else(|| row.observed_states.join("->"));
            let _ = writeln!(
                out,
                "| {} | `{}` | {:.1} | {} | {pos} / {dur} | {pkts} | {enc} | {} |",
                row.id, row.mime, kb, status, note
            );
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn diag_manifest_parses_and_resolves_relative_and_absolute_urls() {
        let raw = r#"{
            "version": 1,
            "description": "WildString speaker test pack",
            "tracks": [
                {
                    "id": "01_mp3",
                    "label": "MP3 44.1kHz",
                    "filename": "01_mp3_44k.mp3",
                    "mime": "audio/mpeg",
                    "sha256": "abcd"
                },
                {
                    "id": "02_ext",
                    "label": "External Mirror",
                    "filename": "02_ext.flac",
                    "url": "https://cdn.example.net/audio/02_ext.flac",
                    "mime": "audio/flac"
                }
            ]
        }"#;
        let manifest: DiagManifest = serde_json::from_str(raw).unwrap();
        let base = Url::parse("https://files.example.org/cast/samples/manifest.json").unwrap();
        let resolved_rel = resolve_manifest_track_url(&base, &manifest.tracks[0]).unwrap();
        let resolved_abs = resolve_manifest_track_url(&base, &manifest.tracks[1]).unwrap();
        assert_eq!(
            resolved_rel.as_str(),
            "https://files.example.org/cast/samples/01_mp3_44k.mp3"
        );
        assert_eq!(
            resolved_abs.as_str(),
            "https://cdn.example.net/audio/02_ext.flac"
        );
    }

    #[test]
    fn diag_sha256_verification_accepts_match_and_rejects_mismatch() {
        let payload = b"wildstring-cast-diag-sample";
        let digest = compute_sha256_hex(payload);
        assert_eq!(
            verify_optional_sha256("sample", payload, Some(&digest.to_ascii_uppercase())).unwrap(),
            digest
        );
        let err = verify_optional_sha256(
            "sample",
            payload,
            Some("0000000000000000000000000000000000000000000000000000000000000000"),
        )
        .unwrap_err();
        assert!(err.contains("SHA-256 mismatch"));
    }

    #[test]
    fn diag_local_matrix_dir_loads_and_verifies_manifest() {
        let dir = tempfile::tempdir().unwrap();
        let wav = generate_silent_wav_bytes(100);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(wav.len(), 44 + 4410 * 4);

        let wav_path = dir.path().join("01_probe.wav");
        std::fs::write(&wav_path, &wav).unwrap();
        let digest = compute_sha256_hex(&wav);
        let manifest = DiagManifest {
            version: 1,
            description: None,
            tracks: vec![DiagManifestItem {
                id: "01_probe".into(),
                label: "Silent WAV".into(),
                filename: "01_probe.wav".into(),
                url: None,
                mime: "audio/wav".into(),
                codec: Some("pcm_s16le".into()),
                sample_rate_hz: Some(44_100),
                bit_depth: Some(16),
                duration_ms: Some(100),
                sha256: Some(digest.clone()),
                size_bytes: Some(wav.len() as u64),
            }],
        };
        std::fs::write(
            dir.path().join("manifest.json"),
            serde_json::to_string_pretty(&manifest).unwrap(),
        )
        .unwrap();

        let loaded = load_local_matrix_tracks(dir.path()).unwrap();
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].sha256, digest);
        assert_eq!(loaded[0].size_bytes, wav.len());
    }

    #[tokio::test]
    async fn diag_remote_matrix_url_downloads_verifies_and_caches_in_tmp() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let wav = Arc::new(generate_silent_wav_bytes(100));
        let digest = compute_sha256_hex(&wav);
        let good_manifest = serde_json::to_vec(&DiagManifest {
            version: 1,
            description: Some("remote test pack".into()),
            tracks: vec![DiagManifestItem {
                id: "01_probe".into(),
                label: "Remote Probe WAV".into(),
                filename: "01_probe.wav".into(),
                url: None,
                mime: "audio/wav".into(),
                codec: Some("pcm_s16le".into()),
                sample_rate_hz: Some(44_100),
                bit_depth: Some(16),
                duration_ms: Some(100),
                sha256: Some(digest.clone()),
                size_bytes: Some(wav.len() as u64),
            }],
        })
        .unwrap();
        let bad_manifest = serde_json::to_vec(&DiagManifest {
            version: 1,
            description: None,
            tracks: vec![DiagManifestItem {
                id: "01_probe".into(),
                label: "Bad Hash WAV".into(),
                filename: "01_probe.wav".into(),
                url: None,
                mime: "audio/wav".into(),
                codec: None,
                sample_rate_hz: None,
                bit_depth: None,
                duration_ms: None,
                sha256: Some(
                    "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff".into(),
                ),
                size_bytes: Some(wav.len() as u64),
            }],
        })
        .unwrap();

        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let good_manifest = Arc::new(good_manifest);
        let bad_manifest = Arc::new(bad_manifest);
        let server_task = tokio::spawn(async move {
            loop {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                let wav = Arc::clone(&wav);
                let good = Arc::clone(&good_manifest);
                let bad = Arc::clone(&bad_manifest);
                tokio::spawn(async move {
                    let mut buf = [0u8; 2048];
                    let Ok(n) = sock.read(&mut buf).await else {
                        return;
                    };
                    let req = String::from_utf8_lossy(&buf[..n]);
                    let target = req
                        .lines()
                        .next()
                        .and_then(|l| l.split_whitespace().nth(1))
                        .unwrap_or("/");
                    let (ctype, body): (&str, &[u8]) = match target {
                        "/manifest.json" => ("application/json", &good),
                        "/bad-manifest.json" => ("application/json", &bad),
                        "/01_probe.wav" => ("audio/wav", &wav),
                        _ => ("text/plain", b"not found"),
                    };
                    let status = if ctype == "text/plain" {
                        "404 Not Found"
                    } else {
                        "200 OK"
                    };
                    let head = format!(
                        "HTTP/1.1 {status}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = sock.write_all(head.as_bytes()).await;
                    let _ = sock.write_all(body).await;
                });
            }
        });

        let cache = BoundedAudioCache::new(
            CacheMode::TempDir,
            PathBuf::from(DEFAULT_CACHE_DIR),
            4 * 1024 * 1024,
            false,
        )
        .unwrap();
        let http = reqwest::Client::new();
        let good_url = Url::parse(&format!("http://{addr}/manifest.json")).unwrap();
        let loaded = load_remote_matrix_tracks(&http, &cache, &good_url)
            .await
            .unwrap();
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].sha256, digest);
        match &loaded[0].source {
            LoadedSource::File(path) => {
                assert!(path.exists(), "expected cached file at {}", path.display());
            }
            LoadedSource::Bytes(_) => panic!("expected TempDir File payload"),
        }

        let bad_url = Url::parse(&format!("http://{addr}/bad-manifest.json")).unwrap();
        let err = load_remote_matrix_tracks(&http, &cache, &bad_url)
            .await
            .err()
            .expect("expected SHA-256 mismatch error");
        assert!(err.contains("SHA-256 mismatch"));

        server_task.abort();
    }
}

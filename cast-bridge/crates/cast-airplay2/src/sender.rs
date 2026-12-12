use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr, UdpSocket as StdUdpSocket};
use std::sync::Arc;
use std::time::Duration;

use cast_core::PlaybackState;
use rand::Rng;
use tokio::net::TcpStream;
use tokio::sync::{oneshot, watch, Mutex};
use tokio::task::JoinHandle;
use tokio::time::timeout;
use uuid::Uuid;

use crate::audio::{alac_magic_cookie, AudioSource, DecoupledAudioPipeline, TrackMetadata};
use crate::discovery::AirPlayDevice;
use crate::ptp::{run_bmca_yield_flow, PtpWorker, PTP_EVENT_PORT};
use crate::rtsp::{
    build_volume_body, decode_bplist, encode_bplist, RtspClient, RtspRequest, SetupPhase1Request,
    SetupPhase1Response, SetupPhase2Request, SetupPhase2Response, StreamDef, TimingPeerInfo,
};
use crate::{AirPlayError, AirPlayPlaybackStatus, AirPlaySender, BoxFuture, StartTrackRequest};

struct ActiveAirPlaySession {
    device: AirPlayDevice,
    source: AudioSource,
    mime_type: Option<String>,
    metadata: TrackMetadata,
    request_uri: String,
    rtsp: Arc<Mutex<RtspClient>>,
    _events_stream: Option<TcpStream>,
    ptp: PtpWorker,
    feedback_task: Option<JoinHandle<()>>,
    pipeline: DecoupledAudioPipeline,
    state: PlaybackState,
    volume: f32,
    muted: bool,
}

impl ActiveAirPlaySession {
    async fn shutdown(mut self) {
        self.pipeline.stop();
        drop(self.source);
        if let Some(handle) = self.feedback_task.take() {
            handle.abort();
        }
        self.ptp.shutdown().await;
        let mut rtsp = self.rtsp.lock().await;
        teardown_rtsp(&mut rtsp, self.request_uri).await;
    }
}

#[derive(Debug, Clone, serde::Serialize)]
pub struct AirPlayHandshakeProbe {
    pub paired_ok: bool,
    pub setup_ok: bool,
    pub ptp_clock_id_hex: String,
    pub ptp_offset_ns: i64,
    pub data_port: u16,
    pub control_port: u16,
    pub event_port: u16,
}

struct EstablishedHandshake {
    request_uri: String,
    rtsp: RtspClient,
    events_stream: Option<TcpStream>,
    control_socket: StdUdpSocket,
    shk: [u8; 32],
    data_dest: SocketAddr,
    control_dest: SocketAddr,
    event_port: u16,
    ptp: PtpWorker,
    offset_rx: watch::Receiver<i64>,
    ptp_clock_id: [u8; 8],
}

async fn establish_airplay_handshake(
    device: &AirPlayDevice,
    clock_wait: Duration,
    offset_wait: Duration,
) -> Result<EstablishedHandshake, AirPlayError> {
    let dest_ip: IpAddr = device.host.parse().map_err(|err| {
        AirPlayError::InvalidDevice(format!(
            "invalid AirPlay receiver host '{}': {err}",
            device.host
        ))
    })?;
    let dest_addr = SocketAddr::new(dest_ip, device.port);
    let client_device_id = random_mac_string();
    let session_uuid = Uuid::new_v4().to_string().to_uppercase();
    let request_uri = format!("rtsp://{}/{}", device.host, session_uuid);

    let mut rtsp = RtspClient::connect(dest_addr, &client_device_id).await?;
    rtsp.pair_transient(&client_device_id, "3939").await?;

    let local_addresses = rtsp.local_ip().into_iter().collect::<Vec<_>>();
    let peer_info = TimingPeerInfo {
        addresses: local_addresses,
        id: session_uuid.clone(),
        supports_clock_port_matching_override: true,
    };
    let phase1_body = encode_bplist(&SetupPhase1Request {
        device_id: client_device_id,
        session_uuid,
        timing_port: PTP_EVENT_PORT,
        timing_protocol: "PTP".to_string(),
        timing_peer_info: Some(peer_info.clone()),
        timing_peer_list: Some(vec![peer_info]),
    })?;
    let phase1_resp = rtsp
        .send(
            RtspRequest::new("SETUP", request_uri.clone())
                .header("Content-Type", "application/x-apple-binary-plist")
                .body(phase1_body),
        )
        .await?;
    if phase1_resp.status_code != 200 {
        return Err(AirPlayError::Rtsp(format!(
            "SETUP phase 1 failed with HTTP {}",
            phase1_resp.status_code
        )));
    }
    if let Some(session_hdr) = phase1_resp.header("Session") {
        rtsp.set_session_header("Session", session_hdr.to_string());
    } else {
        rtsp.set_session_header("Session", "1");
    }
    let phase1: SetupPhase1Response = decode_bplist(&phase1_resp.body)?;

    let events_stream = if phase1.event_port > 0 {
        let events_addr = SocketAddr::new(dest_ip, phase1.event_port);
        timeout(Duration::from_secs(1), TcpStream::connect(events_addr))
            .await
            .ok()
            .and_then(Result::ok)
    } else {
        None
    };

    let control_socket = StdUdpSocket::bind(("0.0.0.0", 0))?;
    let actual_control_port = control_socket.local_addr()?.port();

    let mut shk = [0u8; 32];
    rand::thread_rng().fill(&mut shk);
    let stream_connection_id: u32 = rand::thread_rng().gen();

    let phase2_body = encode_bplist(&SetupPhase2Request {
        streams: vec![StreamDef {
            stream_type: 96,
            audio_format: 0x0004_0000,
            audio_mode: "default".to_string(),
            sample_rate: 44_100,
            ct: 2,
            control_port: actual_control_port,
            is_media: true,
            latency_min: 22_050,
            latency_max: 88_200,
            shk: shk.to_vec(),
            asc: Some(alac_magic_cookie()),
            spf: 352,
            supports_dynamic_stream_id: true,
            stream_connection_id,
        }],
    })?;
    let phase2_resp = rtsp
        .send(
            RtspRequest::new("SETUP", request_uri.clone())
                .header("Content-Type", "application/x-apple-binary-plist")
                .body(phase2_body),
        )
        .await?;
    if phase2_resp.status_code != 200 {
        return Err(AirPlayError::Rtsp(format!(
            "SETUP phase 2 failed with HTTP {}",
            phase2_resp.status_code
        )));
    }
    let phase2: SetupPhase2Response = decode_bplist(&phase2_resp.body)?;
    let audio_stream = phase2
        .streams
        .iter()
        .find(|s| s.stream_type == 96)
        .or_else(|| phase2.streams.first())
        .ok_or_else(|| AirPlayError::Rtsp("SETUP phase 2 returned no streams".into()))?;

    let data_dest = SocketAddr::new(dest_ip, audio_stream.data_port);
    let control_dest = SocketAddr::new(dest_ip, audio_stream.control_port);

    let record_req = RtspRequest::new("RECORD", request_uri.clone())
        .header("X-Apple-ProtocolVersion", "1")
        .header("Range", "npt=0-")
        .header("RTP-Info", "seq=0;rtptime=0");
    let record_resp = timeout(Duration::from_secs(2), rtsp.send(record_req))
        .await
        .map_err(|_| AirPlayError::Rtsp("RECORD timed out".into()))??;
    if record_resp.status_code != 200 {
        tracing::debug!(status = record_resp.status_code, "receiver rejected RECORD");
    }

    let (offset_tx, offset_rx) = watch::channel(0i64);
    let (clock_id_tx, clock_id_rx) = oneshot::channel::<[u8; 8]>();
    let ptp = PtpWorker(tokio::spawn(async move {
        if let Err(err) = run_bmca_yield_flow(dest_ip, 250, offset_tx, clock_id_tx).await {
            tracing::debug!("PTP BMCA loop ended: {err}");
        }
    }));
    let (ptp, offset_rx, ptp_clock_id) =
        wait_for_ptp_sync(ptp, offset_rx, clock_id_rx, clock_wait, offset_wait).await;

    Ok(EstablishedHandshake {
        request_uri,
        rtsp,
        events_stream,
        control_socket,
        shk,
        data_dest,
        control_dest,
        event_port: phase1.event_port,
        ptp,
        offset_rx,
        ptp_clock_id,
    })
}

async fn wait_for_ptp_sync(
    ptp: PtpWorker,
    mut offset_rx: watch::Receiver<i64>,
    clock_id_rx: oneshot::Receiver<[u8; 8]>,
    clock_wait: Duration,
    offset_wait: Duration,
) -> (PtpWorker, watch::Receiver<i64>, [u8; 8]) {
    let clock_id = timeout(clock_wait, clock_id_rx)
        .await
        .ok()
        .and_then(Result::ok)
        .unwrap_or([0; 8]);
    if *offset_rx.borrow() == 0 {
        let _ = timeout(offset_wait, offset_rx.changed()).await;
    }
    (ptp, offset_rx, clock_id)
}

async fn teardown_rtsp(rtsp: &mut RtspClient, request_uri: String) {
    let flush = RtspRequest::new("FLUSH", request_uri.clone())
        .header("Range", "npt=0-")
        .header("RTP-Info", "seq=0;rtptime=0");
    let _ = timeout(Duration::from_millis(800), rtsp.send(flush)).await;
    let teardown = RtspRequest::new("TEARDOWN", request_uri);
    let _ = timeout(Duration::from_millis(800), rtsp.send(teardown)).await;
}

async fn send_rtsp(rtsp: &Arc<Mutex<RtspClient>>, req: RtspRequest) -> Result<(), AirPlayError> {
    let mut guard = rtsp.lock().await;
    guard.send(req).await.map(|_| ())
}

#[derive(Default)]
pub struct NativeAirPlaySender {
    sessions: Arc<Mutex<HashMap<String, ActiveAirPlaySession>>>,
}

impl NativeAirPlaySender {
    pub fn new() -> Self {
        Self::default()
    }

    /// Perform transient HAP pairing, SETUP phase 1/2, and PTP clock lock without streaming audio,
    /// then gracefully tear down the session. Useful for device diagnostics.
    pub async fn probe_handshake(
        &self,
        device: &AirPlayDevice,
    ) -> Result<AirPlayHandshakeProbe, AirPlayError> {
        let mut est = establish_airplay_handshake(
            device,
            Duration::from_millis(2500),
            Duration::from_millis(1200),
        )
        .await?;
        let ptp_offset_ns = *est.offset_rx.borrow();
        let ptp_clock_id_hex = est
            .ptp_clock_id
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>();
        let probe = AirPlayHandshakeProbe {
            paired_ok: true,
            setup_ok: true,
            ptp_clock_id_hex,
            ptp_offset_ns,
            data_port: est.data_dest.port(),
            control_port: est.control_dest.port(),
            event_port: est.event_port,
        };
        est.ptp.shutdown().await;
        teardown_rtsp(&mut est.rtsp, est.request_uri).await;
        tokio::time::sleep(Duration::from_millis(250)).await;
        Ok(probe)
    }
}

impl AirPlaySender for NativeAirPlaySender {
    fn start_track(&self, request: StartTrackRequest) -> BoxFuture<'_, Result<(), AirPlayError>> {
        Box::pin(async move {
            let had_existing = {
                let mut guard = self.sessions.lock().await;
                guard.remove(&request.device.id)
            };
            if let Some(existing) = had_existing {
                existing.shutdown().await;
                tokio::time::sleep(Duration::from_millis(150)).await;
            }

            let mut est = establish_airplay_handshake(
                &request.device,
                Duration::from_secs(4),
                Duration::from_millis(1500),
            )
            .await?;

            let flush_req = RtspRequest::new("FLUSH", est.request_uri.clone())
                .header("Range", "npt=0-")
                .header("RTP-Info", "seq=0;rtptime=0");
            let flush_resp = est.rtsp.send(flush_req).await?;
            if flush_resp.status_code != 200 {
                tracing::debug!(
                    status = flush_resp.status_code,
                    "receiver rejected initial FLUSH"
                );
            }

            let effective_vol = if request.muted {
                0.0
            } else {
                request.volume.clamp(0.0, 1.0)
            };
            let vol_req = RtspRequest::new("SET_PARAMETER", est.request_uri.clone())
                .header("Content-Type", "text/parameters")
                .body(build_volume_body(effective_vol));
            let vol_resp = est.rtsp.send(vol_req).await?;
            if vol_resp.status_code != 200 {
                tracing::debug!(
                    status = vol_resp.status_code,
                    "receiver rejected initial SET_PARAMETER volume"
                );
            }

            // Once audio starts, install the session without another cancellation point.
            let mut sessions = self.sessions.lock().await;
            let pipeline = DecoupledAudioPipeline::start(
                request.source.clone(),
                request.mime_type.clone(),
                request.start_position_ms,
                est.data_dest,
                est.control_dest,
                est.control_socket,
                est.shk,
                22_050,
                est.offset_rx,
                est.ptp_clock_id,
            )?;

            let shared_rtsp = Arc::new(Mutex::new(est.rtsp));
            let fb_rtsp = Arc::clone(&shared_rtsp);
            let fb_uri = est.request_uri.clone();
            let feedback_task = tokio::spawn(async move {
                let mut ticker = tokio::time::interval(Duration::from_secs(2));
                ticker.tick().await;
                loop {
                    ticker.tick().await;
                    let mut guard = fb_rtsp.lock().await;
                    let req = RtspRequest::new("POST", format!("{fb_uri}/feedback"))
                        .header("Content-Type", "application/x-apple-binary-plist");
                    if let Err(err) = guard.send(req).await {
                        tracing::debug!("AirPlay feedback keepalive stopped: {err}");
                        break;
                    }
                }
            });

            let session = ActiveAirPlaySession {
                device: request.device.clone(),
                source: request.source,
                mime_type: request.mime_type,
                metadata: request.metadata,
                request_uri: est.request_uri,
                rtsp: shared_rtsp,
                _events_stream: est.events_stream,
                ptp: est.ptp,
                feedback_task: Some(feedback_task),
                pipeline,
                state: PlaybackState::Playing,
                volume: request.volume.clamp(0.0, 1.0),
                muted: request.muted,
            };
            sessions.insert(request.device.id, session);
            Ok(())
        })
    }

    fn pause(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let (rtsp, uri) = {
                let mut guard = self.sessions.lock().await;
                let sess = guard.get_mut(&device_id).ok_or_else(|| {
                    AirPlayError::InvalidDevice(format!(
                        "no active AirPlay session for '{device_id}'"
                    ))
                })?;
                sess.pipeline.set_paused(true);
                sess.state = PlaybackState::Paused;
                (Arc::clone(&sess.rtsp), sess.request_uri.clone())
            };
            let req = RtspRequest::new("FLUSH", uri)
                .header("Range", "npt=0-")
                .header("RTP-Info", "seq=0;rtptime=0");
            send_rtsp(&rtsp, req).await
        })
    }

    fn resume(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let (rtsp, uri) = {
                let mut guard = self.sessions.lock().await;
                let sess = guard.get_mut(&device_id).ok_or_else(|| {
                    AirPlayError::InvalidDevice(format!(
                        "no active AirPlay session for '{device_id}'"
                    ))
                })?;
                sess.pipeline.set_paused(false);
                sess.state = PlaybackState::Playing;
                (Arc::clone(&sess.rtsp), sess.request_uri.clone())
            };
            let req = RtspRequest::new("RECORD", uri)
                .header("X-Apple-ProtocolVersion", "1")
                .header("Range", "npt=0-")
                .header("RTP-Info", "seq=0;rtptime=0");
            send_rtsp(&rtsp, req).await
        })
    }

    fn seek(&self, device_id: &str, position_ms: u64) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let restart_req = {
                let guard = self.sessions.lock().await;
                let sess = guard.get(&device_id).ok_or_else(|| {
                    AirPlayError::InvalidDevice(format!(
                        "no active AirPlay session for '{device_id}'"
                    ))
                })?;
                StartTrackRequest {
                    device: sess.device.clone(),
                    source: sess.source.clone(),
                    mime_type: sess.mime_type.clone(),
                    metadata: sess.metadata.clone(),
                    start_position_ms: position_ms,
                    volume: sess.volume,
                    muted: sess.muted,
                }
            };
            self.start_track(restart_req).await
        })
    }

    fn set_volume(&self, device_id: &str, volume: f32) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        let clamped = volume.clamp(0.0, 1.0);
        Box::pin(async move {
            let (rtsp, uri, effective) = {
                let mut guard = self.sessions.lock().await;
                let sess = guard.get_mut(&device_id).ok_or_else(|| {
                    AirPlayError::InvalidDevice(format!(
                        "no active AirPlay session for '{device_id}'"
                    ))
                })?;
                sess.volume = clamped;
                let eff = if sess.muted { 0.0 } else { clamped };
                (Arc::clone(&sess.rtsp), sess.request_uri.clone(), eff)
            };
            let req = RtspRequest::new("SET_PARAMETER", uri)
                .header("Content-Type", "text/parameters")
                .body(build_volume_body(effective));
            send_rtsp(&rtsp, req).await
        })
    }

    fn set_mute(&self, device_id: &str, muted: bool) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let (rtsp, uri, effective) = {
                let mut guard = self.sessions.lock().await;
                let sess = guard.get_mut(&device_id).ok_or_else(|| {
                    AirPlayError::InvalidDevice(format!(
                        "no active AirPlay session for '{device_id}'"
                    ))
                })?;
                sess.muted = muted;
                let eff = if muted { 0.0 } else { sess.volume };
                (Arc::clone(&sess.rtsp), sess.request_uri.clone(), eff)
            };
            let req = RtspRequest::new("SET_PARAMETER", uri)
                .header("Content-Type", "text/parameters")
                .body(build_volume_body(effective));
            send_rtsp(&rtsp, req).await
        })
    }

    fn stop(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let existing = self.sessions.lock().await.remove(&device_id);
            if let Some(sess) = existing {
                sess.shutdown().await;
            }
            Ok(())
        })
    }

    fn status(&self, device_id: &str) -> BoxFuture<'_, Option<AirPlayPlaybackStatus>> {
        let device_id = device_id.to_string();
        Box::pin(async move {
            let guard = self.sessions.lock().await;
            let sess = guard.get(&device_id)?;
            let error = sess.pipeline.error();
            Some(AirPlayPlaybackStatus {
                state: if error.is_some() {
                    PlaybackState::Error
                } else if sess.pipeline.is_paused() {
                    PlaybackState::Paused
                } else {
                    sess.state
                },
                position_ms: sess.pipeline.position_ms(),
                duration_ms: sess.pipeline.duration_ms().or(sess.metadata.duration_ms),
                eof_reached: error.is_none() && sess.pipeline.eof_reached(),
                packets_sent: sess.pipeline.packets_sent(),
                max_encode_us: sess.pipeline.max_encode_us(),
                error,
            })
        })
    }
}

fn random_mac_string() -> String {
    let bytes: [u8; 6] = rand::thread_rng().gen();
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        bytes[0] | 0x02,
        bytes[1],
        bytes[2],
        bytes[3],
        bytes[4],
        bytes[5]
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use cast_core::{BoundedAudioCache, CacheMode, CommandAction, ServerCommand};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, UdpSocket};
    use tokio::time::Instant;

    use crate::AirPlayPlaybackController;

    #[tokio::test]
    async fn command_deadline_retires_partial_rtsp_exchange_before_seek_reconnects() {
        async fn read_request(stream: &mut TcpStream) -> String {
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                request.push(stream.read_u8().await.unwrap());
            }
            String::from_utf8(request).unwrap()
        }

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let device = AirPlayDevice::direct("127.0.0.1", address.port(), None);
        let rtsp = RtspClient::connect(address, "test").await.unwrap();
        let (mut original, _) = listener.accept().await.unwrap();
        let (closed_tx, closed_rx) = oneshot::channel();
        let peer = tokio::spawn(async move {
            assert!(read_request(&mut original).await.starts_with("FLUSH "));
            original
                .write_all(b"RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: 5\r\n\r\nst")
                .await
                .unwrap();
            assert_eq!(original.read(&mut [0]).await.unwrap(), 0);
            closed_tx.send(()).unwrap();

            let (mut fresh, _) = listener.accept().await.unwrap();
            let request = read_request(&mut fresh).await;
            assert!(request.starts_with("GET /info RTSP/1.0\r\nCSeq: 1\r\n"));
            // Stop the fresh handshake at its first response.
            fresh
                .write_all(b"RTSP/1.0 503 Retry Later\r\nCSeq: 1\r\n\r\n")
                .await
                .unwrap();
        });

        let source = AudioSource::Memory(
            include_bytes!("../../../../tests/fixtures/audio/playback.mp3").to_vec(),
        );
        let (_offset_tx, offset_rx) = watch::channel(0);
        let pipeline = DecoupledAudioPipeline::start(
            source.clone(),
            Some("audio/mpeg".into()),
            0,
            address,
            address,
            StdUdpSocket::bind("127.0.0.1:0").unwrap(),
            [0; 32],
            22_050,
            offset_rx,
            [0; 8],
        )
        .unwrap();
        let sender = Arc::new(NativeAirPlaySender::new());
        sender.sessions.lock().await.insert(
            device.id.clone(),
            ActiveAirPlaySession {
                device: device.clone(),
                source,
                mime_type: Some("audio/mpeg".into()),
                metadata: TrackMetadata::default(),
                request_uri: "rtsp://127.0.0.1/session".into(),
                rtsp: Arc::new(Mutex::new(rtsp)),
                _events_stream: None,
                ptp: PtpWorker(tokio::spawn(std::future::pending())),
                feedback_task: None,
                pipeline,
                state: PlaybackState::Playing,
                volume: 0.25,
                muted: false,
            },
        );
        let command = |command_id, action| ServerCommand {
            command_id,
            device_id: device.id.clone(),
            action,
        };
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let controller = AirPlayPlaybackController::new(sender, cache, None);
        controller.update_devices(vec![device.clone()]).await;

        let paused = controller
            .execute_command_until(
                command(1, CommandAction::Pause),
                Instant::now() + Duration::from_millis(500),
            )
            .await;
        assert_eq!(paused, Err("airplay_command_timeout".into()));
        timeout(Duration::from_secs(1), closed_rx)
            .await
            .expect("partial RTSP reply must retire the old socket")
            .unwrap();

        let seek = controller
            .execute_command(command(2, CommandAction::Seek { position_ms: 1_000 }))
            .await;
        assert_eq!(
            seek,
            Err("RTSP protocol error: GET /info returned HTTP 503".into())
        );
        peer.await.unwrap();
    }

    #[tokio::test]
    async fn cancelling_handshake_during_ptp_sync_releases_worker_socket() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = socket.local_addr().unwrap();
        let (clock_tx, clock_rx) = oneshot::channel();
        let (offset_tx, mut observer) = watch::channel(0);
        let (worker_offset_tx, offset_rx) = watch::channel(0);
        let worker = PtpWorker(tokio::spawn(async move {
            offset_tx.send(1).unwrap();
            let mut data = [0; 16];
            let _ = socket.recv_from(&mut data).await;
            drop((clock_tx, worker_offset_tx));
        }));

        let mut handshake = Box::pin(wait_for_ptp_sync(
            worker,
            offset_rx,
            clock_rx,
            Duration::from_secs(4),
            Duration::from_secs(1),
        ));
        tokio::select! {
            biased;
            _ = &mut handshake => panic!("handshake finished without a clock"),
            result = observer.changed() => result.unwrap(),
        }
        drop(handshake);
        let ended = timeout(Duration::from_secs(1), observer.changed())
            .await
            .expect("PTP worker must exit during clock wait");
        assert!(ended.is_err());
        UdpSocket::bind(addr).await.expect("PTP socket released");
    }
}

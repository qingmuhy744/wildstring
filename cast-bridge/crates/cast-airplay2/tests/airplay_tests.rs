use std::collections::{BTreeMap, HashMap};
use std::io::{Read, Seek, SeekFrom, Write};
use std::net::Ipv4Addr;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::Duration;

use axum::body::Bytes;
use axum::http::StatusCode;
use axum::routing::get;
use axum::Router;
use cast_airplay2::audio::{
    build_ptp_sync_packet, decode_and_resample_to_alac_frames, parse_retransmit_request,
};
use cast_airplay2::crypto::{
    derive_control_keys, pad_to_n, AudioCipher, ControlCipher, SrpClient, SrpParams,
};
use cast_airplay2::discovery::{
    clean_instance_name, parse_airplay_features_u64, summarize_airplay_features, AirPlayDevice,
    RAOP_SERVICE_TYPE,
};
use cast_airplay2::ptp::{
    apply_ptp_offset, compute_one_way_offset, compute_two_way_offset, PtpHeader, PtpMessageType,
    PtpTimestamp,
};
use cast_airplay2::rtsp::encode_bplist;
use cast_airplay2::tlv8::{
    decode_tlv8, encode_tlv8, pair_setup_m1_transient, pair_setup_m3, TAG_PROOF, TAG_PUBLIC_KEY,
    TAG_SALT, TAG_STATE,
};
use cast_airplay2::{
    AirPlayError, AirPlayPlaybackController, AirPlayPlaybackStatus, AirPlaySender, AudioSource,
    BoxFuture, NativeAirPlaySender, StartTrackRequest,
};
use cast_core::{
    BoundedAudioCache, CacheMode, CommandAction, NodeMessage, PlaybackState, QueueTrack,
    ServerCommand, WildStringClient,
};
use num_bigint::BigUint;
use sha2::{Digest, Sha512};
use tempfile::NamedTempFile;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

#[test]
fn tlv8_roundtrip_splits_and_reassembles_large_values() {
    let big_pk = vec![0xABu8; 384];
    let encoded = encode_tlv8(&[(TAG_STATE, &[0x03]), (TAG_PUBLIC_KEY, &big_pk)]);
    let decoded = decode_tlv8(&encoded).unwrap();
    assert_eq!(decoded.get(&TAG_STATE).unwrap(), &[0x03]);
    assert_eq!(decoded.get(&TAG_PUBLIC_KEY).unwrap(), &big_pk);

    let m1 = pair_setup_m1_transient();
    let m1_map = decode_tlv8(&m1).unwrap();
    assert_eq!(m1_map.get(&0x13).unwrap(), &0x0000_0010u32.to_le_bytes());

    let m3 = pair_setup_m3(&big_pk, &[0x55; 64]);
    let m3_map = decode_tlv8(&m3).unwrap();
    assert_eq!(m3_map.get(&TAG_PROOF).unwrap(), &[0x55; 64]);
}

struct TestSrpPeer {
    params: SrpParams,
    salt: [u8; 16],
    private_key: BigUint,
    public_key: Vec<u8>,
    verifier: BigUint,
}

impl TestSrpPeer {
    fn new() -> Self {
        let params = SrpParams::default();
        let salt = [0x11u8; 16];
        let private_key = BigUint::from_bytes_be(&[0x22u8; 32]);

        let mut outer = Sha512::new();
        outer.update(salt);
        outer.update(Sha512::digest(b"Pair-Setup:3939"));
        let x = BigUint::from_bytes_be(&outer.finalize());
        let verifier = params.g.modpow(&x, &params.n);

        let mut k_h = Sha512::new();
        k_h.update(pad_to_n(&params.n));
        k_h.update(pad_to_n(&params.g));
        let k = BigUint::from_bytes_be(&k_h.finalize());
        let public_key =
            pad_to_n(&((&k * &verifier + params.g.modpow(&private_key, &params.n)) % &params.n));
        Self {
            params,
            salt,
            private_key,
            public_key,
            verifier,
        }
    }

    fn shared_secret(&self, client_public_key: &[u8]) -> Vec<u8> {
        let mut u_h = Sha512::new();
        u_h.update(client_public_key);
        u_h.update(&self.public_key);
        let u = BigUint::from_bytes_be(&u_h.finalize());
        let n = &self.params.n;
        let client_key = BigUint::from_bytes_be(client_public_key);
        let secret = ((client_key * self.verifier.modpow(&u, n)) % n).modpow(&self.private_key, n);
        Sha512::digest(pad_to_n(&secret)).to_vec()
    }
}

#[test]
fn srp_3072_and_hap_ciphers_roundtrip() {
    let peer = TestSrpPeer::new();
    let client = SrpClient::with_private_key(b"Pair-Setup", b"3939", &[0x33u8; 32]);
    let proof = client
        .process_challenge(&peer.salt, &peer.public_key)
        .unwrap();
    let k_srv = peer.shared_secret(&client.public_key());
    assert_eq!(proof.shared_secret, k_srv);

    let mut m2_h = Sha512::new();
    m2_h.update(client.public_key());
    m2_h.update(&proof.client_proof);
    m2_h.update(&k_srv);
    let m2_srv = m2_h.finalize().to_vec();
    assert!(client.verify_server_proof(&m2_srv, &proof.expected_server_proof));

    // HAP ControlCipher multi-block encryption/decryption
    let (write_key, read_key) = derive_control_keys(&proof.shared_secret).unwrap();
    let mut sender_cipher = ControlCipher::new(write_key, read_key);
    let mut peer_cipher = ControlCipher::new(read_key, write_key);
    let large_msg = vec![b'A'; 1500];
    let framed = sender_cipher.encrypt(&large_msg).unwrap();
    let recovered = peer_cipher.decrypt_framed(&framed).unwrap();
    assert_eq!(recovered, large_msg);

    // AudioCipher per-packet encryption/decryption
    let mut audio_cipher = AudioCipher::new([0x7Au8; 32]);
    let payload = b"alac-frame-bytes";
    let (ct, nonce_8, tag_16) = audio_cipher.encrypt_packet(payload, 352 * 4, 0).unwrap();
    assert_eq!(nonce_8, 0u64.to_le_bytes());
    let pt = audio_cipher
        .decrypt_with_trailer(&ct, 352 * 4, 0, &nonce_8, &tag_16)
        .unwrap();
    assert_eq!(pt, payload);
    assert!(audio_cipher
        .decrypt_with_trailer(&ct, 352 * 5, 0, &nonce_8, &tag_16)
        .is_err());
}

#[test]
fn ptp_offset_sign_and_rtcp_pt87_wire_format_match_s260() {
    // Two-way offset: remote clock is +1_000_000 ns ahead of local clock
    let offset_2w = compute_two_way_offset(
        10_000_000, // t1 (remote)
        8_500_000,  // t2 (local) -> t1 - t2 = +1.5ms (1ms offset + 0.5ms delay)
        9_000_000,  // t3 (local)
        10_500_000, // t4 (remote) -> t4 - t3 = +1.5ms (1ms offset + 0.5ms... wait t3->t4 adds delay, so offset=(1.5+1.5)/2? wait delay makes t4 - t3 = offset - delay? Check!)
    );
    assert_eq!(offset_2w, 1_500_000);

    // Explicit symmetric propagation delay d = 500_000ns, remote = local + 1_000_000:
    // t1=10_000_000, t2=9_500_000 (delay 0.5ms => t1-t2=+0.5ms)
    // t3=11_000_000, t4=12_500_000 (delay 0.5ms => t4-t3=+1.5ms)
    let sym = compute_two_way_offset(10_000_000, 9_500_000, 11_000_000, 12_500_000);
    assert_eq!(sym, 1_000_000);

    // One-way S260 fallback: t1 - t2
    let one_way = compute_one_way_offset(50_000_000_000, 1_790_000_000_000_000_000);
    let adjusted = apply_ptp_offset(1_790_000_000_000_000_500, one_way);
    assert_eq!(adjusted, 50_000_000_500);

    // PT=87 packet format check
    let clock_id = [0xAA, 0xBB, 0xCC, 0xFF, 0xFE, 0x11, 0x22, 0x33];
    let pkt = build_ptp_sync_packet(true, 1000, 0x0102_0304_0506_0708, 12_025, &clock_id);
    assert_eq!(pkt[0], 0x90);
    assert_eq!(pkt[1], 0xD7);
    assert_eq!(&pkt[2..4], &[0x00, 0x06]);
    assert_eq!(&pkt[4..8], &1000u32.to_be_bytes());
    assert_eq!(&pkt[8..16], &0x0102_0304_0506_0708u64.to_be_bytes());
    assert_eq!(&pkt[16..20], &12_025u32.to_be_bytes());
    assert_eq!(&pkt[20..28], &clock_id);

    // Retransmit 8-byte PT=85 parsing
    let req = parse_retransmit_request(&[0x80, 0x80 | 85, 0x00, 0x01, 0x01, 0x2C, 0x00, 0x03]);
    assert_eq!(req, Some((300, 3)));

    // PTP timestamp + header serialization roundtrip
    let ts = PtpTimestamp::from_nanos(1_234_567_890_123);
    let parsed_ts = PtpTimestamp::parse(&ts.serialize()).unwrap();
    assert_eq!(parsed_ts, ts);
    let hdr = PtpHeader::new(PtpMessageType::FollowUp, 77);
    let parsed_hdr = PtpHeader::parse(&hdr.serialize()).unwrap();
    assert_eq!(parsed_hdr.sequence_id, 77);
}

#[test]
fn discovery_parsers_decode_s260_features_and_raop_names() {
    let mask = parse_airplay_features_u64("0x445F8A00,0x801C340").unwrap();
    assert_eq!(mask, 0x0801_C340_445F_8A00);
    let flags = summarize_airplay_features(mask);
    assert!(flags.iter().any(|f| f == "bit41:ptp_clock"));
    assert!(flags.iter().any(|f| f == "bit48:transient_pairing"));
    assert_eq!(
        clean_instance_name(
            "6C1629026BD9@EDIFIER S260 6BD9._raop._tcp.local.",
            RAOP_SERVICE_TYPE
        ),
        "EDIFIER S260 6BD9"
    );
}

fn write_test_wav(sample_rate: u32, channels: u16, duration_ms: u32) -> NamedTempFile {
    let mut file = tempfile::Builder::new().suffix(".wav").tempfile().unwrap();
    let total_frames = (sample_rate * duration_ms) / 1000;
    let data_bytes = total_frames * (channels as u32) * 2;
    let byte_rate = sample_rate * (channels as u32) * 2;
    let block_align = channels * 2;

    let mut hdr = Vec::with_capacity(44);
    hdr.extend_from_slice(b"RIFF");
    hdr.extend_from_slice(&(36 + data_bytes).to_le_bytes());
    hdr.extend_from_slice(b"WAVE");
    hdr.extend_from_slice(b"fmt ");
    hdr.extend_from_slice(&16u32.to_le_bytes());
    hdr.extend_from_slice(&1u16.to_le_bytes()); // PCM
    hdr.extend_from_slice(&channels.to_le_bytes());
    hdr.extend_from_slice(&sample_rate.to_le_bytes());
    hdr.extend_from_slice(&byte_rate.to_le_bytes());
    hdr.extend_from_slice(&block_align.to_le_bytes());
    hdr.extend_from_slice(&16u16.to_le_bytes());
    hdr.extend_from_slice(b"data");
    hdr.extend_from_slice(&data_bytes.to_le_bytes());
    file.write_all(&hdr).unwrap();

    let mut pcm = Vec::with_capacity(data_bytes as usize);
    for i in 0..total_frames {
        let phase = 2.0 * std::f32::consts::PI * 440.0 * (i as f32) / (sample_rate as f32);
        let sample = (phase.sin() * 12000.0) as i16;
        for _ in 0..channels {
            pcm.extend_from_slice(&sample.to_le_bytes());
        }
    }
    file.write_all(&pcm).unwrap();
    file.flush().unwrap();
    file
}

#[test]
fn decoupled_decoder_resamples_44k_48k_96k_into_alac_frames() {
    for (rate, ch) in [(44_100, 2), (48_000, 2), (96_000, 1)] {
        let wav = write_test_wav(rate, ch, 200);
        let (dur_ms, packets) = decode_and_resample_to_alac_frames(wav.path(), 0).unwrap();
        assert!(dur_ms.unwrap_or(0) >= 190);
        // 200ms @ 44.1kHz = 8820 samples => ~25..26 packets of 352 frames
        assert!(
            packets.len() >= 24 && packets.len() <= 27,
            "unexpected ALAC packet count {} for {}Hz/{}ch",
            packets.len(),
            rate,
            ch
        );
        assert!(packets.iter().all(|p| !p.is_empty()));
    }
}

#[derive(Default)]
struct MockSenderState {
    started: Vec<(String, String, u64, f32, bool)>,
    paused: usize,
    resumed: usize,
    seeks: Vec<u64>,
    volumes: Vec<f32>,
    mutes: Vec<bool>,
    stopped: usize,
    statuses: HashMap<String, AirPlayPlaybackStatus>,
    sources: HashMap<String, AudioSource>,
    reopened_byte: Option<u8>,
    startup_gate: Option<(Arc<tokio::sync::Notify>, Arc<tokio::sync::Notify>)>,
}

struct MockAirPlaySender {
    state: Arc<StdMutex<MockSenderState>>,
}

impl AirPlaySender for MockAirPlaySender {
    fn start_track(&self, req: StartTrackRequest) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let id = req.device.id.clone();
        let title = req.metadata.title.clone();
        let pos = req.start_position_ms;
        let vol = req.volume;
        let muted = req.muted;
        let dur = req.metadata.duration_ms;
        Box::pin(async move {
            let gate = self.state.lock().unwrap().startup_gate.take();
            if let Some((started, finish)) = gate {
                started.notify_one();
                finish.notified().await;
            }
            let mut g = self.state.lock().unwrap();
            g.started.push((id.clone(), title, pos, vol, muted));
            g.sources.insert(id.clone(), req.source);
            g.statuses.insert(
                id,
                AirPlayPlaybackStatus {
                    state: PlaybackState::Playing,
                    position_ms: pos,
                    duration_ms: dur,
                    eof_reached: false,
                    packets_sent: 0,
                    max_encode_us: 0,
                    error: None,
                },
            );
            Ok(())
        })
    }

    fn pause(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let id = device_id.to_string();
        Box::pin(async move {
            let mut g = self.state.lock().unwrap();
            g.paused += 1;
            if let Some(st) = g.statuses.get_mut(&id) {
                st.state = PlaybackState::Paused;
            }
            Ok(())
        })
    }

    fn resume(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let id = device_id.to_string();
        Box::pin(async move {
            let mut g = self.state.lock().unwrap();
            g.resumed += 1;
            if let Some(st) = g.statuses.get_mut(&id) {
                st.state = PlaybackState::Playing;
            }
            Ok(())
        })
    }

    fn seek(&self, device_id: &str, position_ms: u64) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let id = device_id.to_string();
        Box::pin(async move {
            let mut g = self.state.lock().unwrap();
            // Mirror the native sender's restart from a cloned source on seek.
            if let Some(AudioSource::Cached { lease, .. }) = g.sources.get(&id).cloned() {
                if let cast_core::CachePayload::File { path, len } = &lease.entry().payload {
                    let mut file = std::fs::File::open(path)?;
                    file.seek(SeekFrom::Start(len / 2))?;
                    let mut byte = [0];
                    file.read_exact(&mut byte)?;
                    g.reopened_byte = Some(byte[0]);
                }
            }
            g.seeks.push(position_ms);
            if let Some(st) = g.statuses.get_mut(&id) {
                st.position_ms = position_ms;
            }
            Ok(())
        })
    }

    fn set_volume(&self, _device_id: &str, volume: f32) -> BoxFuture<'_, Result<(), AirPlayError>> {
        Box::pin(async move {
            self.state.lock().unwrap().volumes.push(volume);
            Ok(())
        })
    }

    fn set_mute(&self, _device_id: &str, muted: bool) -> BoxFuture<'_, Result<(), AirPlayError>> {
        Box::pin(async move {
            self.state.lock().unwrap().mutes.push(muted);
            Ok(())
        })
    }

    fn stop(&self, device_id: &str) -> BoxFuture<'_, Result<(), AirPlayError>> {
        let id = device_id.to_string();
        Box::pin(async move {
            let mut g = self.state.lock().unwrap();
            g.stopped += 1;
            g.statuses.remove(&id);
            g.sources.remove(&id);
            Ok(())
        })
    }

    fn status(&self, device_id: &str) -> BoxFuture<'_, Option<AirPlayPlaybackStatus>> {
        let id = device_id.to_string();
        Box::pin(async move { self.state.lock().unwrap().statuses.get(&id).cloned() })
    }
}

#[tokio::test]
async fn record_timeout_fails_play_queue_without_installing_a_session() {
    async fn request(
        stream: &mut TcpStream,
        mut cipher: Option<&mut ControlCipher>,
    ) -> (String, Vec<u8>) {
        let mut bytes = Vec::new();
        let (method, header_end, total_len) = loop {
            if let Some(cipher) = cipher.as_deref_mut() {
                let len = stream.read_u16_le().await.unwrap();
                let mut block = vec![0; usize::from(len) + 16];
                stream.read_exact(&mut block).await.unwrap();
                bytes.extend(cipher.decrypt_block(&block, len).unwrap());
            } else {
                bytes.push(stream.read_u8().await.unwrap());
            }
            if let Some(end) = bytes.windows(4).position(|w| w == b"\r\n\r\n") {
                let head = std::str::from_utf8(&bytes[..end]).unwrap();
                let method = head.lines().next().unwrap().to_string();
                let body_len = head
                    .lines()
                    .find_map(|line| line.strip_prefix("Content-Length: "))
                    .map_or(0, |len| len.parse::<usize>().unwrap());
                break (method, end + 4, end + 4 + body_len);
            }
        };
        if cipher.is_none() {
            bytes.resize(total_len, 0);
            stream.read_exact(&mut bytes[header_end..]).await.unwrap();
        }
        assert_eq!(bytes.len(), total_len);
        (method, bytes.split_off(header_end))
    }

    fn reply(status: &str, body: &[u8]) -> Vec<u8> {
        let mut response = format!(
            "RTSP/1.0 {status}\r\nContent-Length: {}\r\n\r\n",
            body.len()
        )
        .into_bytes();
        response.extend_from_slice(body);
        response
    }

    let receiver = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let device = AirPlayDevice::direct("127.0.0.1", receiver.local_addr().unwrap().port(), None);
    let peer_task = tokio::spawn(async move {
        let (mut stream, _) = receiver.accept().await.unwrap();
        assert_eq!(request(&mut stream, None).await.0, "GET /info RTSP/1.0");
        stream.write_all(&reply("200 OK", &[])).await.unwrap();

        let peer = TestSrpPeer::new();
        let m2 = encode_tlv8(&[(TAG_SALT, &peer.salt), (TAG_PUBLIC_KEY, &peer.public_key)]);
        assert_eq!(
            request(&mut stream, None).await.0,
            "POST /pair-setup RTSP/1.0"
        );
        stream.write_all(&reply("200 OK", &m2)).await.unwrap();

        let (line, m3) = request(&mut stream, None).await;
        assert_eq!(line, "POST /pair-setup RTSP/1.0");
        let m3 = decode_tlv8(&m3).unwrap();
        let secret = peer.shared_secret(&m3[&TAG_PUBLIC_KEY]);
        let mut proof = Sha512::new();
        proof.update(&m3[&TAG_PUBLIC_KEY]);
        proof.update(&m3[&TAG_PROOF]);
        proof.update(&secret);
        let m4 = encode_tlv8(&[(TAG_PROOF, &proof.finalize())]);
        stream.write_all(&reply("200 OK", &m4)).await.unwrap();

        let (write_key, read_key) = derive_control_keys(&secret).unwrap();
        let mut cipher = ControlCipher::new(read_key, write_key);
        assert_eq!(
            request(&mut stream, Some(&mut cipher)).await.0,
            "OPTIONS * RTSP/1.0"
        );
        stream
            .write_all(&cipher.encrypt(&reply("501 Not Implemented", &[])).unwrap())
            .await
            .unwrap();

        let phase1 = encode_bplist(&BTreeMap::from([("eventPort", 0u16)])).unwrap();
        let phase2 = encode_bplist(&BTreeMap::from([(
            "streams",
            [BTreeMap::from([
                ("type", 96u16),
                ("dataPort", 7000),
                ("controlPort", 7001),
            ])],
        )]))
        .unwrap();
        for body in [phase1, phase2] {
            assert!(request(&mut stream, Some(&mut cipher))
                .await
                .0
                .starts_with("SETUP "));
            stream
                .write_all(&cipher.encrypt(&reply("200 OK", &body)).unwrap())
                .await
                .unwrap();
        }

        assert!(request(&mut stream, Some(&mut cipher))
            .await
            .0
            .starts_with("RECORD "));
        // The receiver stalls at RECORD. The sender must retire the socket at its deadline.
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(4), stream.read(&mut [0u8; 1]))
                .await
                .unwrap()
                .unwrap(),
            0
        );
    });

    let audio = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get(|| async {
            (
                [("content-type", "audio/mpeg")],
                Bytes::from_static(include_bytes!(
                    "../../../../tests/fixtures/audio/playback.mp3"
                )),
            )
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let audio_task = tokio::spawn(async move { axum::serve(listener, audio).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024 * 1024, false).unwrap();
    let sender = Arc::new(NativeAirPlaySender::new());
    let controller = AirPlayPlaybackController::new(sender.clone(), cache, Some(upstream));
    controller.update_devices(vec![device.clone()]).await;
    let result = controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: device.id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: "record-timeout".into(),
                    title: "Track".into(),
                    artist: String::new(),
                    album: String::new(),
                    duration_ms: None,
                    mime_type: Some("audio/mpeg".into()),
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: None,
            },
        })
        .await;
    audio_task.abort();

    assert_eq!(result, Err("RTSP protocol error: RECORD timed out".into()));
    assert!(sender.status(&device.id).await.is_none());
    assert!(controller.poll_states().await.is_empty());
    peer_task.await.unwrap();
}

#[tokio::test]
async fn airplay_controller_queue_controls_opus_transcode_and_eof_advance() {
    let requested_queries = Arc::new(StdMutex::new(Vec::<String>::new()));
    let queries_clone = Arc::clone(&requested_queries);
    let upstream_app = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get(move |req: axum::extract::Request| {
            let q = req.uri().query().unwrap_or("").to_string();
            queries_clone.lock().unwrap().push(q);
            async {
                (
                    StatusCode::OK,
                    [("content-type", "audio/mp4")],
                    Bytes::from_static(b"mock-aac-or-audio-bytes"),
                )
            }
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let up_addr = listener.local_addr().unwrap();
    let up_task = tokio::spawn(async move {
        let _ = axum::serve(listener, upstream_app).await;
    });

    let sender_state = Arc::new(StdMutex::new(MockSenderState::default()));
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::clone(&sender_state),
    });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024 * 1024, false).unwrap();
    let upstream = WildStringClient::new(&format!("http://{up_addr}"), "cast_node_secret").unwrap();
    let controller = AirPlayPlaybackController::new(sender, cache.clone(), Some(upstream));

    let dev = AirPlayDevice::direct("192.168.21.123", 7000, Some("EDIFIER S260"));
    let cast_devs = controller.update_devices(vec![dev]).await;
    assert_eq!(cast_devs.len(), 1);
    let dev_id = cast_devs[0].id.clone();

    let msg = controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: dev_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "t-opus".into(),
                        title: "Opus Song".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(12_000),
                        mime_type: Some("audio/opus".into()),
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t-flac".into(),
                        title: "FLAC Song".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(15_000),
                        mime_type: Some("audio/flac".into()),
                        ..QueueTrack::default()
                    },
                ],
                start_index: 0,
                position_ms: Some(2_000),
            },
        })
        .await
        .unwrap();
    assert!(matches!(
        msg[0],
        NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing,
            ..
        }
    ));
    let first_query = requested_queries.lock().unwrap().first().unwrap().clone();
    assert!(
        first_query.contains("format=aac") && first_query.contains("bitrate_kbps=256"),
        "expected AAC transcode query params, got {first_query:?}"
    );

    // Volume, Pause, Resume, Seek
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id.clone(),
            action: CommandAction::SetVolume { volume: 20 },
        })
        .await
        .unwrap();
    controller
        .execute_command(ServerCommand {
            command_id: 3,
            device_id: dev_id.clone(),
            action: CommandAction::Pause,
        })
        .await
        .unwrap();
    controller
        .execute_command(ServerCommand {
            command_id: 4,
            device_id: dev_id.clone(),
            action: CommandAction::Resume,
        })
        .await
        .unwrap();
    controller
        .execute_command(ServerCommand {
            command_id: 5,
            device_id: dev_id.clone(),
            action: CommandAction::Seek { position_ms: 5_000 },
        })
        .await
        .unwrap();

    // EOF triggers auto-advance to Track 2 ("t-flac")
    {
        let mut g = sender_state.lock().unwrap();
        g.statuses.get_mut(&dev_id).unwrap().eof_reached = true;
    }
    let updates = controller.poll_states().await;
    assert_eq!(updates.len(), 1);
    match &updates[0] {
        NodeMessage::PlaybackStateUpdate {
            state, track_id, ..
        } => {
            assert_eq!(*state, PlaybackState::Playing);
            assert_eq!(track_id.as_deref(), Some("t-flac"));
        }
        other => panic!("unexpected update {other:?}"),
    }

    assert!(cache.get("track:t-opus:aac").is_none());
    assert!(cache.get("track:t-flac").is_some());

    // EOF releases the local sender even when discovery misses the speaker.
    controller.update_devices(vec![]).await;
    {
        let mut g = sender_state.lock().unwrap();
        g.statuses.get_mut(&dev_id).unwrap().eof_reached = true;
    }
    let final_updates = controller.poll_states().await;
    assert!(matches!(
        final_updates[0],
        NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped,
            ..
        }
    ));

    assert_eq!(cache.current_bytes(), 0);
    let g = sender_state.lock().unwrap();
    assert_eq!(g.started.len(), 2);
    assert_eq!(g.paused, 1);
    assert_eq!(g.resumed, 1);
    assert_eq!(g.seeks, vec![5_000]);
    assert!(g.volumes.iter().any(|v| (*v - 0.20).abs() < 0.01));
    assert!(g.stopped >= 1);

    up_task.abort();
}

#[tokio::test]
async fn podcast_eof_preserves_the_bookmark_until_an_explicit_next() {
    let app = Router::new().route(
        "/api/v1/podcasts/episodes/{id}/stream",
        get(|| async { Bytes::from_static(b"audio") }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let devices = controller
        .update_devices(vec![AirPlayDevice::direct("127.0.0.1", 7000, None)])
        .await;
    let id = &devices[0].id;
    let command = |action| ServerCommand {
        command_id: 1,
        device_id: id.clone(),
        action,
    };

    for duration_ms in [Some(1_800_000), None] {
        let tracks = ["podcast_ep_a", "podcast_ep_b"]
            .into_iter()
            .map(|track_id| QueueTrack {
                track_id: track_id.into(),
                title: track_id.into(),
                artist: String::new(),
                album: String::new(),
                duration_ms,
                mime_type: None,
                ..QueueTrack::default()
            })
            .collect();
        controller
            .execute_command(command(CommandAction::PlayQueue {
                tracks,
                start_index: 0,
                position_ms: Some(1_790_000),
            }))
            .await
            .unwrap();
        {
            let mut state = sender.state.lock().unwrap();
            let status = state.statuses.get_mut(id).unwrap();
            status.position_ms = 0;
            status.eof_reached = true;
        }
        let updates = controller.poll_states().await;
        assert!(
            matches!(updates.as_slice(), [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped, queue_index: None, track_id: Some(track),
            stop_reason: Some(reason), position_ms, ..
        }] if track == "podcast_ep_a" && reason == "ended" && *position_ms == duration_ms.unwrap_or(1_790_000))
        );
        assert_eq!(cache.current_bytes(), 0);
        assert!(controller.poll_states().await.is_empty());
        let next = controller
            .execute_command(command(CommandAction::Next))
            .await
            .unwrap();
        assert!(matches!(
            next.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                queue_index: Some(1),
                stop_reason: None,
                state: PlaybackState::Playing,
                ..
            }]
        ));
        let stop = controller
            .execute_command(command(CommandAction::Stop))
            .await
            .unwrap();
        assert!(matches!(
            stop.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Stopped,
                stop_reason: None,
                queue_index: None,
                ..
            }]
        ));
    }
    server.abort();
}

#[tokio::test]
async fn shared_cache_streams_dlna_and_keeps_airplay_seekable_under_pressure() {
    use axum::extract::Path;
    use cast_core::proxy::ProxyTrack;
    use cast_core::LanProxy;

    const MIB: usize = 1024 * 1024;
    let app = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get(|Path(id): Path<String>| async move {
            let (size, byte) = match id.as_str() {
                "airplay" => (30 * MIB, b'a'),
                "dlna" => (40 * MIB, b'd'),
                _ => panic!("unexpected source {id}"),
            };
            (
                [("content-type", "audio/wav")],
                Bytes::from(vec![byte; size]),
            )
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();
    let task = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let upstream = WildStringClient::new(&format!("http://{addr}"), "cast_node_secret").unwrap();
    let dir = tempfile::tempdir().unwrap();
    let cache = BoundedAudioCache::new(CacheMode::TempDir, dir.path(), 64 * MIB, false).unwrap();
    let proxy = LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
        .await
        .unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller =
        AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream.clone()));
    let devices = controller
        .update_devices(vec![AirPlayDevice::direct("127.0.0.1", 7000, None)])
        .await;
    let command = |action| ServerCommand {
        command_id: 1,
        device_id: devices[0].id.clone(),
        action,
    };

    controller
        .execute_command(command(CommandAction::PlayQueue {
            tracks: vec![QueueTrack {
                track_id: "airplay".into(),
                title: "AirPlay track".into(),
                artist: String::new(),
                album: String::new(),
                duration_ms: Some(30_000),
                mime_type: Some("audio/wav".into()),
                ..QueueTrack::default()
            }],
            start_index: 0,
            position_ms: None,
        }))
        .await
        .unwrap();
    assert_eq!(cache.current_bytes(), 30 * MIB);

    let dlna = ProxyTrack::prepare(
        &cache,
        &upstream,
        &QueueTrack {
            track_id: "dlna".into(),
            ..QueueTrack::default()
        },
    )
    .await
    .unwrap();
    let token = proxy
        .register_track_session(dlna, String::new(), None)
        .unwrap();
    let response = reqwest::get(proxy.stream_url(&token)).await.unwrap();
    assert_eq!(response.content_length(), Some(40 * MIB as u64));
    let audio = response.bytes().await.unwrap();
    assert_eq!(audio.len(), 40 * MIB);
    assert_eq!(audio[0], b'd');
    assert_eq!(cache.current_bytes(), 30 * MIB);

    cache
        .put_bytes("churn", "audio/wav", Bytes::from(vec![0; 34 * MIB]))
        .unwrap();
    assert_eq!(cache.current_bytes(), 64 * MIB);
    assert!(cache
        .put_bytes("too-large", "audio/wav", Bytes::from(vec![0; 35 * MIB]))
        .is_err());
    controller
        .execute_command(command(CommandAction::Seek { position_ms: 5_000 }))
        .await
        .unwrap();
    assert_eq!(sender.state.lock().unwrap().reopened_byte, Some(b'a'));

    controller
        .execute_command(command(CommandAction::Stop))
        .await
        .unwrap();
    assert!(cache.get("track:airplay").is_none());
    assert_eq!(cache.current_bytes(), 34 * MIB);
    proxy.shutdown().await;
    task.abort();
}

#[tokio::test]
async fn airplay_replaces_large_tracks_and_releases_paused_lease_after_three_misses() {
    use axum::extract::Path;
    use axum::response::IntoResponse;

    const MIB: usize = 1024 * 1024;
    const TRACK_SIZE: usize = 35 * MIB;
    let app = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get(|Path(id): Path<String>| async move {
            if id == "missing" {
                return StatusCode::NOT_FOUND.into_response();
            }
            let fill = id.as_bytes()[0];
            (
                [("content-type", "audio/wav")],
                Bytes::from(vec![fill; TRACK_SIZE]),
            )
                .into_response()
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let dir = tempfile::tempdir().unwrap();
    let cache = BoundedAudioCache::new(CacheMode::TempDir, dir.path(), 64 * MIB, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let device = AirPlayDevice::direct("127.0.0.1", 7000, None);
    let id = controller
        .update_devices(vec![device.clone()])
        .await
        .remove(0)
        .id;
    let command = |action| ServerCommand {
        command_id: 1,
        device_id: id.clone(),
        action,
    };
    let track = |id: &str| QueueTrack {
        track_id: id.into(),
        title: id.into(),
        artist: String::new(),
        album: String::new(),
        duration_ms: Some(30_000),
        mime_type: Some("audio/wav".into()),
        ..QueueTrack::default()
    };

    for (action, expected, index, evicted) in [
        (
            CommandAction::PlayQueue {
                tracks: vec![track("first"), track("first"), track("second")],
                start_index: 0,
                position_ms: None,
            },
            "first",
            0,
            "second",
        ),
        (CommandAction::Next, "first", 1, "second"),
        (CommandAction::Next, "second", 2, "first"),
        (CommandAction::Previous, "first", 1, "second"),
        (
            CommandAction::PlayQueue {
                tracks: vec![track("second")],
                start_index: 0,
                position_ms: None,
            },
            "second",
            0,
            "first",
        ),
    ] {
        let messages = controller.execute_command(command(action)).await.unwrap();
        assert!(matches!(&messages[..],
            [NodeMessage::PlaybackStateUpdate { track_id: Some(id), state: PlaybackState::Playing, queue_index: Some(actual), .. }]
                if id == expected && *actual == index
        ));
        assert!(cache.get(&format!("track:{evicted}")).is_none());
        assert_eq!(cache.current_bytes(), TRACK_SIZE);
    }
    controller
        .execute_command(command(CommandAction::Seek { position_ms: 5_000 }))
        .await
        .unwrap();
    assert_eq!(sender.state.lock().unwrap().reopened_byte, Some(b's'));
    let failed = controller
        .execute_command(command(CommandAction::PlayQueue {
            tracks: vec![track("missing")],
            start_index: 0,
            position_ms: None,
        }))
        .await;
    assert!(failed.is_err());
    assert_eq!(cache.current_bytes(), 0);
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped,
            ..
        }]
    ));
    controller
        .execute_command(command(CommandAction::PlayQueue {
            tracks: vec![track("second")],
            start_index: 0,
            position_ms: None,
        }))
        .await
        .unwrap();
    controller
        .execute_command(command(CommandAction::Pause))
        .await
        .unwrap();
    controller.update_devices(vec![]).await;
    controller.update_devices(vec![device]).await;
    for _ in 0..2 {
        controller.update_devices(vec![]).await;
        assert_eq!(cache.current_bytes(), TRACK_SIZE);
    }
    controller.update_devices(vec![]).await;
    assert_eq!(cache.current_bytes(), 0);
    assert!(sender.status(&id).await.is_none());
    assert!(controller.poll_states().await.is_empty());
    server.abort();
}

#[test]
fn paused_audio_pipeline_joins_workers_on_stop() {
    use cast_airplay2::DecoupledAudioPipeline;
    use std::net::UdpSocket;
    use std::sync::mpsc;
    use std::time::Duration;

    let (stopped_tx, stopped_rx) = mpsc::channel();
    let worker = std::thread::spawn(move || {
        let wav = write_test_wav(44_100, 2, 4_000);
        let receiver = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let destination = receiver.local_addr().unwrap();
        let control = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let (_offset_tx, offset_rx) = tokio::sync::watch::channel(0);
        let mut pipeline = DecoupledAudioPipeline::start(
            AudioSource::File(wav.path().into()),
            Some("audio/wav".into()),
            0,
            destination,
            destination,
            control,
            [0; 32],
            22_050,
            offset_rx,
            [0; 8],
        )
        .unwrap();
        pipeline.set_paused(true);
        // Let the decoder fill the channel while the pacing thread is paused.
        std::thread::sleep(Duration::from_millis(200));
        pipeline.stop();
        stopped_tx.send(()).unwrap();
    });
    stopped_rx
        .recv_timeout(Duration::from_secs(3))
        .expect("paused pipeline should stop promptly");
    worker.join().unwrap();
}

#[tokio::test]
async fn airplay_discards_startup_at_deadline_or_on_stop() {
    use axum::extract::Path;
    use tokio::sync::Notify;
    use tokio::time::{timeout, Duration, Instant};

    let download_entered = Arc::new(Notify::new());
    let finish_download = Arc::new(Notify::new());
    let app = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get({
            let download_entered = download_entered.clone();
            let finish_download = finish_download.clone();
            move |Path(id): Path<String>| {
                let download_entered = download_entered.clone();
                let finish_download = finish_download.clone();
                async move {
                    if id == "slow" {
                        download_entered.notify_one();
                        finish_download.notified().await;
                    }
                    ([("content-type", "audio/wav")], "audio")
                }
            }
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let device = AirPlayDevice::direct("127.0.0.1", 7000, None);
    let device_id = controller.update_devices(vec![device]).await.remove(0).id;

    let sender_entered = Arc::new(Notify::new());
    let finish_handshake = Arc::new(Notify::new());
    for (id, entered, stop) in [
        ("slow", &download_entered, false),
        ("ready", &sender_entered, false),
        ("ready", &sender_entered, true),
    ] {
        sender.state.lock().unwrap().startup_gate =
            Some((sender_entered.clone(), finish_handshake.clone()));
        let command = ServerCommand {
            command_id: 1,
            device_id: device_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: id.into(),
                    title: id.into(),
                    artist: String::new(),
                    album: String::new(),
                    duration_ms: None,
                    mime_type: None,
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: None,
            },
        };
        let deadline = if stop {
            Instant::now() + Duration::from_secs(5)
        } else {
            Instant::now() + Duration::from_millis(500)
        };
        let (outcome, ()) =
            tokio::join!(controller.execute_command_until(command, deadline), async {
                timeout(Duration::from_secs(1), entered.notified())
                    .await
                    .unwrap();
                if stop {
                    let stopped = timeout(
                        Duration::from_secs(1),
                        controller.execute_command(ServerCommand {
                            command_id: 2,
                            device_id: device_id.clone(),
                            action: CommandAction::Stop,
                        }),
                    )
                    .await
                    .expect("stop interrupts the handshake")
                    .unwrap();
                    assert!(matches!(
                        stopped.as_slice(),
                        [NodeMessage::PlaybackStateUpdate {
                            state: PlaybackState::Stopped,
                            queue_index: None,
                            ..
                        }]
                    ));
                }
            },);
        let expected = if stop {
            "airplay_start_cancelled"
        } else {
            "airplay_command_timeout"
        };
        assert_eq!(outcome, Err(expected.into()));
        assert!(sender.state.lock().unwrap().started.is_empty());
        assert!(controller.poll_states().await.is_empty());
    }
    server.abort();
}

#[tokio::test]
async fn decode_error_does_not_report_ended_or_pad_full_duration() {
    let app = Router::new()
        .route(
            "/api/v1/podcasts/episodes/{id}/stream",
            get(|| async { Bytes::from_static(b"podcast-audio") }),
        )
        .route(
            "/api/v1/tracks/{id}/stream",
            get(|| async { Bytes::from_static(b"music-audio") }),
        );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let id = controller
        .update_devices(vec![AirPlayDevice::direct("127.0.0.1", 7000, None)])
        .await
        .remove(0)
        .id;

    // 1) Podcast hits an unrecoverable decode error mid-stream: must NOT report ended or pad to 1800s.
    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: "podcast_ep_corrupt".into(),
                    title: "Corrupt Episode".into(),
                    artist: String::new(),
                    album: String::new(),
                    duration_ms: Some(1_800_000),
                    mime_type: Some("audio/mpeg".into()),
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: Some(120_000),
            },
        })
        .await
        .unwrap();
    {
        let mut g = sender.state.lock().unwrap();
        let st = g.statuses.get_mut(&id).unwrap();
        st.state = PlaybackState::Error;
        st.position_ms = 600_000;
        st.eof_reached = false;
        st.error = Some("audio container read failed: broken pipe".into());
    }
    let updates = controller.poll_states().await;
    assert_eq!(updates.len(), 1);
    match &updates[0] {
        NodeMessage::PlaybackStateUpdate {
            state,
            stop_reason,
            queue_index,
            track_id,
            position_ms,
            error,
            ..
        } => {
            assert_eq!(*state, PlaybackState::Error);
            assert_eq!(*stop_reason, None);
            assert_eq!(*queue_index, None);
            assert_eq!(track_id.as_deref(), Some("podcast_ep_corrupt"));
            assert_eq!(*position_ms, 600_000);
            assert_eq!(
                error.as_deref(),
                Some("audio container read failed: broken pipe")
            );
        }
        other => panic!("unexpected update {other:?}"),
    }
    assert_eq!(cache.current_bytes(), 0);
    assert!(controller.poll_states().await.is_empty());

    // 2) Music track hitting decode error must NOT auto-advance to next music track or report ended.
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "m1".into(),
                        title: "Music 1".into(),
                        artist: String::new(),
                        album: String::new(),
                        duration_ms: Some(240_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "m2".into(),
                        title: "Music 2".into(),
                        artist: String::new(),
                        album: String::new(),
                        duration_ms: Some(240_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
                    },
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();
    {
        let mut g = sender.state.lock().unwrap();
        let st = g.statuses.get_mut(&id).unwrap();
        st.state = PlaybackState::Error;
        st.position_ms = 42_000;
        st.eof_reached = false;
        st.error = Some("audio decode failed: invalid frame".into());
    }
    let updates = controller.poll_states().await;
    assert_eq!(updates.len(), 1);
    match &updates[0] {
        NodeMessage::PlaybackStateUpdate {
            state,
            stop_reason,
            queue_index,
            track_id,
            position_ms,
            error,
            ..
        } => {
            assert_eq!(*state, PlaybackState::Error);
            assert_eq!(*stop_reason, None);
            assert_eq!(*queue_index, None);
            assert_eq!(track_id.as_deref(), Some("m1"));
            assert_eq!(*position_ms, 42_000);
            assert_eq!(error.as_deref(), Some("audio decode failed: invalid frame"));
        }
        other => panic!("unexpected update {other:?}"),
    }
    assert_eq!(sender.state.lock().unwrap().started.len(), 2);
    assert_eq!(cache.current_bytes(), 0);
    server.abort();
}

#[tokio::test]
async fn mixed_music_to_podcast_queue_stops_for_client_while_music_to_music_advances() {
    let app = Router::new()
        .route(
            "/api/v1/tracks/{id}/stream",
            get(|| async { Bytes::from_static(b"music-audio") }),
        )
        .route(
            "/api/v1/podcasts/episodes/{id}/stream",
            get(|| async { Bytes::from_static(b"podcast-audio") }),
        );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let id = controller
        .update_devices(vec![AirPlayDevice::direct("127.0.0.1", 7000, None)])
        .await
        .remove(0)
        .id;

    let item = |track_id: &str, duration_ms: Option<u64>| QueueTrack {
        track_id: track_id.into(),
        title: track_id.into(),
        artist: String::new(),
        album: String::new(),
        duration_ms,
        mime_type: None,
        ..QueueTrack::default()
    };

    // [Music, Podcast] -> Music ends with stop_reason="ended", does NOT auto-advance into Podcast.
    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    item("m1", Some(180_000)),
                    item("podcast_ep_1", Some(1_800_000)),
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();
    sender
        .state
        .lock()
        .unwrap()
        .statuses
        .get_mut(&id)
        .unwrap()
        .eof_reached = true;
    let updates = controller.poll_states().await;
    assert!(matches!(
        updates.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped,
            track_id: Some(ref track),
            queue_index: None,
            stop_reason: Some(ref reason),
            position_ms: 180_000,
            ..
        }] if track == "m1" && reason == "ended"
    ));
    assert_eq!(cache.current_bytes(), 0);
    assert_eq!(sender.state.lock().unwrap().started.len(), 1);
    assert!(controller.poll_states().await.is_empty());

    // [Music, Music] -> still auto-advances normally on EOF.
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![item("m1", Some(180_000)), item("m2", Some(200_000))],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();
    sender
        .state
        .lock()
        .unwrap()
        .statuses
        .get_mut(&id)
        .unwrap()
        .eof_reached = true;
    let updates = controller.poll_states().await;
    assert!(matches!(
        updates.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing,
            track_id: Some(ref track),
            queue_index: Some(1),
            stop_reason: None,
            ..
        }] if track == "m2"
    ));
    assert_eq!(sender.state.lock().unwrap().started.len(), 3);
    server.abort();
}

#[tokio::test]
async fn chapter_start_and_seek_use_file_time_while_reports_use_chapter_time() {
    let app = Router::new().route(
        "/api/v1/books/b/audiobook/files/0/stream",
        get(|| async { Bytes::from_static(b"audio") }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let upstream = WildStringClient::new(
        &format!("http://{}", listener.local_addr().unwrap()),
        "cast_node_secret",
    )
    .unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let sender = Arc::new(MockAirPlaySender {
        state: Arc::default(),
    });
    let controller = AirPlayPlaybackController::new(sender.clone(), cache.clone(), Some(upstream));
    let id = controller
        .update_devices(vec![AirPlayDevice::direct("127.0.0.1", 7000, None)])
        .await
        .remove(0)
        .id;
    let command = |action| ServerCommand {
        command_id: 1,
        device_id: id.clone(),
        action,
    };
    let track = QueueTrack {
        track_id: "book_ch_b_2".into(),
        title: "Chapter".into(),
        stream_path: Some("/api/v1/books/b/audiobook/files/0/stream".into()),
        clip_start_ms: Some(20_000),
        clip_end_ms: Some(30_000),
        duration_ms: Some(10_000),
        ..Default::default()
    };
    let initial = controller
        .execute_command(command(CommandAction::PlayQueue {
            tracks: vec![track],
            start_index: 0,
            position_ms: Some(2_000),
        }))
        .await
        .unwrap();
    assert!(matches!(
        initial.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            position_ms: 2_000,
            duration_ms: Some(10_000),
            ..
        }]
    ));
    assert_eq!(sender.state.lock().unwrap().started[0].2, 22_000);
    let sought = controller
        .execute_command(command(CommandAction::Seek { position_ms: 4_000 }))
        .await
        .unwrap();
    assert!(matches!(
        sought.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            position_ms: 4_000,
            duration_ms: Some(10_000),
            ..
        }]
    ));
    {
        let mut guard = sender.state.lock().unwrap();
        assert_eq!(guard.seeks, [24_000]);
        let status = guard.statuses.get_mut(&id).unwrap();
        status.position_ms = 25_000;
        status.duration_ms = Some(60_000);
    }
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            position_ms: 5_000,
            duration_ms: Some(10_000),
            ..
        }]
    ));
    controller
        .execute_command(command(CommandAction::Stop))
        .await
        .unwrap();
    assert_eq!(cache.current_bytes(), 0);
    server.abort();
}

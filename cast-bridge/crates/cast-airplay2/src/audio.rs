use std::collections::VecDeque;
use std::fs::File;
use std::io::{Cursor, ErrorKind};
use std::net::{SocketAddr, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use alac_encoder::{AlacEncoder, FormatDescription};
use symphonia::core::audio::{AudioBufferRef, Signal};
use symphonia::core::codecs::DecoderOptions;
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, SeekMode, SeekTo};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;
use tokio::sync::watch;

use crate::crypto::AudioCipher;
use crate::ptp::{apply_ptp_offset, now_wall_ns};
use crate::AirPlayError;

pub const TARGET_SAMPLE_RATE: u32 = 44_100;
pub const TARGET_CHANNELS: u16 = 2;
pub const FRAMES_PER_PACKET: u32 = 352;
pub const RTP_PAYLOAD_AUDIO: u8 = 96;
pub const RTP_PAYLOAD_RETRANSMIT_REQUEST: u8 = 85;
pub const RTP_PAYLOAD_RETRANSMIT_RESPONSE: u8 = 86;
pub const RTP_PAYLOAD_PTP_SYNC: u8 = 87;
const PACKET_HISTORY_SIZE: usize = 512;
const MAX_CONSECUTIVE_DECODE_ERRORS: usize = 32;
const MAX_CONSECUTIVE_RTP_SEND_ERRORS: usize = 8;

pub(crate) trait RtpPacketSender: Send {
    fn send_rtp_packet(&mut self, buf: &[u8], dest: SocketAddr) -> std::io::Result<usize>;
}

impl RtpPacketSender for UdpSocket {
    fn send_rtp_packet(&mut self, buf: &[u8], dest: SocketAddr) -> std::io::Result<usize> {
        self.send_to(buf, dest)
    }
}

fn is_unrecoverable_rtp_send_error(err: &std::io::Error) -> bool {
    matches!(
        err.kind(),
        ErrorKind::InvalidInput
            | ErrorKind::PermissionDenied
            | ErrorKind::AddrNotAvailable
            | ErrorKind::Unsupported
            | ErrorKind::NotConnected
    )
}

fn record_pipeline_error(error_slot: &Arc<Mutex<Option<String>>>, message: String) {
    if let Ok(mut slot) = error_slot.lock() {
        if slot.is_none() {
            *slot = Some(message);
        }
    }
}

enum DecodeMessage {
    Frames(Vec<i16>),
    Eof,
    Error(String),
}

#[derive(Debug, Clone)]
pub enum AudioSource {
    File(PathBuf),
    Memory(Vec<u8>),
    Cached {
        lease: Arc<cast_core::CacheLease>,
        clip_end_ms: Option<u64>,
    },
}

impl AudioSource {
    fn clip_end_ms(&self) -> Option<u64> {
        match self {
            Self::Cached { clip_end_ms, .. } => *clip_end_ms,
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct TrackMetadata {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_ms: Option<u64>,
}

pub fn alac_magic_cookie() -> Vec<u8> {
    let alac_fmt = FormatDescription::alac(
        TARGET_SAMPLE_RATE as f64,
        FRAMES_PER_PACKET,
        TARGET_CHANNELS as u32,
    );
    let encoder = AlacEncoder::new(&alac_fmt);
    encoder.magic_cookie().to_vec()
}

pub fn probe_audio_duration_ms(path: &std::path::Path) -> Option<u64> {
    let source = AudioSource::File(path.to_path_buf());
    let (mss, hint) = open_media_source(&source, None).ok()?;
    let probed = symphonia::default::get_probe()
        .format(
            &hint,
            mss,
            &FormatOptions::default(),
            &MetadataOptions::default(),
        )
        .ok()?;
    let track = probed.format.default_track()?;
    let rate = track.codec_params.sample_rate? as u64;
    let frames = track.codec_params.n_frames?;
    if rate == 0 {
        return None;
    }
    Some(frames.saturating_mul(1000) / rate)
}

fn open_media_source(
    source: &AudioSource,
    mime_type: Option<&str>,
) -> Result<(MediaSourceStream, Hint), AirPlayError> {
    let mut hint = Hint::new();
    if let Some(mime) = mime_type.map(str::trim).filter(|m| !m.is_empty()) {
        let base = mime.split(';').next().unwrap_or(mime).trim();
        hint.mime_type(base);
    }
    let mss = match source {
        AudioSource::File(path) => {
            if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
                hint.with_extension(ext);
            }
            let file = File::open(path)?;
            MediaSourceStream::new(Box::new(file), Default::default())
        }
        AudioSource::Cached { lease, .. } => match &lease.entry().payload {
            cast_core::CachePayload::File { path, .. } => {
                MediaSourceStream::new(Box::new(File::open(path)?), Default::default())
            }
            cast_core::CachePayload::Memory(bytes) => {
                MediaSourceStream::new(Box::new(Cursor::new(bytes.clone())), Default::default())
            }
        },
        AudioSource::Memory(bytes) => {
            MediaSourceStream::new(Box::new(Cursor::new(bytes.clone())), Default::default())
        }
    };
    Ok((mss, hint))
}

pub fn build_ptp_sync_packet(
    first_sync: bool,
    current_rtp_ts: u32,
    ptp_clock_ns: u64,
    earliest_rtp_ts: u32,
    master_clock_id: &[u8; 8],
) -> [u8; 28] {
    let mut pkt = [0u8; 28];
    pkt[0] = if first_sync { 0x90 } else { 0x80 };
    pkt[1] = 0x80 | RTP_PAYLOAD_PTP_SYNC;
    // Receiver validates RTCP length word 0x0006 (= 7 x 32-bit words = 28 bytes).
    pkt[2] = 0x00;
    pkt[3] = 0x06;
    pkt[4..8].copy_from_slice(&current_rtp_ts.to_be_bytes());
    // EDIFIER S260 expects raw 64-bit big-endian nanoseconds here.
    pkt[8..16].copy_from_slice(&ptp_clock_ns.to_be_bytes());
    pkt[16..20].copy_from_slice(&earliest_rtp_ts.to_be_bytes());
    pkt[20..28].copy_from_slice(master_clock_id);
    pkt
}

pub fn build_retransmit_response(original_packet: &[u8]) -> Vec<u8> {
    let mut response = Vec::with_capacity(4 + original_packet.len());
    response.push(0x80);
    response.push(0x80 | RTP_PAYLOAD_RETRANSMIT_RESPONSE);
    if original_packet.len() >= 4 {
        response.push(original_packet[2]);
        response.push(original_packet[3]);
    } else {
        response.push(0);
        response.push(0);
    }
    response.extend_from_slice(original_packet);
    response
}

pub fn parse_retransmit_request(data: &[u8]) -> Option<(u16, u16)> {
    if data.len() < 8 || (data[1] & 0x7F) != RTP_PAYLOAD_RETRANSMIT_REQUEST {
        return None;
    }
    if data.len() == 8 {
        Some((
            u16::from_be_bytes([data[4], data[5]]),
            u16::from_be_bytes([data[6], data[7]]),
        ))
    } else if data.len() >= 12 {
        Some((
            u16::from_be_bytes([data[8], data[9]]),
            u16::from_be_bytes([data[10], data[11]]),
        ))
    } else {
        None
    }
}

pub fn decode_and_resample_to_alac_frames(
    path: &std::path::Path,
    start_position_ms: u64,
) -> Result<(Option<u64>, Vec<Vec<u8>>), AirPlayError> {
    let mut encoder = create_alac_encoder();
    let (duration_ms, frame_rx, handle) = spawn_decode_worker(
        AudioSource::File(path.to_path_buf()),
        None,
        start_position_ms,
        Arc::new(AtomicBool::new(false)),
    )?;
    let mut packets = Vec::new();
    let mut saw_eof = false;
    while let Ok(msg) = frame_rx.recv() {
        match msg {
            DecodeMessage::Frames(samples) => {
                packets.push(encode_alac_packet(&mut encoder, &samples));
            }
            DecodeMessage::Eof => {
                saw_eof = true;
                break;
            }
            DecodeMessage::Error(err) => {
                let _ = handle.join();
                return Err(AirPlayError::Audio(err));
            }
        }
    }
    let _ = handle.join();
    if !saw_eof {
        return Err(AirPlayError::Audio(
            "audio decoder terminated unexpectedly".into(),
        ));
    }
    Ok((duration_ms, packets))
}

pub struct DecoupledAudioPipeline {
    stop_flag: Arc<AtomicBool>,
    pause_flag: Arc<AtomicBool>,
    eof_flag: Arc<AtomicBool>,
    error: Arc<Mutex<Option<String>>>,
    position_ms: Arc<AtomicU64>,
    duration_ms: Option<u64>,
    packets_sent: Arc<AtomicU64>,
    max_encode_us: Arc<AtomicU64>,
    decode_handle: Option<JoinHandle<()>>,
    pacing_handle: Option<JoinHandle<()>>,
}

impl DecoupledAudioPipeline {
    #[allow(clippy::too_many_arguments)]
    pub fn start(
        source: AudioSource,
        mime_type: Option<String>,
        start_position_ms: u64,
        data_dest: SocketAddr,
        control_dest: SocketAddr,
        control_socket: UdpSocket,
        stream_key: [u8; 32],
        latency_min: u32,
        offset_rx: watch::Receiver<i64>,
        ptp_clock_id: [u8; 8],
    ) -> Result<Self, AirPlayError> {
        let (mss, hint) = open_media_source(&source, mime_type.as_deref())?;
        Self::start_from_stream(
            mss,
            hint,
            start_position_ms,
            source.clip_end_ms(),
            data_dest,
            control_dest,
            control_socket,
            stream_key,
            latency_min,
            offset_rx,
            ptp_clock_id,
        )
    }

    #[cfg(test)]
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn start_with_sender<S: RtpPacketSender + 'static>(
        source: AudioSource,
        mime_type: Option<String>,
        start_position_ms: u64,
        data_dest: SocketAddr,
        control_dest: SocketAddr,
        control_socket: UdpSocket,
        stream_key: [u8; 32],
        latency_min: u32,
        offset_rx: watch::Receiver<i64>,
        ptp_clock_id: [u8; 8],
        data_sender: S,
    ) -> Result<Self, AirPlayError> {
        let (mss, hint) = open_media_source(&source, mime_type.as_deref())?;
        Self::start_from_stream_with_sender(
            mss,
            hint,
            start_position_ms,
            source.clip_end_ms(),
            data_dest,
            control_dest,
            control_socket,
            stream_key,
            latency_min,
            offset_rx,
            ptp_clock_id,
            data_sender,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn start_from_stream(
        mss: MediaSourceStream,
        hint: Hint,
        start_position_ms: u64,
        clip_end_ms: Option<u64>,
        data_dest: SocketAddr,
        control_dest: SocketAddr,
        control_socket: UdpSocket,
        stream_key: [u8; 32],
        latency_min: u32,
        offset_rx: watch::Receiver<i64>,
        ptp_clock_id: [u8; 8],
    ) -> Result<Self, AirPlayError> {
        let data_socket = UdpSocket::bind(("0.0.0.0", 0))?;
        Self::start_from_stream_with_sender(
            mss,
            hint,
            start_position_ms,
            clip_end_ms,
            data_dest,
            control_dest,
            control_socket,
            stream_key,
            latency_min,
            offset_rx,
            ptp_clock_id,
            data_socket,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn start_from_stream_with_sender<S: RtpPacketSender + 'static>(
        mss: MediaSourceStream,
        hint: Hint,
        start_position_ms: u64,
        clip_end_ms: Option<u64>,
        data_dest: SocketAddr,
        control_dest: SocketAddr,
        control_socket: UdpSocket,
        stream_key: [u8; 32],
        latency_min: u32,
        offset_rx: watch::Receiver<i64>,
        ptp_clock_id: [u8; 8],
        data_sender: S,
    ) -> Result<Self, AirPlayError> {
        let stop_flag = Arc::new(AtomicBool::new(false));
        let pause_flag = Arc::new(AtomicBool::new(false));
        let eof_flag = Arc::new(AtomicBool::new(false));
        let error = Arc::new(Mutex::new(None));
        let position_ms = Arc::new(AtomicU64::new(start_position_ms));
        let packets_sent = Arc::new(AtomicU64::new(0));
        let max_encode_us = Arc::new(AtomicU64::new(0));

        let (duration_ms, frame_rx, decode_handle) = spawn_decode_worker_from_stream(
            mss,
            hint,
            start_position_ms,
            clip_end_ms,
            Arc::clone(&stop_flag),
        )?;

        let _ = control_socket.set_read_timeout(Some(Duration::from_millis(2)));

        let p_stop = Arc::clone(&stop_flag);
        let p_pause = Arc::clone(&pause_flag);
        let p_eof = Arc::clone(&eof_flag);
        let p_error = Arc::clone(&error);
        let p_pos = Arc::clone(&position_ms);
        let p_sent = Arc::clone(&packets_sent);
        let p_max_enc = Arc::clone(&max_encode_us);

        let pacing_handle = thread::Builder::new()
            .name("airplay2-rtp-pace".into())
            .spawn(move || {
                run_rtp_pacing_loop(
                    frame_rx,
                    data_sender,
                    data_dest,
                    control_socket,
                    control_dest,
                    stream_key,
                    latency_min,
                    offset_rx,
                    ptp_clock_id,
                    start_position_ms,
                    p_stop,
                    p_pause,
                    p_eof,
                    p_error,
                    p_pos,
                    p_sent,
                    p_max_enc,
                );
            })?;

        Ok(Self {
            stop_flag,
            pause_flag,
            eof_flag,
            error,
            position_ms,
            duration_ms,
            packets_sent,
            max_encode_us,
            decode_handle: Some(decode_handle),
            pacing_handle: Some(pacing_handle),
        })
    }

    pub fn set_paused(&self, paused: bool) {
        self.pause_flag.store(paused, Ordering::Release);
    }

    pub fn is_paused(&self) -> bool {
        self.pause_flag.load(Ordering::Acquire)
    }

    pub fn eof_reached(&self) -> bool {
        self.eof_flag.load(Ordering::Acquire)
    }

    pub fn error(&self) -> Option<String> {
        self.error.lock().ok().and_then(|slot| slot.clone())
    }

    pub fn position_ms(&self) -> u64 {
        self.position_ms.load(Ordering::Acquire)
    }

    pub fn duration_ms(&self) -> Option<u64> {
        self.duration_ms
    }

    pub fn packets_sent(&self) -> u64 {
        self.packets_sent.load(Ordering::Acquire)
    }

    pub fn max_encode_us(&self) -> u64 {
        self.max_encode_us.load(Ordering::Acquire)
    }

    pub fn stop(&mut self) {
        self.stop_flag.store(true, Ordering::Release);
        // Dropping the pacing receiver also unblocks a decoder waiting to send
        // into a full channel while playback is paused.
        if let Some(h) = self.pacing_handle.take() {
            let _ = h.join();
        }
        if let Some(h) = self.decode_handle.take() {
            let _ = h.join();
        }
    }
}

impl Drop for DecoupledAudioPipeline {
    fn drop(&mut self) {
        self.stop();
    }
}

fn create_alac_encoder() -> AlacEncoder {
    let alac_fmt = FormatDescription::alac(
        TARGET_SAMPLE_RATE as f64,
        FRAMES_PER_PACKET,
        TARGET_CHANNELS as u32,
    );
    AlacEncoder::new(&alac_fmt)
}

fn encode_alac_packet(encoder: &mut AlacEncoder, stereo_samples: &[i16]) -> Vec<u8> {
    let pcm_fmt = FormatDescription::pcm::<i16>(TARGET_SAMPLE_RATE as f64, TARGET_CHANNELS as u32);
    let mut raw = Vec::with_capacity(stereo_samples.len() * 2);
    for s in stereo_samples {
        raw.extend_from_slice(&s.to_ne_bytes());
    }
    let mut out = vec![0u8; FRAMES_PER_PACKET as usize * TARGET_CHANNELS as usize * 2 + 256];
    let len = encoder.encode(&pcm_fmt, &raw, &mut out);
    out.truncate(len);
    out
}

#[allow(clippy::too_many_arguments)]
fn run_rtp_pacing_loop<S: RtpPacketSender>(
    frame_rx: mpsc::Receiver<DecodeMessage>,
    mut data_sender: S,
    data_dest: SocketAddr,
    control_socket: UdpSocket,
    control_dest: SocketAddr,
    stream_key: [u8; 32],
    latency_min: u32,
    offset_rx: watch::Receiver<i64>,
    ptp_clock_id: [u8; 8],
    start_position_ms: u64,
    stop_flag: Arc<AtomicBool>,
    pause_flag: Arc<AtomicBool>,
    eof_flag: Arc<AtomicBool>,
    error_slot: Arc<Mutex<Option<String>>>,
    position_ms: Arc<AtomicU64>,
    packets_sent: Arc<AtomicU64>,
    max_encode_us: Arc<AtomicU64>,
) {
    let mut encoder = create_alac_encoder();
    let mut cipher = AudioCipher::new(stream_key);
    let packet_interval = Duration::from_nanos(
        ((FRAMES_PER_PACKET as u64) * 1_000_000_000) / (TARGET_SAMPLE_RATE as u64),
    );
    let mut history: Vec<Option<Vec<u8>>> = vec![None; PACKET_HISTORY_SIZE];
    let mut sequence: u16 = 0;
    let mut rtp_ts: u32 = 0;
    let mut sent_total: u64 = 0;
    let mut consecutive_send_errors: usize = 0;
    let mut last_send_error: Option<String> = None;
    let mut last_sync_rtp: u32 = 0;
    let mut first_sync = true;
    let mut first_audio = true;
    let mut deadline = Instant::now();
    let mut ctrl_buf = [0u8; 128];

    loop {
        if stop_flag.load(Ordering::Acquire) {
            break;
        }
        if pause_flag.load(Ordering::Acquire) {
            thread::sleep(Duration::from_millis(20));
            deadline = Instant::now();
            first_audio = true;
            first_sync = true;
            continue;
        }

        poll_retransmit(&control_socket, control_dest, &history, &mut ctrl_buf);

        let samples = match frame_rx.recv_timeout(Duration::from_millis(50)) {
            Ok(DecodeMessage::Frames(s)) => s,
            Ok(DecodeMessage::Eof) => {
                if consecutive_send_errors > 0 {
                    let detail = last_send_error
                        .take()
                        .unwrap_or_else(|| "unknown socket error".into());
                    record_pipeline_error(
                        &error_slot,
                        format!(
                            "RTP audio send failed before stream end ({consecutive_send_errors} consecutive error(s)): {detail}"
                        ),
                    );
                } else {
                    eof_flag.store(true, Ordering::Release);
                }
                break;
            }
            Ok(DecodeMessage::Error(err)) => {
                record_pipeline_error(&error_slot, err);
                break;
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                if !stop_flag.load(Ordering::Acquire) {
                    record_pipeline_error(
                        &error_slot,
                        "audio decoder terminated unexpectedly".into(),
                    );
                }
                break;
            }
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
        };

        let now = Instant::now();
        if deadline > now {
            let sleep_dur = deadline - now;
            if sleep_dur > Duration::from_millis(2) {
                thread::sleep(sleep_dur - Duration::from_millis(1));
            }
            while Instant::now() < deadline {
                if stop_flag.load(Ordering::Acquire) {
                    return;
                }
                std::hint::spin_loop();
            }
        } else if now - deadline > Duration::from_millis(40) {
            deadline = now;
        }
        deadline += packet_interval;

        let enc_start = Instant::now();
        let encoded = encode_alac_packet(&mut encoder, &samples);
        let enc_us = enc_start.elapsed().as_micros() as u64;
        p_fetch_max(&max_encode_us, enc_us);

        let need_sync = first_sync || rtp_ts.wrapping_sub(last_sync_rtp) >= TARGET_SAMPLE_RATE;
        if need_sync {
            let offset_ns = *offset_rx.borrow();
            let ptp_ns = apply_ptp_offset(now_wall_ns(), offset_ns);
            let eff_latency = latency_min.max(22050);
            let cur_rtp = rtp_ts.wrapping_sub(eff_latency);
            let earliest_rtp = rtp_ts.wrapping_sub(11025);
            let sync_pkt =
                build_ptp_sync_packet(first_sync, cur_rtp, ptp_ns, earliest_rtp, &ptp_clock_id);
            if let Err(err) = control_socket.send_to(&sync_pkt, control_dest) {
                tracing::debug!(dest = %control_dest, "RTP PTP sync send failed: {err}");
            }
            first_sync = false;
            last_sync_rtp = rtp_ts;
        }

        let wire =
            match build_rtp_audio_packet(&mut cipher, &encoded, sequence, rtp_ts, first_audio) {
                Ok(wire) => wire,
                Err(err) => {
                    record_pipeline_error(
                        &error_slot,
                        format!("RTP audio packet build failed: {err}"),
                    );
                    stop_flag.store(true, Ordering::Release);
                    break;
                }
            };

        let send_result = match data_sender.send_rtp_packet(&wire, data_dest) {
            Ok(written) if written == wire.len() => Ok(()),
            Ok(written) => Err(std::io::Error::new(
                ErrorKind::WriteZero,
                format!("short RTP packet send ({written}/{} bytes)", wire.len()),
            )),
            Err(err) => Err(err),
        };

        let pkt_seq = sequence;
        sequence = sequence.wrapping_add(1);
        rtp_ts = rtp_ts.wrapping_add(FRAMES_PER_PACKET);

        match send_result {
            Ok(()) => {
                consecutive_send_errors = 0;
                last_send_error = None;
                first_audio = false;
                history[pkt_seq as usize % PACKET_HISTORY_SIZE] = Some(wire);
                sent_total += 1;
                packets_sent.store(sent_total, Ordering::Release);
                let played_ms = start_position_ms
                    + (sent_total * FRAMES_PER_PACKET as u64 * 1000) / TARGET_SAMPLE_RATE as u64;
                position_ms.store(played_ms, Ordering::Release);
            }
            Err(err) => {
                history[pkt_seq as usize % PACKET_HISTORY_SIZE] = Some(wire);
                consecutive_send_errors += 1;
                let unrecoverable = is_unrecoverable_rtp_send_error(&err);
                let err_text = err.to_string();
                tracing::debug!(
                    dest = %data_dest,
                    seq = pkt_seq,
                    consecutive = consecutive_send_errors,
                    unrecoverable,
                    "RTP audio packet send failed: {err_text}"
                );
                if unrecoverable || consecutive_send_errors >= MAX_CONSECUTIVE_RTP_SEND_ERRORS {
                    let message = if unrecoverable {
                        format!("unrecoverable RTP audio send error: {err_text}")
                    } else {
                        format!(
                            "RTP audio send failed after {consecutive_send_errors} consecutive errors: {err_text}"
                        )
                    };
                    record_pipeline_error(&error_slot, message);
                    stop_flag.store(true, Ordering::Release);
                    break;
                }
                last_send_error = Some(err_text);
            }
        }
    }
}

fn build_rtp_audio_packet(
    cipher: &mut AudioCipher,
    encoded: &[u8],
    sequence: u16,
    timestamp: u32,
    marker: bool,
) -> Result<Vec<u8>, AirPlayError> {
    let ssrc = 0u32;
    let (ciphertext, nonce, tag) = cipher.encrypt_packet(encoded, timestamp, ssrc)?;
    let mut wire = Vec::with_capacity(12 + ciphertext.len() + 24);
    wire.push(0x80);
    wire.push((u8::from(marker) << 7) | RTP_PAYLOAD_AUDIO);
    wire.extend_from_slice(&sequence.to_be_bytes());
    wire.extend_from_slice(&timestamp.to_be_bytes());
    wire.extend_from_slice(&ssrc.to_be_bytes());
    wire.extend_from_slice(&ciphertext);
    wire.extend_from_slice(&tag);
    wire.extend_from_slice(&nonce);
    Ok(wire)
}

fn p_fetch_max(target: &AtomicU64, value: u64) {
    let mut cur = target.load(Ordering::Relaxed);
    while value > cur {
        match target.compare_exchange_weak(cur, value, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => break,
            Err(actual) => cur = actual,
        }
    }
}

fn poll_retransmit(
    control_socket: &UdpSocket,
    control_dest: SocketAddr,
    history: &[Option<Vec<u8>>],
    buf: &mut [u8],
) {
    while let Ok((len, _)) = control_socket.recv_from(buf) {
        if let Some((start_seq, count)) = parse_retransmit_request(&buf[..len]) {
            for idx in 0..count {
                let seq = start_seq.wrapping_add(idx);
                if let Some(pkt) = &history[seq as usize % PACKET_HISTORY_SIZE] {
                    if pkt.len() >= 4 && u16::from_be_bytes([pkt[2], pkt[3]]) == seq {
                        let resp = build_retransmit_response(pkt);
                        let _ = control_socket.send_to(&resp, control_dest);
                    }
                }
            }
        }
    }
}

type FrameChannelResult = (Option<u64>, mpsc::Receiver<DecodeMessage>, JoinHandle<()>);

fn spawn_decode_worker(
    source: AudioSource,
    mime_type: Option<String>,
    start_position_ms: u64,
    stop_flag: Arc<AtomicBool>,
) -> Result<FrameChannelResult, AirPlayError> {
    let (mss, hint) = open_media_source(&source, mime_type.as_deref())?;
    spawn_decode_worker_from_stream(
        mss,
        hint,
        start_position_ms,
        source.clip_end_ms(),
        stop_flag,
    )
}

fn spawn_decode_worker_from_stream(
    mss: MediaSourceStream,
    hint: Hint,
    start_position_ms: u64,
    clip_end_ms: Option<u64>,
    stop_flag: Arc<AtomicBool>,
) -> Result<FrameChannelResult, AirPlayError> {
    let mut probed = symphonia::default::get_probe()
        .format(
            &hint,
            mss,
            &FormatOptions::default(),
            &MetadataOptions::default(),
        )
        .map_err(|err| AirPlayError::Audio(format!("unable to probe audio container: {err}")))?;

    let track = probed
        .format
        .default_track()
        .ok_or_else(|| AirPlayError::Audio("no audio track found".into()))?;
    let track_id = track.id;
    let codec_params = track.codec_params.clone();
    let src_rate = codec_params.sample_rate.unwrap_or(TARGET_SAMPLE_RATE);
    let duration_ms = codec_params
        .n_frames
        .filter(|_| src_rate > 0)
        .map(|frames| frames.saturating_mul(1000) / src_rate as u64);

    let mut decoder = symphonia::default::get_codecs()
        .make(&codec_params, &DecoderOptions::default())
        .map_err(|err| AirPlayError::Audio(format!("unsupported codec: {err}")))?;

    let target_frames = |ms: u64| ms.saturating_mul(u64::from(TARGET_SAMPLE_RATE)) / 1000;
    let mut remaining = clip_end_ms.map_or(u64::MAX, |end| {
        target_frames(end.saturating_sub(start_position_ms))
    });
    let mut skip_target_samples = if start_position_ms > 0 {
        let seek_res = probed.format.seek(
            SeekMode::Accurate,
            SeekTo::Time {
                time: Time::from(Duration::from_millis(start_position_ms)),
                track_id: Some(track_id),
            },
        );
        match seek_res {
            // Accurate seeks still land at a packet boundary. Discard the
            // leading frames before the requested chapter offset.
            Ok(seek) => {
                let ticks = seek.required_ts.saturating_sub(seek.actual_ts);
                let seconds = codec_params.time_base.map_or_else(
                    || ticks as f64 / f64::from(src_rate),
                    |base| ticks as f64 * f64::from(base.numer) / f64::from(base.denom),
                );
                (seconds * f64::from(TARGET_SAMPLE_RATE)).round() as u64
            }
            Err(_) => target_frames(start_position_ms),
        }
    } else {
        0
    };

    let (tx, rx) = mpsc::sync_channel::<DecodeMessage>(256);
    let handle = thread::Builder::new()
        .name("airplay2-decode".into())
        .spawn(move || {
            let mut resampler = CubicStereoResampler::new(src_rate, TARGET_SAMPLE_RATE);
            let mut out_chunk = Vec::with_capacity(FRAMES_PER_PACKET as usize * 2);
            let mut decode_error: Option<String> = None;
            let mut consecutive_decode_errors: usize = 0;
            let mut write_sample = |left, right, remaining: &mut u64| {
                if skip_target_samples > 0 {
                    skip_target_samples -= 1;
                    return true;
                }
                out_chunk.push(f32_to_i16(left));
                out_chunk.push(f32_to_i16(right));
                if out_chunk.len() == FRAMES_PER_PACKET as usize * 2 {
                    let pkt = std::mem::replace(
                        &mut out_chunk,
                        Vec::with_capacity(FRAMES_PER_PACKET as usize * 2),
                    );
                    if tx.send(DecodeMessage::Frames(pkt)).is_err() {
                        *remaining = 0;
                        return false;
                    }
                }
                *remaining -= 1;
                *remaining > 0 && !stop_flag.load(Ordering::Acquire)
            };

            while remaining > 0 {
                if stop_flag.load(Ordering::Acquire) {
                    return;
                }
                let packet = match probed.format.next_packet() {
                    Ok(pkt) => pkt,
                    Err(SymphoniaError::IoError(err))
                        if err.kind() == std::io::ErrorKind::UnexpectedEof
                            && err.to_string() == "end of stream" =>
                    {
                        break;
                    }
                    Err(SymphoniaError::ResetRequired) => {
                        decoder.reset();
                        continue;
                    }
                    Err(err) => {
                        decode_error = Some(format!("audio container read failed: {err}"));
                        break;
                    }
                };
                if packet.track_id() != track_id {
                    continue;
                }
                let decoded = match decoder.decode(&packet) {
                    Ok(buf) => {
                        consecutive_decode_errors = 0;
                        buf
                    }
                    Err(SymphoniaError::DecodeError(err)) => {
                        consecutive_decode_errors += 1;
                        if consecutive_decode_errors >= MAX_CONSECUTIVE_DECODE_ERRORS {
                            decode_error = Some(format!("audio decode failed: {err}"));
                            break;
                        }
                        continue;
                    }
                    Err(err) => {
                        decode_error = Some(format!("audio decode failed: {err}"));
                        break;
                    }
                };

                let stereo_frames = audio_buf_to_stereo_f32(decoded);
                resampler.push_frames(&stereo_frames);
                resampler.drain_resampled(|left, right| write_sample(left, right, &mut remaining));
            }

            if stop_flag.load(Ordering::Acquire) {
                return;
            }
            if let Some(err) = decode_error {
                let _ = tx.send(DecodeMessage::Error(err));
                return;
            }

            if remaining > 0 {
                resampler.flush_tail(|left, right| write_sample(left, right, &mut remaining));
            }
            if stop_flag.load(Ordering::Acquire) {
                return;
            }
            if !out_chunk.is_empty() {
                out_chunk.resize(FRAMES_PER_PACKET as usize * 2, 0);
                if tx.send(DecodeMessage::Frames(out_chunk)).is_err() {
                    return;
                }
            }
            if !stop_flag.load(Ordering::Acquire) {
                let _ = tx.send(DecodeMessage::Eof);
            }
        })?;

    Ok((duration_ms, rx, handle))
}

struct CubicStereoResampler {
    src_rate: u32,
    dst_rate: u32,
    step: f64,
    pos: f64,
    buf: VecDeque<(f32, f32)>,
}

impl CubicStereoResampler {
    fn new(src_rate: u32, dst_rate: u32) -> Self {
        Self {
            src_rate,
            dst_rate,
            step: (src_rate.max(1) as f64) / (dst_rate.max(1) as f64),
            pos: 0.0,
            buf: VecDeque::with_capacity(8192),
        }
    }

    fn push_frames(&mut self, frames: &[(f32, f32)]) {
        self.buf.extend(frames.iter().copied());
    }

    fn drain_resampled<F>(&mut self, mut on_sample: F)
    where
        F: FnMut(f32, f32) -> bool,
    {
        if self.src_rate == self.dst_rate {
            while let Some((l, r)) = self.buf.pop_front() {
                if !on_sample(l, r) {
                    return;
                }
            }
            return;
        }

        loop {
            let idx = self.pos.floor() as usize;
            if idx + 2 >= self.buf.len() {
                break;
            }
            let frac = (self.pos - idx as f64) as f32;
            let p0 = self.buf[idx.saturating_sub(1)];
            let p1 = self.buf[idx];
            let p2 = self.buf[idx + 1];
            let p3 = self.buf[idx + 2];
            let l = cubic_hermite(p0.0, p1.0, p2.0, p3.0, frac);
            let r = cubic_hermite(p0.1, p1.1, p2.1, p3.1, frac);
            if !on_sample(l, r) {
                return;
            }
            self.pos += self.step;
        }

        let discard = (self.pos.floor() as usize).saturating_sub(1);
        if discard > 0 {
            for _ in 0..discard {
                let _ = self.buf.pop_front();
            }
            self.pos -= discard as f64;
        }
    }

    fn flush_tail<F>(&mut self, mut on_sample: F)
    where
        F: FnMut(f32, f32) -> bool,
    {
        if self.src_rate == self.dst_rate {
            self.drain_resampled(on_sample);
            return;
        }
        while (self.pos.floor() as usize) < self.buf.len() {
            let idx = self.pos.floor() as usize;
            let frac = (self.pos - idx as f64) as f32;
            let last = self.buf.len() - 1;
            let p0 = self.buf[idx.saturating_sub(1)];
            let p1 = self.buf[idx];
            let p2 = self.buf[(idx + 1).min(last)];
            let p3 = self.buf[(idx + 2).min(last)];
            let l = cubic_hermite(p0.0, p1.0, p2.0, p3.0, frac);
            let r = cubic_hermite(p0.1, p1.1, p2.1, p3.1, frac);
            if !on_sample(l, r) {
                return;
            }
            self.pos += self.step;
        }
        self.buf.clear();
    }
}

fn cubic_hermite(y0: f32, y1: f32, y2: f32, y3: f32, t: f32) -> f32 {
    let a = -0.5 * y0 + 1.5 * y1 - 1.5 * y2 + 0.5 * y3;
    let b = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
    let c = -0.5 * y0 + 0.5 * y2;
    ((a * t + b) * t + c) * t + y1
}

fn f32_to_i16(sample: f32) -> i16 {
    (sample.clamp(-1.0, 1.0) * 32767.0).round() as i16
}

fn audio_buf_to_stereo_f32(buf: AudioBufferRef<'_>) -> Vec<(f32, f32)> {
    let channels = buf.spec().channels.count();
    let frames = buf.frames();
    let mut out = Vec::with_capacity(frames);
    if channels == 0 || frames == 0 {
        return out;
    }

    match buf {
        AudioBufferRef::F32(b) => push_channels(frames, channels, |ch, i| b.chan(ch)[i], &mut out),
        AudioBufferRef::F64(b) => {
            push_channels(frames, channels, |ch, i| b.chan(ch)[i] as f32, &mut out)
        }
        AudioBufferRef::S32(b) => push_channels(
            frames,
            channels,
            |ch, i| b.chan(ch)[i] as f32 / 2_147_483_648.0,
            &mut out,
        ),
        AudioBufferRef::S24(b) => push_channels(
            frames,
            channels,
            |ch, i| b.chan(ch)[i].inner() as f32 / 8_388_608.0,
            &mut out,
        ),
        AudioBufferRef::S16(b) => push_channels(
            frames,
            channels,
            |ch, i| b.chan(ch)[i] as f32 / 32768.0,
            &mut out,
        ),
        AudioBufferRef::S8(b) => push_channels(
            frames,
            channels,
            |ch, i| b.chan(ch)[i] as f32 / 128.0,
            &mut out,
        ),
        AudioBufferRef::U32(b) => push_channels(
            frames,
            channels,
            |ch, i| ((b.chan(ch)[i] as f64 / 2_147_483_648.0) - 1.0) as f32,
            &mut out,
        ),
        AudioBufferRef::U24(b) => push_channels(
            frames,
            channels,
            |ch, i| (b.chan(ch)[i].inner() as f32 / 8_388_608.0) - 1.0,
            &mut out,
        ),
        AudioBufferRef::U16(b) => push_channels(
            frames,
            channels,
            |ch, i| (b.chan(ch)[i] as f32 / 32768.0) - 1.0,
            &mut out,
        ),
        AudioBufferRef::U8(b) => push_channels(
            frames,
            channels,
            |ch, i| (b.chan(ch)[i] as f32 / 128.0) - 1.0,
            &mut out,
        ),
    }
    out
}

fn push_channels<F>(frames: usize, channels: usize, get: F, out: &mut Vec<(f32, f32)>)
where
    F: Fn(usize, usize) -> f32,
{
    if channels == 1 {
        for i in 0..frames {
            let s = get(0, i);
            out.push((s, s));
        }
    } else {
        for i in 0..frames {
            out.push((get(0, i), get(1, i)));
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use chacha20poly1305::{
        aead::{Aead, KeyInit, Payload},
        ChaCha20Poly1305,
    };

    use super::*;

    #[test]
    fn rtp_audio_nonce_keeps_increasing_across_sequence_wrap() {
        let key = [0x7a; 32];
        let mut sender = AudioCipher::new(key);
        let receiver = ChaCha20Poly1305::new(&key.into());
        let mut sequence = u16::MAX - 1;
        let mut timestamp = u32::MAX - FRAMES_PER_PACKET;
        for counter in 0u64..65_537 {
            let audio = counter.to_be_bytes();
            let packet =
                build_rtp_audio_packet(&mut sender, &audio, sequence, timestamp, counter == 0)
                    .unwrap();
            assert_eq!(packet[0], 0x80);
            assert_eq!(packet[1] & 0x7f, RTP_PAYLOAD_AUDIO);
            assert_eq!(packet[1] >> 7, u8::from(counter == 0));
            assert_eq!(packet[2..4], sequence.to_be_bytes());
            assert_eq!(packet[4..8], timestamp.to_be_bytes());
            assert_eq!(packet[8..12], [0; 4]);

            let trailer_offset = packet.len() - 8;
            let trailer = &packet[trailer_offset..];
            assert_eq!(trailer, &counter.to_le_bytes());
            let mut nonce = [0; 12];
            nonce[4..].copy_from_slice(trailer);
            let recovered = receiver
                .decrypt(
                    &nonce.into(),
                    Payload {
                        msg: &packet[12..trailer_offset],
                        aad: &packet[4..12],
                    },
                )
                .unwrap();
            assert_eq!(recovered, audio);
            sequence = sequence.wrapping_add(1);
            timestamp = timestamp.wrapping_add(FRAMES_PER_PACKET);
        }
    }

    pub(crate) fn build_pcm_wav_bytes(
        sample_rate: u32,
        channels: u16,
        duration_ms: u32,
    ) -> Vec<u8> {
        let total_frames = (sample_rate * duration_ms) / 1000;
        let data_bytes = total_frames * (channels as u32) * 2;
        let byte_rate = sample_rate * (channels as u32) * 2;
        let block_align = channels * 2;

        let mut bytes = Vec::with_capacity(44 + data_bytes as usize);
        bytes.extend_from_slice(b"RIFF");
        bytes.extend_from_slice(&(36 + data_bytes).to_le_bytes());
        bytes.extend_from_slice(b"WAVE");
        bytes.extend_from_slice(b"fmt ");
        bytes.extend_from_slice(&16u32.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&channels.to_le_bytes());
        bytes.extend_from_slice(&sample_rate.to_le_bytes());
        bytes.extend_from_slice(&byte_rate.to_le_bytes());
        bytes.extend_from_slice(&block_align.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&data_bytes.to_le_bytes());
        for i in 0..total_frames {
            let phase = 2.0 * std::f32::consts::PI * 440.0 * (i as f32) / (sample_rate as f32);
            let sample = (phase.sin() * 12000.0) as i16;
            for _ in 0..channels {
                bytes.extend_from_slice(&sample.to_le_bytes());
            }
        }
        bytes
    }

    #[test]
    fn decode_chapter_skips_preroll_and_zero_pads_only_the_last_packet() {
        let mut wav = build_pcm_wav_bytes(TARGET_SAMPLE_RATE, TARGET_CHANNELS, 1_000);
        let start_frame = TARGET_SAMPLE_RATE as usize / 10;
        let end_frame = 2 * start_frame;
        let (frames, _) = wav[44..].as_chunks_mut::<4>();
        for (index, frame) in frames.iter_mut().enumerate() {
            let sample = if (start_frame..end_frame).contains(&index) {
                1000i16
            } else {
                -1000i16
            };
            frame[..2].copy_from_slice(&sample.to_le_bytes());
            frame[2..].copy_from_slice(&sample.to_le_bytes());
        }
        let mut hint = Hint::new();
        hint.with_extension("wav");
        let mss = MediaSourceStream::new(Box::new(Cursor::new(wav)), Default::default());
        let (_, rx, worker) = spawn_decode_worker_from_stream(
            mss,
            hint,
            100,
            Some(200),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap();
        let mut output = Vec::new();
        loop {
            match rx.recv().unwrap() {
                DecodeMessage::Frames(samples) => output.extend(samples),
                DecodeMessage::Eof => break,
                DecodeMessage::Error(err) => panic!("failed to decode chapter: {err}"),
            }
        }
        worker.join().unwrap();
        let samples = (end_frame - start_frame) * 2;
        let packet = FRAMES_PER_PACKET as usize * 2;
        assert_eq!(output.len(), samples.div_ceil(packet) * packet);
        assert!(output[..samples].iter().all(|&value| value > 0));
        assert!(output[samples..].iter().all(|&value| value == 0));
    }

    struct FailingMediaSource {
        data: Cursor<Vec<u8>>,
        fail_after_byte: u64,
    }

    impl std::io::Read for FailingMediaSource {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            let pos = self.data.position();
            if pos >= self.fail_after_byte {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "simulated mid-stream IO error",
                ));
            }
            let remaining = (self.fail_after_byte - pos) as usize;
            let limit = buf.len().min(remaining);
            self.data.read(&mut buf[..limit])
        }
    }

    impl std::io::Seek for FailingMediaSource {
        fn seek(&mut self, pos: std::io::SeekFrom) -> std::io::Result<u64> {
            self.data.seek(pos)
        }
    }

    impl symphonia::core::io::MediaSource for FailingMediaSource {
        fn is_seekable(&self) -> bool {
            false
        }

        fn byte_len(&self) -> Option<u64> {
            Some(self.data.get_ref().len() as u64)
        }
    }

    #[test]
    fn mid_stream_io_error_sets_pipeline_error_without_eof_or_full_duration() {
        let wav = build_pcm_wav_bytes(TARGET_SAMPLE_RATE, TARGET_CHANNELS, 4_000);
        let source = FailingMediaSource {
            data: Cursor::new(wav),
            fail_after_byte: 44 + 70_560, // ~400ms into a 4000ms WAV
        };
        let mut hint = Hint::new();
        hint.with_extension("wav");
        let mss = MediaSourceStream::new(Box::new(source), Default::default());

        let sink = UdpSocket::bind("127.0.0.1:0").unwrap();
        let dest = sink.local_addr().unwrap();
        let ctrl = UdpSocket::bind("127.0.0.1:0").unwrap();
        let (_offset_tx, offset_rx) = watch::channel(0);

        let mut pipeline = DecoupledAudioPipeline::start_from_stream(
            mss, hint, 0, None, dest, dest, ctrl, [0x11; 32], 22_050, offset_rx, [0x22; 8],
        )
        .unwrap();

        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            if pipeline.error().is_some() || pipeline.eof_reached() {
                break;
            }
            thread::sleep(Duration::from_millis(20));
        }

        let err = pipeline
            .error()
            .expect("mid-stream IO error must populate pipeline error");
        assert!(
            err.contains("simulated mid-stream IO error"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert!(pipeline.packets_sent() > 0);
        let dur = pipeline.duration_ms().unwrap();
        assert!(
            pipeline.position_ms() > 0 && pipeline.position_ms() < dur,
            "position {} must remain partial (< {dur})",
            pipeline.position_ms()
        );
        pipeline.stop();
    }

    #[test]
    fn normal_stream_completion_reaches_eof_without_error() {
        let wav = build_pcm_wav_bytes(TARGET_SAMPLE_RATE, TARGET_CHANNELS, 200);
        let mut hint = Hint::new();
        hint.with_extension("wav");
        let mss = MediaSourceStream::new(Box::new(Cursor::new(wav)), Default::default());

        let sink = UdpSocket::bind("127.0.0.1:0").unwrap();
        let dest = sink.local_addr().unwrap();
        let ctrl = UdpSocket::bind("127.0.0.1:0").unwrap();
        let (_offset_tx, offset_rx) = watch::channel(0);

        let mut pipeline = DecoupledAudioPipeline::start_from_stream(
            mss, hint, 0, None, dest, dest, ctrl, [0x11; 32], 22_050, offset_rx, [0x22; 8],
        )
        .unwrap();

        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if pipeline.eof_reached() || pipeline.error().is_some() {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }

        assert!(pipeline.eof_reached());
        assert!(pipeline.error().is_none());
        pipeline.stop();
    }

    #[test]
    fn channel_disconnect_without_eof_sentinel_reports_error() {
        let (tx, rx) = mpsc::sync_channel::<DecodeMessage>(4);
        tx.send(DecodeMessage::Frames(vec![
            0;
            FRAMES_PER_PACKET as usize * 2
        ]))
        .unwrap();
        drop(tx);

        let sink = UdpSocket::bind("127.0.0.1:0").unwrap();
        let dest = sink.local_addr().unwrap();
        let data_socket = UdpSocket::bind("127.0.0.1:0").unwrap();
        let ctrl = UdpSocket::bind("127.0.0.1:0").unwrap();
        ctrl.set_read_timeout(Some(Duration::from_millis(2)))
            .unwrap();
        let (_offset_tx, offset_rx) = watch::channel(0);
        let stop_flag = Arc::new(AtomicBool::new(false));
        let pause_flag = Arc::new(AtomicBool::new(false));
        let eof_flag = Arc::new(AtomicBool::new(false));
        let error_slot = Arc::new(Mutex::new(None));
        let position_ms = Arc::new(AtomicU64::new(0));
        let packets_sent = Arc::new(AtomicU64::new(0));
        let max_encode_us = Arc::new(AtomicU64::new(0));

        run_rtp_pacing_loop(
            rx,
            data_socket,
            dest,
            ctrl,
            dest,
            [0x33; 32],
            22_050,
            offset_rx,
            [0x44; 8],
            0,
            stop_flag,
            pause_flag,
            Arc::clone(&eof_flag),
            Arc::clone(&error_slot),
            position_ms,
            packets_sent,
            max_encode_us,
        );

        assert!(!eof_flag.load(Ordering::Acquire));
        assert_eq!(
            error_slot.lock().unwrap().as_deref(),
            Some("audio decoder terminated unexpectedly")
        );
    }

    #[derive(Clone)]
    pub(crate) enum RtpSendBehavior {
        AlwaysOk,
        FailFrom {
            start_attempt: u64,
            kind: ErrorKind,
            message: &'static str,
        },
        FailOnly {
            attempt: u64,
            kind: ErrorKind,
            message: &'static str,
        },
        ShortWriteFrom {
            start_attempt: u64,
            bytes: usize,
        },
    }

    #[derive(Default)]
    pub(crate) struct ScriptedRtpStats {
        pub(crate) attempts: AtomicU64,
        pub(crate) succeeded: AtomicU64,
        pub(crate) failed: AtomicU64,
    }

    pub(crate) struct ScriptedRtpSender {
        behavior: RtpSendBehavior,
        stats: Arc<ScriptedRtpStats>,
    }

    impl ScriptedRtpSender {
        pub(crate) fn new(behavior: RtpSendBehavior) -> (Self, Arc<ScriptedRtpStats>) {
            let stats = Arc::new(ScriptedRtpStats::default());
            (
                Self {
                    behavior,
                    stats: Arc::clone(&stats),
                },
                stats,
            )
        }
    }

    impl RtpPacketSender for ScriptedRtpSender {
        fn send_rtp_packet(&mut self, buf: &[u8], _dest: SocketAddr) -> std::io::Result<usize> {
            let idx = self.stats.attempts.fetch_add(1, Ordering::AcqRel);
            match self.behavior {
                RtpSendBehavior::AlwaysOk => {
                    self.stats.succeeded.fetch_add(1, Ordering::AcqRel);
                    Ok(buf.len())
                }
                RtpSendBehavior::FailFrom {
                    start_attempt,
                    kind,
                    message,
                } if idx >= start_attempt => {
                    self.stats.failed.fetch_add(1, Ordering::AcqRel);
                    Err(std::io::Error::new(kind, message))
                }
                RtpSendBehavior::FailOnly {
                    attempt,
                    kind,
                    message,
                } if idx == attempt => {
                    self.stats.failed.fetch_add(1, Ordering::AcqRel);
                    Err(std::io::Error::new(kind, message))
                }
                RtpSendBehavior::ShortWriteFrom {
                    start_attempt,
                    bytes,
                } if idx >= start_attempt => {
                    self.stats.failed.fetch_add(1, Ordering::AcqRel);
                    Ok(bytes)
                }
                _ => {
                    self.stats.succeeded.fetch_add(1, Ordering::AcqRel);
                    Ok(buf.len())
                }
            }
        }
    }

    fn start_pipeline_with_wav(
        duration_ms: u32,
        start_position_ms: u64,
        behavior: RtpSendBehavior,
    ) -> (DecoupledAudioPipeline, Arc<ScriptedRtpStats>) {
        let wav = build_pcm_wav_bytes(TARGET_SAMPLE_RATE, TARGET_CHANNELS, duration_ms);
        let mut hint = Hint::new();
        hint.with_extension("wav");
        let mss = MediaSourceStream::new(Box::new(Cursor::new(wav)), Default::default());
        let ctrl = UdpSocket::bind("127.0.0.1:0").unwrap();
        let dest = ctrl.local_addr().unwrap();
        let (_offset_tx, offset_rx) = watch::channel(0);
        let (sender, stats) = ScriptedRtpSender::new(behavior);
        let pipeline = DecoupledAudioPipeline::start_from_stream_with_sender(
            mss,
            hint,
            start_position_ms,
            None,
            dest,
            dest,
            ctrl,
            [0x11; 32],
            22_050,
            offset_rx,
            [0x22; 8],
            sender,
        )
        .unwrap();
        (pipeline, stats)
    }

    fn wait_for_pipeline_terminal(pipeline: &DecoupledAudioPipeline) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            if pipeline.error().is_some() || pipeline.eof_reached() {
                return;
            }
            thread::sleep(Duration::from_millis(10));
        }
        panic!("pipeline did not reach terminal state within timeout");
    }

    #[test]
    fn sustained_rtp_send_errors_fail_pipeline_without_eof_or_counting_failed_packets() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            4_000,
            0,
            RtpSendBehavior::FailFrom {
                start_attempt: 5,
                kind: ErrorKind::HostUnreachable,
                message: "host unreachable",
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        let err = pipeline
            .error()
            .expect("sustained RTP send errors must populate pipeline error");
        assert!(
            err.contains("8 consecutive errors") && err.contains("host unreachable"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert_eq!(pipeline.packets_sent(), 5);
        assert_eq!(stats.succeeded.load(Ordering::Acquire), 5);
        assert_eq!(
            stats.failed.load(Ordering::Acquire),
            MAX_CONSECUTIVE_RTP_SEND_ERRORS as u64
        );
        assert_eq!(
            stats.attempts.load(Ordering::Acquire),
            5 + MAX_CONSECUTIVE_RTP_SEND_ERRORS as u64
        );
        let expected_pos = (5 * FRAMES_PER_PACKET as u64 * 1000) / TARGET_SAMPLE_RATE as u64;
        let dur = pipeline.duration_ms().unwrap();
        assert_eq!(pipeline.position_ms(), expected_pos);
        assert!(pipeline.position_ms() < dur);
    }

    #[test]
    fn sustained_rtp_send_errors_from_first_packet_keep_zero_packets_and_start_position() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            4_000,
            500,
            RtpSendBehavior::FailFrom {
                start_attempt: 0,
                kind: ErrorKind::NetworkUnreachable,
                message: "network unreachable",
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        let err = pipeline
            .error()
            .expect("sustained RTP send errors from first packet must fail");
        assert!(
            err.contains("network unreachable"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert_eq!(pipeline.packets_sent(), 0);
        assert_eq!(pipeline.position_ms(), 500);
        assert_eq!(stats.succeeded.load(Ordering::Acquire), 0);
        assert_eq!(
            stats.failed.load(Ordering::Acquire),
            MAX_CONSECUTIVE_RTP_SEND_ERRORS as u64
        );
    }

    #[test]
    fn unrecoverable_rtp_send_error_fails_immediately() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            4_000,
            0,
            RtpSendBehavior::FailFrom {
                start_attempt: 3,
                kind: ErrorKind::InvalidInput,
                message: "invalid socket argument",
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        let err = pipeline
            .error()
            .expect("unrecoverable RTP send error must fail immediately");
        assert!(
            err.contains("unrecoverable RTP audio send error")
                && err.contains("invalid socket argument"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert_eq!(pipeline.packets_sent(), 3);
        assert_eq!(stats.attempts.load(Ordering::Acquire), 4);
        assert_eq!(stats.succeeded.load(Ordering::Acquire), 3);
        assert_eq!(stats.failed.load(Ordering::Acquire), 1);
    }

    #[test]
    fn sustained_short_rtp_writes_fail_without_eof_or_counting_packets() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            4_000,
            0,
            RtpSendBehavior::ShortWriteFrom {
                start_attempt: 0,
                bytes: 4,
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        let err = pipeline
            .error()
            .expect("sustained short RTP writes must fail");
        assert!(
            err.contains("short RTP packet send"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert_eq!(pipeline.packets_sent(), 0);
        assert_eq!(pipeline.position_ms(), 0);
        assert_eq!(
            stats.failed.load(Ordering::Acquire),
            MAX_CONSECUTIVE_RTP_SEND_ERRORS as u64
        );
    }

    #[test]
    fn trailing_rtp_send_errors_before_eof_fail_instead_of_reporting_eof() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            200,
            0,
            RtpSendBehavior::FailFrom {
                start_attempt: 23,
                kind: ErrorKind::ConnectionRefused,
                message: "trailing failure",
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        let err = pipeline
            .error()
            .expect("trailing RTP send errors before EOF must fail");
        assert!(
            err.contains("before stream end") && err.contains("trailing failure"),
            "unexpected error: {err}"
        );
        assert!(!pipeline.eof_reached());
        assert_eq!(pipeline.packets_sent(), 23);
        assert_eq!(stats.succeeded.load(Ordering::Acquire), 23);
        assert!(stats.failed.load(Ordering::Acquire) > 0);
        assert!(stats.failed.load(Ordering::Acquire) < MAX_CONSECUTIVE_RTP_SEND_ERRORS as u64);
        let dur = pipeline.duration_ms().unwrap();
        assert!(pipeline.position_ms() < dur);
    }

    #[test]
    fn transient_single_rtp_send_error_recovers_without_counting_failed_packet() {
        let (mut pipeline, stats) = start_pipeline_with_wav(
            200,
            0,
            RtpSendBehavior::FailOnly {
                attempt: 5,
                kind: ErrorKind::WouldBlock,
                message: "transient wouldblock",
            },
        );

        wait_for_pipeline_terminal(&pipeline);
        pipeline.stop();

        assert!(pipeline.eof_reached());
        assert!(pipeline.error().is_none());
        assert_eq!(stats.failed.load(Ordering::Acquire), 1);
        let attempts = stats.attempts.load(Ordering::Acquire);
        let succeeded = stats.succeeded.load(Ordering::Acquire);
        assert_eq!(succeeded, attempts - 1);
        assert_eq!(pipeline.packets_sent(), succeeded);
    }
}

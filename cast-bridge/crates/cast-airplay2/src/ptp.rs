use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket as StdUdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use socket2::{Domain, Protocol, Socket, Type};
use tokio::net::UdpSocket;
use tokio::sync::{oneshot, watch};

use crate::AirPlayError;

pub const PTP_EVENT_PORT: u16 = 319;
pub const PTP_GENERAL_PORT: u16 = 320;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum PtpMessageType {
    Sync = 0x00,
    DelayReq = 0x01,
    FollowUp = 0x08,
    DelayResp = 0x09,
    Announce = 0x0B,
    Signaling = 0x0C,
}

impl PtpMessageType {
    pub fn from_byte(b: u8) -> Option<Self> {
        match b & 0x0F {
            0x00 => Some(Self::Sync),
            0x01 => Some(Self::DelayReq),
            0x08 => Some(Self::FollowUp),
            0x09 => Some(Self::DelayResp),
            0x0B => Some(Self::Announce),
            0x0C => Some(Self::Signaling),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct PtpTimestamp {
    pub seconds: u64,
    pub nanoseconds: u32,
}

impl PtpTimestamp {
    pub fn now() -> Self {
        Self::from_nanos(now_wall_ns() as u128)
    }

    pub fn from_nanos(nanos: u128) -> Self {
        Self {
            seconds: (nanos / 1_000_000_000) as u64,
            nanoseconds: (nanos % 1_000_000_000) as u32,
        }
    }

    pub fn to_nanos(&self) -> i128 {
        (self.seconds as i128) * 1_000_000_000 + (self.nanoseconds as i128)
    }

    pub fn serialize(&self) -> [u8; 10] {
        let mut buf = [0u8; 10];
        let sec_be = self.seconds.to_be_bytes();
        buf[0..6].copy_from_slice(&sec_be[2..8]);
        buf[6..10].copy_from_slice(&self.nanoseconds.to_be_bytes());
        buf
    }

    pub fn parse(data: &[u8]) -> Result<Self, AirPlayError> {
        if data.len() < 10 {
            return Err(AirPlayError::Timing(
                "PTP timestamp shorter than 10 bytes".into(),
            ));
        }
        let mut sec_be = [0u8; 8];
        sec_be[2..8].copy_from_slice(&data[0..6]);
        let seconds = u64::from_be_bytes(sec_be);
        let nanoseconds = u32::from_be_bytes([data[6], data[7], data[8], data[9]]);
        Ok(Self {
            seconds,
            nanoseconds,
        })
    }
}

#[derive(Debug, Clone)]
pub struct PtpHeader {
    pub message_type: PtpMessageType,
    pub message_length: u16,
    pub flags: u16,
    pub source_port_identity: [u8; 10],
    pub sequence_id: u16,
    pub control_field: u8,
    pub log_message_interval: i8,
}

impl PtpHeader {
    pub fn new(message_type: PtpMessageType, sequence_id: u16) -> Self {
        let control_field = match message_type {
            PtpMessageType::Sync => 0,
            PtpMessageType::DelayReq => 1,
            PtpMessageType::FollowUp => 2,
            PtpMessageType::DelayResp => 3,
            PtpMessageType::Announce | PtpMessageType::Signaling => 5,
        };
        Self {
            message_type,
            message_length: 44,
            flags: 0,
            source_port_identity: [0; 10],
            sequence_id,
            control_field,
            log_message_interval: 0,
        }
    }

    pub fn serialize(&self) -> [u8; 34] {
        let mut buf = [0u8; 34];
        buf[0] = self.message_type as u8;
        buf[1] = 2;
        buf[2..4].copy_from_slice(&self.message_length.to_be_bytes());
        buf[6..8].copy_from_slice(&self.flags.to_be_bytes());
        buf[20..30].copy_from_slice(&self.source_port_identity);
        buf[30..32].copy_from_slice(&self.sequence_id.to_be_bytes());
        buf[32] = self.control_field;
        buf[33] = self.log_message_interval as u8;
        buf
    }

    pub fn parse(data: &[u8]) -> Result<Self, AirPlayError> {
        if data.len() < 34 {
            return Err(AirPlayError::Timing(
                "PTP header shorter than 34 bytes".into(),
            ));
        }
        let message_type = PtpMessageType::from_byte(data[0]).ok_or_else(|| {
            AirPlayError::Timing(format!("unknown PTP message type 0x{:02x}", data[0]))
        })?;
        let mut source_port_identity = [0u8; 10];
        source_port_identity.copy_from_slice(&data[20..30]);
        Ok(Self {
            message_type,
            message_length: u16::from_be_bytes([data[2], data[3]]),
            flags: u16::from_be_bytes([data[6], data[7]]),
            source_port_identity,
            sequence_id: u16::from_be_bytes([data[30], data[31]]),
            control_field: data[32],
            log_message_interval: data[33] as i8,
        })
    }
}

pub fn now_wall_ns() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos() as u64
}

pub fn apply_ptp_offset(local_wall_ns: u64, offset_ns: i64) -> u64 {
    ((local_wall_ns as i128) + (offset_ns as i128)).max(0) as u64
}

pub fn compute_two_way_offset(t1_ns: i128, t2_ns: i128, t3_ns: i128, t4_ns: i128) -> i64 {
    (((t1_ns - t2_ns) + (t4_ns - t3_ns)) / 2) as i64
}

pub fn compute_one_way_offset(t1_ns: i128, t2_ns: i128) -> i64 {
    (t1_ns - t2_ns) as i64
}

async fn bind_reusable_udp(port: u16) -> Result<UdpSocket, AirPlayError> {
    if let Ok(sock) = create_udp_socket(port) {
        if let Ok(tokio_sock) = UdpSocket::from_std(sock) {
            return Ok(tokio_sock);
        }
    }
    let fallback = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await?;
    Ok(fallback)
}

fn create_udp_socket(port: u16) -> Result<StdUdpSocket, std::io::Error> {
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    sock.set_nonblocking(true)?;
    let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port);
    sock.bind(&addr.into())?;
    Ok(sock.into())
}

fn build_gptp_followup_tlv() -> [u8; 32] {
    let mut buf = [0u8; 32];
    buf[0..2].copy_from_slice(&0x0003u16.to_be_bytes());
    buf[2..4].copy_from_slice(&28u16.to_be_bytes());
    buf[4..7].copy_from_slice(&[0x00, 0x80, 0xC2]);
    buf[7..10].copy_from_slice(&[0x00, 0x00, 0x01]);
    buf
}

fn build_interval_tlv(link_delay: i8, sync: i8, announce: i8, flags: u8) -> [u8; 14] {
    let mut buf = [0u8; 14];
    buf[0..2].copy_from_slice(&0x0003u16.to_be_bytes());
    buf[2..4].copy_from_slice(&10u16.to_be_bytes());
    buf[4..7].copy_from_slice(&[0x00, 0x80, 0xC2]);
    buf[7..10].copy_from_slice(&[0x00, 0x00, 0x02]);
    buf[10] = link_delay as u8;
    buf[11] = sync as u8;
    buf[12] = announce as u8;
    buf[13] = flags;
    buf
}

fn build_apple_tlv(subtype: u8, payload: &[u8]) -> Vec<u8> {
    let mut buf = Vec::with_capacity(4 + 6 + payload.len());
    buf.extend_from_slice(&0x0003u16.to_be_bytes());
    buf.extend_from_slice(&((6 + payload.len()) as u16).to_be_bytes());
    buf.extend_from_slice(&[0x00, 0x0D, 0x93]);
    buf.extend_from_slice(&[0x00, 0x00, subtype]);
    buf.extend_from_slice(payload);
    buf
}

fn source_port_id(clock_identity: &[u8; 8]) -> [u8; 10] {
    let mut id = [0u8; 10];
    id[..8].copy_from_slice(clock_identity);
    id[8..10].copy_from_slice(&1u16.to_be_bytes());
    id
}

async fn send_sync_and_followup(
    event_socket: &UdpSocket,
    general_socket: &UdpSocket,
    master_ip: IpAddr,
    clock_identity: &[u8; 8],
    seq: &mut u16,
) -> Result<(), AirPlayError> {
    *seq = seq.wrapping_add(1);
    let mut sync_header = PtpHeader::new(PtpMessageType::Sync, *seq);
    sync_header.flags = 0x0200;
    sync_header.source_port_identity = source_port_id(clock_identity);

    let mut sync_pkt = [0u8; 44];
    sync_pkt[..34].copy_from_slice(&sync_header.serialize());
    event_socket
        .send_to(&sync_pkt, SocketAddr::new(master_ip, PTP_EVENT_PORT))
        .await?;
    let t1 = PtpTimestamp::now();

    let tlv = build_gptp_followup_tlv();
    let mut fu_header = PtpHeader::new(PtpMessageType::FollowUp, *seq);
    fu_header.source_port_identity = source_port_id(clock_identity);
    fu_header.message_length = 44 + tlv.len() as u16;

    let mut fu_pkt = Vec::with_capacity(44 + tlv.len());
    fu_pkt.extend_from_slice(&fu_header.serialize());
    fu_pkt.extend_from_slice(&t1.serialize());
    fu_pkt.extend_from_slice(&tlv);
    general_socket
        .send_to(&fu_pkt, SocketAddr::new(master_ip, PTP_GENERAL_PORT))
        .await?;
    Ok(())
}

async fn send_announce(
    general_socket: &UdpSocket,
    master_ip: IpAddr,
    clock_identity: &[u8; 8],
    seq: &mut u16,
    clock_class: u8,
    priority1: u8,
) -> Result<(), AirPlayError> {
    *seq = seq.wrapping_add(1);
    let mut header = PtpHeader::new(PtpMessageType::Announce, *seq);
    header.source_port_identity = source_port_id(clock_identity);
    header.message_length = 64;
    header.log_message_interval = 1;

    let mut pkt = [0u8; 64];
    pkt[..34].copy_from_slice(&header.serialize());
    pkt[44..46].copy_from_slice(&37i16.to_be_bytes());
    pkt[47] = priority1;
    pkt[48] = clock_class;
    pkt[49] = 0xFE;
    pkt[50..52].copy_from_slice(&0xFFFFu16.to_be_bytes());
    pkt[52] = 128;
    pkt[53..61].copy_from_slice(clock_identity);

    general_socket
        .send_to(&pkt, SocketAddr::new(master_ip, PTP_GENERAL_PORT))
        .await?;
    Ok(())
}

async fn send_mac_signaling(
    general_socket: &UdpSocket,
    master_ip: IpAddr,
    clock_identity: &[u8; 8],
    seq: &mut u16,
) -> Result<(), AirPlayError> {
    *seq = seq.wrapping_add(1);
    let interval_tlv = build_interval_tlv(-3, -3, -2, 0x02);
    let apple_01 = build_apple_tlv(
        0x01,
        &[
            0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x27, 0x10, 0x00, 0x00, 0x27, 0x10, 0x00, 0x00,
            0x00, 0x00,
        ],
    );
    let apple_05 = build_apple_tlv(
        0x05,
        &[
            0x00, 0x0f, 0x00, 0x00, 0x00, 0x00, 0x27, 0x10, 0x00, 0x00, 0x27, 0x10, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        ],
    );

    let mut header = PtpHeader::new(PtpMessageType::Signaling, *seq);
    header.source_port_identity = source_port_id(clock_identity);
    header.message_length = (34 + 10 + interval_tlv.len() + apple_01.len() + apple_05.len()) as u16;

    let mut pkt = Vec::with_capacity(header.message_length as usize);
    pkt.extend_from_slice(&header.serialize());
    pkt.extend_from_slice(&[0xFF; 10]);
    pkt.extend_from_slice(&interval_tlv);
    pkt.extend_from_slice(&apple_01);
    pkt.extend_from_slice(&apple_05);

    general_socket
        .send_to(&pkt, SocketAddr::new(master_ip, PTP_GENERAL_PORT))
        .await?;
    Ok(())
}

async fn send_stop_signaling(
    general_socket: &UdpSocket,
    master_ip: IpAddr,
    clock_identity: &[u8; 8],
    seq: &mut u16,
) -> Result<(), AirPlayError> {
    *seq = seq.wrapping_add(1);
    let stop_tlv = build_interval_tlv(0x7E, 0x7E, 0x7E, 0x00);
    let mut header = PtpHeader::new(PtpMessageType::Signaling, *seq);
    header.source_port_identity = source_port_id(clock_identity);
    header.message_length = (34 + 10 + stop_tlv.len()) as u16;

    let mut pkt = Vec::with_capacity(header.message_length as usize);
    pkt.extend_from_slice(&header.serialize());
    pkt.extend_from_slice(&[0xFF; 10]);
    pkt.extend_from_slice(&stop_tlv);

    general_socket
        .send_to(&pkt, SocketAddr::new(master_ip, PTP_GENERAL_PORT))
        .await?;
    Ok(())
}

pub async fn run_bmca_yield_flow(
    master_ip: IpAddr,
    priority1: u8,
    offset_tx: watch::Sender<i64>,
    clock_id_tx: oneshot::Sender<[u8; 8]>,
    stop: Arc<AtomicBool>,
) -> Result<(), AirPlayError> {
    let event_socket = bind_reusable_udp(PTP_EVENT_PORT).await?;
    let general_socket = bind_reusable_udp(PTP_GENERAL_PORT).await?;
    let clock_identity = now_wall_ns().to_be_bytes();

    let mut sync_seq: u16 = 0;
    let mut announce_seq: u16 = 0;
    let mut signaling_seq: u16 = 0;

    for i in 0..3 {
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        send_sync_and_followup(
            &event_socket,
            &general_socket,
            master_ip,
            &clock_identity,
            &mut sync_seq,
        )
        .await?;
        if i < 2 {
            send_announce(
                &general_socket,
                master_ip,
                &clock_identity,
                &mut announce_seq,
                248,
                priority1,
            )
            .await?;
        }
        tokio::time::sleep(Duration::from_millis(125)).await;
    }
    send_mac_signaling(
        &general_socket,
        master_ip,
        &clock_identity,
        &mut signaling_seq,
    )
    .await?;

    let mut remote_clock_id = [0u8; 8];
    let mut remote_priority1: u8 = 255;
    let mut general_buf = [0u8; 256];
    let mut event_buf = [0u8; 256];
    let bmca_deadline = tokio::time::Instant::now() + Duration::from_secs(3);

    loop {
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        tokio::select! {
            _ = tokio::time::sleep_until(bmca_deadline) => break,
            res = general_socket.recv_from(&mut general_buf) => {
                if let Ok((len, src)) = res {
                    if src.ip() != master_ip {
                        continue;
                    }
                    if let Ok(hdr) = PtpHeader::parse(&general_buf[..len]) {
                        if hdr.message_type == PtpMessageType::Announce && len >= 61 {
                            remote_priority1 = general_buf[47];
                            remote_clock_id.copy_from_slice(&general_buf[53..61]);
                            break;
                        }
                    }
                }
            }
            res = event_socket.recv_from(&mut event_buf) => {
                let _ = res;
            }
        }
    }

    if priority1 >= remote_priority1 {
        let _ = send_stop_signaling(
            &general_socket,
            master_ip,
            &clock_identity,
            &mut signaling_seq,
        )
        .await;
    }
    let _ = clock_id_tx.send(remote_clock_id);

    let mut t1: Option<PtpTimestamp> = None;
    let mut t2: Option<PtpTimestamp> = None;
    let mut t3: Option<PtpTimestamp> = None;
    let mut last_sync_seq: Option<u16> = None;
    let mut delay_req_seq: u16 = 0;
    let mut delay_resp_count: u64 = 0;

    while !stop.load(Ordering::Acquire) {
        tokio::select! {
            _ = tokio::time::sleep(Duration::from_millis(250)) => {}
            res = event_socket.recv_from(&mut event_buf) => {
                if let Ok((len, src)) = res {
                    if src.ip() != master_ip {
                        continue;
                    }
                    if let Ok(hdr) = PtpHeader::parse(&event_buf[..len]) {
                        if hdr.message_type == PtpMessageType::Sync {
                            t2 = Some(PtpTimestamp::now());
                            last_sync_seq = Some(hdr.sequence_id);
                        }
                    }
                }
            }
            res = general_socket.recv_from(&mut general_buf) => {
                if let Ok((len, src)) = res {
                    if src.ip() != master_ip {
                        continue;
                    }
                    let Ok(hdr) = PtpHeader::parse(&general_buf[..len]) else {
                        continue;
                    };
                    match hdr.message_type {
                        PtpMessageType::FollowUp if len >= 44 => {
                            if let Ok(ts) = PtpTimestamp::parse(&general_buf[34..44]) {
                                t1 = Some(ts);
                                if let (Some(t2v), Some(s_seq)) = (t2, last_sync_seq) {
                                    if s_seq == hdr.sequence_id && delay_resp_count == 0 {
                                        let offset = compute_one_way_offset(ts.to_nanos(), t2v.to_nanos());
                                        let _ = offset_tx.send(offset);
                                    }
                                }
                                delay_req_seq = delay_req_seq.wrapping_add(1);
                                let mut req_hdr = PtpHeader::new(PtpMessageType::DelayReq, delay_req_seq);
                                req_hdr.source_port_identity = source_port_id(&clock_identity);
                                let mut pkt = [0u8; 44];
                                pkt[..34].copy_from_slice(&req_hdr.serialize());
                                let sent = PtpTimestamp::now();
                                pkt[34..44].copy_from_slice(&sent.serialize());
                                if event_socket.send_to(&pkt, SocketAddr::new(master_ip, PTP_EVENT_PORT)).await.is_ok() {
                                    t3 = Some(sent);
                                }
                            }
                        }
                        PtpMessageType::DelayResp if len >= 44 => {
                            delay_resp_count += 1;
                            if let Ok(t4) = PtpTimestamp::parse(&general_buf[34..44]) {
                                if let (Some(t1v), Some(t2v), Some(t3v)) = (t1, t2, t3) {
                                    let offset = compute_two_way_offset(
                                        t1v.to_nanos(),
                                        t2v.to_nanos(),
                                        t3v.to_nanos(),
                                        t4.to_nanos(),
                                    );
                                    let _ = offset_tx.send(offset);
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
    }

    Ok(())
}

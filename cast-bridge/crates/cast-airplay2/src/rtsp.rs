use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::timeout;

use crate::crypto::{derive_control_keys, ControlCipher, SrpClient};
use crate::tlv8::{
    decode_tlv8, pair_setup_m1_transient, pair_setup_m3, TAG_ERROR, TAG_PROOF, TAG_PUBLIC_KEY,
    TAG_SALT,
};
use crate::AirPlayError;

#[derive(Debug, Clone)]
pub struct RtspResponse {
    pub status_code: u16,
    pub status_text: String,
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

impl RtspResponse {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    pub fn parse(raw: &[u8]) -> Result<Self, AirPlayError> {
        let header_end = raw
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .ok_or_else(|| AirPlayError::Rtsp("RTSP response missing header terminator".into()))?;
        let head = String::from_utf8_lossy(&raw[..header_end]);
        let mut lines = head.split("\r\n");
        let status_line = lines
            .next()
            .ok_or_else(|| AirPlayError::Rtsp("empty RTSP response".into()))?;
        let mut parts = status_line.splitn(3, ' ');
        let _proto = parts.next();
        let status_code = parts
            .next()
            .and_then(|s| s.parse::<u16>().ok())
            .ok_or_else(|| {
                AirPlayError::Rtsp(format!("invalid RTSP status line: {status_line}"))
            })?;
        let status_text = parts.next().unwrap_or("").to_string();

        let mut headers = BTreeMap::new();
        for line in lines {
            if let Some((k, v)) = line.split_once(':') {
                headers.insert(k.trim().to_string(), v.trim().to_string());
            }
        }
        let body = raw[header_end + 4..].to_vec();
        Ok(Self {
            status_code,
            status_text,
            headers,
            body,
        })
    }
}

pub struct RtspRequest {
    pub method: String,
    pub uri: String,
    pub headers: BTreeMap<String, String>,
    pub body: Option<Vec<u8>>,
}

impl RtspRequest {
    pub fn new(method: impl Into<String>, uri: impl Into<String>) -> Self {
        Self {
            method: method.into(),
            uri: uri.into(),
            headers: BTreeMap::new(),
            body: None,
        }
    }

    pub fn header(mut self, key: impl Into<String>, val: impl Into<String>) -> Self {
        self.headers.insert(key.into(), val.into());
        self
    }

    pub fn body(mut self, data: Vec<u8>) -> Self {
        self.body = Some(data);
        self
    }

    pub fn serialize(&self, cseq: u32) -> Vec<u8> {
        let mut buf =
            format!("{} {} RTSP/1.0\r\nCSeq: {cseq}\r\n", self.method, self.uri).into_bytes();
        for (k, v) in &self.headers {
            buf.extend_from_slice(format!("{k}: {v}\r\n").as_bytes());
        }
        if let Some(body) = &self.body {
            if !self
                .headers
                .keys()
                .any(|k| k.eq_ignore_ascii_case("Content-Length"))
            {
                buf.extend_from_slice(format!("Content-Length: {}\r\n", body.len()).as_bytes());
            }
            buf.extend_from_slice(b"\r\n");
            buf.extend_from_slice(body);
        } else {
            buf.extend_from_slice(b"\r\n");
        }
        buf
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TimingPeerInfo {
    #[serde(rename = "Addresses")]
    pub addresses: Vec<String>,
    #[serde(rename = "ID")]
    pub id: String,
    #[serde(rename = "SupportsClockPortMatchingOverride", default)]
    pub supports_clock_port_matching_override: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct SetupPhase1Request {
    #[serde(rename = "deviceID")]
    pub device_id: String,
    #[serde(rename = "sessionUUID")]
    pub session_uuid: String,
    #[serde(rename = "timingPort")]
    pub timing_port: u16,
    #[serde(rename = "timingProtocol")]
    pub timing_protocol: String,
    #[serde(rename = "timingPeerInfo", skip_serializing_if = "Option::is_none")]
    pub timing_peer_info: Option<TimingPeerInfo>,
    #[serde(rename = "timingPeerList", skip_serializing_if = "Option::is_none")]
    pub timing_peer_list: Option<Vec<TimingPeerInfo>>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SetupPhase1Response {
    #[serde(rename = "eventPort", default)]
    pub event_port: u16,
    #[serde(rename = "timingPort", default)]
    pub timing_port: u16,
}

#[derive(Debug, Clone, Serialize)]
pub struct StreamDef {
    #[serde(rename = "type")]
    pub stream_type: u32,
    #[serde(rename = "audioFormat")]
    pub audio_format: u32,
    #[serde(rename = "audioMode")]
    pub audio_mode: String,
    #[serde(rename = "sr")]
    pub sample_rate: u32,
    pub ct: u8,
    #[serde(rename = "controlPort")]
    pub control_port: u16,
    #[serde(rename = "isMedia")]
    pub is_media: bool,
    #[serde(rename = "latencyMin")]
    pub latency_min: u32,
    #[serde(rename = "latencyMax")]
    pub latency_max: u32,
    #[serde(with = "serde_bytes")]
    pub shk: Vec<u8>,
    #[serde(with = "serde_bytes", skip_serializing_if = "Option::is_none")]
    pub asc: Option<Vec<u8>>,
    pub spf: u32,
    #[serde(rename = "supportsDynamicStreamID")]
    pub supports_dynamic_stream_id: bool,
    #[serde(rename = "streamConnectionID")]
    pub stream_connection_id: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct SetupPhase2Request {
    pub streams: Vec<StreamDef>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StreamResponse {
    #[serde(rename = "type")]
    pub stream_type: u32,
    #[serde(rename = "dataPort")]
    pub data_port: u16,
    #[serde(rename = "controlPort")]
    pub control_port: u16,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SetupPhase2Response {
    pub streams: Vec<StreamResponse>,
}

pub fn encode_bplist<T: Serialize>(val: &T) -> Result<Vec<u8>, AirPlayError> {
    let mut buf = Vec::new();
    plist::to_writer_binary(std::io::Cursor::new(&mut buf), val)
        .map_err(|err| AirPlayError::Plist(err.to_string()))?;
    Ok(buf)
}

pub fn decode_bplist<T: for<'de> Deserialize<'de>>(data: &[u8]) -> Result<T, AirPlayError> {
    plist::from_bytes(data).map_err(|err| AirPlayError::Plist(err.to_string()))
}

pub struct RtspClient {
    stream: Option<TcpStream>,
    cseq: u32,
    session_headers: BTreeMap<String, String>,
    cipher: Option<ControlCipher>,
}

impl RtspClient {
    pub async fn connect(addr: SocketAddr, client_device_id: &str) -> Result<Self, AirPlayError> {
        let stream = timeout(Duration::from_secs(5), TcpStream::connect(addr))
            .await
            .map_err(|_| AirPlayError::Rtsp(format!("RTSP connect to {addr} timed out")))??;
        let _ = stream.set_nodelay(true);
        let client_instance = client_device_id.replace(':', "");

        let mut headers = BTreeMap::new();
        headers.insert("User-Agent".into(), "AirPlay/745.83".into());
        headers.insert("X-Apple-Client-Name".into(), "WildString Cast".into());
        headers.insert("X-Apple-Device-ID".into(), client_device_id.to_string());
        headers.insert("DACP-ID".into(), client_instance.clone());
        headers.insert("Client-Instance".into(), client_instance);
        headers.insert("Active-Remote".into(), "1234567890".into());

        Ok(Self {
            stream: Some(stream),
            cseq: 0,
            session_headers: headers,
            cipher: None,
        })
    }

    pub fn local_ip(&self) -> Option<String> {
        self.stream
            .as_ref()?
            .local_addr()
            .ok()
            .map(|sa| sa.ip().to_string())
    }

    pub fn set_session_header(&mut self, key: impl Into<String>, value: impl Into<String>) {
        self.session_headers.insert(key.into(), value.into());
    }

    pub fn set_cipher(&mut self, cipher: ControlCipher) {
        self.cipher = Some(cipher);
    }

    pub async fn pair_transient(
        &mut self,
        client_device_id: &str,
        pin: &str,
    ) -> Result<(), AirPlayError> {
        let info_resp = self.send(RtspRequest::new("GET", "/info")).await?;
        if info_resp.status_code != 200 {
            return Err(AirPlayError::Rtsp(format!(
                "GET /info returned HTTP {}",
                info_resp.status_code
            )));
        }

        let dacp_id = client_device_id.replace(':', "");
        let srp = SrpClient::new(b"Pair-Setup", pin.as_bytes());
        let m1_body = pair_setup_m1_transient();
        let m1_req = RtspRequest::new("POST", "/pair-setup")
            .header("Content-Type", "application/octet-stream")
            .header("X-Apple-Device-ID", client_device_id)
            .header("X-Apple-HKP", "4")
            .header("DACP-ID", dacp_id.clone())
            .body(m1_body);
        let m2_resp = self.send(m1_req).await?;
        if m2_resp.status_code != 200 {
            return Err(AirPlayError::Pairing(format!(
                "/pair-setup M1 failed with HTTP {}",
                m2_resp.status_code
            )));
        }

        let m2_tlv = decode_tlv8(&m2_resp.body)?;
        if let Some(err) = m2_tlv.get(&TAG_ERROR) {
            return Err(AirPlayError::Pairing(format!(
                "receiver rejected M1 pairing with TLV error {:02x?}",
                err
            )));
        }
        let salt = m2_tlv
            .get(&TAG_SALT)
            .ok_or_else(|| AirPlayError::Pairing("M2 missing salt TLV".into()))?;
        let server_pk = m2_tlv
            .get(&TAG_PUBLIC_KEY)
            .ok_or_else(|| AirPlayError::Pairing("M2 missing public key TLV".into()))?;
        let proof = srp.process_challenge(salt, server_pk)?;

        let m3_body = pair_setup_m3(&srp.public_key(), &proof.client_proof);
        let m3_req = RtspRequest::new("POST", "/pair-setup")
            .header("Content-Type", "application/octet-stream")
            .header("X-Apple-Device-ID", client_device_id)
            .header("X-Apple-HKP", "4")
            .header("DACP-ID", dacp_id)
            .body(m3_body);
        let m4_resp = self.send(m3_req).await?;
        if m4_resp.status_code != 200 {
            return Err(AirPlayError::Pairing(format!(
                "/pair-setup M3 failed with HTTP {}",
                m4_resp.status_code
            )));
        }

        let m4_tlv = decode_tlv8(&m4_resp.body)?;
        if let Some(err) = m4_tlv.get(&TAG_ERROR) {
            return Err(AirPlayError::Pairing(format!(
                "receiver rejected M3 pairing proof with TLV error {:02x?}",
                err
            )));
        }
        if let Some(server_proof) = m4_tlv.get(&TAG_PROOF) {
            if !srp.verify_server_proof(server_proof, &proof.expected_server_proof) {
                return Err(AirPlayError::Pairing("SRP server M4 proof mismatch".into()));
            }
        }

        let (write_key, read_key) = derive_control_keys(&proof.shared_secret)?;
        self.set_cipher(ControlCipher::new(write_key, read_key));
        let _ = self.send(RtspRequest::new("OPTIONS", "*")).await;
        Ok(())
    }

    pub async fn send(&mut self, mut req: RtspRequest) -> Result<RtspResponse, AirPlayError> {
        // The future owns the socket until the full response is parsed. Cancellation
        // or an I/O error drops it, along with any unread bytes from this exchange.
        let mut stream = self.stream.take().ok_or_else(|| {
            AirPlayError::Rtsp("RTSP connection retired; start a new playback session".into())
        })?;
        for (k, v) in &self.session_headers {
            if !req.headers.keys().any(|ek| ek.eq_ignore_ascii_case(k)) {
                req.headers.insert(k.clone(), v.clone());
            }
        }
        self.cseq = self.cseq.wrapping_add(1);
        let plain = req.serialize(self.cseq);

        let wire = if let Some(cipher) = &mut self.cipher {
            cipher.encrypt(&plain)?
        } else {
            plain
        };
        stream.write_all(&wire).await?;
        stream.flush().await?;

        let raw_resp = if let Some(cipher) = &mut self.cipher {
            timeout(
                Duration::from_secs(10),
                Self::read_encrypted_response(&mut stream, cipher),
            )
            .await
            .map_err(|_| AirPlayError::Rtsp("encrypted RTSP response timeout".into()))??
        } else {
            timeout(
                Duration::from_secs(10),
                Self::read_plaintext_response(&mut stream),
            )
            .await
            .map_err(|_| AirPlayError::Rtsp("plaintext RTSP response timeout".into()))??
        };

        let response = RtspResponse::parse(&raw_resp)?;
        self.stream = Some(stream);
        Ok(response)
    }

    async fn read_plaintext_response(stream: &mut TcpStream) -> Result<Vec<u8>, AirPlayError> {
        let mut buf = Vec::with_capacity(512);
        let mut byte = [0u8; 1];
        loop {
            let n = stream.read(&mut byte).await?;
            if n == 0 {
                return Err(AirPlayError::Rtsp(
                    "EOF reading plaintext RTSP headers".into(),
                ));
            }
            buf.push(byte[0]);
            if buf.ends_with(b"\r\n\r\n") {
                break;
            }
            if buf.len() > 64 * 1024 {
                return Err(AirPlayError::Rtsp("RTSP headers exceeded 64 KiB".into()));
            }
        }
        let content_len = parse_content_length(&buf).unwrap_or(0);
        if content_len > 0 {
            let mut body = vec![0u8; content_len];
            stream.read_exact(&mut body).await?;
            buf.extend_from_slice(&body);
        }
        Ok(buf)
    }

    async fn read_encrypted_response(
        stream: &mut TcpStream,
        cipher: &mut ControlCipher,
    ) -> Result<Vec<u8>, AirPlayError> {
        let mut raw = Vec::new();
        loop {
            let mut len_buf = [0u8; 2];
            stream.read_exact(&mut len_buf).await?;
            let block_len = u16::from_le_bytes(len_buf);
            let mut block = vec![0u8; block_len as usize + 16];
            stream.read_exact(&mut block).await?;
            let plain = cipher.decrypt_block(&block, block_len)?;
            raw.extend_from_slice(&plain);

            if let Some(end) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                let content_len = parse_content_length(&raw[..end + 4]).unwrap_or(0);
                if raw.len() >= end + 4 + content_len {
                    return Ok(raw);
                }
            }
        }
    }
}

pub fn build_volume_body(volume: f32) -> Vec<u8> {
    let clamped = volume.clamp(0.0, 1.0);
    let volume_db = if clamped <= 0.0 {
        -144.0_f32
    } else if clamped >= 1.0 {
        0.0_f32
    } else {
        20.0 * clamped.log10()
    };
    format!("volume: {volume_db:.2}\r\n").into_bytes()
}

fn parse_content_length(header_bytes: &[u8]) -> Option<usize> {
    let text = String::from_utf8_lossy(header_bytes);
    text.lines().find_map(|line| {
        let (k, v) = line.split_once(':')?;
        if k.trim().eq_ignore_ascii_case("Content-Length") {
            v.trim().parse::<usize>().ok()
        } else {
            None
        }
    })
}

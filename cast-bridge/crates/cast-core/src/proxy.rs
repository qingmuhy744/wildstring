use std::collections::HashMap;
use std::io::SeekFrom;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::{Arc, RwLock};

use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, HeaderValue, Method, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::Router;
use bytes::Bytes;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio_util::io::ReaderStream;

use crate::cache::{BoundedAudioCache, CachePayload};
use crate::CastError;

#[derive(Debug, Clone)]
pub struct ProxySession {
    pub cache_key: String,
    pub dlna_features: String,
    pub cover: Option<(String, Bytes)>,
}

#[derive(Clone)]
struct ProxyState {
    cache: BoundedAudioCache,
    sessions: Arc<RwLock<HashMap<String, ProxySession>>>,
}

pub struct LanProxy {
    advertised_ip: Ipv4Addr,
    bound_addr: SocketAddr,
    cache: BoundedAudioCache,
    sessions: Arc<RwLock<HashMap<String, ProxySession>>>,
    shutdown_tx: Option<oneshot::Sender<()>>,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl LanProxy {
    pub async fn start(
        bind_ip: Ipv4Addr,
        port: u16,
        cache: BoundedAudioCache,
    ) -> Result<Self, CastError> {
        let addr = SocketAddr::V4(SocketAddrV4::new(bind_ip, port));
        let listener = TcpListener::bind(addr).await.map_err(|err| {
            CastError::Network(format!("failed to bind LAN proxy on {addr}: {err}"))
        })?;
        let bound_addr = listener.local_addr().map_err(|err| {
            CastError::Network(format!("failed to read bound LAN proxy address: {err}"))
        })?;
        let sessions = Arc::new(RwLock::new(HashMap::new()));
        let state = ProxyState {
            cache: cache.clone(),
            sessions: sessions.clone(),
        };

        let app = Router::new()
            .route("/stream/{token}", get(serve_stream).head(serve_stream))
            .route("/cover/{token}", get(serve_cover).head(serve_cover))
            .with_state(state);

        let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
        let task = tokio::spawn(async move {
            let server = axum::serve(listener, app).with_graceful_shutdown(async move {
                let _ = shutdown_rx.await;
            });
            if let Err(err) = server.await {
                tracing::warn!("LAN HTTP proxy stopped with error: {err}");
            }
        });

        Ok(Self {
            advertised_ip: bind_ip,
            bound_addr,
            cache,
            sessions,
            shutdown_tx: Some(shutdown_tx),
            task: Some(task),
        })
    }

    pub fn bound_addr(&self) -> SocketAddr {
        self.bound_addr
    }

    pub fn advertised_ip(&self) -> Ipv4Addr {
        self.advertised_ip
    }

    pub fn stream_url(&self, session_token: &str) -> String {
        format!(
            "http://{}:{}/stream/{session_token}",
            self.advertised_ip,
            self.bound_addr.port()
        )
    }

    pub fn cover_url(&self, session_token: &str) -> String {
        format!(
            "http://{}:{}/cover/{session_token}",
            self.advertised_ip,
            self.bound_addr.port()
        )
    }

    pub fn register_session(&self, session: ProxySession) -> Result<String, CastError> {
        let token = generate_session_token()?;
        let mut guard = self.sessions.write().expect("proxy sessions poisoned");
        guard.insert(token.clone(), session);
        Ok(token)
    }

    pub fn revoke_session(&self, token: &str) {
        let key = {
            let mut guard = self.sessions.write().expect("proxy sessions poisoned");
            guard.remove(token).map(|s| s.cache_key)
        };
        if let Some(cache_key) = key {
            self.cache.remove(&cache_key);
        }
    }

    pub fn active_sessions(&self) -> usize {
        self.sessions.read().expect("proxy sessions poisoned").len()
    }

    pub async fn shutdown(mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
        if let Some(handle) = self.task.take() {
            let _ = handle.await;
        }
    }
}

impl Drop for LanProxy {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

pub fn generate_session_token() -> Result<String, CastError> {
    let mut raw = [0u8; 16];
    getrandom::getrandom(&mut raw)
        .map_err(|err| CastError::Internal(format!("random token failure: {err}")))?;
    let mut hex = String::with_capacity(32);
    for byte in raw {
        use std::fmt::Write;
        let _ = write!(&mut hex, "{byte:02x}");
    }
    Ok(hex)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ByteRange {
    All,
    Partial { start: u64, end: u64 },
    Unsatisfiable,
}

pub fn parse_range_header(header_value: &str, total_len: u64) -> ByteRange {
    let raw = header_value.trim();
    if !raw.starts_with("bytes=") {
        return ByteRange::All;
    }
    let spec = &raw[6..];
    if spec.contains(',') {
        return ByteRange::Unsatisfiable;
    }
    let Some((left, right)) = spec.split_once('-') else {
        return ByteRange::Unsatisfiable;
    };
    if total_len == 0 {
        return ByteRange::Unsatisfiable;
    }
    if left.is_empty() {
        let Ok(suffix) = right.trim().parse::<u64>() else {
            return ByteRange::Unsatisfiable;
        };
        if suffix == 0 {
            return ByteRange::Unsatisfiable;
        }
        let start = total_len.saturating_sub(suffix);
        return ByteRange::Partial {
            start,
            end: total_len - 1,
        };
    }
    let Ok(start) = left.trim().parse::<u64>() else {
        return ByteRange::Unsatisfiable;
    };
    if start >= total_len {
        return ByteRange::Unsatisfiable;
    }
    let end = if right.trim().is_empty() {
        total_len - 1
    } else {
        let Ok(parsed_end) = right.trim().parse::<u64>() else {
            return ByteRange::Unsatisfiable;
        };
        if parsed_end < start {
            return ByteRange::Unsatisfiable;
        }
        parsed_end.min(total_len - 1)
    };
    ByteRange::Partial { start, end }
}

async fn serve_cover(
    method: Method,
    Path(token): Path<String>,
    State(state): State<ProxyState>,
) -> Response {
    let cover = {
        let guard = state.sessions.read().expect("proxy sessions poisoned");
        guard.get(&token).and_then(|s| s.cover.clone())
    };
    let Some((content_type, data)) = cover else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let mut headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(&content_type) {
        headers.insert(header::CONTENT_TYPE, val);
    }
    if let Ok(val) = HeaderValue::from_str(&data.len().to_string()) {
        headers.insert(header::CONTENT_LENGTH, val);
    }
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    let body = if method == Method::HEAD {
        Body::empty()
    } else {
        Body::from(data)
    };
    (StatusCode::OK, headers, body).into_response()
}

async fn serve_stream(
    method: Method,
    Path(token): Path<String>,
    req_headers: HeaderMap,
    State(state): State<ProxyState>,
) -> Response {
    let session = {
        let guard = state.sessions.read().expect("proxy sessions poisoned");
        guard.get(&token).cloned()
    };
    let Some(session) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(entry) = state.cache.get(&session.cache_key) else {
        return StatusCode::NOT_FOUND.into_response();
    };

    let total_len = entry.meta.total_len;
    let range = req_headers
        .get(header::RANGE)
        .and_then(|h| h.to_str().ok())
        .map_or(ByteRange::All, |raw| parse_range_header(raw, total_len));

    if range == ByteRange::Unsatisfiable {
        let mut headers = HeaderMap::new();
        if let Ok(val) = HeaderValue::from_str(&format!("bytes */{total_len}")) {
            headers.insert(header::CONTENT_RANGE, val);
        }
        return (StatusCode::RANGE_NOT_SATISFIABLE, headers).into_response();
    }

    let (status, start, len) = match range {
        ByteRange::All => (StatusCode::OK, 0u64, total_len),
        ByteRange::Partial { start, end } => (StatusCode::PARTIAL_CONTENT, start, end - start + 1),
        ByteRange::Unsatisfiable => unreachable!(),
    };

    let mut headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(&entry.meta.content_type) {
        headers.insert(header::CONTENT_TYPE, val);
    }
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        "transferMode.dlna.org",
        HeaderValue::from_static("Streaming"),
    );
    if let Ok(val) = HeaderValue::from_str(&session.dlna_features) {
        headers.insert("contentFeatures.dlna.org", val);
    }
    if let Ok(val) = HeaderValue::from_str(&len.to_string()) {
        headers.insert(header::CONTENT_LENGTH, val);
    }
    if status == StatusCode::PARTIAL_CONTENT {
        let end = start + len - 1;
        if let Ok(val) = HeaderValue::from_str(&format!("bytes {start}-{end}/{total_len}")) {
            headers.insert(header::CONTENT_RANGE, val);
        }
    }

    if method == Method::HEAD {
        return (status, headers, Body::empty()).into_response();
    }

    match entry.payload {
        CachePayload::Memory(bytes) => {
            let start_idx = start as usize;
            let end_idx = (start + len) as usize;
            let slice = bytes.slice(start_idx..end_idx);
            (status, headers, Body::from(slice)).into_response()
        }
        CachePayload::File { path, .. } => match tokio::fs::File::open(&path).await {
            Ok(mut file) => {
                if start > 0 && file.seek(SeekFrom::Start(start)).await.is_err() {
                    return StatusCode::INTERNAL_SERVER_ERROR.into_response();
                }
                let limited = file.take(len);
                let stream = ReaderStream::new(limited);
                (status, headers, Body::from_stream(stream)).into_response()
            }
            Err(_) => StatusCode::NOT_FOUND.into_response(),
        },
    }
}

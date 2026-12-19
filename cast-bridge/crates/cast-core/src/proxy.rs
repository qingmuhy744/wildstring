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
use tokio::time::{timeout, Duration};
use tokio_util::io::ReaderStream;
use url::Url;

use crate::cache::{BoundedAudioCache, CacheLease, CachePayload};
use crate::upstream::stream_content_type;
use crate::{CastError, QueueTrack, WildStringClient};

#[derive(Debug, Clone)]
pub struct ProxySession {
    pub cache_key: String,
    pub dlna_features: String,
    pub cover: Option<(String, Bytes)>,
}

pub struct ProxyTrack(TrackSource);

// Keep most of the DLNA startup budget available for renderer control.
const STARTUP_CACHE_BUDGET: Duration = Duration::from_secs(2);

enum TrackSource {
    Cached(CacheLease),
    Upstream {
        client: WildStringClient,
        url: Url,
        content_type: String,
    },
}

impl ProxyTrack {
    pub async fn prepare(
        cache: &BoundedAudioCache,
        upstream: &WildStringClient,
        track: &QueueTrack,
    ) -> Result<Self, CastError> {
        let url = upstream.queue_stream_url(track, None, None)?;
        let key = format!(
            "dlna:track:{}",
            track.stream_path.as_deref().unwrap_or(&track.track_id)
        );
        if let Some(lease) = cache.lease(&key) {
            return Ok(Self(TrackSource::Cached(lease)));
        }

        let response = upstream.open_track(&track.track_id, url.clone()).await?;
        let content_type = stream_content_type(&response);
        let content_length = response.content_length();
        if response.status() == StatusCode::OK
            && content_length.is_some_and(|len| len <= cache.available_bytes() as u64)
        {
            let download =
                cache.lease_stream(&key, &content_type, content_length, response.bytes_stream());
            match timeout(STARTUP_CACHE_BUDGET, download).await {
                Ok(Ok(lease)) => return Ok(Self(TrackSource::Cached(lease))),
                Ok(Err(CastError::Cache(_))) | Err(_) => {}
                Ok(Err(err)) => return Err(err),
            }
        }
        Ok(Self(TrackSource::Upstream {
            client: upstream.clone(),
            url,
            content_type,
        }))
    }

    pub fn content_type(&self) -> &str {
        match &self.0 {
            TrackSource::Cached(lease) => &lease.entry.meta.content_type,
            TrackSource::Upstream { content_type, .. } => content_type,
        }
    }
}

struct RegisteredSession {
    track: ProxyTrack,
    dlna_features: String,
    cover: Option<(String, Bytes)>,
}

type Sessions = Arc<RwLock<HashMap<String, Arc<RegisteredSession>>>>;

#[derive(Clone)]
struct ProxyState {
    sessions: Sessions,
}

pub struct LanProxy {
    advertised_ip: Ipv4Addr,
    bound_addr: SocketAddr,
    cache: BoundedAudioCache,
    sessions: Sessions,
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
        let lease = self.cache.lease(&session.cache_key).ok_or_else(|| {
            CastError::Cache(format!("missing cached track '{}'", session.cache_key))
        })?;
        self.register_track_session(
            ProxyTrack(TrackSource::Cached(lease)),
            session.dlna_features,
            session.cover,
        )
    }

    pub fn register_track_session(
        &self,
        track: ProxyTrack,
        dlna_features: String,
        cover: Option<(String, Bytes)>,
    ) -> Result<String, CastError> {
        let token = generate_session_token()?;
        let mut guard = self.sessions.write().expect("proxy sessions poisoned");
        guard.insert(
            token.clone(),
            Arc::new(RegisteredSession {
                track,
                dlna_features,
                cover,
            }),
        );
        Ok(token)
    }

    pub fn revoke_session(&self, token: &str) {
        self.sessions
            .write()
            .expect("proxy sessions poisoned")
            .remove(token);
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
    let entry = match &session.track.0 {
        TrackSource::Cached(lease) => &lease.entry,
        TrackSource::Upstream {
            client,
            url,
            content_type,
        } => {
            let range = req_headers.get(header::RANGE);
            // WildString handles Range on GET. A ranged HEAD only needs those GET headers.
            let upstream_method = if method == Method::HEAD && range.is_some() {
                Method::GET
            } else {
                method.clone()
            };
            let Ok(response) = client
                .request_track(url.clone(), upstream_method, range)
                .await
            else {
                return StatusCode::BAD_GATEWAY.into_response();
            };
            let status = response.status();
            if status == StatusCode::RANGE_NOT_SATISFIABLE {
                let mut headers = HeaderMap::new();
                if let Some(value) = response.headers().get(header::CONTENT_RANGE) {
                    headers.insert(header::CONTENT_RANGE, value.clone());
                }
                return (status, headers).into_response();
            }
            if !matches!(status, StatusCode::OK | StatusCode::PARTIAL_CONTENT) {
                return StatusCode::BAD_GATEWAY.into_response();
            }

            let mut headers = stream_headers(content_type, &session.dlna_features);
            for name in [
                header::CONTENT_TYPE,
                header::CONTENT_LENGTH,
                header::CONTENT_RANGE,
                header::ACCEPT_RANGES,
            ] {
                if let Some(value) = response.headers().get(&name) {
                    headers.insert(name, value.clone());
                }
            }
            let body = if method == Method::HEAD {
                Body::empty()
            } else {
                Body::from_stream(response.bytes_stream())
            };
            return (status, headers, body).into_response();
        }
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

    let mut headers = stream_headers(&entry.meta.content_type, &session.dlna_features);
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

    match &entry.payload {
        CachePayload::Memory(bytes) => {
            let start_idx = start as usize;
            let end_idx = (start + len) as usize;
            let slice = bytes.slice(start_idx..end_idx);
            (status, headers, Body::from(slice)).into_response()
        }
        CachePayload::File { path, .. } => match tokio::fs::File::open(path).await {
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

fn stream_headers(content_type: &str, dlna_features: &str) -> HeaderMap {
    let mut headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(content_type) {
        headers.insert(header::CONTENT_TYPE, val);
    }
    headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        "transferMode.dlna.org",
        HeaderValue::from_static("Streaming"),
    );
    if let Ok(val) = HeaderValue::from_str(dlna_features) {
        headers.insert("contentFeatures.dlna.org", val);
    }
    headers
}

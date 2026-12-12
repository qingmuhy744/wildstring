use std::sync::Once;
use std::time::Duration;

use bytes::Bytes;
use reqwest::{header, Client, Method, Response, StatusCode};
use url::Url;

use crate::cache::{BoundedAudioCache, CacheLease};
use crate::{CastError, QueueTrack};

static RUSTLS_INIT: Once = Once::new();

pub fn ensure_rustls_provider() {
    RUSTLS_INIT.call_once(|| {
        if rustls::crypto::CryptoProvider::get_default().is_none() {
            #[allow(deprecated)]
            let _ = rustls::crypto::ring::default_provider().install_default();
        }
    });
}

#[derive(Clone)]
pub struct WildStringClient {
    base_url: Url,
    token: String,
    http: Client,
}

impl std::fmt::Debug for WildStringClient {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WildStringClient")
            .field("base_url", &self.base_url.as_str())
            .field("token", &crate::config::redact_token(&self.token))
            .finish()
    }
}

impl WildStringClient {
    pub fn new(server_url: &str, token: impl Into<String>) -> Result<Self, CastError> {
        ensure_rustls_provider();
        let mut parsed = Url::parse(server_url.trim())
            .map_err(|err| CastError::Config(format!("invalid server URL: {err}")))?;
        if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none() {
            return Err(CastError::Config(
                "server URL must use http:// or https://".into(),
            ));
        }
        if !parsed.path().ends_with('/') {
            let trimmed = parsed.path().trim_end_matches('/');
            parsed.set_path(&format!("{trimmed}/"));
        }
        let http = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(10))
            .user_agent(concat!("wildstring-cast/", env!("CARGO_PKG_VERSION")))
            .build()
            .map_err(|err| CastError::Upstream(format!("failed to init HTTP client: {err}")))?;

        Ok(Self {
            base_url: parsed,
            token: token.into(),
            http,
        })
    }

    pub fn base_url(&self) -> &Url {
        &self.base_url
    }

    pub fn ws_url(&self) -> Result<Url, CastError> {
        let mut ws = self
            .base_url
            .join("api/cast/ws")
            .map_err(|err| CastError::Config(format!("failed to build ws URL: {err}")))?;
        let scheme = match ws.scheme() {
            "https" => "wss",
            "http" => "ws",
            other => {
                return Err(CastError::Config(format!(
                    "unsupported URL scheme for websocket: {other}"
                )))
            }
        };
        ws.set_scheme(scheme)
            .map_err(|_| CastError::Config("failed to switch scheme to ws/wss".into()))?;
        Ok(ws)
    }

    pub fn stream_url(
        &self,
        track_id: &str,
        format: Option<&str>,
        bitrate_kbps: Option<u32>,
    ) -> Result<Url, CastError> {
        if let Some(episode_id) = track_id.strip_prefix("podcast_ep_") {
            validate_path_id(episode_id)?;
            return self
                .base_url
                .join(&format!(
                    "api/v1/podcasts/episodes/{episode_id}/stream?proxy=1&cache=1"
                ))
                .map_err(|err| CastError::Config(format!("failed to build episode URL: {err}")));
        }
        validate_path_id(track_id)?;
        let mut url = self
            .base_url
            .join(&format!("api/v1/tracks/{track_id}/stream"))
            .map_err(|err| CastError::Config(format!("failed to build stream URL: {err}")))?;
        {
            let mut pairs = url.query_pairs_mut();
            if let Some(fmt) = format {
                pairs.append_pair("format", fmt);
            }
            if let Some(kbps) = bitrate_kbps {
                pairs.append_pair("bitrate_kbps", &kbps.to_string());
            }
        }
        if url.query().is_some_and(|q| q.is_empty()) {
            url.set_query(None);
        }
        Ok(url)
    }

    pub fn cover_url(&self, track_id: &str, size: u16) -> Result<Url, CastError> {
        validate_path_id(track_id)?;
        let mut url = self
            .base_url
            .join(&format!("api/v1/tracks/{track_id}/cover"))
            .map_err(|err| CastError::Config(format!("failed to build cover URL: {err}")))?;
        url.query_pairs_mut()
            .append_pair("size", &size.clamp(64, 768).to_string());
        Ok(url)
    }

    pub fn queue_cover_url(&self, track: &QueueTrack, size: u16) -> Result<Option<Url>, CastError> {
        let podcast = track.track_id.starts_with("podcast_ep_");
        let Some(path) = track.cover_url.as_deref() else {
            return if podcast {
                Ok(None)
            } else {
                self.cover_url(&track.track_id, size).map(Some)
            };
        };
        // Check raw segments before URL joining can normalize dot segments or backslashes.
        let parts: Vec<_> = path.split('/').collect();
        match parts.as_slice() {
            ["", "api", "v1", "tracks", id, "cover"] if !podcast && *id == track.track_id => {
                self.cover_url(id, size).map(Some)
            }
            ["", "api", "v1", "podcasts", id, "cover"] if podcast => {
                validate_path_id(id)?;
                self.base_url.join(&path[1..]).map(Some).map_err(|err| {
                    CastError::Config(format!("failed to build podcast cover URL: {err}"))
                })
            }
            _ => Err(CastError::Config("invalid queue cover path".into())),
        }
    }

    pub async fn health_ready(&self) -> Result<(), CastError> {
        let url = self
            .base_url
            .join("health/ready")
            .map_err(|err| CastError::Config(format!("invalid health URL: {err}")))?;
        let resp = self
            .http
            .get(url)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|err| CastError::Upstream(format!("server health check failed: {err}")))?;
        if !resp.status().is_success() {
            return Err(CastError::Upstream(format!(
                "server health check returned HTTP {}",
                resp.status()
            )));
        }
        Ok(())
    }

    pub async fn fetch_track_into_cache(
        &self,
        track_id: &str,
        format: Option<&str>,
        bitrate_kbps: Option<u32>,
        cache: &BoundedAudioCache,
        cache_key: &str,
    ) -> Result<CacheLease, CastError> {
        if let Some(lease) = cache.lease(cache_key) {
            return Ok(lease);
        }
        let url = self.stream_url(track_id, format, bitrate_kbps)?;
        let resp = self.open_track(track_id, url).await?;
        cache
            .lease_stream(
                cache_key,
                stream_content_type(&resp),
                resp.content_length(),
                resp.bytes_stream(),
            )
            .await
    }

    pub(crate) async fn open_track(&self, track_id: &str, url: Url) -> Result<Response, CastError> {
        let resp = self.request_track(url, Method::GET, None).await?;
        match resp.status() {
            StatusCode::OK | StatusCode::PARTIAL_CONTENT => Ok(resp),
            StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN => Err(CastError::Upstream(format!(
                "node token rejected by server (HTTP {})",
                resp.status()
            ))),
            StatusCode::NOT_FOUND => Err(CastError::Upstream(format!(
                "track '{track_id}' not found on server"
            ))),
            other => Err(CastError::Upstream(format!(
                "unexpected stream HTTP status {other}"
            ))),
        }
    }

    pub(crate) async fn request_track(
        &self,
        url: Url,
        method: Method,
        range: Option<&header::HeaderValue>,
    ) -> Result<Response, CastError> {
        let mut req = self.http.request(method, url).bearer_auth(&self.token);
        if let Some(range) = range {
            req = req.header(header::RANGE, range);
        }
        req.send()
            .await
            .map_err(|err| CastError::Upstream(format!("track stream request failed: {err}")))
    }

    pub async fn fetch_cover(
        &self,
        track: &QueueTrack,
        size: u16,
    ) -> Result<Option<(String, Bytes)>, CastError> {
        const MAX_COVER_BYTES: usize = 2 * 1024 * 1024;
        let Some(url) = self.queue_cover_url(track, size)? else {
            return Ok(None);
        };
        let resp = self
            .http
            .get(url)
            .bearer_auth(&self.token)
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|err| CastError::Upstream(format!("cover request failed: {err}")))?;
        if resp.status() == StatusCode::NOT_FOUND {
            return Ok(None);
        }
        if !resp.status().is_success() {
            return Err(CastError::Upstream(format!(
                "cover request returned HTTP {}",
                resp.status()
            )));
        }
        let content_type = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("image/jpeg")
            .to_string();
        let data = resp
            .bytes()
            .await
            .map_err(|err| CastError::Upstream(format!("cover body error: {err}")))?;
        if data.len() > MAX_COVER_BYTES {
            return Ok(None);
        }
        Ok(Some((content_type, data)))
    }
}

pub(crate) fn stream_content_type(resp: &Response) -> String {
    resp.headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.split(';').next().unwrap_or(s).trim())
        .filter(|s| !s.is_empty())
        .unwrap_or("application/octet-stream")
        .to_string()
}

fn validate_path_id(id: &str) -> Result<(), CastError> {
    if id.is_empty()
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return Err(CastError::Config(format!("invalid track id '{id}'")));
    }
    Ok(())
}

use super::{App, Playback, internal, servers::Profile};
use axum::{
    body::Body,
    extract::{Request, State},
    http::{HeaderMap, HeaderValue, Method, StatusCode, header::*},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt;
use reqwest::Url;
use std::sync::Arc;
use uuid::Uuid;

// Only the three authenticated stream endpoints can become local files. Network
// hints affect podcast fetching, not identity. Never cache a seeked transcode.
pub fn media_key(path: &str) -> Option<String> {
    let uri = path.parse::<axum::http::Uri>().ok()?;
    if uri.authority().is_some() || !path.starts_with("/api/v1/") {
        return None;
    }
    let parts: Vec<_> = uri.path()[8..].split('/').collect();
    let id = match parts.as_slice() {
        ["tracks", id, "stream"] | ["podcasts", "episodes", id, "stream"] => id,
        ["books", id, "audiobook", "files", n, "stream"] if n.parse::<u32>().is_ok() => id,
        _ => return None,
    };
    if id.is_empty() || id.contains('.') || id.to_ascii_lowercase().contains("%2e") {
        return None;
    }
    if parts[0] == "podcasts" {
        return Some(format!("{}?proxy=1", uri.path()));
    }
    if let Some(query) = uri.query() {
        for pair in query.split('&') {
            let (k, v) = pair.split_once('=')?;
            match k {
                "format" if v == "aac" => (),
                "bitrate_kbps" | "revision" if v.parse::<u32>().is_ok() => (),
                "start_ms" if v == "0" => (),
                _ => return None,
            }
        }
    }
    Some(path.into())
}

fn upstream(
    app: &App,
    profile: &Profile,
    method: Method,
    path: &str,
) -> Result<reqwest::RequestBuilder, StatusCode> {
    let url = Url::parse(&format!("{}{path}", profile.server.url))
        .map_err(|_| StatusCode::BAD_REQUEST)?;
    let cookies = profile.cookies(&url);
    let mut req = app.client.request(method, url);
    if !cookies.is_empty() {
        req = req.header(COOKIE, cookies);
    }
    Ok(req)
}

pub async fn download(app: &App, path: &str, title: &str) -> Result<(), StatusCode> {
    let key = media_key(path).ok_or(StatusCode::BAD_REQUEST)?;
    let (generation, request, download) = {
        let servers = app.servers.lock().await;
        if servers.switching {
            return Err(StatusCode::CONFLICT);
        }
        let p = servers
            .current
            .as_ref()
            .filter(|p| p.signed_in())
            .ok_or(StatusCode::UNAUTHORIZED)?;
        (
            servers.generation,
            upstream(app, p, Method::GET, &key)?,
            p.cache.prepare(&key, title).map_err(internal)?,
        )
    };
    let response = request
        .header("x-wildstring-client", "web")
        .send()
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    if matches!(
        response.status(),
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN | StatusCode::NOT_FOUND
    ) {
        let mut servers = app.servers.lock().await;
        if servers.generation == generation
            && let Some(p) = &mut servers.current
        {
            if response.status() == StatusCode::UNAUTHORIZED {
                p.logout().map_err(internal)?;
                app.playback.send_replace(Playback::default());
            } else {
                p.cache.evict(&key).map_err(internal)?;
            }
            servers.generation = Uuid::new_v4();
        }
        return Err(response.status());
    }
    let download = download
        .write(response)
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    let mut servers = app.servers.lock().await;
    if servers.generation != generation {
        return Err(StatusCode::CONFLICT);
    }
    let p = servers
        .current
        .as_mut()
        .filter(|p| p.signed_in())
        .ok_or(StatusCode::UNAUTHORIZED)?;
    p.cache.commit(download).map_err(internal)
}

fn strip_transport(headers: &mut HeaderMap) {
    for name in [
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    ] {
        headers.remove(name);
    }
}

pub async fn forward(
    State(app): State<Arc<App>>,
    request: Request,
) -> Result<Response, StatusCode> {
    let (parts, body) = request.into_parts();
    let path = parts
        .uri
        .path_and_query()
        .ok_or(StatusCode::BAD_REQUEST)?
        .as_str();
    let logout = parts.method == Method::POST && parts.uri.path() == "/api/v1/auth/logout";
    let (generation, mut req) = {
        let mut servers = app.servers.lock().await;
        if servers.switching {
            return Err(StatusCode::CONFLICT);
        }
        let p = servers
            .current
            .as_mut()
            .ok_or(StatusCode::SERVICE_UNAVAILABLE)?;
        if matches!(parts.method, Method::GET | Method::HEAD)
            && let Some(key) = media_key(path)
            && p.signed_in()
            && let Some(hit) = p
                .cache
                .serve(&key, parts.method.clone(), parts.headers.clone())
                .await
                .map_err(internal)?
        {
            return Ok(hit);
        }
        let req = upstream(&app, p, parts.method.clone(), path)?;
        // Local logout also works offline. The outgoing request keeps the old cookie.
        if logout {
            p.logout().map_err(internal)?;
            servers.generation = Uuid::new_v4();
            app.playback.send_replace(Playback::default());
        }
        (servers.generation, req)
    };
    let mut headers = parts.headers;
    strip_transport(&mut headers);
    for name in [
        HOST,
        COOKIE,
        ORIGIN,
        REFERER,
        ACCEPT_ENCODING,
        FORWARDED,
        HeaderName::from_static("x-forwarded-host"),
        HeaderName::from_static("x-forwarded-proto"),
        HeaderName::from_static("x-wildstring-desktop"),
    ] {
        headers.remove(name);
    }
    req = req.headers(headers);
    if !matches!(parts.method, Method::GET | Method::HEAD) {
        req = req.body(reqwest::Body::wrap_stream(body.into_data_stream()));
    }
    let response = req.send().await.map_err(|_| StatusCode::BAD_GATEWAY)?;
    let status = response.status();
    let url = response.url().clone();
    let mut headers = response.headers().clone();
    strip_transport(&mut headers);
    let (body, anonymous) = if status == StatusCode::OK
        && parts.uri.path() == "/api/v1/auth/status"
        && parts.method == Method::GET
    {
        let bytes = response
            .bytes()
            .await
            .map_err(|_| StatusCode::BAD_GATEWAY)?;
        let anonymous = serde_json::from_slice::<serde_json::Value>(&bytes)
            .is_ok_and(|s| s["authenticated"] == false);
        (Body::from(bytes), anonymous)
    } else {
        (
            Body::from_stream(
                response
                    .bytes_stream()
                    .take_until(app.stop.clone().cancelled_owned()),
            ),
            false,
        )
    };
    {
        let mut servers = app.servers.lock().await;
        if servers.generation != generation {
            return Err(StatusCode::CONFLICT);
        }
        let p = servers.current.as_mut().ok_or(StatusCode::CONFLICT)?;
        let expired = p.signed_in()
            && (anonymous
                || status == StatusCode::UNAUTHORIZED && parts.uri.path() != "/api/v1/auth/login");
        if expired {
            p.logout().map_err(internal)?;
        }
        if expired
            || !logout
                && headers.contains_key(SET_COOKIE)
                && p.set_cookies(&url, &headers).map_err(internal)?
        {
            servers.generation = Uuid::new_v4();
            app.playback.send_replace(Playback::default());
        }
    }
    for name in [
        SET_COOKIE,
        ACCESS_CONTROL_ALLOW_ORIGIN,
        ACCESS_CONTROL_ALLOW_CREDENTIALS,
        HeaderName::from_static("clear-site-data"),
    ] {
        headers.remove(name);
    }
    // A proxied HTML/SVG document must not gain desktop privileges.
    headers.insert(
        CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("sandbox; default-src 'none'"),
    );
    headers.insert(X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    Ok((status, headers, body).into_response())
}

//! The desktop owns a private HTTP origin. No native API is exposed to upstream pages.
mod cache;
mod proxy;
mod servers;

use axum::{
    Json, Router,
    extract::{Path, Request, State},
    http::{HeaderValue, Method, StatusCode, header},
    middleware::{self, Next},
    response::{Html, IntoResponse, Redirect, Response, Sse, sse::Event},
    routing::{get, post},
};
use base64::prelude::{BASE64_STANDARD, Engine};
use cache::CacheView;
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use servers::{CloseBehavior, Config, Server, Servers, normalize};
use std::{
    convert::Infallible,
    fs::File,
    io::{self, Write},
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tempfile::NamedTempFile;
use tokio::{
    net::TcpListener,
    sync::{Mutex, broadcast, watch},
    task::JoinHandle,
};
use tokio_stream::wrappers::BroadcastStream;
use tokio_util::sync::CancellationToken;
use tower_http::services::ServeDir;
use uuid::Uuid;

pub(crate) fn save(
    dir: &std::path::Path,
    name: &str,
    write: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<()> {
    let mut tmp = NamedTempFile::new_in(dir)?;
    write(tmp.as_file_mut())?;
    tmp.as_file().sync_all()?;
    tmp.persist(dir.join(name))?;
    Ok(())
}

#[derive(Clone, Copy, Debug)]
pub enum Command {
    PlayPause,
    Play,
    Pause,
    Next,
    Previous,
    Servers,
}

#[derive(Clone, Copy, Debug, Default, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Theme {
    Light,
    Dark,
    #[default]
    System,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct Playback {
    pub title: String,
    #[serde(default)]
    pub artist: String,
    #[serde(default)]
    pub album: String,
    pub playing: bool,
    pub position: Option<f64>,
    pub duration: Option<f64>,
    #[serde(skip)]
    pub cover: Option<Arc<Cover>>,
}

#[derive(Debug)]
pub struct Cover {
    pub url: String,
    // Keep the file available to the OS until this track is replaced.
    file: tempfile::TempPath,
}

#[derive(Deserialize)]
struct PlaybackInput {
    #[serde(flatten)]
    state: Playback,
    cover_data_url: Option<String>,
}

struct App {
    index: String,
    cover_dir: PathBuf,
    host: String,
    launch: String,
    launched: AtomicBool,
    cookie: String,
    token: String,
    client: reqwest::Client,
    servers: Mutex<Servers>,
    playback: watch::Sender<Playback>,
    theme: watch::Sender<Theme>,
    commands: broadcast::Sender<Command>,
    stop: CancellationToken,
}

pub struct Desktop {
    app: Arc<App>,
    task: Mutex<Option<JoinHandle<()>>>,
}

impl Desktop {
    pub async fn start(data_dir: PathBuf, web_dist: PathBuf) -> io::Result<Self> {
        let cover_dir = data_dir.join("covers");
        let mut servers = Servers::open(data_dir)?;
        let port = servers.config.loopback_port.unwrap_or(0);
        let listener = match TcpListener::bind(("127.0.0.1", port)).await {
            Ok(listener) => listener,
            Err(e) if port != 0 && e.kind() == io::ErrorKind::AddrInUse => {
                TcpListener::bind(("127.0.0.1", 0)).await?
            }
            Err(e) => return Err(e),
        };
        let addr = listener.local_addr()?;
        if addr.port() != port {
            servers.update(Config {
                loopback_port: Some(addr.port()),
                ..servers.config.clone()
            })?;
        }
        let token = Uuid::new_v4().to_string();
        let index = std::fs::read_to_string(web_dist.join("index.html"))
            .map_err(|e| {
                io::Error::new(e.kind(), format!("无法读取桌面 Web 入口 index.html（{e}）"))
            })?
            .replacen(
                "<head>",
                &format!(
                    r#"<head><script>window.__WILDSTRING_DESKTOP__="{token}";{}</script>"#,
                    include_str!("theme.js")
                ),
                1,
            );
        let stop = CancellationToken::new();
        let app = Arc::new(App {
            index,
            cover_dir,
            host: addr.to_string(),
            launch: format!("/__wildstring_desktop/launch/{}", Uuid::new_v4()),
            launched: AtomicBool::new(false),
            cookie: format!("ws_desktop_{}={}", addr.port(), Uuid::new_v4()),
            token,
            client: reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(8))
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .map_err(io::Error::other)?,
            servers: Mutex::new(servers),
            playback: watch::channel(Playback::default()).0,
            theme: watch::channel(Theme::System).0,
            commands: broadcast::channel(16).0,
            stop: stop.clone(),
        });
        let router = Router::new()
            .route("/", get(index_page))
            .route("/index.html", get(index_page))
            .route("/oauth/authorize", get(index_page))
            .route("/sw.js", get(|| async {
                ([(header::CONTENT_TYPE, "application/javascript")],
                    "self.addEventListener('activate',e=>e.waitUntil(self.registration.unregister()));")
            }))
            .route("/__wildstring_desktop/state", get(snapshot))
            .route("/__wildstring_desktop/commands", get(commands))
            .route("/__wildstring_desktop/playback", post(playback))
            .route("/__wildstring_desktop/{action}", post(control))
            .route("/api/{*path}", axum::routing::any(proxy::forward))
            .route("/health/{*path}", axum::routing::any(proxy::forward))
            .fallback_service(ServeDir::new(web_dist))
            .layer(middleware::from_fn_with_state(app.clone(), authorize))
            .with_state(app.clone());
        let task = tokio::spawn(async move {
            if let Err(error) = axum::serve(listener, router)
                .with_graceful_shutdown(stop.cancelled_owned())
                .await
            {
                eprintln!("桌面回环服务异常退出（{error}）");
            }
        });
        Ok(Self {
            app,
            task: Mutex::new(Some(task)),
        })
    }

    pub fn launch_url(&self) -> String {
        format!("http://{}{}", self.app.host, self.app.launch)
    }

    /// Register the host check only after creating the tray icon successfully.
    pub async fn set_tray_probe(&self, available: fn() -> bool) {
        self.app.servers.lock().await.tray_available = available;
    }

    pub async fn hide_on_close(&self) -> bool {
        let servers = self.app.servers.lock().await;
        servers.config.close_behavior == CloseBehavior::Tray && (servers.tray_available)()
    }

    pub fn theme(&self) -> watch::Receiver<Theme> {
        self.app.theme.subscribe()
    }

    pub fn playback(&self) -> watch::Receiver<Playback> {
        self.app.playback.subscribe()
    }
    pub fn commands(&self) -> broadcast::Sender<Command> {
        self.app.commands.clone()
    }

    pub async fn shutdown(&self) {
        self.app.stop.cancel();
        if let Some(mut task) = self.task.lock().await.take()
            && tokio::time::timeout(Duration::from_secs(2), &mut task)
                .await
                .is_err()
        {
            task.abort();
        }
        // The native event loop exits without dropping all media task handles.
        if let Some(cover) = self.app.playback.send_replace(Playback::default()).cover {
            let _ = std::fs::remove_file(&cover.file);
        }
    }
}

impl Drop for Desktop {
    fn drop(&mut self) {
        self.app.stop.cancel();
    }
}

async fn authorize(
    State(app): State<Arc<App>>,
    req: Request,
    next: Next,
) -> Result<Response, StatusCode> {
    let headers = req.headers();
    let path = req.uri().path();
    if !headers
        .get(header::HOST)
        .is_some_and(|h| h == app.host.as_str())
        || headers
            .get(header::ORIGIN)
            .is_some_and(|h| h != &format!("http://{}", app.host))
        || headers
            .get("sec-fetch-site")
            .is_some_and(|h| h != "same-origin" && h != "none")
    {
        return Err(StatusCode::FORBIDDEN);
    }
    // Exchange the one-use bootstrap URL for a local, HttpOnly session. The
    // browser never sees a server cookie or sends the desktop cookie upstream.
    let mut response = if path == app.launch
        && req.method() == Method::GET
        && !app.launched.swap(true, Ordering::Relaxed)
    {
        (
            [(
                header::SET_COOKIE,
                format!("{}; HttpOnly; SameSite=Strict; Path=/", app.cookie),
            )],
            Redirect::to("/"),
        )
            .into_response()
    } else {
        if !headers
            .get(header::COOKIE)
            .and_then(|h| h.to_str().ok())
            .is_some_and(|v| v.split(';').any(|c| c.trim() == app.cookie))
        {
            return Err(StatusCode::UNAUTHORIZED);
        }
        if path.starts_with("/__wildstring_desktop/")
            && path != "/__wildstring_desktop/commands"
            && !headers
                .get("x-wildstring-desktop")
                .is_some_and(|v| v == app.token.as_str())
        {
            return Err(StatusCode::FORBIDDEN);
        }
        next.run(req).await
    };
    let h = response.headers_mut();
    h.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    h.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    Ok(response)
}

async fn index_page(State(app): State<Arc<App>>) -> Html<String> {
    Html(app.index.clone())
}

fn cache_cover(dir: &std::path::Path, data: &str) -> Result<Cover, StatusCode> {
    // Never give the OS a URL or a filesystem path supplied by a web page.
    let bad = StatusCode::BAD_REQUEST;
    let (kind, encoded) = data.split_once(',').ok_or(bad)?;
    let bytes = BASE64_STANDARD.decode(encoded).map_err(|_| bad)?;
    let extension = match kind {
        "data:image/png;base64" if bytes.starts_with(b"\x89PNG\r\n\x1a\n") => ".png",
        "data:image/jpeg;base64" if bytes.starts_with(&[0xff, 0xd8, 0xff]) => ".jpg",
        _ => return Err(bad),
    };
    std::fs::create_dir_all(dir).map_err(internal)?;
    let mut file = tempfile::Builder::new()
        .prefix("current-cover-")
        .suffix(extension)
        .tempfile_in(dir)
        .map_err(internal)?;
    file.write_all(&bytes).map_err(internal)?;
    let path = file.into_temp_path();
    // souvlaki's SMTC backend strips file:// and passes the rest to GetFileFromPathAsync.
    #[cfg(windows)]
    let url = format!("file://{}", path.display());
    #[cfg(not(windows))]
    let url = reqwest::Url::from_file_path(&path)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .to_string();
    Ok(Cover { url, file: path })
}

async fn playback(
    State(app): State<Arc<App>>,
    Json(input): Json<PlaybackInput>,
) -> Result<StatusCode, StatusCode> {
    let mut state = input.state;
    if [&state.title, &state.artist, &state.album]
        .iter()
        .any(|s| s.contains('\0'))
        || [state.position, state.duration]
            .into_iter()
            .flatten()
            .any(|t| !(0.0..=u32::MAX as f64).contains(&t))
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    if let Some(data) = input.cover_data_url {
        state.cover = Some(Arc::new(cache_cover(&app.cover_dir, &data)?));
    }
    app.playback.send_replace(state);
    Ok(StatusCode::NO_CONTENT)
}

async fn commands(State(app): State<Arc<App>>) -> Response {
    let stream = BroadcastStream::new(app.commands.subscribe())
        .take_until(app.stop.clone().cancelled_owned())
        .filter_map(|cmd| async move {
            let value = match cmd.ok()? {
                Command::PlayPause => "play_pause",
                Command::Play => "play",
                Command::Pause => "pause",
                Command::Next => "next",
                Command::Previous => "previous",
                Command::Servers => "servers",
            };
            Some(Ok::<_, Infallible>(Event::default().data(value)))
        });
    Sse::new(stream).into_response()
}

#[derive(Serialize)]
struct Snapshot {
    #[serde(flatten)]
    config: Config,
    tray_available: bool,
    cache: CacheView,
}

fn internal(_: io::Error) -> StatusCode {
    StatusCode::INTERNAL_SERVER_ERROR
}

async fn snapshot(State(app): State<Arc<App>>) -> Result<Json<Snapshot>, StatusCode> {
    let mut servers = app.servers.lock().await;
    // App mounts only after the next document reads /state. Until then, do not
    // send the old document's pagehide writes to the newly selected server.
    servers.switching = false;
    view(&mut servers)
}

fn view(servers: &mut Servers) -> Result<Json<Snapshot>, StatusCode> {
    let cache = if let Some(profile) = &mut servers.current {
        profile.expire().map_err(internal)?;
        profile.cache.view()
    } else {
        CacheView::default()
    };
    Ok(Json(Snapshot {
        config: servers.config.clone(),
        tray_available: (servers.tray_available)(),
        cache,
    }))
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum Action {
    Theme {
        theme: Theme,
    },
    Preferences {
        close_behavior: Option<CloseBehavior>,
        tray_hint_shown: Option<bool>,
    },
    Test {
        url: String,
    },
    Add {
        url: String,
    },
    Select {
        id: Uuid,
    },
    Remove {
        id: Uuid,
    },
    Limit {
        limit_mb: u64,
    },
    Clear,
    Cache {
        path: String,
        title: String,
    },
    Evict {
        path: String,
    },
}

async fn control(
    State(app): State<Arc<App>>,
    Path(action): Path<String>,
    Json(mut data): Json<serde_json::Value>,
) -> Result<Response, StatusCode> {
    let bad = StatusCode::BAD_REQUEST;
    data.as_object_mut()
        .ok_or(bad)?
        .insert("action".into(), action.into());
    let action = serde_json::from_value(data).map_err(|_| bad)?;
    let mut servers = app.servers.lock().await;
    let mut config = servers.config.clone();
    match action {
        Action::Theme { theme } => {
            app.theme.send_replace(theme);
            return Ok(StatusCode::NO_CONTENT.into_response());
        }
        Action::Preferences {
            close_behavior,
            tray_hint_shown,
        } => {
            if close_behavior.is_none() && tray_hint_shown.is_none() {
                return Err(bad);
            }
            if let Some(behavior) = close_behavior {
                config.close_behavior = behavior;
            }
            if let Some(shown) = tray_hint_shown {
                config.tray_hint_shown = shown;
            }
        }
        Action::Test { url } => {
            drop(servers);
            let base = normalize(&url)?;
            let result = app
                .client
                .get(format!("{base}/api/v1/auth/status"))
                .timeout(Duration::from_secs(8))
                .send()
                .await
                .map_err(|_| StatusCode::BAD_GATEWAY)?;
            #[derive(Deserialize)]
            struct Status {
                #[serde(rename = "authenticated")]
                _authenticated: bool,
            }
            if result.status() != StatusCode::OK || result.json::<Status>().await.is_err() {
                return Err(StatusCode::BAD_GATEWAY);
            }
            return Ok(StatusCode::NO_CONTENT.into_response());
        }
        Action::Cache { path, title } => {
            drop(servers);
            proxy::download(&app, &path, &title).await?;
            return Ok(view(&mut *app.servers.lock().await)?.into_response());
        }
        Action::Add { url } => {
            let url = normalize(&url)?;
            if config.servers.iter().any(|s| s.url == url) {
                return Err(StatusCode::CONFLICT);
            }
            let id = Uuid::new_v4();
            config.servers.push(Server { id, url });
            config.active = Some(id);
        }
        Action::Select { id } | Action::Remove { id } => {
            if !config.servers.iter().any(|s| s.id == id) {
                return Err(StatusCode::NOT_FOUND);
            }
            if matches!(action, Action::Remove { .. }) {
                config.servers.retain(|s| s.id != id);
                if config.active == Some(id) {
                    config.active = config.servers.first().map(|s| s.id);
                }
            } else {
                config.active = Some(id);
            }
        }
        Action::Clear | Action::Limit { .. } | Action::Evict { .. } => {
            let cache = &mut servers.current.as_mut().ok_or(StatusCode::CONFLICT)?.cache;
            match action {
                Action::Limit { limit_mb } => cache.set_limit(limit_mb),
                Action::Evict { path } => cache.evict(&proxy::media_key(&path).ok_or(bad)?),
                _ => cache.clear(),
            }
            .map_err(internal)?;
            servers.generation = Uuid::new_v4();
            return Ok(view(&mut servers)?.into_response());
        }
    }
    servers.update(config).map_err(internal)?;
    if servers.switching {
        app.playback.send_replace(Playback::default());
    }
    Ok(view(&mut servers)?.into_response())
}

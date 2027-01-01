use axum::{
    Json, Router,
    body::Body,
    http::{HeaderMap, StatusCode, header::*},
    response::IntoResponse,
    routing::{get, post},
};
use futures_util::{StreamExt, stream};
use reqwest::{Client, RequestBuilder, Response};
use serde_json::{Value, json};
use std::{convert::Infallible, fs, path::Path, time::Duration};
use tokio::{net::TcpListener, task::JoinHandle};
use wildstring_desktop_core::{Command, Desktop, Theme};

const TRACK: &str = "/api/v1/tracks/t1/stream";
const TOKEN: &str = "X-WildString-Desktop";

struct Window {
    app: Desktop,
    base: String,
    client: Client,
    cookie: String,
    token: String,
}

impl Window {
    async fn open(dir: &Path) -> Self {
        let web = dir.join("web");
        fs::create_dir_all(&web).unwrap();
        fs::write(web.join("index.html"), "<head></head>").unwrap();
        fs::write(web.join("asset.js"), "local").unwrap();
        let app = Desktop::start(dir.join("data"), web).await.unwrap();
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(4))
            .build()
            .unwrap();
        let bootstrap = client.get(app.launch_url()).send().await.unwrap();
        assert_eq!(bootstrap.status(), 303);
        let base = bootstrap.url().origin().ascii_serialization();
        let cookie = bootstrap.headers()[SET_COOKIE]
            .to_str()
            .unwrap()
            .split(';')
            .next()
            .unwrap()
            .to_owned();
        let html = client
            .get(format!("{base}/"))
            .header(COOKIE, &cookie)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        let token = html
            .split_once("__WILDSTRING_DESKTOP__=\"")
            .unwrap()
            .1
            .split('"')
            .next()
            .unwrap()
            .to_owned();
        Self {
            app,
            base,
            client,
            cookie,
            token,
        }
    }
    fn get(&self, path: &str) -> RequestBuilder {
        self.client
            .get(format!("{}{path}", self.base))
            .header(COOKIE, &self.cookie)
    }
    fn post(&self, path: &str) -> RequestBuilder {
        self.client
            .post(format!("{}{path}", self.base))
            .header(COOKIE, &self.cookie)
    }
    async fn command(&self, action: &str, body: Value) -> Response {
        self.post(&format!("/__wildstring_desktop/{action}"))
            .header(TOKEN, &self.token)
            .json(&body)
            .send()
            .await
            .unwrap()
    }
    async fn state(&self) -> Value {
        self.get("/__wildstring_desktop/state")
            .header(TOKEN, &self.token)
            .send()
            .await
            .unwrap()
            .error_for_status()
            .unwrap()
            .json()
            .await
            .unwrap()
    }
    async fn login(&self, url: &str) -> Value {
        let state: Value = self
            .command("add", json!({"url":url}))
            .await
            .error_for_status()
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(state["cache"]["used_bytes"], 0);
        assert_eq!(self.state().await["active"], state["active"]);
        assert_eq!(self.who().await, "");
        let r = self
            .post("/api/v1/auth/login")
            .header("X-WildString-Client", "web")
            .json(&json!({"username":"trial"}))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        assert!(!r.headers().contains_key(SET_COOKIE));
        state["active"].clone()
    }
    async fn who(&self) -> String {
        self.get("/api/who")
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap()
    }
}

async fn upstream(name: &'static str) -> (String, JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let app = Router::new()
        .route(
            "/api/v1/auth/status",
            get(|| async { Json(json!({"authenticated":false})) }),
        )
        .route(
            "/api/v1/auth/login",
            post(move |h: HeaderMap, Json(v): Json<Value>| async move {
                assert_eq!(h["X-WildString-Client"], "web");
                assert_eq!(v["username"], "trial");
                [(
                    SET_COOKIE,
                    format!("wildstring_session={name}; Path=/; HttpOnly; Max-Age=600"),
                )]
            }),
        )
        .route(
            "/api/v1/auth/logout",
            post(|| async { StatusCode::NO_CONTENT }),
        )
        .route(
            "/api/who",
            get(|h: HeaderMap| async move {
                assert!(!h.contains_key(TOKEN));
                h.get(COOKIE).map_or("", |h| h.to_str().unwrap()).to_owned()
            }),
        )
        .route("/api/upload", post(|body: Body| async { body }))
        .route(
            "/api/v1/tracks/revoked/stream",
            get(|| async { StatusCode::UNAUTHORIZED }),
        )
        .route(
            "/api/v1/tracks/denied/stream",
            get(|| async { StatusCode::FORBIDDEN }),
        )
        .route("/health/ready", get(|| async { "ok" }))
        .route(
            "/api/v1/events",
            get(|| async {
                let data =
                    stream::iter([Ok::<_, Infallible>("data: ready\n\n")]).chain(stream::pending());
                (
                    [(CONTENT_TYPE, "text/event-stream")],
                    Body::from_stream(data),
                )
            }),
        )
        .route(
            "/api/v1/{*media}",
            get(move |h: HeaderMap| async move {
                if !h.contains_key(COOKIE) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                if h.get(RANGE).is_some_and(|v| v == "bytes=1-2") {
                    return (
                        StatusCode::PARTIAL_CONTENT,
                        [(CONTENT_RANGE, "bytes 1-2/6")],
                        "bc",
                    )
                        .into_response();
                }
                ([(CONTENT_TYPE, "audio/mpeg")], name).into_response()
            }),
        );
    (
        base,
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() }),
    )
}

#[tokio::test]
async fn local_assets_one_use_launch_and_cross_site_guards() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    assert!(w.base.starts_with("http://127.0.0.1:"));
    assert!(
        !w.client
            .get(w.app.launch_url())
            .send()
            .await
            .unwrap()
            .status()
            .is_success()
    );
    assert_eq!(
        w.get("/asset.js")
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap(),
        "local"
    );
    assert!(
        w.get("/sw.js")
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap()
            .contains("unregister")
    );
    let url = "/__wildstring_desktop/state";
    for request in [
        w.client
            .get(format!("{}{url}", w.base))
            .header(TOKEN, &w.token),
        w.get(url),
        w.get(url).header(TOKEN, "wrong"),
        w.get(url)
            .header(TOKEN, &w.token)
            .header(ORIGIN, "https://outside.invalid"),
        w.get(url)
            .header(TOKEN, &w.token)
            .header(HOST, "outside.invalid"),
        w.get("/__wildstring_desktop/commands")
            .header("sec-fetch-site", "cross-site"),
        w.client.get(format!("{}/api/who", w.base)),
    ] {
        assert!(request.send().await.unwrap().status().is_client_error());
    }
    for url in [
        "bogus",
        "file:///tmp",
        "ftp://host",
        "http://",
        "http:///a",
        "https://u:p@example.test",
        "http://host/?q=1",
        "https://host/#x",
    ] {
        assert_eq!(w.command("add", json!({"url":url})).await.status(), 400);
    }
    assert_eq!(
        w.command("add", json!({"url":"https://EXAMPLE.test/"}))
            .await
            .status(),
        200
    );
    assert_eq!(w.state().await["servers"][0]["url"], "https://example.test");
    assert_eq!(
        w.command("add", json!({"url":"https://example.test"}))
            .await
            .status(),
        409
    );
    w.app.shutdown().await;
}

#[tokio::test]
async fn servers_isolate_sessions_and_logout_and_deletion_forget_data() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let (a, _a) = upstream("abcdef").await;
    let (b, _b) = upstream("uvwxyz").await;
    assert_eq!(w.command("test", json!({"url":a})).await.status(), 204);
    assert_eq!(w.state().await["servers"], json!([]));
    let first = w.login(&a).await;
    assert_eq!(
        w.command("cache", json!({"path":TRACK,"title":"first"}))
            .await
            .status(),
        200
    );
    let second = w.login(&b).await;
    assert_eq!(w.who().await, "wildstring_session=uvwxyz");
    assert_eq!(
        w.get(TRACK).send().await.unwrap().text().await.unwrap(),
        "uvwxyz"
    );
    let profile = dir.path().join("data").join(first.as_str().unwrap());
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(profile.join("cookies.json"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
    }
    w.app.shutdown().await;
    let w = Window::open(dir.path()).await;
    assert_eq!(w.who().await, "wildstring_session=uvwxyz");
    assert_eq!(w.command("select", json!({"id":first})).await.status(), 200);
    // The old document can still submit its last position during pagehide.
    assert_eq!(
        w.post("/api/upload")
            .body("old progress")
            .send()
            .await
            .unwrap()
            .status(),
        409
    );
    assert_eq!(w.state().await["cache"]["used_bytes"], 6);
    assert_eq!(w.who().await, "wildstring_session=abcdef");
    assert_eq!(
        w.post("/api/v1/auth/logout").send().await.unwrap().status(),
        204
    );
    assert_eq!(w.who().await, "");
    assert_eq!(w.state().await["cache"]["used_bytes"], 0);
    assert_eq!(
        w.command("cache", json!({"path":TRACK,"title":"x"}))
            .await
            .status(),
        401
    );
    assert_eq!(w.command("remove", json!({"id":first})).await.status(), 200);
    assert!(!profile.exists());
    assert_eq!(w.state().await["active"], second);
    assert_eq!(
        w.command("remove", json!({"id":second})).await.status(),
        200
    );
    assert!(w.state().await["active"].is_null());
    w.app.shutdown().await;
}

#[tokio::test]
async fn proxy_streams_upload_range_and_live_events_without_collecting_the_body() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let (url, _task) = upstream("abcdef").await;
    w.login(&url).await;
    assert_eq!(
        w.get("/health/ready")
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap(),
        "ok"
    );
    let mut sse = w.get("/api/v1/events").send().await.unwrap();
    assert_eq!(sse.chunk().await.unwrap().unwrap(), "data: ready\n\n");
    let res = w
        .get(TRACK)
        .header(RANGE, "bytes=1-2")
        .send()
        .await
        .unwrap();
    assert_eq!(res.status(), 206);
    assert_eq!(res.headers()[CONTENT_RANGE], "bytes 1-2/6");
    assert_eq!(res.text().await.unwrap(), "bc");
    let stream = stream::iter((0..4).map(|_| Ok::<_, Infallible>(vec![7u8; 1024 * 1024])));
    let r = w
        .post("/api/upload")
        .body(reqwest::Body::wrap_stream(stream))
        .send()
        .await
        .unwrap();
    assert_eq!(r.bytes().await.unwrap().len(), 4 * 1024 * 1024);
    w.app.shutdown().await;
}

#[tokio::test]
async fn three_media_kinds_seek_after_upstream_is_gone_and_desktop_restarts() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let (url, task) = upstream("abcdef").await;
    w.login(&url).await;
    for path in [
        "https://example.test/api/v1/tracks/x/stream",
        "/api/v1/auth/status",
        "/api/v1/tracks/../stream",
        "/api/v1/tracks/x/stream?start_ms=888",
    ] {
        assert_eq!(
            w.command("cache", json!({"path":path,"title":"x"}))
                .await
                .status(),
            400
        );
    }
    let paths = [
        TRACK,
        "/api/v1/podcasts/episodes/ep/stream?proxy=1&network=wifi",
        "/api/v1/books/b/audiobook/files/0/stream?revision=2",
    ];
    for path in paths {
        assert_eq!(
            w.command("cache", json!({"path":path,"title":path}))
                .await
                .status(),
            200
        );
    }
    w.app.shutdown().await;
    task.abort();
    let w = Window::open(dir.path()).await;
    assert_eq!(w.state().await["cache"]["used_bytes"], 18);
    assert_eq!(w.get("/health/ready").send().await.unwrap().status(), 502);
    for path in paths {
        let res = w.get(path).header(RANGE, "bytes=2-4").send().await.unwrap();
        assert_eq!(res.status(), 206);
        assert_eq!(res.headers()[CONTENT_RANGE], "bytes 2-4/6");
        assert_eq!(res.headers()[CONTENT_TYPE], "audio/mpeg");
        assert_eq!(res.headers()[ACCEPT_RANGES], "bytes");
        assert_eq!(res.text().await.unwrap(), "cde");
    }
    assert_eq!(
        w.command("evict", json!({"path":TRACK})).await.status(),
        200
    );
    assert_eq!(w.get(TRACK).send().await.unwrap().status(), 502);
    assert_eq!(
        w.command("limit", json!({"limit_mb":1})).await.status(),
        200
    );
    assert_eq!(w.command("clear", json!({})).await.status(), 200);
    assert_eq!(w.state().await["cache"]["used_bytes"], 0);
    w.app.shutdown().await;
}

#[tokio::test]
async fn player_updates_and_tray_commands_flow_in_both_directions() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let mut state = w.app.playback();
    let mut events = w
        .get("/__wildstring_desktop/commands")
        .send()
        .await
        .unwrap();
    assert_eq!(
        w.command(
            "playback",
            json!({"title":"River","artist":"Ada","playing":true,"position":7.5,"duration":120})
        )
        .await
        .status(),
        204
    );
    state.changed().await.unwrap();
    assert_eq!(state.borrow().position, Some(7.5));
    assert_eq!(state.borrow().artist, "Ada");
    assert!(state.borrow().playing);
    for (command, name) in [
        (Command::PlayPause, "play_pause"),
        (Command::Previous, "previous"),
        (Command::Next, "next"),
        (Command::Play, "play"),
        (Command::Pause, "pause"),
        (Command::Servers, "servers"),
    ] {
        w.app.commands().send(command).unwrap();
        assert_eq!(
            events.chunk().await.unwrap().unwrap(),
            format!("data: {name}\n\n")
        );
    }
    w.app.shutdown().await;
}

#[tokio::test]
async fn forbidden_streams_are_not_saved_and_session_revocation_removes_previous_audio() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let (url, _task) = upstream("abcdef").await;
    w.login(&url).await;
    for (id, status, count) in [("t1", 200, 1), ("denied", 403, 1), ("revoked", 401, 0)] {
        let path = format!("/api/v1/tracks/{id}/stream");
        assert_eq!(
            w.command("cache", json!({"path":path,"title":id}))
                .await
                .status(),
            status
        );
        assert_eq!(
            w.state().await["cache"]["items"].as_array().unwrap().len(),
            count
        );
    }
    assert_eq!(w.who().await, "");
    w.app.shutdown().await;
}

#[tokio::test]
async fn restart_reuses_origin_and_replaces_only_an_occupied_port() {
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("data/servers.json");
    fs::create_dir(dir.path().join("data")).unwrap();
    fs::write(&config, r#"{"servers":[],"active":null}"#).unwrap();

    let first = Window::open(dir.path()).await;
    let origin = first.base.clone();
    let port = reqwest::Url::parse(&origin).unwrap().port().unwrap();
    first.app.shutdown().await;
    let second = Window::open(dir.path()).await;
    assert_eq!(second.base, origin);
    assert_ne!(second.cookie, first.cookie);
    assert_ne!(second.token, first.token);
    assert_eq!(first.get("/").send().await.unwrap().status(), 401);
    second.app.shutdown().await;

    let occupied = TcpListener::bind(("127.0.0.1", port)).await.unwrap();
    let third = Window::open(dir.path()).await;
    assert_ne!(third.base, origin);
    let persisted: Value = serde_json::from_slice(&fs::read(config).unwrap()).unwrap();
    assert_eq!(
        third.base,
        format!("http://127.0.0.1:{}", persisted["loopback_port"])
    );
    third.app.shutdown().await;
    drop(occupied);
    let fourth = Window::open(dir.path()).await;
    assert_eq!(fourth.base, third.base);
    fourth.app.shutdown().await;
}

#[tokio::test]
async fn only_hide_with_a_working_tray_and_persist_user_preferences() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let state = w.state().await;
    assert_eq!(state["close_behavior"], "tray");
    assert_eq!(state["tray_hint_shown"], false);
    assert_eq!(state["tray_available"], false);
    assert!(!w.app.hide_on_close().await);

    w.app.set_tray_probe(|| true).await;
    assert!(w.app.hide_on_close().await);
    assert_eq!(w.state().await["tray_available"], true);
    for invalid in [
        json!({"close_behavior":"hide"}),
        json!({"tray_available":false}),
        json!({"tray_hint_shown":1}),
    ] {
        assert_eq!(w.command("preferences", invalid).await.status(), 400);
    }
    for change in [
        json!({"close_behavior":"quit"}),
        json!({"tray_hint_shown":true}),
    ] {
        assert_eq!(w.command("preferences", change).await.status(), 200);
        assert!(!w.app.hide_on_close().await);
    }
    w.app.shutdown().await;
    let w = Window::open(dir.path()).await;
    let state = w.state().await;
    assert_eq!(state["close_behavior"], "quit");
    assert_eq!(state["tray_hint_shown"], true);
    assert_eq!(state["tray_available"], false);
    w.app.set_tray_probe(|| true).await;
    assert!(!w.app.hide_on_close().await);
    w.command("preferences", json!({"close_behavior":"tray"}))
        .await
        .error_for_status()
        .unwrap();
    assert!(w.app.hide_on_close().await);
    w.app.set_tray_probe(|| false).await;
    assert_eq!(w.state().await["tray_available"], false);
    assert!(!w.app.hide_on_close().await);
    w.app.shutdown().await;
}

#[tokio::test]
async fn native_preferences_and_theme_require_the_control_token() {
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let mut theme = w.app.theme();
    for (action, body) in [
        ("theme", json!({"theme":"dark"})),
        ("preferences", json!({"close_behavior":"quit"})),
    ] {
        let path = format!("/__wildstring_desktop/{action}");
        assert_eq!(
            w.post(&path).json(&body).send().await.unwrap().status(),
            403
        );
        assert_eq!(
            w.post(&path)
                .header(TOKEN, "wrong")
                .json(&body)
                .send()
                .await
                .unwrap()
                .status(),
            403
        );
    }
    assert_eq!(w.state().await["close_behavior"], "tray");
    assert_eq!(
        w.command("theme", json!({"theme":"auto"})).await.status(),
        400
    );
    assert!(!theme.has_changed().unwrap());
    for (name, expected) in [
        ("dark", Theme::Dark),
        ("light", Theme::Light),
        ("system", Theme::System),
    ] {
        assert_eq!(
            w.command("theme", json!({"theme":name})).await.status(),
            204
        );
        assert!(theme.has_changed().unwrap());
        assert_eq!(*theme.borrow_and_update(), expected);
    }
    w.app.shutdown().await;
}

#[tokio::test]
async fn playback_only_publishes_desktop_owned_cover_files() {
    use base64::prelude::{BASE64_STANDARD, Engine};
    let dir = tempfile::tempdir().unwrap();
    let w = Window::open(dir.path()).await;
    let playback = w.app.playback();
    for data in [
        "file:///tmp/private",
        "https://other.invalid/cover.png",
        "data:image/svg+xml;base64,PHN2Zz4=",
        "data:image/png;base64,YWJj",
        "data:image/jpeg;base64,!",
    ] {
        assert_eq!(
            w.command(
                "playback",
                json!({"title":"River","playing":true,"cover_data_url":data})
            )
            .await
            .status(),
            400
        );
    }
    assert!(!playback.has_changed().unwrap());

    let image = include_bytes!("../../../src-tauri/icons/32x32.png");
    let data = format!("data:image/png;base64,{}", BASE64_STANDARD.encode(image));
    assert_eq!(
        w.command(
            "playback",
            json!({"title":"River","playing":true,"cover_data_url":data})
        )
        .await
        .status(),
        204
    );
    let url = playback.borrow().cover.as_ref().unwrap().url.clone();
    #[cfg(windows)]
    let path = std::path::PathBuf::from(url.strip_prefix("file://").unwrap());
    #[cfg(not(windows))]
    let path = reqwest::Url::parse(&url).unwrap().to_file_path().unwrap();
    assert!(path.starts_with(dir.path().join("data/covers")));
    assert_eq!(fs::read(&path).unwrap(), image.as_slice());
    assert_eq!(
        w.command(
            "playback",
            json!({"title":"Next","playing":false,"cover_url":"file:///tmp/private"})
        )
        .await
        .status(),
        204
    );
    assert!(playback.borrow().cover.is_none());
    assert!(!path.exists());

    w.command(
        "playback",
        json!({"title":"River","playing":true,"cover_data_url":data}),
    )
    .await
    .error_for_status()
    .unwrap();
    let last_published = playback.borrow().clone();
    assert!(last_published.cover.is_some());
    w.app.shutdown().await;
    assert_eq!(
        fs::read_dir(dir.path().join("data/covers"))
            .unwrap()
            .count(),
        0
    );
}

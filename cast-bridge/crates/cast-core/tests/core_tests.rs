use std::future::Future;
use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::extract::Path as AxumPath;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::get;
use axum::Router;
use bytes::Bytes;
use cast_core::cache::CachePayload;
use cast_core::network::LanInterface;
use cast_core::protocol::{
    CastProtocol, CommandAction, NodeMessage, QueueTrack, ServerCommand, ServerMessage,
};
use cast_core::{
    parse_mount_fs_type, redact_token, run_ws_loop, select_lan_interface, BoundedAudioCache,
    CacheMode, CommandDeduplicator, CommandHandler, Config, LanProxy, ProxySession,
    WildStringClient, WsClientOptions,
};
use futures_util::{SinkExt, StreamExt};
use reqwest::Client;
use tempfile::TempDir;
use tokio::net::TcpListener;
use tokio::sync::{mpsc, watch};
use tokio_tungstenite::tungstenite::Message;

#[test]
fn config_redacts_token_and_enforces_overlay_and_permissions() {
    let secret = "ws_cast_super_secret_token_123456";
    let cfg = Config {
        server_url: "https://music.example.invalid".to_string(),
        token: secret.to_string(),
        node_name: "openwrt-livingroom".to_string(),
        interface: Some("br-lan".to_string()),
        listen_port: 0,
        cache_mode: CacheMode::TempDir,
        cache_dir: PathBuf::from("/tmp/wildstring-cast-cache"),
        max_cache_mb: 64,
        allow_persistent_cache: false,
    };
    let debug_text = format!("{cfg:?}");
    assert!(!debug_text.contains(secret));
    assert!(debug_text.contains(&redact_token(secret)));
    assert_eq!(redact_token("short"), "[REDACTED]");

    let tmp = TempDir::new().unwrap();
    let cfg_path = tmp.path().join("nested/config.toml");
    cfg.save(&cfg_path).unwrap();

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = std::fs::metadata(&cfg_path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
    }

    let loaded = Config::load(&cfg_path).unwrap();
    assert_eq!(loaded, cfg);

    let mut bad_overlay = cfg.clone();
    bad_overlay.cache_dir = PathBuf::from("/overlay/upper/cache");
    assert!(bad_overlay.validate().is_err());

    bad_overlay.allow_persistent_cache = true;
    assert!(bad_overlay.validate().is_ok());

    let mut bad_scheme = cfg;
    bad_scheme.server_url = "ftp://example.invalid".to_string();
    assert!(bad_scheme.validate().is_err());
}

#[test]
fn lan_interface_selection_and_mounts_detection() {
    let ifaces = vec![
        LanInterface {
            name: "docker0".to_string(),
            ip: Ipv4Addr::new(172, 17, 0, 1),
            netmask: Ipv4Addr::new(255, 255, 0, 0),
        },
        LanInterface {
            name: "tailscale0".to_string(),
            ip: Ipv4Addr::new(100, 64, 0, 1),
            netmask: Ipv4Addr::new(255, 192, 0, 0),
        },
        LanInterface {
            name: "br-lan".to_string(),
            ip: Ipv4Addr::new(192, 168, 31, 1),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
        },
    ];

    let picked = select_lan_interface(&ifaces, None).unwrap();
    assert_eq!(picked.name, "br-lan");

    let explicit = select_lan_interface(&ifaces, Some("tailscale0")).unwrap();
    assert_eq!(explicit.ip, Ipv4Addr::new(100, 64, 0, 1));

    assert!(select_lan_interface(&ifaces, Some("wlan9")).is_err());

    let mounts = "\
/dev/root /rom squashfs ro,relatime 0 0
overlayfs:/overlay / overlay rw,noatime 0 0
tmpfs /tmp tmpfs rw,nosuid,nodev,noatime 0 0
";
    assert_eq!(
        parse_mount_fs_type(mounts, Path::new("/tmp/wildstring-cast-cache")).as_deref(),
        Some("tmpfs")
    );
    assert_eq!(
        parse_mount_fs_type(mounts, Path::new("/etc/wildstring-cast")).as_deref(),
        Some("overlay")
    );
}

#[test]
fn command_dedup_tracks_bounded_window() {
    let mut dedup = CommandDeduplicator::new(3);
    assert!(dedup.check_and_record(10));
    assert!(!dedup.check_and_record(10));
    assert!(dedup.check_and_record(11));
    assert!(dedup.check_and_record(12));
    assert!(dedup.check_and_record(13));
    assert_eq!(dedup.len(), 3);
    assert_eq!(dedup.last_command_id(), Some(13));
    assert!(!dedup.check_and_record(12));
    assert!(dedup.check_and_record(10));
}

#[test]
fn bounded_cache_evicts_lru_and_cleans_temp_files() {
    let tmp = TempDir::new().unwrap();
    let cache = BoundedAudioCache::new(CacheMode::TempDir, tmp.path(), 10, false).unwrap();

    let e1 = cache
        .put_bytes("k1", "audio/flac", Bytes::from_static(b"123456"))
        .unwrap();
    let p1 = match e1.payload {
        CachePayload::File { path, .. } => path,
        _ => panic!("expected file payload"),
    };
    assert!(p1.exists());
    assert_eq!(cache.current_bytes(), 6);

    let _e2 = cache
        .put_bytes("k2", "audio/mpeg", Bytes::from_static(b"abcdef"))
        .unwrap();
    assert!(!p1.exists(), "k1 file must be deleted upon LRU eviction");
    assert!(cache.get("k1").is_none());
    assert_eq!(cache.current_bytes(), 6);

    let oversize = cache.put_bytes("k3", "audio/flac", Bytes::from(vec![0u8; 11]));
    assert!(oversize.is_err());

    cache.clear();
    assert_eq!(cache.current_bytes(), 0);
}

#[tokio::test]
async fn lan_proxy_serves_head_range_cover_and_revokes_cleanly() {
    for mode in [CacheMode::Memory, CacheMode::TempDir] {
        let tmp = TempDir::new().unwrap();
        let cache = BoundedAudioCache::new(mode, tmp.path(), 1024 * 1024, false).unwrap();
        cache
            .put_bytes("track-1", "audio/flac", Bytes::from_static(b"0123456789"))
            .unwrap();

        let proxy = LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap();

        let token = proxy
            .register_session(ProxySession {
                cache_key: "track-1".to_string(),
                dlna_features: "DLNA.ORG_OP=01;DLNA.ORG_CI=0".to_string(),
                cover: Some(("image/jpeg".to_string(), Bytes::from_static(b"JPEGDATA"))),
            })
            .unwrap();

        let http = Client::new();
        let stream_url = proxy.stream_url(&token);

        let head = http.head(&stream_url).send().await.unwrap();
        assert_eq!(head.status(), StatusCode::OK);
        assert_eq!(head.headers()[header::CONTENT_LENGTH], "10");
        assert_eq!(head.headers()[header::ACCEPT_RANGES], "bytes");
        assert_eq!(head.headers()["transferMode.dlna.org"], "Streaming");
        assert!(head.bytes().await.unwrap().is_empty());

        let partial = http
            .get(&stream_url)
            .header(header::RANGE, "bytes=2-5")
            .send()
            .await
            .unwrap();
        assert_eq!(partial.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(partial.headers()[header::CONTENT_RANGE], "bytes 2-5/10");
        assert_eq!(partial.bytes().await.unwrap().as_ref(), b"2345");

        let suffix = http
            .get(&stream_url)
            .header(header::RANGE, "bytes=-3")
            .send()
            .await
            .unwrap();
        assert_eq!(suffix.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(suffix.headers()[header::CONTENT_RANGE], "bytes 7-9/10");
        assert_eq!(suffix.bytes().await.unwrap().as_ref(), b"789");

        let oob = http
            .get(&stream_url)
            .header(header::RANGE, "bytes=20-30")
            .send()
            .await
            .unwrap();
        assert_eq!(oob.status(), StatusCode::RANGE_NOT_SATISFIABLE);

        let cover = http.get(proxy.cover_url(&token)).send().await.unwrap();
        assert_eq!(cover.status(), StatusCode::OK);
        assert_eq!(cover.bytes().await.unwrap().as_ref(), b"JPEGDATA");

        proxy.revoke_session(&token);
        assert_eq!(cache.current_bytes(), 0);
        let gone = http.get(&stream_url).send().await.unwrap();
        assert_eq!(gone.status(), StatusCode::NOT_FOUND);

        proxy.shutdown().await;
    }
}

#[tokio::test]
async fn upstream_client_sends_bearer_token_and_caches_stream() {
    let seen_auth = Arc::new(Mutex::new(Vec::<String>::new()));
    let seen_clone = seen_auth.clone();

    let app = Router::new()
        .route("/health/ready", get(|| async { StatusCode::OK }))
        .route(
            "/api/v1/tracks/{id}/stream",
            get(move |AxumPath(id): AxumPath<String>, headers: HeaderMap| {
                let seen_clone = seen_clone.clone();
                async move {
                    if let Some(val) = headers
                        .get(header::AUTHORIZATION)
                        .and_then(|v| v.to_str().ok())
                    {
                        seen_clone.lock().unwrap().push(val.to_string());
                    }
                    if id == "trk-42" {
                        (
                            StatusCode::OK,
                            [(header::CONTENT_TYPE, "audio/mpeg")],
                            b"AUDIO-PAYLOAD".to_vec(),
                        )
                            .into_response()
                    } else {
                        StatusCode::NOT_FOUND.into_response()
                    }
                }
            }),
        );

    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let client = WildStringClient::new(&format!("http://{addr}"), "ws_node_abc123456").unwrap();
    client.health_ready().await.unwrap();
    assert!(client.stream_url("../etc/passwd", None, None).is_err());

    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let entry = client
        .fetch_track_into_cache("trk-42", Some("aac"), Some(256), &cache, "sess-1")
        .await
        .unwrap();
    assert_eq!(entry.meta.total_len, 13);
    assert_eq!(entry.meta.content_type, "audio/mpeg");
    assert_eq!(
        seen_auth.lock().unwrap().as_slice(),
        &["Bearer ws_node_abc123456"]
    );
}

struct RecordingHandler {
    calls: Arc<AtomicUsize>,
}

impl CommandHandler for RecordingHandler {
    fn handle_command<'a>(
        &'a self,
        _cmd: ServerCommand,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Box::pin(async { Ok(()) })
    }
}

#[tokio::test]
async fn ws_client_deduplicates_command_id_across_reconnects() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();

    let acks = Arc::new(Mutex::new(Vec::<(u64, bool)>::new()));
    let hellos = Arc::new(AtomicUsize::new(0));
    let auth_ok = Arc::new(AtomicUsize::new(0));

    let acks_srv = acks.clone();
    let hellos_srv = hellos.clone();
    let auth_srv = auth_ok.clone();

    tokio::spawn(async move {
        for attempt in 0..2 {
            let (stream, _) = listener.accept().await.unwrap();
            let auth_check = auth_srv.clone();
            let ws = tokio_tungstenite::accept_hdr_async(
                stream,
                move |req: &tokio_tungstenite::tungstenite::handshake::server::Request, resp| {
                    if req
                        .headers()
                        .get("Authorization")
                        .and_then(|v| v.to_str().ok())
                        == Some("Bearer node_tok_123456")
                    {
                        auth_check.fetch_add(1, Ordering::SeqCst);
                    }
                    Ok(resp)
                },
            )
            .await
            .unwrap();
            let (mut write, mut read) = ws.split();

            if let Some(Ok(Message::Text(hello_txt))) = read.next().await {
                if matches!(
                    serde_json::from_str::<NodeMessage>(&hello_txt).unwrap(),
                    NodeMessage::NodeHello { .. }
                ) {
                    hellos_srv.fetch_add(1, Ordering::SeqCst);
                }
            }

            let cmd = ServerMessage::Command(ServerCommand {
                command_id: 99,
                device_id: "dlna:dev1".to_string(),
                action: CommandAction::PlayQueue {
                    tracks: vec![QueueTrack {
                        track_id: "t1".to_string(),
                        title: "Song".to_string(),
                        artist: "Artist".to_string(),
                        album: "Album".to_string(),
                        duration_ms: Some(1000),
                        mime_type: None,
                        cover_url: None,
                    }],
                    start_index: 0,
                    position_ms: None,
                },
            });
            write
                .send(Message::Text(serde_json::to_string(&cmd).unwrap().into()))
                .await
                .unwrap();

            if let Some(Ok(Message::Text(ack_txt))) = read.next().await {
                if let NodeMessage::CommandAck { command_id, ok, .. } =
                    serde_json::from_str(&ack_txt).unwrap()
                {
                    acks_srv.lock().unwrap().push((command_id, ok));
                }
            }

            if attempt == 0 {
                // Simulate network drop after attempt 0 to trigger reconnect + duplicate delivery.
                drop(write);
            } else {
                let _ = write.send(Message::Close(None)).await;
                break;
            }
        }
    });

    let calls = Arc::new(AtomicUsize::new(0));
    let handler: Arc<dyn CommandHandler> = Arc::new(RecordingHandler {
        calls: calls.clone(),
    });
    let options = WsClientOptions {
        ws_url: format!("ws://{addr}/api/cast/ws"),
        token: "node_tok_123456".to_string(),
        hello: NodeMessage::NodeHello {
            node_name: "test-node".to_string(),
            version: "0.1.0".to_string(),
            protocols: vec![CastProtocol::Dlna],
            lan_ip: "127.0.0.1".to_string(),
            capabilities: vec!["dlna".to_string()],
        },
        heartbeat_interval: Duration::from_secs(60),
        pong_timeout: Duration::from_secs(120),
        initial_backoff: Duration::from_millis(50),
        max_backoff: Duration::from_millis(100),
        dedup_capacity: 64,
    };

    let (_out_tx, out_rx) = mpsc::channel(8);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);

    let loop_task = tokio::spawn(run_ws_loop(options, handler, out_rx, shutdown_rx));

    tokio::time::timeout(Duration::from_secs(5), async {
        while acks.lock().unwrap().len() < 2 {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();

    let _ = shutdown_tx.send(true);
    let _ = loop_task.await.unwrap();

    assert_eq!(auth_ok.load(Ordering::SeqCst), 2);
    assert_eq!(hellos.load(Ordering::SeqCst), 2);
    assert_eq!(*acks.lock().unwrap(), vec![(99, true), (99, true)]);
    assert_eq!(
        calls.load(Ordering::SeqCst),
        1,
        "command_id 99 must execute only once across reconnect"
    );
}

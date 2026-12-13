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
    CastDevice, CastProtocol, CommandAction, NodeMessage, QueueTrack, ServerCommand, ServerMessage,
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
use tokio::sync::watch;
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
            name: "utun3".to_string(),
            ip: Ipv4Addr::new(10, 0, 0, 1),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
        },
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

    let wifi = LanInterface {
        name: "en0".into(),
        ..ifaces[0].clone()
    };
    assert_eq!(
        select_lan_interface(&[wifi, ifaces[0].clone()], None)
            .unwrap()
            .name,
        "en0"
    );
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
    let failure = Err("speaker offline".to_string());
    dedup.record(10, failure.clone());
    dedup.record(10, Ok(()));
    assert_eq!(dedup.get(10), Some(&failure));
    dedup.record(11, Ok(()));
    dedup.record(12, failure.clone());
    dedup.record(13, Ok(()));
    assert_eq!(dedup.len(), 3);
    assert_eq!(dedup.last_command_id(), Some(13));
    assert_eq!(dedup.get(12), Some(&failure));
    assert_eq!(dedup.get(13), Some(&Ok(())));
    assert_eq!(dedup.get(10), None);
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
        .fetch_track_into_cache(
            &QueueTrack {
                track_id: "trk-42".into(),
                ..QueueTrack::default()
            },
            Some("aac"),
            Some(256),
            &cache,
            "sess-1",
        )
        .await
        .unwrap();
    assert_eq!(entry.entry().meta.total_len, 13);
    assert_eq!(entry.entry().meta.content_type, "audio/mpeg");
    assert_eq!(
        seen_auth.lock().unwrap().as_slice(),
        &["Bearer ws_node_abc123456"]
    );
}

struct RecordingHandler {
    calls: AtomicUsize,
}

const COMMAND_FAILURE: &str = "speaker refused to stop";

impl CommandHandler for RecordingHandler {
    fn handle_command<'a>(
        &'a self,
        cmd: ServerCommand,
        _deadline: tokio::time::Instant,
    ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + 'a>> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Box::pin(async move {
            if cmd.action == CommandAction::Stop {
                Err(COMMAND_FAILURE.to_string())
            } else {
                Ok(())
            }
        })
    }
}

async fn read_node_message(
    ws: &mut tokio_tungstenite::WebSocketStream<tokio::net::TcpStream>,
) -> NodeMessage {
    let frame = ws.next().await.unwrap().unwrap();
    serde_json::from_str(frame.to_text().unwrap()).unwrap()
}

#[tokio::test]
async fn ws_client_republishes_devices_and_replays_command_results_across_reconnects() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();
    let devices = vec![CastDevice {
        id: "dlna:dev1".to_string(),
        protocol: CastProtocol::Dlna,
        name: "Test Speaker".to_string(),
        manufacturer: String::new(),
        model: String::new(),
        host: "127.0.0.1".to_string(),
        port: 80,
        capabilities: Default::default(),
    }];
    let (devices_tx, devices_rx) = watch::channel(devices.clone());

    let server = tokio::spawn(async move {
        for attempt in 0..3 {
            let (stream, _) = listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_hdr_async(
                stream,
                |req: &tokio_tungstenite::tungstenite::handshake::server::Request, resp| {
                    assert_eq!(req.headers()["Authorization"], "Bearer node_tok_123456");
                    Ok(resp)
                },
            )
            .await
            .unwrap();
            assert!(matches!(
                read_node_message(&mut ws).await,
                NodeMessage::NodeHello { .. }
            ));
            let expected_devices = if attempt < 2 {
                devices.clone()
            } else {
                Vec::new()
            };
            assert_eq!(
                read_node_message(&mut ws).await,
                NodeMessage::DeviceSnapshot {
                    devices: expected_devices
                },
            );

            for (command_id, action, error) in [
                (99, CommandAction::Pause, None),
                (100, CommandAction::Stop, Some(COMMAND_FAILURE)),
            ] {
                let cmd = ServerMessage::Command(ServerCommand {
                    command_id,
                    device_id: "dlna:dev1".to_string(),
                    action,
                });
                ws.send(Message::Text(serde_json::to_string(&cmd).unwrap().into()))
                    .await
                    .unwrap();
                assert_eq!(
                    read_node_message(&mut ws).await,
                    NodeMessage::CommandAck {
                        command_id,
                        ok: error.is_none(),
                        error: error.map(String::from),
                    },
                );
            }

            if attempt == 1 {
                devices_tx.send_replace(Vec::new());
                assert_eq!(
                    read_node_message(&mut ws).await,
                    NodeMessage::DeviceSnapshot {
                        devices: Vec::new()
                    },
                );
            }
        }
    });

    let handler = Arc::new(RecordingHandler {
        calls: AtomicUsize::new(0),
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

    let reports = Arc::new(cast_core::PlaybackReports::default());
    let (shutdown_tx, shutdown_rx) = watch::channel(false);

    let loop_task = tokio::spawn(run_ws_loop(
        options,
        handler.clone(),
        devices_rx,
        reports,
        shutdown_rx,
    ));
    tokio::time::timeout(Duration::from_secs(5), server)
        .await
        .unwrap()
        .unwrap();
    shutdown_tx.send(true).unwrap();
    loop_task.await.unwrap().unwrap();
    assert_eq!(handler.calls.load(Ordering::SeqCst), 2);
}

fn playback_report(device_id: &str, position_ms: u64) -> NodeMessage {
    NodeMessage::PlaybackStateUpdate {
        device_id: device_id.into(),
        report_seq: cast_core::ReportSequence::next(),
        state: cast_core::PlaybackState::Playing,
        track_id: Some("track".into()),
        queue_index: None,
        stop_reason: None,
        position_ms,
        duration_ms: None,
        volume: None,
        muted: None,
        error: None,
    }
}

#[tokio::test]
async fn ws_client_coalesces_disconnected_reports_and_acks_commands_on_reconnect() {
    use cast_core::PlaybackReports;
    use tokio::sync::oneshot;

    struct PublishingHandler(Arc<PlaybackReports>);
    impl CommandHandler for PublishingHandler {
        fn handle_command(
            &self,
            cmd: ServerCommand,
            _deadline: tokio::time::Instant,
        ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
            Box::pin(async move {
                self.0.publish(playback_report(&cmd.device_id, 2_000));
                Ok(())
            })
        }
    }

    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();
    let (disconnected_tx, disconnected_rx) = oneshot::channel();
    let (reconnect_tx, reconnect_rx) = oneshot::channel();
    let reports = Arc::new(PlaybackReports::default());
    let server = tokio::spawn(async move {
        let mut ws = tokio_tungstenite::accept_async(listener.accept().await.unwrap().0)
            .await
            .unwrap();
        read_node_message(&mut ws).await;
        read_node_message(&mut ws).await;
        ws.close(None).await.unwrap();
        // Wait for the client to leave the old connection before publishing.
        while matches!(ws.next().await, Some(Ok(frame)) if !frame.is_close()) {}
        drop(ws);
        disconnected_tx.send(()).unwrap();
        reconnect_rx.await.unwrap();

        let mut ws = tokio_tungstenite::accept_async(listener.accept().await.unwrap().0)
            .await
            .unwrap();
        read_node_message(&mut ws).await;
        read_node_message(&mut ws).await;
        let cmd = ServerMessage::Command(ServerCommand {
            command_id: 7,
            device_id: "dlna:command".into(),
            action: CommandAction::Pause,
        });
        ws.send(Message::Text(serde_json::to_string(&cmd).unwrap().into()))
            .await
            .unwrap();

        let mut ack = false;
        let mut latest = false;
        let mut command_update = false;
        while !(ack && latest && command_update) {
            match read_node_message(&mut ws).await {
                NodeMessage::CommandAck {
                    command_id: 7,
                    ok: true,
                    error: None,
                } => ack = true,
                NodeMessage::PlaybackStateUpdate {
                    device_id,
                    position_ms,
                    ..
                } if device_id == "dlna:polled" => {
                    assert_eq!(position_ms, 999);
                    latest = true;
                }
                NodeMessage::PlaybackStateUpdate {
                    device_id,
                    position_ms,
                    ..
                } if device_id == "dlna:command" => {
                    assert!(ack);
                    assert_eq!(position_ms, 2_000);
                    command_update = true;
                }
                other => panic!("unexpected message {other:?}"),
            }
        }
    });
    let mut options = WsClientOptions::new(
        format!("ws://{addr}/api/cast/ws"),
        "node_tok_123456",
        NodeMessage::NodeHello {
            node_name: "test-node".into(),
            version: "0.1.0".into(),
            protocols: vec![CastProtocol::Dlna],
            lan_ip: "127.0.0.1".into(),
            capabilities: vec![],
        },
    );
    options.initial_backoff = Duration::from_millis(50);
    let devices = ["dlna:polled", "dlna:command", "dlna:retired"].map(|id| CastDevice {
        id: id.into(),
        protocol: CastProtocol::Dlna,
        name: id.into(),
        manufacturer: String::new(),
        model: String::new(),
        host: "127.0.0.1".into(),
        port: 80,
        capabilities: Default::default(),
    });
    let (_devices_tx, devices_rx) = watch::channel(devices.to_vec());
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let client = tokio::spawn(run_ws_loop(
        options,
        Arc::new(PublishingHandler(reports.clone())),
        devices_rx,
        reports.clone(),
        shutdown_rx,
    ));
    tokio::time::timeout(Duration::from_secs(5), async {
        disconnected_rx.await.unwrap();
        for position in 0..1_000 {
            reports.publish(playback_report(
                &format!("dlna:transient-{position}"),
                position,
            ));
            reports.publish(playback_report("dlna:polled", position));
        }
        reports.publish(playback_report("dlna:retired", 500));
        reports.update_devices(&devices[..2]);
        reports.publish(playback_report("dlna:retired", 600));
        // Rediscover before reconnecting. Neither report from the earlier
        // discovery generation should be sent even though the ID is valid again.
        reports.update_devices(&devices);
        reconnect_tx.send(()).unwrap();
        server.await.unwrap();
        shutdown_tx.send(true).unwrap();
        client.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn ws_dispatches_distinct_speakers_in_parallel_and_counts_same_speaker_queue_time() {
    #[derive(Default)]
    struct SlowRenderer(Mutex<Vec<u64>>);
    impl CommandHandler for SlowRenderer {
        fn handle_command(
            &self,
            cmd: ServerCommand,
            _deadline: tokio::time::Instant,
        ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
            Box::pin(async move {
                tokio::time::sleep(Duration::from_secs(6)).await;
                self.0.lock().unwrap().push(cmd.command_id);
                Ok(())
            })
        }
    }

    let hub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let options = WsClientOptions::new(
        format!("ws://{}", hub.local_addr().unwrap()),
        "node_tok_123456",
        NodeMessage::Heartbeat,
    );
    let (_devices_tx, devices_rx) = watch::channel(vec![]);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let renderer = Arc::new(SlowRenderer::default());
    let bridge = tokio::spawn(run_ws_loop(
        options,
        renderer.clone(),
        devices_rx,
        Arc::default(),
        shutdown_rx,
    ));
    let mut ws = tokio_tungstenite::accept_async(hub.accept().await.unwrap().0)
        .await
        .unwrap();
    read_node_message(&mut ws).await;
    read_node_message(&mut ws).await;
    tokio::time::timeout(Duration::from_secs(8), async {
        for (command_id, device_id) in [(1, "dlna:1"), (2, "dlna:2"), (3, "dlna:1")] {
            let command = ServerMessage::Command(ServerCommand {
                command_id,
                device_id: device_id.into(),
                action: CommandAction::Stop,
            });
            ws.send(Message::Text(
                serde_json::to_string(&command).unwrap().into(),
            ))
            .await
            .unwrap();
        }
        let mut acknowledged = Vec::new();
        for _ in 0..2 {
            let NodeMessage::CommandAck {
                command_id,
                ok: true,
                error: None,
            } = read_node_message(&mut ws).await
            else {
                panic!("expected successful command acknowledgment");
            };
            acknowledged.push(command_id);
        }
        acknowledged.sort_unstable();
        assert_eq!(acknowledged, [1, 2]);
    })
    .await
    .expect("both six-second commands should finish within eight seconds");
    let expired = tokio::time::timeout(Duration::from_secs(5), read_node_message(&mut ws))
        .await
        .expect("queued command must expire before its six seconds of work can finish");
    assert_eq!(
        expired,
        NodeMessage::CommandAck {
            command_id: 3,
            ok: false,
            error: Some("dlna_command_timeout".into()),
        }
    );
    assert!(!renderer.0.lock().unwrap().contains(&3));
    shutdown_tx.send(true).unwrap();
    bridge.await.unwrap().unwrap();
}

#[tokio::test]
async fn airplay_stop_cancels_running_and_queued_startups() {
    use tokio::sync::Notify;

    #[derive(Default)]
    struct StartingRenderer {
        started: Notify,
        executed: Mutex<Vec<u64>>,
    }

    impl CommandHandler for StartingRenderer {
        fn handle_command(
            &self,
            cmd: ServerCommand,
            _deadline: tokio::time::Instant,
        ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
            Box::pin(async move {
                self.executed.lock().unwrap().push(cmd.command_id);
                if cmd.action != CommandAction::Stop {
                    self.started.notify_one();
                    std::future::pending().await
                } else {
                    Ok(())
                }
            })
        }
    }

    let hub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let options = WsClientOptions::new(
        format!("ws://{}", hub.local_addr().unwrap()),
        "node_tok_123456",
        NodeMessage::Heartbeat,
    );
    let (_devices_tx, devices_rx) = watch::channel(vec![]);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let renderer = Arc::new(StartingRenderer::default());
    let bridge = tokio::spawn(run_ws_loop(
        options,
        renderer.clone(),
        devices_rx,
        Arc::default(),
        shutdown_rx,
    ));

    tokio::time::timeout(Duration::from_secs(2), async {
        let mut ws = tokio_tungstenite::accept_async(hub.accept().await.unwrap().0)
            .await
            .unwrap();
        read_node_message(&mut ws).await;
        read_node_message(&mut ws).await;
        for (command_id, action) in [
            (1, CommandAction::Next),
            (2, CommandAction::Previous),
            (3, CommandAction::Stop),
        ] {
            let command = ServerMessage::Command(ServerCommand {
                command_id,
                device_id: "airplay2:speaker".into(),
                action,
            });
            ws.send(Message::Text(
                serde_json::to_string(&command).unwrap().into(),
            ))
            .await
            .unwrap();
            if command_id == 1 {
                renderer.started.notified().await;
            }
        }
        for command_id in 1..=3 {
            let ok = command_id == 3;
            assert_eq!(
                read_node_message(&mut ws).await,
                NodeMessage::CommandAck {
                    command_id,
                    ok,
                    error: (!ok).then(|| "airplay_start_cancelled".into()),
                }
            );
        }
        assert_eq!(*renderer.executed.lock().unwrap(), [1, 3]);
        shutdown_tx.send(true).unwrap();
        bridge.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}

#[test]
fn playback_queue_index_is_optional_on_the_wire() {
    let previous = serde_json::json!({
        "type": "playback_state_update", "device_id": "dlna:speaker", "state": "stopped"
    });
    let report: NodeMessage = serde_json::from_value(previous.clone()).unwrap();
    let encoded = serde_json::to_value(report).unwrap();
    assert!(encoded.get("queue_index").is_none());
    assert!(encoded.get("stop_reason").is_none());

    let mut ended = previous.clone();
    ended["stop_reason"] = "ended".into();
    let report: NodeMessage = serde_json::from_value(ended).unwrap();
    assert_eq!(
        serde_json::to_value(report).unwrap()["stop_reason"],
        "ended"
    );

    let mut current = previous;
    current["state"] = "playing".into();
    current["queue_index"] = 2.into();
    let report: NodeMessage = serde_json::from_value(current).unwrap();
    assert_eq!(serde_json::to_value(report).unwrap()["queue_index"], 2);
}

#[tokio::test]
async fn concurrent_cache_downloads_reserve_space_and_release_it_on_cancel() {
    use futures_util::{future, stream};
    use tokio::sync::oneshot;

    const MIB: usize = 1024 * 1024;
    const TRACK: usize = 40 * MIB;
    let dir = tempfile::tempdir().unwrap();
    for known_length in [Some(TRACK as u64), None] {
        let cache =
            BoundedAudioCache::new(CacheMode::TempDir, dir.path(), 64 * MIB, false).unwrap();
        let (staged_tx, staged_rx) = oneshot::channel();
        let first_cache = cache.clone();
        let first = tokio::spawn(async move {
            let stream = stream::once(future::ready(Ok::<_, std::io::Error>(Bytes::from(
                vec![0; TRACK],
            ))))
            .chain(stream::once(Box::pin(async {
                staged_tx.send(()).unwrap();
                future::pending().await
            })));
            first_cache
                .lease_stream("first", "audio/mpeg", known_length, stream)
                .await
        });
        staged_rx.await.unwrap();

        let audio = Bytes::from(vec![1; TRACK]);
        let second = || stream::once(future::ready(Ok::<_, std::io::Error>(audio.clone())));
        assert!(cache
            .lease_stream("second", "audio/mpeg", known_length, second())
            .await
            .is_err());
        let cache_dir = dir
            .path()
            .read_dir()
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        let staged_bytes: u64 = cache_dir
            .read_dir()
            .unwrap()
            .map(|entry| entry.unwrap().metadata().unwrap().len())
            .sum();
        assert_eq!(staged_bytes, TRACK as u64);

        first.abort();
        assert!(first.await.unwrap_err().is_cancelled());
        let invalid = stream::once(future::ready(Err::<Bytes, _>("interrupted body")));
        assert!(cache
            .lease_stream("failed", "audio/mpeg", known_length, invalid)
            .await
            .is_err());
        let lease = cache
            .lease_stream("second", "audio/mpeg", known_length, second())
            .await
            .unwrap();
        assert_eq!(cache.current_bytes(), TRACK);
        drop(lease);
        assert_eq!(cache.current_bytes(), 0);
        assert_eq!(cache_dir.read_dir().unwrap().count(), 0);
    }
}

#[tokio::test]
async fn slow_cacheable_track_starts_with_upstream_range_streaming() {
    use axum::body::Body;
    use cast_core::proxy::ProxyTrack;
    use futures_util::stream;

    const MIB: usize = 1024 * 1024;
    let app = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get(|headers: HeaderMap| async move {
            if let Some(range) = headers.get(header::RANGE) {
                assert_eq!(range, "bytes=0-2");
                return (
                    StatusCode::PARTIAL_CONTENT,
                    [(header::CONTENT_RANGE, "bytes 0-2/31457280")],
                    "abc",
                )
                    .into_response();
            }
            let body = stream::iter([Ok::<_, std::io::Error>(Bytes::from_static(b"abc"))])
                .chain(stream::pending());
            (
                [
                    (header::CONTENT_TYPE, "audio/mpeg"),
                    (header::CONTENT_LENGTH, "31457280"),
                ],
                Body::from_stream(body),
            )
                .into_response()
        }),
    );
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let upstream = WildStringClient::new(&base, "node_tok_123456").unwrap();
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 64 * MIB, false).unwrap();
    let proxy = LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(4), async {
        let track = ProxyTrack::prepare(
            &cache,
            &upstream,
            &QueueTrack {
                track_id: "slow".into(),
                ..QueueTrack::default()
            },
        )
        .await
        .unwrap();
        let token = proxy
            .register_track_session(track, String::new(), None)
            .unwrap();
        let response = Client::new()
            .get(proxy.stream_url(&token))
            .header(header::RANGE, "bytes=0-2")
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            response.headers()[header::CONTENT_RANGE],
            "bytes 0-2/31457280"
        );
        assert_eq!(response.bytes().await.unwrap(), "abc");
    })
    .await
    .expect("startup should fall back before the renderer budget expires");
    assert_eq!(cache.current_bytes(), 0);
    cache
        .put_bytes("whole-cache", "audio/mpeg", Bytes::from(vec![0; 64 * MIB]))
        .unwrap();
    proxy.shutdown().await;
    server.abort();
}

#[test]
fn podcast_urls_accept_only_server_media_paths() {
    let client = WildStringClient::new("https://example.invalid/music", "node").unwrap();
    let mut track: QueueTrack = serde_json::from_str(
        r#"{"track_id":"podcast_ep_a-b_2","title":"Episode","cover_url":"/api/v1/podcasts/show-1/cover"}"#,
    ).unwrap();
    assert_eq!(
        client
            .stream_url(&track.track_id, Some("aac"), Some(256))
            .unwrap()
            .as_str(),
        "https://example.invalid/music/api/v1/podcasts/episodes/a-b_2/stream?proxy=1&cache=1"
    );
    assert_eq!(
        client
            .queue_cover_url(&track, 512)
            .unwrap()
            .unwrap()
            .as_str(),
        "https://example.invalid/music/api/v1/podcasts/show-1/cover"
    );
    for invalid in [
        "",
        ".",
        "..",
        "../x",
        "%2e%2e",
        "a%2fb",
        "x?cache=0",
        "a#b",
        "a\\b",
        "x y",
    ] {
        assert!(client
            .stream_url(&format!("podcast_ep_{invalid}"), None, None)
            .is_err());
        track.cover_url = Some(format!("/api/v1/podcasts/{invalid}/cover"));
        assert!(client.queue_cover_url(&track, 512).is_err());
    }
    for path in [
        "https://other.invalid/api/v1/podcasts/show/cover",
        "//other.invalid/api/v1/podcasts/show/cover",
        "/api/v1/podcasts/show/cover?x=1",
        "/api/v1/podcasts/show/cover#fragment",
        "/api/v1/podcasts/../tracks/xyz/cover",
        "/api/v1/cast/nodes",
        "/api/v1/tracks/xyz/cover",
    ] {
        track.cover_url = Some(path.into());
        assert!(client.queue_cover_url(&track, 512).is_err());
    }
    track.cover_url = None;
    assert!(client.queue_cover_url(&track, 512).unwrap().is_none());
    track.track_id = "xyz".into();
    for path in [None, Some("/api/v1/tracks/xyz/cover".into())] {
        track.cover_url = path;
        assert_eq!(
            client
                .queue_cover_url(&track, 512)
                .unwrap()
                .unwrap()
                .as_str(),
            "https://example.invalid/music/api/v1/tracks/xyz/cover?size=512"
        );
    }
}

#[test]
fn automatic_next_stops_at_podcast_boundaries_and_advances_between_music() {
    let item = |id: &str| QueueTrack {
        track_id: id.into(),
        title: id.into(),
        artist: String::new(),
        album: String::new(),
        duration_ms: None,
        mime_type: None,
        ..QueueTrack::default()
    };
    let music_to_music = [item("m1"), item("m2")];
    assert_eq!(QueueTrack::automatic_next(&music_to_music, 0), Some(1));
    assert_eq!(QueueTrack::automatic_next(&music_to_music, 1), None);

    let music_to_podcast = [item("m1"), item("podcast_ep_1")];
    assert_eq!(QueueTrack::automatic_next(&music_to_podcast, 0), None);

    let podcast_to_music = [item("podcast_ep_1"), item("m1")];
    assert_eq!(QueueTrack::automatic_next(&podcast_to_music, 0), None);

    let podcast_to_podcast = [item("podcast_ep_1"), item("podcast_ep_2")];
    assert_eq!(QueueTrack::automatic_next(&podcast_to_podcast, 0), None);
}

#[test]
fn chapter_urls_require_the_matching_book_and_decimal_indices() {
    let client = WildStringClient::new("https://example.invalid/music", "node").unwrap();
    let mut track: QueueTrack = serde_json::from_str(
        r#"{
        "track_id":"book_ch_a_b-1_5","title":"Chapter",
        "stream_path":"/api/v1/books/a_b-1/audiobook/files/2/stream",
        "cover_url":"/api/v1/books/a_b-1/cover",
        "clip_start_ms":10000,"clip_end_ms":25000
    }"#,
    )
    .unwrap();
    assert!(track.is_audiobook() && track.is_client_managed());
    assert_eq!(track.file_position_ms(3_000), 13_000);
    assert_eq!(track.relative_position_ms(500), 0);
    assert_eq!(track.relative_position_ms(40_000), 15_000);
    assert_eq!(
        client
            .queue_stream_url(&track, Some("aac"), Some(256))
            .unwrap()
            .as_str(),
        "https://example.invalid/music/api/v1/books/a_b-1/audiobook/files/2/stream"
    );
    assert_eq!(
        client
            .queue_cover_url(&track, 512)
            .unwrap()
            .unwrap()
            .as_str(),
        "https://example.invalid/music/api/v1/books/a_b-1/cover"
    );
    for id in [
        "book_ch_other_5",
        "book_ch_a_b-1_",
        "book_ch_a_b-1_-1",
        "book_ch_a_b-1_１",
        "podcast_ep_p",
        "music",
    ] {
        track.track_id = id.into();
        assert!(client.queue_stream_url(&track, None, None).is_err(), "{id}");
        assert!(client.queue_cover_url(&track, 512).is_err(), "{id}");
    }
    track.track_id = "book_ch_a_b-1_5".into();
    for path in [
        "//other.invalid/api/v1/books/a_b-1/audiobook/files/2/stream",
        "https://other.invalid/api/v1/books/a_b-1/audiobook/files/2/stream",
        "/api/v1/books/other/audiobook/files/2/stream",
        "/api/v1/books/a_b-1/audiobook/files/2/stream?x=1",
        "/api/v1/books/a_b-1/audiobook/files/2/stream#x",
        "/api/v1/books/a_b-1/audiobook/files/2/../3/stream",
        "/api/v1/books/a_b-1/audiobook/files/2/stream/",
        "/api/v1/tracks/book_ch_a_b-1_5/stream",
        "/api/v1/books/a_b-1/cover",
    ] {
        track.stream_path = Some(path.into());
        assert!(
            client.queue_stream_url(&track, None, None).is_err(),
            "{path}"
        );
    }
    for index in ["", "-1", "+1", "a", "1.0", "１", "%31", ".", "..", "0%2f1"] {
        track.stream_path = Some(format!(
            "/api/v1/books/a_b-1/audiobook/files/{index}/stream"
        ));
        assert!(
            client.queue_stream_url(&track, None, None).is_err(),
            "{index}"
        );
    }
    for path in [
        "/api/v1/books/other/cover",
        "/api/v1/books/a_b-1/cover?x=1",
        "/api/v1/books/a_b-1/cover#x",
        "/api/v1/books/a_b-1/../other/cover",
        "/api/v1/tracks/book_ch_a_b-1_5/cover",
        "/api/v1/podcasts/a_b-1/cover",
        "//other.invalid/api/v1/books/a_b-1/cover",
    ] {
        track.cover_url = Some(path.into());
        assert!(client.queue_cover_url(&track, 512).is_err(), "{path}");
    }
    for id in ["", "..", "%2e%2e", "x%2fy", "x\\y", "x?y", "x#y"] {
        track.track_id = format!("book_ch_{id}_5");
        track.stream_path = Some(format!("/api/v1/books/{id}/audiobook/files/0/stream"));
        track.cover_url = Some(format!("/api/v1/books/{id}/cover"));
        assert!(client.queue_stream_url(&track, None, None).is_err(), "{id}");
        assert!(client.queue_cover_url(&track, 512).is_err(), "{id}");
    }
    track.track_id = "book_ch_a_b-1_5".into();
    track.stream_path = None;
    track.cover_url = None;
    assert!(client.queue_stream_url(&track, None, None).is_err());
    assert!(client.queue_cover_url(&track, 512).unwrap().is_none());
}

#[test]
fn no_automatic_advance_into_or_out_of_a_chapter() {
    let chapter = QueueTrack {
        track_id: "book_ch_a_b_0".into(),
        ..Default::default()
    };
    for id in ["book_ch_a_b_1", "podcast_ep_show", "music"] {
        let item = QueueTrack {
            track_id: id.into(),
            ..Default::default()
        };
        let queue = [chapter.clone(), item, chapter.clone()];
        assert_eq!(QueueTrack::automatic_next(&queue, 0), None);
        assert_eq!(QueueTrack::automatic_next(&queue, 1), None);
    }
}

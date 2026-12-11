use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::Router;
use tokio::net::TcpListener;
use url::Url;

use cast_core::{
    BoundedAudioCache, CacheMode, CommandAction, LanProxy, PlaybackState, QueueTrack, ServerCommand,
};
use cast_dlna::{
    build_didl_lite, build_msearch_packet, escape_xml, fetch_device_description,
    format_upnp_duration, parse_device_description, parse_protocol_info_codecs,
    parse_soap_response, parse_ssdp_response, parse_upnp_duration, DidlMetadata, DlnaClient,
    DlnaError, DlnaPlaybackController, TransportState, ST_MEDIA_RENDERER,
};

#[derive(Default)]
struct MockRendererState {
    next_uri_fails: bool,
    next_uri_fault_code: Option<String>,
    pause_reports_stopped: bool,
    transport_state: String,
    track_duration: Option<String>,
    current_uri: String,
    next_uri: String,
    rel_time: String,
    volume: u8,
    muted: bool,
    calls: Vec<(String, String)>,
}

async fn mock_device_xml(State(addr): State<Arc<Mutex<Option<SocketAddr>>>>) -> Response {
    let base = {
        let g = addr.lock().unwrap();
        let sock = g.unwrap();
        format!("http://{}", sock)
    };
    let xml = format!(
        r#"<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <URLBase>{base}</URLBase>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>Edifier S260 Living Room</friendlyName>
    <manufacturer>Edifier</manufacturer>
    <modelName>S260</modelName>
    <modelDescription>Wireless &amp; DLNA Speaker</modelDescription>
    <UDN>uuid:edifier-s260-1234</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <controlURL>/upnp/control/AVTransport1</controlURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <controlURL>/upnp/control/RenderingControl1</controlURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <controlURL>/upnp/control/ConnectionManager1</controlURL>
      </service>
    </serviceList>
  </device>
</root>"#
    );
    (StatusCode::OK, [("content-type", "text/xml")], xml).into_response()
}

fn xml_tag_text(body: &str, tag: &str) -> Option<String> {
    let doc = roxmltree::Document::parse(body).ok()?;
    doc.descendants()
        .find(|n| n.is_element() && n.tag_name().name() == tag)
        .and_then(|n| n.text())
        .map(|s| s.to_string())
}

async fn mock_soap(
    State(state): State<Arc<Mutex<MockRendererState>>>,
    headers: HeaderMap,
    body: String,
) -> Response {
    let action_header = headers
        .get("SOAPACTION")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let action = action_header
        .trim_matches('"')
        .split('#')
        .nth(1)
        .unwrap_or("Unknown")
        .to_string();

    let mut guard = state.lock().unwrap();
    guard.calls.push((action.clone(), body.clone()));

    let (svc, inner) = match action.as_str() {
        "GetProtocolInfo" => (
            "urn:schemas-upnp-org:service:ConnectionManager:1",
            "<Source></Source><Sink>http-get:*:audio/mpeg:*,http-get:*:audio/flac:*,http-get:*:audio/mp4:*</Sink>".to_string(),
        ),
        "GetCurrentTransportActions" => (
            "urn:schemas-upnp-org:service:AVTransport:1",
            "<Actions>Play,Pause,Stop,Seek,Next</Actions>".to_string(),
        ),
        "SetAVTransportURI" => {
            guard.current_uri = xml_tag_text(&body, "CurrentURI").unwrap_or_default();
            guard.transport_state = "STOPPED".to_string();
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "SetNextAVTransportURI" => {
            if guard.next_uri_fails {
                let code = guard
                    .next_uri_fault_code
                    .as_deref()
                    .unwrap_or("711");
                let fault = format!(
                    r#"<?xml version="1.0"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>
    <detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>{code}</errorCode><errorDescription>Illegal seek target or unsupported next URI</errorDescription></UPnPError></detail>
  </s:Fault></s:Body>
</s:Envelope>"#
                );
                return (StatusCode::INTERNAL_SERVER_ERROR, [("content-type", "text/xml")], fault)
                    .into_response();
            }
            guard.next_uri = xml_tag_text(&body, "NextURI").unwrap_or_default();
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "Play" => {
            guard.transport_state = "PLAYING".to_string();
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "Pause" => {
            if guard.pause_reports_stopped {
                guard.transport_state = "STOPPED".to_string();
                guard.rel_time = "0:00:00".to_string();
            } else {
                guard.transport_state = "PAUSED_PLAYBACK".to_string();
            }
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "Stop" => {
            guard.transport_state = "STOPPED".to_string();
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "Seek" => {
            guard.rel_time = xml_tag_text(&body, "Target").unwrap_or_default();
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "GetTransportInfo" => (
            "urn:schemas-upnp-org:service:AVTransport:1",
            format!(
                "<CurrentTransportState>{}</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>",
                guard.transport_state
            ),
        ),
        "GetPositionInfo" => {
            let dur = guard.track_duration.as_deref().unwrap_or("0:03:20");
            (
                "urn:schemas-upnp-org:service:AVTransport:1",
                format!(
                    "<Track>1</Track><TrackDuration>{}</TrackDuration><TrackMetaData></TrackMetaData><TrackURI>{}</TrackURI><RelTime>{}</RelTime>",
                    escape_xml(dur),
                    escape_xml(&guard.current_uri),
                    escape_xml(&guard.rel_time)
                ),
            )
        }
        "SetVolume" => {
            guard.volume = xml_tag_text(&body, "DesiredVolume")
                .and_then(|s| s.parse().ok())
                .unwrap_or(0);
            ("urn:schemas-upnp-org:service:RenderingControl:1", String::new())
        }
        "GetVolume" => (
            "urn:schemas-upnp-org:service:RenderingControl:1",
            format!("<CurrentVolume>{}</CurrentVolume>", guard.volume),
        ),
        "SetMute" => {
            guard.muted = xml_tag_text(&body, "DesiredMute").as_deref() == Some("1");
            ("urn:schemas-upnp-org:service:RenderingControl:1", String::new())
        }
        "GetMute" => (
            "urn:schemas-upnp-org:service:RenderingControl:1",
            format!("<CurrentMute>{}</CurrentMute>", u8::from(guard.muted)),
        ),
        other => {
            return (StatusCode::BAD_REQUEST, format!("unexpected action {other}")).into_response();
        }
    };

    let resp_xml = format!(
        r#"<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:{action}Response xmlns:u="{svc}">{inner}</u:{action}Response></s:Body>
</s:Envelope>"#
    );
    (StatusCode::OK, [("content-type", "text/xml")], resp_xml).into_response()
}

#[test]
fn ssdp_packet_and_response_parser_handle_dlna_headers() {
    let packet = build_msearch_packet(ST_MEDIA_RENDERER, 4);
    assert!(packet.contains("M-SEARCH * HTTP/1.1\r\n"));
    assert!(packet.contains("HOST: 239.255.255.250:1900\r\n"));
    assert!(packet.contains("MAN: \"ssdp:discover\"\r\n"));
    assert!(packet.contains("MX: 4\r\n"));
    assert!(packet.contains(ST_MEDIA_RENDERER));

    let raw = "HTTP/1.1 200 OK\r\n\
               CACHE-CONTROL: max-age=1800\r\n\
               location: http://192.168.8.50:49152/description.xml\r\n\
               ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\
               USN: uuid:edifier-s260::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\
               SERVER: Linux/5.4 UPnP/1.0\r\n\r\n";
    let ann = parse_ssdp_response(raw, Ipv4Addr::new(192, 168, 8, 50)).unwrap();
    assert_eq!(
        ann.location.as_str(),
        "http://192.168.8.50:49152/description.xml"
    );
    assert_eq!(ann.st, ST_MEDIA_RENDERER);
    assert!(ann.usn.starts_with("uuid:edifier-s260"));
}

#[test]
fn nested_device_xml_and_didl_escaping_work() {
    let xml = r#"<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device>
    <deviceType>urn:schemas-upnp-org:device:RootContainer:1</deviceType>
    <friendlyName>Outer Hub</friendlyName>
    <deviceList>
      <device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
        <friendlyName>卧室音箱 &amp; DAC</friendlyName>
        <manufacturer>Edifier</manufacturer>
        <modelName>S260</modelName>
        <UDN>uuid:nested-speaker-1</UDN>
        <serviceList>
          <service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <controlURL>AVT/control</controlURL>
          </service>
        </serviceList>
      </device>
    </deviceList>
  </device>
</root>"#;
    let base = Url::parse("http://192.168.8.66:49152/upnp/dev.xml").unwrap();
    let dev = parse_device_description(&base, xml).unwrap();
    assert_eq!(dev.friendly_name, "卧室音箱 & DAC");
    assert_eq!(
        dev.av_transport_control_url.as_str(),
        "http://192.168.8.66:49152/upnp/AVT/control"
    );
    assert_eq!(dev.to_cast_device().id, "dlna:nested-speaker-1");

    let meta = DidlMetadata {
        id: "trk_1".into(),
        title: "夜晚 & 回声 <Live>".into(),
        artist: "陈婧霏".into(),
        album: "Saye \"Special\"".into(),
        duration_ms: Some(215_000),
        mime_type: "audio/flac".into(),
        stream_url: "http://192.168.8.1:18080/stream/abc".into(),
        cover_url: Some("http://192.168.8.1:18080/cover/abc".into()),
    };
    let didl = build_didl_lite(&meta);
    assert!(didl.contains("夜晚 &amp; 回声 &lt;Live&gt;"));
    assert!(didl.contains("duration=\"0:03:35\""));
    assert!(
        didl.contains("<upnp:albumArtURI>http://192.168.8.1:18080/cover/abc</upnp:albumArtURI>")
    );

    assert_eq!(format_upnp_duration(3_723_000), "1:02:03");
    assert_eq!(parse_upnp_duration("1:02:03.500"), Some(3_723_000));
    assert_eq!(parse_upnp_duration("NOT_IMPLEMENTED"), None);
    assert_eq!(
        parse_protocol_info_codecs(
            "http-get:*:audio/mpeg:*,http-get:*:audio/flac:*,http-get:*:audio/x-m4a:*"
        ),
        vec!["aac", "flac", "mp3"]
    );
}

#[test]
fn parse_soap_fault_extracts_upnp_error() {
    let xml = r#"<?xml version="1.0"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>
    <detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode><errorDescription>Transition not available</errorDescription></UPnPError></detail>
  </s:Fault></s:Body>
</s:Envelope>"#;
    let err = parse_soap_response("Pause", xml).unwrap_err();
    match err {
        DlnaError::Soap { code, description } => {
            assert_eq!(code, "701");
            assert_eq!(description, "Transition not available");
        }
        other => panic!("expected Soap fault, got {other:?}"),
    }
}

#[tokio::test]
async fn end_to_end_dlna_client_and_playback_controller_with_mock_speaker() {
    let renderer_state = Arc::new(Mutex::new(MockRendererState {
        next_uri_fails: true,
        transport_state: "STOPPED".to_string(),
        rel_time: "0:00:00".to_string(),
        volume: 35,
        ..Default::default()
    }));
    let addr_slot = Arc::new(Mutex::new(None::<SocketAddr>));

    let listener = TcpListener::bind(SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let local_addr = listener.local_addr().unwrap();
    *addr_slot.lock().unwrap() = Some(local_addr);

    let renderer_app = Router::new()
        .route(
            "/description.xml",
            get(mock_device_xml).with_state(addr_slot.clone()),
        )
        .route(
            "/upnp/control/AVTransport1",
            post(mock_soap).with_state(renderer_state.clone()),
        )
        .route(
            "/upnp/control/RenderingControl1",
            post(mock_soap).with_state(renderer_state.clone()),
        )
        .route(
            "/upnp/control/ConnectionManager1",
            post(mock_soap).with_state(renderer_state.clone()),
        );

    let mock_task = tokio::spawn(async move {
        let _ = axum::serve(listener, renderer_app).await;
    });

    // Also spin up a mock WildString upstream server serving /stream & /cover
    let upstream_app = Router::new()
        .route(
            "/api/v1/tracks/{id}/stream",
            get(|| async {
                (
                    StatusCode::OK,
                    [("content-type", "audio/mpeg")],
                    Bytes::from_static(b"ID3-mock-mp3-audio-payload"),
                )
            }),
        )
        .route(
            "/api/v1/tracks/{id}/cover",
            get(|| async { StatusCode::NOT_FOUND }),
        );
    let up_listener = TcpListener::bind(SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let up_addr = up_listener.local_addr().unwrap();
    let up_task = tokio::spawn(async move {
        let _ = axum::serve(up_listener, upstream_app).await;
    });

    let client = DlnaClient::new();
    let loc = Url::parse(&format!("http://{local_addr}/description.xml")).unwrap();
    let mut dev = fetch_device_description(client.http(), &loc).await.unwrap();
    client.probe_capabilities(&mut dev).await.unwrap();
    assert_eq!(dev.friendly_name, "Edifier S260 Living Room");
    assert_eq!(dev.supported_codecs, vec!["aac", "flac", "mp3"]);
    assert!(dev.capabilities.can_set_volume);

    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024 * 1024, false).unwrap();
    let proxy = Arc::new(
        LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap(),
    );
    let upstream =
        cast_core::WildStringClient::new(&format!("http://{up_addr}"), "cast_node_secret").unwrap();
    let controller =
        DlnaPlaybackController::new(client.clone(), proxy.clone(), cache, Some(upstream), None);
    let cast_devices = controller.update_devices(vec![dev.clone()]).await;
    assert_eq!(cast_devices.len(), 1);
    let dev_id = cast_devices[0].id.clone();

    let messages = controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: dev_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "t1".into(),
                        title: "Track One".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(120_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(90_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                ],
                start_index: 0,
                position_ms: Some(15_000),
            },
        })
        .await
        .unwrap();
    assert_eq!(messages.len(), 1);
    // Even though SetNextAVTransportURI failed (711), play still succeeded cleanly with 1 active LAN proxy session
    assert_eq!(proxy.active_sessions(), 1);

    // Fetch the registered LAN proxy URL directly to confirm DLNA headers & audio bytes
    let proxy_url = {
        let g = renderer_state.lock().unwrap();
        g.current_uri.clone()
    };
    let fetched = client.http().get(&proxy_url).send().await.unwrap();
    assert_eq!(fetched.status(), StatusCode::OK);
    assert_eq!(
        fetched.headers().get("transferMode.dlna.org").unwrap(),
        "Streaming"
    );
    assert_eq!(
        fetched.bytes().await.unwrap().as_ref(),
        b"ID3-mock-mp3-audio-payload"
    );

    // Simulate speaker reaching track end (STOPPED) while poll_states auto-advances to Track Two
    {
        let mut g = renderer_state.lock().unwrap();
        g.transport_state = "STOPPED".to_string();
    }
    let updates = controller.poll_states().await;
    assert_eq!(updates.len(), 1);
    match &updates[0] {
        cast_core::NodeMessage::PlaybackStateUpdate {
            state, track_id, ..
        } => {
            assert_eq!(*state, PlaybackState::Playing);
            assert_eq!(track_id.as_deref(), Some("t2"));
        }
        other => panic!("unexpected update {other:?}"),
    }

    // Volume & mute & stop
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id.clone(),
            action: CommandAction::SetVolume { volume: 64 },
        })
        .await
        .unwrap();
    assert_eq!(
        client
            .get_volume(dev.rendering_control_url.as_ref().unwrap())
            .await
            .unwrap(),
        64
    );

    controller
        .execute_command(ServerCommand {
            command_id: 3,
            device_id: dev_id,
            action: CommandAction::Stop,
        })
        .await
        .unwrap();
    assert_eq!(proxy.active_sessions(), 0);

    // Ensure calls map didn't drop anything
    let actions: HashMap<String, usize> = {
        let g = renderer_state.lock().unwrap();
        let mut counts = HashMap::new();
        for (act, _) in &g.calls {
            *counts.entry(act.clone()).or_insert(0) += 1;
        }
        assert_eq!(g.rel_time, "0:00:15");
        counts
    };
    assert!(actions.get("SetAVTransportURI").copied().unwrap_or(0) >= 2);
    assert!(actions.get("Seek").copied().unwrap_or(0) >= 1);
    assert!(actions.get("Stop").copied().unwrap_or(0) >= 1);
    assert_eq!(
        TransportState::from_upnp("PLAYING"),
        TransportState::Playing
    );

    mock_task.abort();
    up_task.abort();
}

async fn setup_mock_controller(
    renderer_state: Arc<Mutex<MockRendererState>>,
) -> (
    DlnaPlaybackController,
    Arc<LanProxy>,
    String,
    tokio::task::JoinHandle<()>,
    tokio::task::JoinHandle<()>,
) {
    let addr_slot = Arc::new(Mutex::new(None::<SocketAddr>));
    let listener = TcpListener::bind(SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let local_addr = listener.local_addr().unwrap();
    *addr_slot.lock().unwrap() = Some(local_addr);

    let renderer_app = Router::new()
        .route(
            "/description.xml",
            get(mock_device_xml).with_state(addr_slot),
        )
        .route(
            "/upnp/control/AVTransport1",
            post(mock_soap).with_state(renderer_state.clone()),
        )
        .route(
            "/upnp/control/RenderingControl1",
            post(mock_soap).with_state(renderer_state.clone()),
        )
        .route(
            "/upnp/control/ConnectionManager1",
            post(mock_soap).with_state(renderer_state),
        );
    let mock_task = tokio::spawn(async move {
        let _ = axum::serve(listener, renderer_app).await;
    });

    let upstream_app = Router::new()
        .route(
            "/api/v1/tracks/{id}/stream",
            get(|| async {
                (
                    StatusCode::OK,
                    [("content-type", "audio/mpeg")],
                    Bytes::from_static(b"ID3-mock-mp3-audio-payload"),
                )
            }),
        )
        .route(
            "/api/v1/tracks/{id}/cover",
            get(|| async { StatusCode::NOT_FOUND }),
        );
    let up_listener = TcpListener::bind(SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)))
        .await
        .unwrap();
    let up_addr = up_listener.local_addr().unwrap();
    let up_task = tokio::spawn(async move {
        let _ = axum::serve(up_listener, upstream_app).await;
    });

    let client = DlnaClient::new();
    let loc = Url::parse(&format!("http://{local_addr}/description.xml")).unwrap();
    let mut dev = fetch_device_description(client.http(), &loc).await.unwrap();
    client.probe_capabilities(&mut dev).await.unwrap();

    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024 * 1024, false).unwrap();
    let proxy = Arc::new(
        LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap(),
    );
    let upstream =
        cast_core::WildStringClient::new(&format!("http://{up_addr}"), "cast_node_secret").unwrap();
    let controller =
        DlnaPlaybackController::new(client, proxy.clone(), cache, Some(upstream), None);
    let cast_devices = controller.update_devices(vec![dev]).await;
    let dev_id = cast_devices[0].id.clone();

    (controller, proxy, dev_id, mock_task, up_task)
}

#[tokio::test]
async fn xiaoai_pause_reporting_stopped_preserves_paused_state_and_resumes() {
    let renderer_state = Arc::new(Mutex::new(MockRendererState {
        next_uri_fails: true,
        next_uri_fault_code: Some("401".into()),
        pause_reports_stopped: true,
        transport_state: "STOPPED".into(),
        track_duration: Some("0:00:15".into()),
        rel_time: "0:00:00".into(),
        volume: 25,
        ..Default::default()
    }));
    let (controller, _proxy, dev_id, mock_task, up_task) =
        setup_mock_controller(renderer_state.clone()).await;

    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: dev_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "t1".into(),
                        title: "Track One".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(15_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(15_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();

    {
        let mut g = renderer_state.lock().unwrap();
        g.rel_time = "0:00:06".into();
    }
    let _ = controller.poll_states().await;

    // XiaoAi reports STOPPED and rel_time=0:00:00 right after Pause
    let paused = controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id.clone(),
            action: CommandAction::Pause,
        })
        .await
        .unwrap();
    assert!(matches!(
        paused[0],
        cast_core::NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Paused,
            ..
        }
    ));

    let updates = controller.poll_states().await;
    assert_eq!(updates.len(), 1);
    match &updates[0] {
        cast_core::NodeMessage::PlaybackStateUpdate {
            state,
            track_id,
            position_ms,
            ..
        } => {
            assert_eq!(*state, PlaybackState::Paused);
            assert_eq!(track_id.as_deref(), Some("t1"));
            assert_eq!(*position_ms, 6_000);
        }
        other => panic!("unexpected update {other:?}"),
    }

    // Resume transitions cleanly back to Playing
    let resumed = controller
        .execute_command(ServerCommand {
            command_id: 3,
            device_id: dev_id,
            action: CommandAction::Resume,
        })
        .await
        .unwrap();
    assert!(matches!(
        resumed[0],
        cast_core::NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing,
            ..
        }
    ));

    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn xiaoai_loop_wraparound_advances_queue_and_stops_after_last_track() {
    let renderer_state = Arc::new(Mutex::new(MockRendererState {
        next_uri_fails: true,
        next_uri_fault_code: Some("401".into()),
        transport_state: "STOPPED".into(),
        track_duration: Some("0:00:07".into()),
        rel_time: "0:00:00".into(),
        volume: 25,
        ..Default::default()
    }));
    let (controller, proxy, dev_id, mock_task, up_task) =
        setup_mock_controller(renderer_state.clone()).await;

    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: dev_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "t1".into(),
                        title: "Track One".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(7_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(5_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();

    // Advance to 6s then execute an explicit backward Seek to 1s: must stay on t1
    {
        renderer_state.lock().unwrap().rel_time = "0:00:06".into();
    }
    let _ = controller.poll_states().await;
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id,
            action: CommandAction::Seek { position_ms: 1_000 },
        })
        .await
        .unwrap();
    let after_seek = controller.poll_states().await;
    match &after_seek[0] {
        cast_core::NodeMessage::PlaybackStateUpdate {
            state,
            track_id,
            position_ms,
            ..
        } => {
            assert_eq!(*state, PlaybackState::Playing);
            assert_eq!(track_id.as_deref(), Some("t1"));
            assert_eq!(*position_ms, 1_000);
        }
        other => panic!("unexpected update {other:?}"),
    }

    // Track 1 reaches 5s then loops back to 0s while staying PLAYING -> auto-advance to t2
    {
        renderer_state.lock().unwrap().rel_time = "0:00:05".into();
    }
    let _ = controller.poll_states().await;
    {
        let mut g = renderer_state.lock().unwrap();
        g.rel_time = "0:00:00".into();
        g.track_duration = Some("0:00:00".into());
    }
    let advanced = controller.poll_states().await;
    match &advanced[0] {
        cast_core::NodeMessage::PlaybackStateUpdate {
            state, track_id, ..
        } => {
            assert_eq!(*state, PlaybackState::Playing);
            assert_eq!(track_id.as_deref(), Some("t2"));
        }
        other => panic!("unexpected update {other:?}"),
    }

    // Last track t2 (duration 5s) reaches 4s then loops to 0s -> must Stop and revoke tokens
    {
        let mut g = renderer_state.lock().unwrap();
        g.track_duration = Some("0:00:05".into());
        g.rel_time = "0:00:04".into();
    }
    let _ = controller.poll_states().await;
    {
        let mut g = renderer_state.lock().unwrap();
        g.rel_time = "0:00:00".into();
        g.track_duration = Some("0:00:00".into());
    }
    let stopped = controller.poll_states().await;
    match &stopped[0] {
        cast_core::NodeMessage::PlaybackStateUpdate {
            state, position_ms, ..
        } => {
            assert_eq!(*state, PlaybackState::Stopped);
            assert_eq!(*position_ms, 0);
        }
        other => panic!("unexpected update {other:?}"),
    }
    assert_eq!(proxy.active_sessions(), 0);
    let stop_calls = renderer_state
        .lock()
        .unwrap()
        .calls
        .iter()
        .filter(|(act, _)| act == "Stop")
        .count();
    assert!(stop_calls >= 1);

    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn set_next_uri_failure_is_cached_per_device() {
    let renderer_state = Arc::new(Mutex::new(MockRendererState {
        next_uri_fails: true,
        next_uri_fault_code: Some("401".into()),
        transport_state: "STOPPED".into(),
        track_duration: Some("0:03:00".into()),
        rel_time: "0:00:00".into(),
        volume: 25,
        ..Default::default()
    }));
    let (controller, _proxy, dev_id, mock_task, up_task) =
        setup_mock_controller(renderer_state.clone()).await;

    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: dev_id.clone(),
            action: CommandAction::PlayQueue {
                tracks: vec![
                    QueueTrack {
                        track_id: "t1".into(),
                        title: "One".into(),
                        artist: "A".into(),
                        album: "B".into(),
                        duration_ms: Some(180_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Two".into(),
                        artist: "A".into(),
                        album: "B".into(),
                        duration_ms: Some(180_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                    QueueTrack {
                        track_id: "t3".into(),
                        title: "Three".into(),
                        artist: "A".into(),
                        album: "B".into(),
                        duration_ms: Some(180_000),
                        mime_type: Some("audio/mpeg".into()),
                        cover_url: None,
                    },
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();

    // Advancing to t2 (with t3 next) must NOT retry SetNextAVTransportURI again
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id,
            action: CommandAction::Next,
        })
        .await
        .unwrap();

    let next_uri_calls = renderer_state
        .lock()
        .unwrap()
        .calls
        .iter()
        .filter(|(act, _)| act == "SetNextAVTransportURI")
        .count();
    assert_eq!(next_uri_calls, 1);

    mock_task.abort();
    up_task.abort();
}

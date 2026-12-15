use std::collections::{HashMap, VecDeque};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::{Arc, Mutex};

use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, Method, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::Router;
use tokio::net::TcpListener;
use url::Url;

use cast_core::{
    parse_range_header, BoundedAudioCache, ByteRange, CacheMode, CommandAction, LanProxy,
    NodeMessage, PlaybackState, QueueTrack, ServerCommand, WildStringClient,
};
use cast_dlna::{
    build_didl_lite, build_msearch_packet, escape_xml, fetch_device_description,
    format_upnp_duration, parse_device_description, parse_protocol_info_codecs,
    parse_soap_response, parse_ssdp_response, parse_upnp_duration, DidlMetadata, DlnaClient,
    DlnaDevice, DlnaError, DlnaPlaybackController, TransportState, ST_MEDIA_RENDERER,
};

#[derive(Default)]
struct MockRendererState {
    stall: Option<(
        &'static str,
        Arc<tokio::sync::Notify>,
        Arc<tokio::sync::Notify>,
    )>,
    timeout_action: Option<(&'static str, u64)>,
    next_uri_fails: bool,
    next_uri_fault_code: Option<String>,
    pause_reports_stopped: bool,
    reject_play_once: bool,
    reject_seeks: usize,
    ignore_seeks: usize,
    ready_probes: VecDeque<(u64, &'static str)>,
    position_reports: VecDeque<&'static str>,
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

    // Advance only after a real loopback request arrives. A globally paused
    // Tokio clock can expire reqwest's connect timeout before TCP connects.
    let skip = {
        let mut guard = state.lock().unwrap();
        if guard.timeout_action.is_some_and(|(name, _)| name == action) {
            guard.timeout_action.take()
        } else {
            None
        }
    };
    if let Some((_, millis)) = skip {
        tokio::time::pause();
        tokio::time::advance(tokio::time::Duration::from_millis(millis)).await;
        tokio::time::resume();
        return std::future::pending().await;
    }
    let stall = {
        let mut guard = state.lock().unwrap();
        if guard
            .stall
            .as_ref()
            .is_some_and(|(name, _, _)| *name == action)
        {
            guard.stall.take()
        } else {
            None
        }
    };
    if let Some((_, entered, resume)) = stall {
        entered.notify_one();
        resume.notified().await;
    }

    let probe = {
        let mut guard = state.lock().unwrap();
        guard.calls.push((action.clone(), body.clone()));
        if action == "GetTransportInfo" && guard.transport_state == "PLAYING" {
            guard.ready_probes.pop_front()
        } else {
            None
        }
    };
    if let Some((delay, response)) = probe.filter(|(delay, _)| *delay > 0) {
        tokio::time::pause();
        tokio::time::advance(tokio::time::Duration::from_millis(delay)).await;
        tokio::time::resume();
        if response == "TIMEOUT" {
            return std::future::pending().await;
        }
    }
    let mut guard = state.lock().unwrap();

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
        "Play" if std::mem::take(&mut guard.reject_play_once) => {
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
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
        "Seek" if guard.reject_seeks > 0 => {
            guard.reject_seeks -= 1;
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
        "Seek" => {
            if guard.ignore_seeks > 0 {
                guard.ignore_seeks -= 1;
            } else {
                guard.rel_time = xml_tag_text(&body, "Target").unwrap_or_default();
            }
            ("urn:schemas-upnp-org:service:AVTransport:1", String::new())
        }
        "GetTransportInfo" => {
            let state = match probe {
                Some((_, "ERROR")) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
                Some((_, state)) => state,
                None => &guard.transport_state,
            };
            (
                "urn:schemas-upnp-org:service:AVTransport:1",
                format!(
                    "<CurrentTransportState>{state}</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>"
                ),
            )
        }
        "GetPositionInfo" => {
            let position = guard.position_reports.pop_front().unwrap_or(&guard.rel_time);
            let dur = guard.track_duration.as_deref().unwrap_or("0:03:20");
            (
                "urn:schemas-upnp-org:service:AVTransport:1",
                format!(
                    "<Track>1</Track><TrackDuration>{}</TrackDuration><TrackMetaData></TrackMetaData><TrackURI>{}</TrackURI><RelTime>{}</RelTime>",
                    escape_xml(dur),
                    escape_xml(&guard.current_uri),
                    escape_xml(position)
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
fn version_two_services_are_discovered_and_non_renderers_are_ignored() {
    let base = Url::parse("http://192.168.8.66/description.xml").unwrap();
    let xml = r#"<root><device><serviceList>
      <service><serviceType>urn:schemas-upnp-org:service:AVTransport:2</serviceType><controlURL>/av</controlURL></service>
      <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:2</serviceType><controlURL>/rc</controlURL></service>
      <service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:2</serviceType><controlURL>/cm</controlURL></service>
    </serviceList></device></root>"#;
    let dev = parse_device_description(&base, xml).unwrap();
    assert_eq!(dev.av_transport_control_url.path(), "/av");
    assert_eq!(dev.rendering_control_url.unwrap().path(), "/rc");
    assert_eq!(dev.connection_manager_url.unwrap().path(), "/cm");
    assert!(matches!(
        parse_device_description(&base, &xml.replace("AVTransport", "AVTransportOther")),
        Err(DlnaError::InvalidDevice(_))
    ));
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
    assert_eq!(parse_upnp_duration("1:02:03.500"), Some(3_723_500));
    assert_eq!(parse_upnp_duration("1:02:03.5"), Some(3_723_500));
    assert_eq!(parse_upnp_duration("1:02:03.0019"), Some(3_723_001));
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
        DlnaPlaybackController::new(client.clone(), proxy.clone(), cache, Some(upstream));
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
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(90_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
                    },
                ],
                start_index: 0,
                position_ms: Some(15_000),
            },
        })
        .await
        .unwrap();
    assert_eq!(messages.len(), 1);
    controller.preload_next(&dev_id).await;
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

async fn start_mock_renderer(
    client: &DlnaClient,
    renderer_state: Arc<Mutex<MockRendererState>>,
) -> (DlnaDevice, tokio::task::JoinHandle<()>) {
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

    let loc = Url::parse(&format!("http://{local_addr}/description.xml")).unwrap();
    let mut dev = fetch_device_description(client.http(), &loc).await.unwrap();
    client.probe_capabilities(&mut dev).await.unwrap();
    (dev, mock_task)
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
    let client = DlnaClient::new();
    let (dev, mock_task) = start_mock_renderer(&client, renderer_state).await;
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

    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024 * 1024, false).unwrap();
    let proxy = Arc::new(
        LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap(),
    );
    let upstream =
        cast_core::WildStringClient::new(&format!("http://{up_addr}"), "cast_node_secret").unwrap();
    let controller = DlnaPlaybackController::new(client, proxy.clone(), cache, Some(upstream));
    let cast_devices = controller.update_devices(vec![dev]).await;
    let dev_id = cast_devices[0].id.clone();

    (controller, proxy, dev_id, mock_task, up_task)
}

async fn fixture_stream(
    Path(track): Path<String>,
    State(tracks): State<HashMap<&'static str, Bytes>>,
    method: Method,
    headers: HeaderMap,
) -> Response {
    assert_eq!(headers[header::AUTHORIZATION], "Bearer cast_node_secret");
    let Some(data) = tracks.get(track.as_str()) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let len = data.len();
    let mut response_headers = HeaderMap::new();
    response_headers.insert(header::CONTENT_TYPE, "audio/mpeg".parse().unwrap());
    response_headers.insert(header::ACCEPT_RANGES, "bytes".parse().unwrap());
    match headers
        .get(header::RANGE)
        .filter(|_| method == Method::GET)
        .map_or(ByteRange::All, |value| {
            parse_range_header(value.to_str().unwrap(), len as u64)
        }) {
        ByteRange::All => (StatusCode::OK, response_headers, data.clone()).into_response(),
        ByteRange::Partial { start, end } => {
            response_headers.insert(
                header::CONTENT_RANGE,
                format!("bytes {start}-{end}/{len}").parse().unwrap(),
            );
            (
                StatusCode::PARTIAL_CONTENT,
                response_headers,
                data.slice(start as usize..=end as usize),
            )
                .into_response()
        }
        ByteRange::Unsatisfiable => {
            response_headers.insert(
                header::CONTENT_RANGE,
                format!("bytes */{len}").parse().unwrap(),
            );
            (StatusCode::RANGE_NOT_SATISFIABLE, response_headers).into_response()
        }
    }
}

async fn fixture_controller(
    cache: &BoundedAudioCache,
    speakers: &[Arc<Mutex<MockRendererState>>],
    tracks: HashMap<&'static str, Bytes>,
) -> (DlnaPlaybackController, Arc<LanProxy>, Vec<String>) {
    let client = DlnaClient::new();
    let mut devices = Vec::new();
    for (index, state) in speakers.iter().enumerate() {
        let (mut speaker, _) = start_mock_renderer(&client, state.clone()).await;
        speaker.udn = format!("uuid:fixture-speaker-{index}");
        devices.push(speaker);
    }
    let upstream_app = Router::new()
        .route("/api/v1/tracks/{track}/stream", get(fixture_stream))
        .route(
            "/api/v1/books/a_b/audiobook/files/{track}/stream",
            get(fixture_stream),
        )
        .route(
            "/api/v1/books/a_b/cover",
            get(|headers: HeaderMap| async move {
                assert_eq!(headers[header::AUTHORIZATION], "Bearer cast_node_secret");
                ([(header::CONTENT_TYPE, "image/jpeg")], "book art")
            }),
        )
        .route(
            "/api/v1/podcasts/episodes/{track}/stream",
            get(fixture_stream),
        )
        .route(
            "/api/v1/podcasts/show/cover",
            get(|headers: HeaderMap| async move {
                assert_eq!(headers[header::AUTHORIZATION], "Bearer cast_node_secret");
                ([(header::CONTENT_TYPE, "image/jpeg")], "artwork")
            }),
        )
        .with_state(tracks);
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, upstream_app).await.unwrap() });

    let proxy = Arc::new(
        LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap(),
    );
    let upstream = WildStringClient::new(&format!("http://{addr}"), "cast_node_secret").unwrap();
    let controller =
        DlnaPlaybackController::new(client, proxy.clone(), cache.clone(), Some(upstream));
    let ids = controller
        .update_devices(devices)
        .await
        .into_iter()
        .map(|device| device.id)
        .collect();
    (controller, proxy, ids)
}

fn play_fixture_tracks(ids: &[&str]) -> CommandAction {
    CommandAction::PlayQueue {
        tracks: ids
            .iter()
            .map(|&id| QueueTrack {
                track_id: id.into(),
                title: id.into(),
                artist: "Artist".into(),
                album: "Album".into(),
                duration_ms: Some(15_000),
                mime_type: None,
                ..QueueTrack::default()
            })
            .collect(),
        start_index: 0,
        position_ms: None,
    }
}

async fn fixture_command(
    controller: &DlnaPlaybackController,
    device_id: &str,
    action: CommandAction,
) {
    controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: device_id.to_string(),
            action,
        })
        .await
        .unwrap();
    controller.preload_next(device_id).await;
}

async fn assert_fixture_audio(http: &reqwest::Client, url: &str, expected: &[u8]) {
    let response = http.get(url).send().await.unwrap();
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(response.bytes().await.unwrap().as_ref(), expected);
}

#[tokio::test]
async fn shared_track_survives_speaker_replay_selection_of_preload_and_stop() {
    for mode in [CacheMode::Memory, CacheMode::TempDir] {
        let temp = tempfile::tempdir().unwrap();
        let cache = BoundedAudioCache::new(mode, temp.path(), 12, false).unwrap();
        let room = Arc::new(Mutex::new(MockRendererState::default()));
        let kitchen = Arc::new(Mutex::new(MockRendererState::default()));
        let (controller, proxy, devices) = fixture_controller(
            &cache,
            &[room.clone(), kitchen.clone()],
            HashMap::from([
                ("first", Bytes::from_static(b"first!")),
                ("next", Bytes::from_static(b"second")),
            ]),
        )
        .await;
        let http = reqwest::Client::new();

        fixture_command(
            &controller,
            &devices[0],
            play_fixture_tracks(&["first", "next"]),
        )
        .await;
        fixture_command(&controller, &devices[1], play_fixture_tracks(&["first"])).await;
        let kitchen_url = kitchen.lock().unwrap().current_uri.clone();
        let first_room_url = room.lock().unwrap().current_uri.clone();
        assert_ne!(first_room_url, kitchen_url);
        assert_eq!(cache.current_bytes(), 12);
        assert_fixture_audio(&http, &first_room_url, b"first!").await;
        assert_fixture_audio(&http, &kitchen_url, b"first!").await;

        fixture_command(
            &controller,
            &devices[0],
            play_fixture_tracks(&["first", "next"]),
        )
        .await;
        let (replay_url, preloaded_url) = {
            let speaker = room.lock().unwrap();
            (speaker.current_uri.clone(), speaker.next_uri.clone())
        };
        assert_fixture_audio(&http, &replay_url, b"first!").await;
        assert_fixture_audio(&http, &preloaded_url, b"second").await;
        assert_fixture_audio(&http, &kitchen_url, b"first!").await;

        fixture_command(&controller, &devices[0], CommandAction::Next).await;
        let selected_url = room.lock().unwrap().current_uri.clone();
        assert_fixture_audio(&http, &selected_url, b"second").await;
        assert_fixture_audio(&http, &kitchen_url, b"first!").await;

        // Give both speakers a lease on the same track again before stopping one.
        fixture_command(&controller, &devices[0], play_fixture_tracks(&["first"])).await;
        let room_url = room.lock().unwrap().current_uri.clone();
        fixture_command(&controller, &devices[1], CommandAction::Stop).await;
        assert_eq!(
            http.get(kitchen_url).send().await.unwrap().status(),
            StatusCode::NOT_FOUND
        );
        assert_fixture_audio(&http, &room_url, b"first!").await;
        assert_eq!(cache.current_bytes(), 6);
        fixture_command(&controller, &devices[0], CommandAction::Stop).await;
        assert_eq!(proxy.active_sessions(), 0);
        assert_eq!(cache.current_bytes(), 0);
    }
}

#[tokio::test]
async fn cache_pressure_preserves_playing_track_and_promotes_preloaded_url() {
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 8, false).unwrap();
    let renderer = Arc::new(Mutex::new(MockRendererState::default()));
    let (controller, proxy, devices) = fixture_controller(
        &cache,
        std::slice::from_ref(&renderer),
        HashMap::from([
            ("first", Bytes::from_static(b"first!")),
            ("next", Bytes::from_static(b"second")),
        ]),
    )
    .await;
    let http = reqwest::Client::new();
    fixture_command(
        &controller,
        &devices[0],
        play_fixture_tracks(&["first", "next"]),
    )
    .await;
    let (current_url, next_url) = {
        let mut speaker = renderer.lock().unwrap();
        let current_url = speaker.current_uri.clone();
        let next_url = speaker.next_uri.clone();
        speaker.current_uri.clone_from(&next_url);
        (current_url, next_url)
    };
    assert_eq!(cache.current_bytes(), 6);
    assert_eq!(proxy.active_sessions(), 2);
    assert_fixture_audio(&http, &current_url, b"first!").await;
    assert_fixture_audio(&http, &next_url, b"second").await;

    let updates = controller.poll_states().await;
    assert!(matches!(
        updates.as_slice(),
        [NodeMessage::PlaybackStateUpdate { track_id: Some(id), state: PlaybackState::Playing, .. }]
            if id == "next"
    ));
    assert_eq!(cache.current_bytes(), 0);
    assert_eq!(proxy.active_sessions(), 1);
    assert_eq!(
        http.get(current_url).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
    assert_fixture_audio(&http, &next_url, b"second").await;

    renderer.lock().unwrap().transport_state = "STOPPED".into();
    controller.poll_states().await;
    assert_eq!(proxy.active_sessions(), 0);
    assert_eq!(
        http.get(next_url).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn podcast_waits_for_explicit_next_on_stop_or_wraparound() {
    for transport in ["STOPPED", "NO_MEDIA_PRESENT", "PLAYING"] {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([
                ("a", Bytes::from_static(b"one")),
                ("b", Bytes::from_static(b"two")),
            ]),
        )
        .await;
        fixture_command(
            &controller,
            &ids[0],
            play_fixture_tracks(&["podcast_ep_a", "podcast_ep_b"]),
        )
        .await;
        assert_eq!(proxy.active_sessions(), 1);
        {
            let mut state = speaker.lock().unwrap();
            assert!(state.next_uri.is_empty());
            state.rel_time = "0:29:59".into();
            state.track_duration = Some("0:30:00".into());
        }
        controller.poll_states().await;
        {
            let mut state = speaker.lock().unwrap();
            state.transport_state = transport.into();
            state.rel_time = "0:00:00".into();
            state.track_duration = Some("0:00:00".into());
        }
        let updates = controller.poll_states().await;
        assert!(
            matches!(updates.as_slice(), [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped, track_id: Some(id), queue_index: None,
            position_ms: 1_800_000, stop_reason: Some(reason), ..
        }] if id == "podcast_ep_a" && reason == "ended")
        );
        assert_eq!(proxy.active_sessions(), 0);
        assert!(controller.poll_states().await.is_empty());
        let next = controller
            .execute_command(ServerCommand {
                command_id: 2,
                device_id: ids[0].clone(),
                action: CommandAction::Next,
            })
            .await
            .unwrap();
        assert!(
            matches!(next.as_slice(), [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing, track_id: Some(id), queue_index: Some(1),
            stop_reason: None, ..
        }] if id == "podcast_ep_b")
        );
    }
}

#[tokio::test]
async fn early_renderer_stop_does_not_complete_a_podcast() {
    let speaker = Arc::new(Mutex::new(MockRendererState::default()));
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let (controller, _, ids) = fixture_controller(
        &cache,
        std::slice::from_ref(&speaker),
        HashMap::from([("a", Bytes::from_static(b"one"))]),
    )
    .await;
    fixture_command(&controller, &ids[0], play_fixture_tracks(&["podcast_ep_a"])).await;
    speaker.lock().unwrap().rel_time = "0:01:00".into();
    controller.poll_states().await;
    {
        let mut state = speaker.lock().unwrap();
        state.transport_state = "STOPPED".into();
        state.rel_time = "0:00:00".into();
    }
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Stopped,
            stop_reason: None,
            position_ms: 60_000,
            ..
        }]
    ));
}

#[tokio::test]
async fn podcast_uses_node_auth_and_only_advertises_proxy_urls() {
    let speaker = Arc::new(Mutex::new(MockRendererState::default()));
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1, false).unwrap();
    let (controller, _proxy, ids) = fixture_controller(
        &cache,
        std::slice::from_ref(&speaker),
        HashMap::from([("episode", Bytes::from_static(b"0123456789"))]),
    )
    .await;
    let mut action = play_fixture_tracks(&["podcast_ep_episode"]);
    if let CommandAction::PlayQueue { tracks, .. } = &mut action {
        tracks[0].cover_url = Some("/api/v1/podcasts/show/cover".into());
    }
    fixture_command(&controller, &ids[0], action).await;
    let (url, cover) = {
        let state = speaker.lock().unwrap();
        let (_, body) = state
            .calls
            .iter()
            .find(|(name, _)| name == "SetAVTransportURI")
            .unwrap();
        assert!(!body.contains("cast_node_secret") && !body.contains("/api/v1/"));
        let didl = xml_tag_text(body, "CurrentURIMetaData").unwrap();
        (
            state.current_uri.clone(),
            xml_tag_text(&didl, "albumArtURI").unwrap(),
        )
    };
    let http = reqwest::Client::new();
    assert_fixture_audio(&http, &cover, b"artwork").await;
    for method in [Method::HEAD, Method::GET] {
        let response = http
            .request(method.clone(), &url)
            .header(header::RANGE, "bytes=2-5")
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(response.headers()[header::CONTENT_RANGE], "bytes 2-5/10");
        assert_eq!(
            response.bytes().await.unwrap(),
            if method == Method::HEAD { "" } else { "2345" }
        );
    }
}

#[tokio::test]
async fn track_over_64_mib_streams_with_ranges_and_preserves_cached_playback() {
    const CACHE_LIMIT: usize = 64 * 1024 * 1024;
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", CACHE_LIMIT, false).unwrap();
    let room = Arc::new(Mutex::new(MockRendererState::default()));
    let kitchen = Arc::new(Mutex::new(MockRendererState::default()));
    let mut large = vec![b'x'; CACHE_LIMIT + 3];
    large[CACHE_LIMIT..].copy_from_slice(b"end");
    let (controller, proxy, devices) = fixture_controller(
        &cache,
        &[room.clone(), kitchen.clone()],
        HashMap::from([
            ("small", Bytes::from_static(b"first!")),
            ("large", Bytes::from(large)),
        ]),
    )
    .await;
    fixture_command(&controller, &devices[0], play_fixture_tracks(&["small"])).await;
    fixture_command(&controller, &devices[1], play_fixture_tracks(&["large"])).await;
    let small_url = room.lock().unwrap().current_uri.clone();
    let large_url = kitchen.lock().unwrap().current_uri.clone();
    let http = reqwest::Client::new();
    let head = http.head(&large_url).send().await.unwrap();
    assert_eq!(head.status(), StatusCode::OK);
    assert_eq!(
        head.headers()[header::CONTENT_LENGTH],
        (CACHE_LIMIT + 3).to_string()
    );
    assert_eq!(head.headers()[header::ACCEPT_RANGES], "bytes");
    assert!(head.bytes().await.unwrap().is_empty());
    let ranged_head = http
        .head(&large_url)
        .header(header::RANGE, "bytes=-3")
        .send()
        .await
        .unwrap();
    assert_eq!(ranged_head.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(ranged_head.headers()[header::CONTENT_LENGTH], "3");
    assert!(ranged_head.bytes().await.unwrap().is_empty());
    let tail = http
        .get(&large_url)
        .header(header::RANGE, "bytes=-3")
        .bearer_auth("renderer-token")
        .send()
        .await
        .unwrap();
    assert_eq!(tail.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(tail.headers()["transferMode.dlna.org"], "Streaming");
    assert_eq!(
        tail.headers()[header::CONTENT_RANGE],
        format!(
            "bytes {CACHE_LIMIT}-{}/{}",
            CACHE_LIMIT + 2,
            CACHE_LIMIT + 3
        )
    );
    assert_eq!(tail.bytes().await.unwrap().as_ref(), b"end");
    let invalid = http
        .get(&large_url)
        .header(header::RANGE, format!("bytes={}-", CACHE_LIMIT + 3))
        .send()
        .await
        .unwrap();
    assert_eq!(invalid.status(), StatusCode::RANGE_NOT_SATISFIABLE);
    assert_eq!(
        invalid.headers()[header::CONTENT_RANGE],
        format!("bytes */{}", CACHE_LIMIT + 3)
    );
    let mut full = http.get(&large_url).send().await.unwrap();
    assert_eq!(full.status(), StatusCode::OK);
    let mut received = 0;
    while let Some(chunk) = full.chunk().await.unwrap() {
        received += chunk.len();
        assert_eq!(cache.current_bytes(), 6);
    }
    assert_eq!(received, CACHE_LIMIT + 3);
    assert_fixture_audio(&http, &small_url, b"first!").await;
    fixture_command(&controller, &devices[1], CommandAction::Stop).await;
    assert_eq!(
        http.get(large_url).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
    assert_eq!(proxy.active_sessions(), 1);
    assert_fixture_audio(&http, &small_url, b"first!").await;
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
        muted: true,
        ..Default::default()
    }));
    let (controller, _proxy, dev_id, mock_task, up_task) =
        setup_mock_controller(renderer_state.clone()).await;

    let initial = controller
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
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(15_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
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
        assert!(matches!(
            initial.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                volume: Some(25),
                muted: Some(true),
                ..
            }]
        ));
        for action in ["GetVolume", "GetMute"] {
            assert_eq!(g.calls.iter().filter(|(name, _)| name == action).count(), 1);
        }
        g.rel_time = "0:00:06".into();
    }
    let _ = controller.poll_states().await;

    let current_uri = renderer_state.lock().unwrap().current_uri.clone();
    let entered = Arc::new(tokio::sync::Notify::new());
    let finish_poll = Arc::new(tokio::sync::Notify::new());
    renderer_state.lock().unwrap().stall =
        Some(("GetPositionInfo", entered.clone(), finish_poll.clone()));
    let stale_poll = tokio::spawn({
        let controller = controller.clone();
        async move { controller.poll_states().await }
    });
    tokio::time::timeout(std::time::Duration::from_secs(2), entered.notified())
        .await
        .expect("poll read PLAYING and began reading position");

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

    finish_poll.notify_one();
    assert!(stale_poll.await.unwrap().is_empty());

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

    assert_eq!(renderer_state.lock().unwrap().current_uri, current_uri);
    assert_eq!(
        DlnaClient::new()
            .http()
            .get(&current_uri)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::OK
    );

    renderer_state.lock().unwrap().calls.clear();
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
            position_ms: 6_000,
            queue_index: Some(0),
            ..
        }
    ));

    let speaker = renderer_state.lock().unwrap();
    assert_eq!(
        speaker
            .calls
            .iter()
            .map(|(name, _)| name.as_str())
            .collect::<Vec<_>>(),
        [
            "SetAVTransportURI",
            "Play",
            "GetTransportInfo",
            "Seek",
            "GetPositionInfo"
        ]
    );
    assert_eq!(speaker.rel_time, "0:00:06");
    assert_eq!(speaker.current_uri, current_uri);
    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn pause_samples_before_pause_and_transient_zero_does_not_clear_position() {
    let speaker = Arc::new(Mutex::new(MockRendererState::default()));
    let (controller, proxy, id, mock_task, up_task) = setup_mock_controller(speaker.clone()).await;
    fixture_command(&controller, &id, play_fixture_tracks(&["a"])).await;
    {
        let mut state = speaker.lock().unwrap();
        state.calls.clear();
        state.rel_time = "0:00:06".into();
    }
    fixture_command(&controller, &id, CommandAction::Pause).await;
    {
        let state = speaker.lock().unwrap();
        assert_eq!(
            state
                .calls
                .iter()
                .map(|(act, _)| act.as_str())
                .collect::<Vec<_>>(),
            ["GetPositionInfo", "Pause"]
        );
    }
    for transport in [
        "PAUSED_PLAYBACK",
        "TRANSITIONING",
        "STOPPED",
        "NO_MEDIA_PRESENT",
    ] {
        {
            let mut state = speaker.lock().unwrap();
            state.transport_state = transport.into();
            state.rel_time = "0:00:00".into();
        }
        assert!(matches!(
            controller.poll_states().await.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Paused,
                position_ms: 6_000,
                stop_reason: None,
                ..
            }]
        ));
        assert_eq!(proxy.active_sessions(), 1);
    }
    fixture_command(&controller, &id, CommandAction::Resume).await;
    {
        let mut state = speaker.lock().unwrap();
        state.transport_state = "TRANSITIONING".into();
        state.rel_time = "0:00:00".into();
    }
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Buffering,
            position_ms: 6_000,
            ..
        }]
    ));
    for timeout in [None, Some(("GetPositionInfo", 751))] {
        speaker.lock().unwrap().timeout_action = timeout;
        let report = controller
            .execute_command(ServerCommand {
                command_id: 2,
                device_id: id.clone(),
                action: CommandAction::Pause,
            })
            .await
            .unwrap();
        assert!(matches!(
            report.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Paused,
                position_ms: 6_000,
                ..
            }]
        ));
    }
    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn initial_seek_waits_for_playing_and_retries_rejected_or_ignored_seek_once() {
    for (reject_seeks, ignore_seeks) in [(1, 0), (0, 1), (0, 2)] {
        let speaker = Arc::new(Mutex::new(MockRendererState {
            reject_seeks,
            ignore_seeks,
            ready_probes: [(0, "TRANSITIONING"); 2].into(),
            rel_time: "0:00:00".into(),
            ..Default::default()
        }));
        let (controller, proxy, id, mock_task, up_task) =
            setup_mock_controller(speaker.clone()).await;
        speaker.lock().unwrap().calls.clear();
        let mut action = play_fixture_tracks(&["a"]);
        if let CommandAction::PlayQueue { position_ms, .. } = &mut action {
            *position_ms = Some(3_000);
        }
        let report = controller
            .execute_command(ServerCommand {
                device_id: id,
                command_id: 1,
                action,
            })
            .await
            .unwrap();
        let NodeMessage::PlaybackStateUpdate {
            error,
            position_ms,
            state,
            ..
        } = &report[0]
        else {
            unreachable!()
        };
        assert_eq!(*state, PlaybackState::Playing);
        assert_eq!(proxy.active_sessions(), 1);
        if ignore_seeks == 2 {
            assert_eq!(*position_ms, 0);
            assert_eq!(error.as_deref(), Some("dlna_initial_seek_failed"));
        } else {
            assert_eq!(*position_ms, 3_000);
            assert_eq!(*error, None);
        }
        let state = speaker.lock().unwrap();
        let actions: Vec<_> = state
            .calls
            .iter()
            .map(|(act, _)| act.as_str())
            .filter(|act| !matches!(*act, "GetVolume" | "GetMute"))
            .collect();
        let mut expected = vec![
            "SetAVTransportURI",
            "Play",
            "GetTransportInfo",
            "GetTransportInfo",
            "GetTransportInfo",
            "Seek",
        ];
        if reject_seeks == 0 {
            expected.push("GetPositionInfo");
        }
        expected.extend(["GetTransportInfo", "Seek", "GetPositionInfo"]);
        assert_eq!(actions, expected);
        mock_task.abort();
        up_task.abort();
    }
}

#[tokio::test]
async fn podcast_seek_waits_for_the_bookmark_and_does_not_accept_progress_from_zero() {
    for (renderer, seeks, expected_error) in [
        (
            MockRendererState {
                ignore_seeks: 2,
                position_reports: ["0:00:02", "0:00:03"].into(),
                rel_time: "0:00:04".into(),
                ..Default::default()
            },
            2,
            Some("dlna_initial_seek_failed"),
        ),
        (
            MockRendererState {
                position_reports: ["0:00:00", "0:00:01", "0:00:02", "0:00:14"].into(),
                ..Default::default()
            },
            1,
            None,
        ),
        (
            MockRendererState {
                reject_seeks: 2,
                ..Default::default()
            },
            2,
            Some("dlna_initial_seek_failed"),
        ),
        (
            MockRendererState {
                position_reports: ["NOT_IMPLEMENTED"].into(),
                ..Default::default()
            },
            1,
            None,
        ),
        (
            MockRendererState {
                timeout_action: Some(("GetPositionInfo", 9_001)),
                ..Default::default()
            },
            1,
            Some("dlna_initial_seek_timeout"),
        ),
    ] {
        let speaker = Arc::new(Mutex::new(renderer));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([("a", Bytes::from_static(b"episode"))]),
        )
        .await;
        let mut action = play_fixture_tracks(&["podcast_ep_a"]);
        if let CommandAction::PlayQueue { position_ms, .. } = &mut action {
            *position_ms = Some(13_450);
        }
        let report = controller
            .execute_command(ServerCommand {
                command_id: 1,
                device_id: ids[0].clone(),
                action,
            })
            .await
            .unwrap();
        let NodeMessage::PlaybackStateUpdate {
            state,
            position_ms,
            error,
            ..
        } = &report[0]
        else {
            unreachable!()
        };
        assert_eq!(*state, PlaybackState::Playing);
        assert_eq!(error.as_deref(), expected_error);
        assert_eq!(
            *position_ms,
            if expected_error.is_some() { 0 } else { 13_450 }
        );
        assert_eq!(proxy.active_sessions(), 1);
        let state = speaker.lock().unwrap();
        assert!(state.position_reports.is_empty());
        assert_eq!(
            state
                .calls
                .iter()
                .filter(|(name, _)| name == "Seek")
                .count(),
            seeks
        );
    }
}

#[tokio::test]
async fn initial_seek_uses_independent_best_effort_ready_windows() {
    // Leave less than one poll interval in each readiness window. The
    // renderer can handle Seek even while it keeps reporting TRANSITIONING.
    for (probes, ignore_seeks, reject_seeks) in [
        (vec![(2_450, "TRANSITIONING")], 0, 0),
        (vec![(2_450, "TRANSITIONING"), (950, "TRANSITIONING")], 1, 0),
        (vec![(2_450, "TRANSITIONING"), (0, "PLAYING")], 0, 1),
        (vec![(2_501, "TIMEOUT")], 0, 0),
        (vec![(0, "UNKNOWN")], 0, 0),
        (vec![(0, "ERROR")], 0, 0),
    ] {
        let speaker = Arc::new(Mutex::new(MockRendererState {
            ready_probes: probes.into(),
            ignore_seeks,
            reject_seeks,
            rel_time: "0:00:00".into(),
            ..Default::default()
        }));
        let (controller, proxy, id, mock_task, up_task) =
            setup_mock_controller(speaker.clone()).await;
        let mut action = play_fixture_tracks(&["a"]);
        if let CommandAction::PlayQueue { position_ms, .. } = &mut action {
            *position_ms = Some(7_000);
        }
        let report = controller
            .execute_command(ServerCommand {
                command_id: 1,
                device_id: id,
                action,
            })
            .await
            .unwrap();
        assert!(
            matches!(
                report.as_slice(),
                [NodeMessage::PlaybackStateUpdate {
                    state: PlaybackState::Playing,
                    position_ms: 7_000,
                    error: None,
                    ..
                }]
            ),
            "{report:?}"
        );
        assert_eq!(proxy.active_sessions(), 1);
        let state = speaker.lock().unwrap();
        assert_eq!(state.rel_time, "0:00:07");
        let actions: Vec<_> = state
            .calls
            .iter()
            .map(|(act, _)| act.as_str())
            .filter(|act| matches!(*act, "GetTransportInfo" | "Seek" | "GetPositionInfo"))
            .collect();
        let mut expected = vec![];
        if ignore_seeks + reject_seeks > 0 {
            expected.extend(["GetTransportInfo", "Seek"]);
            if ignore_seeks > 0 {
                expected.push("GetPositionInfo");
            }
        }
        expected.extend(["GetTransportInfo", "Seek", "GetPositionInfo"]);
        assert_eq!(actions, expected);
        mock_task.abort();
        up_task.abort();
    }
}

#[tokio::test]
async fn expired_or_superseded_start_never_seeks() {
    for superseded in [false, true] {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let (controller, proxy, id, mock_task, up_task) =
            setup_mock_controller(speaker.clone()).await;
        let entered = Arc::new(tokio::sync::Notify::new());
        let release = Arc::new(tokio::sync::Notify::new());
        if superseded {
            speaker.lock().unwrap().stall =
                Some(("GetTransportInfo", entered.clone(), release.clone()));
        } else {
            speaker.lock().unwrap().timeout_action = Some(("GetTransportInfo", 9_001));
        }
        let mut action = play_fixture_tracks(&["a"]);
        if let CommandAction::PlayQueue { position_ms, .. } = &mut action {
            *position_ms = Some(7_000);
        }
        let start = tokio::spawn({
            let controller = controller.clone();
            async move {
                controller
                    .execute_command(ServerCommand {
                        device_id: id,
                        command_id: 1,
                        action,
                    })
                    .await
            }
        });
        if superseded {
            tokio::time::timeout(tokio::time::Duration::from_secs(2), entered.notified())
                .await
                .unwrap();
            for _ in 0..3 {
                controller.update_devices(Vec::new()).await;
            }
            release.notify_one();
            assert_eq!(start.await.unwrap().unwrap_err(), "dlna_command_superseded");
            assert_eq!(proxy.active_sessions(), 0);
        } else {
            assert!(
                matches!(start.await.unwrap().unwrap().as_slice(), [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Playing, position_ms: 0, error: Some(e), ..
            }] if e == "dlna_initial_seek_timeout")
            );
            assert_eq!(proxy.active_sessions(), 1);
        }
        assert!(speaker
            .lock()
            .unwrap()
            .calls
            .iter()
            .all(|(act, _)| act != "Seek"));
        mock_task.abort();
        up_task.abort();
    }
}

#[tokio::test]
async fn resume_handles_play_rejection_timeout_and_lost_media() {
    for scenario in [
        "paused",
        "rejected",
        "timeout",
        "no_media",
        "stopped",
        "quick_stop",
        "probe_timeout",
        "position_timeout",
        "unknown_position",
        "reset",
    ] {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let (controller, _proxy, id, mock_task, up_task) =
            setup_mock_controller(speaker.clone()).await;
        fixture_command(&controller, &id, play_fixture_tracks(&["a", "b"])).await;
        fixture_command(&controller, &id, CommandAction::Next).await;
        fixture_command(&controller, &id, CommandAction::Seek { position_ms: 4000 }).await;
        let pause = if scenario == "stopped" {
            CommandAction::Stop
        } else {
            CommandAction::Pause
        };
        fixture_command(&controller, &id, pause).await;
        if scenario == "no_media" {
            let mut state = speaker.lock().unwrap();
            state.transport_state = "NO_MEDIA_PRESENT".into();
            state.rel_time = "0:00:00".into();
        }
        if scenario != "quick_stop" {
            controller.poll_states().await;
        }
        {
            let mut state = speaker.lock().unwrap();
            state.calls.clear();
            if scenario == "quick_stop" {
                state.transport_state = "STOPPED".into();
                state.rel_time = "0:00:00".into();
                state.ready_probes = [(0, "TRANSITIONING"); 2].into();
            }
            if scenario == "probe_timeout" {
                state.timeout_action = Some(("GetTransportInfo", 1_001));
            }
            if scenario == "position_timeout" {
                state.timeout_action = Some(("GetPositionInfo", 751));
            }
            if scenario == "unknown_position" {
                state.ready_probes.push_back((0, "ERROR"));
                state.rel_time = "NOT_IMPLEMENTED".into();
            }
            if scenario == "reset" {
                state.ready_probes.push_back((0, "UNKNOWN"));
                state.rel_time = "0:00:02".into();
                state.ignore_seeks = 1;
            }
            state.reject_play_once = scenario == "rejected";
            if scenario == "timeout" {
                state.timeout_action = Some(("Play", 3_001));
            }
        }
        let report = controller
            .execute_command(ServerCommand {
                device_id: id,
                action: CommandAction::Resume,
                command_id: 2,
            })
            .await
            .unwrap();
        assert!(
            matches!(report.as_slice(), [NodeMessage::PlaybackStateUpdate {
            position_ms, queue_index: Some(1), state: PlaybackState::Playing, error: None, ..
        }] if *position_ms == if scenario == "stopped" { 0 } else { 4000 })
        );
        let state = speaker.lock().unwrap();
        let actions: Vec<_> = state.calls.iter().map(|(name, _)| name.as_str()).collect();
        let reload = [
            "SetAVTransportURI",
            "Play",
            "GetTransportInfo",
            "Seek",
            "GetPositionInfo",
        ];
        match scenario {
            "stopped" => assert_eq!(actions, ["SetAVTransportURI", "Play"]),
            "paused" | "unknown_position" => assert_eq!(
                actions,
                [
                    "GetTransportInfo",
                    "Play",
                    "GetTransportInfo",
                    "GetPositionInfo"
                ]
            ),
            "rejected" => assert_eq!(
                actions,
                [&["GetTransportInfo", "Play"][..], &reload].concat()
            ),
            "timeout" => assert_eq!(actions, [&["GetTransportInfo"][..], &reload].concat()),
            "probe_timeout" => assert_eq!(actions, ["Play", "GetTransportInfo", "GetPositionInfo"]),
            "position_timeout" => {
                assert_eq!(actions, ["GetTransportInfo", "Play", "GetTransportInfo"])
            }
            "quick_stop" => assert_eq!(
                actions,
                [
                    "GetTransportInfo",
                    "SetAVTransportURI",
                    "Play",
                    "GetTransportInfo",
                    "GetTransportInfo",
                    "GetTransportInfo",
                    "Seek",
                    "GetPositionInfo"
                ]
            ),
            "reset" => {
                assert_eq!(
                    actions,
                    [
                        "GetTransportInfo",
                        "Play",
                        "GetTransportInfo",
                        "GetPositionInfo",
                        "Seek",
                        "GetPositionInfo",
                        "GetTransportInfo",
                        "Seek",
                        "GetPositionInfo"
                    ]
                );
                assert_eq!(state.rel_time, "0:00:04");
            }
            _ => assert_eq!(actions, reload),
        }
        mock_task.abort();
        up_task.abort();
    }
}

#[tokio::test]
async fn resume_seek_errors_report_partial_success_and_keep_the_stream() {
    use tokio::time::{Duration, Instant};

    let speaker = Arc::new(Mutex::new(MockRendererState {
        pause_reports_stopped: true,
        ..Default::default()
    }));
    let (controller, proxy, id, mock_task, up_task) = setup_mock_controller(speaker.clone()).await;
    fixture_command(&controller, &id, play_fixture_tracks(&["a"])).await;
    for expected in ["dlna_initial_seek_failed", "dlna_initial_seek_timeout"] {
        fixture_command(&controller, &id, CommandAction::Seek { position_ms: 4_000 }).await;
        fixture_command(&controller, &id, CommandAction::Pause).await;
        controller.poll_states().await;
        if expected == "dlna_initial_seek_failed" {
            speaker.lock().unwrap().reject_seeks = 2;
        } else {
            speaker.lock().unwrap().timeout_action = Some(("Seek", 1_001));
        }
        let reports = controller
            .execute_command_until(
                ServerCommand {
                    command_id: 2,
                    device_id: id.clone(),
                    action: CommandAction::Resume,
                },
                Instant::now() + Duration::from_secs(1),
            )
            .await
            .unwrap();
        assert!(matches!(
            reports.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Playing,
                error: Some(error),
                queue_index: Some(0),
                position_ms: 0,
                ..
            }] if error == expected
        ));
        assert_eq!(proxy.active_sessions(), 1);
    }
    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn stalled_volume_does_not_block_play_or_discard_mute() {
    let release = Arc::new(tokio::sync::Notify::new());
    let speaker = Arc::new(Mutex::new(MockRendererState {
        muted: true,
        ..Default::default()
    }));
    let (controller, _proxy, id, mock_task, up_task) = setup_mock_controller(speaker.clone()).await;
    speaker.lock().unwrap().stall = Some(("GetVolume", Arc::default(), release.clone()));
    let result = controller
        .execute_command(ServerCommand {
            command_id: 1,
            device_id: id,
            action: play_fixture_tracks(&["t"]),
        })
        .await
        .unwrap();
    assert!(matches!(
        result.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing,
            volume: None,
            muted: Some(true),
            ..
        }]
    ));
    release.notify_one();
    mock_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn initial_seek_invalidates_a_poll_that_sampled_position_zero() {
    use tokio::sync::Notify;
    use tokio::time::{timeout, Duration};

    let seek_entered = Arc::new(Notify::new());
    let finish_seek = Arc::new(Notify::new());
    let renderer = Arc::new(Mutex::new(MockRendererState {
        stall: Some(("Seek", seek_entered.clone(), finish_seek.clone())),
        track_duration: Some("0:00:15".into()),
        rel_time: "0:00:00".into(),
        ..Default::default()
    }));
    let (controller, _, device_id, renderer_task, upstream_task) =
        setup_mock_controller(renderer.clone()).await;
    let CommandAction::PlayQueue { tracks, .. } = play_fixture_tracks(&["a", "b"]) else {
        unreachable!();
    };
    let startup = tokio::spawn({
        let controller = controller.clone();
        async move {
            controller
                .execute_command(ServerCommand {
                    command_id: 1,
                    device_id,
                    action: CommandAction::PlayQueue {
                        tracks,
                        start_index: 0,
                        position_ms: Some(14_000),
                    },
                })
                .await
                .unwrap()
        }
    });
    timeout(Duration::from_secs(2), seek_entered.notified())
        .await
        .unwrap();

    // Stall after the poll has sampled PLAYING at zero, before it commits.
    let poll_sampled = Arc::new(Notify::new());
    let finish_poll = Arc::new(Notify::new());
    renderer.lock().unwrap().stall = Some(("GetVolume", poll_sampled.clone(), finish_poll.clone()));
    let poll = tokio::spawn({
        let controller = controller.clone();
        async move { controller.poll_states().await }
    });
    timeout(Duration::from_secs(2), poll_sampled.notified())
        .await
        .unwrap();
    finish_seek.notify_one();
    let started = startup.await.unwrap();
    assert!(matches!(
        started.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            queue_index: Some(0),
            position_ms: 14_000,
            state: PlaybackState::Playing,
            ..
        }]
    ));

    finish_poll.notify_one();
    assert!(poll.await.unwrap().is_empty());
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            queue_index: Some(0),
            position_ms: 14_000,
            state: PlaybackState::Playing,
            ..
        }]
    ));
    renderer_task.abort();
    upstream_task.abort();
}

#[tokio::test]
async fn initial_seek_timeout_keeps_playing_proxy_lease() {
    use tokio::sync::Notify;
    use tokio::time::{timeout, Duration, Instant};

    let entered = Arc::new(Notify::new());
    let finish_seek = Arc::new(Notify::new());
    let renderer = Arc::new(Mutex::new(MockRendererState {
        stall: Some(("Seek", entered.clone(), finish_seek)),
        ..Default::default()
    }));
    let (controller, _, device_id, mock_task, up_task) =
        setup_mock_controller(renderer.clone()).await;
    let CommandAction::PlayQueue { tracks, .. } = play_fixture_tracks(&["a", "b", "a"]) else {
        unreachable!();
    };
    let startup = tokio::spawn({
        let controller = controller.clone();
        let device_id = device_id.clone();
        async move {
            controller
                .execute_command_until(
                    ServerCommand {
                        command_id: 1,
                        device_id,
                        action: CommandAction::PlayQueue {
                            tracks,
                            start_index: 2,
                            position_ms: Some(5_000),
                        },
                    },
                    Instant::now() + Duration::from_secs(1),
                )
                .await
                .unwrap()
        }
    });
    timeout(Duration::from_secs(2), entered.notified())
        .await
        .unwrap();
    let uri = renderer.lock().unwrap().current_uri.clone();
    let reports = startup.await.unwrap();
    assert!(
        matches!(reports.as_slice(), [NodeMessage::PlaybackStateUpdate {
        track_id: Some(id),
        queue_index: Some(2),
        position_ms: 0,
        state: PlaybackState::Playing,
        error: Some(error),
        ..
    }] if id == "a" && error == "dlna_initial_seek_timeout")
    );
    let http = DlnaClient::new();
    assert_eq!(
        http.http().get(&uri).send().await.unwrap().status(),
        StatusCode::OK
    );
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            queue_index: Some(2),
            state: PlaybackState::Playing,
            ..
        }]
    ));
    let stopped = controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id,
            action: CommandAction::Stop,
        })
        .await
        .unwrap();
    assert!(matches!(
        stopped.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            queue_index: None,
            stop_reason: None,
            state: PlaybackState::Stopped,
            ..
        }]
    ));
    assert_eq!(
        http.http().get(&uri).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );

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
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Track Two".into(),
                        artist: "Artist".into(),
                        album: "Album".into(),
                        duration_ms: Some(5_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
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
            state,
            position_ms,
            stop_reason,
            ..
        } => {
            assert_eq!(*state, PlaybackState::Stopped);
            assert_eq!(*position_ms, 5_000);
            assert_eq!(stop_reason.as_deref(), Some("ended"));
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
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t2".into(),
                        title: "Two".into(),
                        artist: "A".into(),
                        album: "B".into(),
                        duration_ms: Some(180_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
                    },
                    QueueTrack {
                        track_id: "t3".into(),
                        title: "Three".into(),
                        artist: "A".into(),
                        album: "B".into(),
                        duration_ms: Some(180_000),
                        mime_type: Some("audio/mpeg".into()),
                        ..QueueTrack::default()
                    },
                ],
                start_index: 0,
                position_ms: None,
            },
        })
        .await
        .unwrap();

    controller.preload_next(&dev_id).await;

    // Advancing to t2 (with t3 next) must NOT retry SetNextAVTransportURI again
    controller
        .execute_command(ServerCommand {
            command_id: 2,
            device_id: dev_id.clone(),
            action: CommandAction::Next,
        })
        .await
        .unwrap();

    controller.preload_next(&dev_id).await;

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

#[tokio::test]
async fn play_queue_acks_before_starting_slow_next_track_preload() {
    use cast_core::{
        run_ws_loop, CastProtocol, CommandHandler, PlaybackReports, ServerMessage, WsClientOptions,
    };
    use futures_util::{SinkExt, StreamExt};
    use std::{future::Future, pin::Pin, time::Duration};
    use tokio::sync::{watch, Notify};
    use tokio_tungstenite::tungstenite::Message;

    struct Handler(DlnaPlaybackController);
    impl CommandHandler for Handler {
        fn handle_command(
            &self,
            cmd: ServerCommand,
            deadline: tokio::time::Instant,
        ) -> Pin<Box<dyn Future<Output = Result<(), String>> + Send + '_>> {
            Box::pin(async move {
                self.0
                    .execute_command_until(cmd, deadline)
                    .await
                    .map(|_| ())
            })
        }

        fn after_ack(&self, device_id: &str) {
            self.0.spawn_preload(device_id.into());
        }
    }

    let next_requested = Arc::new(Notify::new());
    let finish_next = Arc::new(Notify::new());
    let upstream = Router::new().route(
        "/api/v1/tracks/{id}/stream",
        get({
            let next_requested = next_requested.clone();
            let finish_next = finish_next.clone();
            move |Path(id): Path<String>| {
                let next_requested = next_requested.clone();
                let finish_next = finish_next.clone();
                async move {
                    if id == "next" {
                        next_requested.notify_one();
                        finish_next.notified().await;
                    }
                    ([("content-type", "audio/mpeg")], "audio")
                }
            }
        }),
    );
    let up_listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let up_addr = up_listener.local_addr().unwrap();
    let up_task = tokio::spawn(async move { axum::serve(up_listener, upstream).await.unwrap() });
    let renderer = Arc::new(Mutex::new(MockRendererState::default()));
    let dlna = DlnaClient::new();
    let (speaker, renderer_task) = start_mock_renderer(&dlna, renderer.clone()).await;
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
    let proxy = Arc::new(
        LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
            .await
            .unwrap(),
    );
    let upstream = WildStringClient::new(&format!("http://{up_addr}"), "cast_node_secret").unwrap();
    let controller = DlnaPlaybackController::new(dlna, proxy.clone(), cache, Some(upstream));
    let devices = controller.update_devices(vec![speaker]).await;

    let hub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let options = WsClientOptions::new(
        format!("ws://{}", hub.local_addr().unwrap()),
        "cast_node_secret",
        NodeMessage::NodeHello {
            node_name: "test".into(),
            version: "test".into(),
            protocols: vec![CastProtocol::Dlna],
            lan_ip: "127.0.0.1".into(),
            capabilities: vec![],
        },
    );
    let (_devices_tx, devices_rx) = watch::channel(devices.clone());
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let bridge = tokio::spawn(run_ws_loop(
        options,
        Arc::new(Handler(controller)),
        devices_rx,
        Arc::new(PlaybackReports::default()),
        shutdown_rx,
    ));

    tokio::time::timeout(Duration::from_secs(3), async {
        let mut ws = tokio_tungstenite::accept_async(hub.accept().await.unwrap().0)
            .await
            .unwrap();
        ws.next().await.unwrap().unwrap(); // hello
        ws.next().await.unwrap().unwrap(); // device snapshot
        let command = ServerMessage::Command(ServerCommand {
            command_id: 1,
            device_id: devices[0].id.clone(),
            action: play_fixture_tracks(&["first", "next"]),
        });
        ws.send(Message::Text(
            serde_json::to_string(&command).unwrap().into(),
        ))
        .await
        .unwrap();
        let frame = ws.next().await.unwrap().unwrap();
        assert_eq!(
            serde_json::from_str::<NodeMessage>(frame.to_text().unwrap()).unwrap(),
            NodeMessage::CommandAck {
                command_id: 1,
                ok: true,
                error: None
            }
        );
        {
            let state = renderer.lock().unwrap();
            assert_eq!(state.transport_state, "PLAYING");
            assert!(state.next_uri.is_empty());
        }
        assert_eq!(proxy.active_sessions(), 1);
        next_requested.notified().await;
        finish_next.notify_one();
        loop {
            if !renderer.lock().unwrap().next_uri.is_empty() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        shutdown_tx.send(true).unwrap();
        bridge.await.unwrap().unwrap();
    })
    .await
    .unwrap();
    renderer_task.abort();
    up_task.abort();
}

#[tokio::test]
async fn repeated_discovery_misses_release_current_and_preloaded_leases() {
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 12, false).unwrap();
    let renderer = Arc::new(Mutex::new(MockRendererState::default()));
    let (controller, proxy, devices) = fixture_controller(
        &cache,
        &[renderer],
        HashMap::from([
            ("first", Bytes::from_static(b"first!")),
            ("next", Bytes::from_static(b"second")),
        ]),
    )
    .await;
    fixture_command(
        &controller,
        &devices[0],
        play_fixture_tracks(&["first", "next"]),
    )
    .await;
    assert_eq!(proxy.active_sessions(), 2);
    assert_eq!(cache.current_bytes(), 12);

    for _ in 0..2 {
        controller.update_devices(vec![]).await;
        assert_eq!(cache.current_bytes(), 12);
    }
    controller.update_devices(vec![]).await;
    assert_eq!(proxy.active_sessions(), 0);
    assert_eq!(cache.current_bytes(), 0);
}

#[tokio::test]
async fn delayed_auto_advance_cannot_overwrite_or_revoke_manual_playback() {
    use tokio::sync::Notify;
    use tokio::time::{timeout, Duration};

    for (replace, fail_staging) in [(false, false), (true, false), (true, true)] {
        let staging = Arc::new(Notify::new());
        let finish = Arc::new(Notify::new());
        let app = Router::new().route(
            "/api/v1/tracks/{id}/stream",
            get({
                let staging = staging.clone();
                let finish = finish.clone();
                move |Path(id): Path<String>| {
                    let staging = staging.clone();
                    let finish = finish.clone();
                    async move {
                        if id == "delayed" {
                            staging.notify_one();
                            finish.notified().await;
                            if fail_staging {
                                return StatusCode::NOT_FOUND.into_response();
                            }
                        }
                        ([(header::CONTENT_TYPE, "audio/mpeg")], id).into_response()
                    }
                }
            }),
        );
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let upstream = WildStringClient::new(
            &format!("http://{}", listener.local_addr().unwrap()),
            "cast_node_secret",
        )
        .unwrap();
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let renderer = Arc::new(Mutex::new(MockRendererState::default()));
        let dlna = DlnaClient::new();
        let (speaker, renderer_task) = start_mock_renderer(&dlna, renderer.clone()).await;
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let proxy = Arc::new(
            LanProxy::start(Ipv4Addr::LOCALHOST, 0, cache.clone())
                .await
                .unwrap(),
        );
        let controller =
            DlnaPlaybackController::new(dlna, proxy.clone(), cache.clone(), Some(upstream));
        let device_id = controller.update_devices(vec![speaker]).await.remove(0).id;
        let send = |action| ServerCommand {
            command_id: 1,
            device_id: device_id.clone(),
            action,
        };
        controller
            .execute_command(send(play_fixture_tracks(&["first", "delayed"])))
            .await
            .unwrap();
        renderer.lock().unwrap().transport_state = "STOPPED".into();
        let polling = tokio::spawn({
            let controller = controller.clone();
            async move { controller.poll_states().await }
        });
        timeout(Duration::from_secs(3), staging.notified())
            .await
            .unwrap();

        let replacement = if replace {
            play_fixture_tracks(&["replacement"])
        } else {
            CommandAction::Stop
        };
        timeout(
            Duration::from_secs(3),
            controller.execute_command(send(replacement)),
        )
        .await
        .unwrap()
        .unwrap();
        let (uri, call_count) = {
            let renderer = renderer.lock().unwrap();
            (renderer.current_uri.clone(), renderer.calls.len())
        };
        finish.notify_one();
        assert!(timeout(Duration::from_secs(3), polling)
            .await
            .unwrap()
            .unwrap()
            .is_empty());
        {
            let renderer = renderer.lock().unwrap();
            assert_eq!(renderer.current_uri, uri);
            assert_eq!(renderer.calls.len(), call_count);
            assert_eq!(
                renderer.transport_state,
                if replace { "PLAYING" } else { "STOPPED" }
            );
        }
        assert_eq!(proxy.active_sessions(), usize::from(replace));
        assert!(cache.get("dlna:track:delayed").is_none());
        if replace {
            assert_fixture_audio(&reqwest::Client::new(), &uri, b"replacement").await;
        }
        renderer_task.abort();
        server.abort();
    }
}

#[tokio::test]
async fn backward_seek_resets_end_watermark_before_stop() {
    for terminal in ["STOPPED", "NO_MEDIA_PRESENT"] {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, _proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([("ep", Bytes::from_static(b"episode"))]),
        )
        .await;
        let tracks = vec![QueueTrack {
            track_id: "podcast_ep_ep".into(),
            title: "Episode".into(),
            artist: "Show".into(),
            album: "Show".into(),
            duration_ms: Some(1_800_000),
            mime_type: None,
            ..QueueTrack::default()
        }];
        fixture_command(
            &controller,
            &ids[0],
            CommandAction::PlayQueue {
                tracks,
                start_index: 0,
                position_ms: None,
            },
        )
        .await;
        {
            let mut state = speaker.lock().unwrap();
            state.rel_time = "0:29:59".into();
            state.track_duration = Some("0:30:00".into());
        }
        controller.poll_states().await;

        // External seek backward from 1799s to 600s while playing, then speaker stops at 0:00:00.
        speaker.lock().unwrap().rel_time = "0:10:00".into();
        let playing = controller.poll_states().await;
        assert!(matches!(
            playing.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Playing,
                position_ms: 600_000,
                stop_reason: None,
                ..
            }]
        ));

        {
            let mut state = speaker.lock().unwrap();
            state.transport_state = terminal.into();
            state.rel_time = "0:00:00".into();
        }
        let stopped = controller.poll_states().await;
        assert!(matches!(
            stopped.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Stopped,
                stop_reason: None,
                position_ms: 600_000,
                ..
            }]
        ));
    }

    // Seeking backward from 1799s to 600s and stopping between polls also avoids false ended.
    {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, _proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([("ep", Bytes::from_static(b"episode"))]),
        )
        .await;
        fixture_command(
            &controller,
            &ids[0],
            CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: "podcast_ep_ep".into(),
                    title: "Episode".into(),
                    artist: "Show".into(),
                    album: "Show".into(),
                    duration_ms: Some(1_800_000),
                    mime_type: None,
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: None,
            },
        )
        .await;
        {
            let mut state = speaker.lock().unwrap();
            state.rel_time = "0:29:59".into();
            state.track_duration = Some("0:30:00".into());
        }
        controller.poll_states().await;

        {
            let mut state = speaker.lock().unwrap();
            state.transport_state = "STOPPED".into();
            state.rel_time = "0:10:00".into();
        }
        let stopped = controller.poll_states().await;
        assert!(matches!(
            stopped.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Stopped,
                stop_reason: None,
                position_ms: 600_000,
                ..
            }]
        ));
    }

    // Seeking backward to 600s then 1s while playing must not trigger wrapped_eof.
    {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, _proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([("ep", Bytes::from_static(b"episode"))]),
        )
        .await;
        fixture_command(
            &controller,
            &ids[0],
            CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: "podcast_ep_ep".into(),
                    title: "Episode".into(),
                    artist: "Show".into(),
                    album: "Show".into(),
                    duration_ms: Some(1_800_000),
                    mime_type: None,
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: None,
            },
        )
        .await;
        {
            let mut state = speaker.lock().unwrap();
            state.rel_time = "0:29:59".into();
            state.track_duration = Some("0:30:00".into());
        }
        controller.poll_states().await;
        speaker.lock().unwrap().rel_time = "0:10:00".into();
        controller.poll_states().await;
        speaker.lock().unwrap().rel_time = "0:00:01".into();
        let near_start = controller.poll_states().await;
        assert!(matches!(
            near_start.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Playing,
                position_ms: 1_000,
                stop_reason: None,
                ..
            }]
        ));
    }

    // Natural end without backward seek (1798s -> STOPPED at 0s) still reports ended.
    {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, _proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([("ep", Bytes::from_static(b"episode"))]),
        )
        .await;
        fixture_command(
            &controller,
            &ids[0],
            CommandAction::PlayQueue {
                tracks: vec![QueueTrack {
                    track_id: "podcast_ep_ep".into(),
                    title: "Episode".into(),
                    artist: "Show".into(),
                    album: "Show".into(),
                    duration_ms: Some(1_800_000),
                    mime_type: None,
                    ..QueueTrack::default()
                }],
                start_index: 0,
                position_ms: None,
            },
        )
        .await;
        {
            let mut state = speaker.lock().unwrap();
            state.rel_time = "0:29:58".into();
            state.track_duration = Some("0:30:00".into());
        }
        controller.poll_states().await;
        {
            let mut state = speaker.lock().unwrap();
            state.transport_state = "STOPPED".into();
            state.rel_time = "0:00:00".into();
        }
        let stopped = controller.poll_states().await;
        assert!(matches!(
            stopped.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Stopped,
                stop_reason: Some(ref reason),
                position_ms: 1_800_000,
                ..
            }] if reason == "ended"
        ));
    }
}

#[tokio::test]
async fn mixed_music_to_podcast_queue_stops_for_client_without_preload_or_auto_advance() {
    for end_mode in ["STOPPED", "LOOP_PLAYING"] {
        let speaker = Arc::new(Mutex::new(MockRendererState::default()));
        let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1024, false).unwrap();
        let (controller, proxy, ids) = fixture_controller(
            &cache,
            std::slice::from_ref(&speaker),
            HashMap::from([
                ("m1", Bytes::from_static(b"music")),
                ("ep1", Bytes::from_static(b"podcast")),
            ]),
        )
        .await;
        fixture_command(
            &controller,
            &ids[0],
            play_fixture_tracks(&["m1", "podcast_ep_ep1"]),
        )
        .await;
        assert_eq!(proxy.active_sessions(), 1);
        {
            let state = speaker.lock().unwrap();
            assert!(state.next_uri.is_empty());
            assert!(state
                .calls
                .iter()
                .all(|(action, _)| action != "SetNextAVTransportURI"));
        }

        {
            let mut state = speaker.lock().unwrap();
            state.rel_time = "0:00:14".into();
            state.track_duration = Some("0:00:15".into());
        }
        controller.poll_states().await;

        {
            let mut state = speaker.lock().unwrap();
            if end_mode == "STOPPED" {
                state.transport_state = "STOPPED".into();
                state.rel_time = "0:00:00".into();
            } else {
                state.transport_state = "PLAYING".into();
                state.rel_time = "0:00:00".into();
                state.track_duration = Some("0:00:00".into());
            }
        }
        let updates = controller.poll_states().await;
        assert!(matches!(
            updates.as_slice(),
            [NodeMessage::PlaybackStateUpdate {
                state: PlaybackState::Stopped,
                track_id: Some(ref id),
                queue_index: None,
                position_ms: 15_000,
                stop_reason: Some(ref reason),
                ..
            }] if id == "m1" && reason == "ended"
        ));
        assert_eq!(proxy.active_sessions(), 0);
        assert!(cache.get("dlna:track:podcast_ep_ep1").is_none());
        assert!(controller.poll_states().await.is_empty());
    }
}

#[tokio::test]
async fn chapter_positions_are_relative_and_clip_end_stops_without_preload_or_advance() {
    let speaker = Arc::new(Mutex::new(MockRendererState {
        pause_reports_stopped: true,
        ..Default::default()
    }));
    let cache = BoundedAudioCache::new(CacheMode::Memory, "/tmp", 1, false).unwrap();
    let (controller, proxy, ids) = fixture_controller(
        &cache,
        std::slice::from_ref(&speaker),
        HashMap::from([
            ("2", Bytes::from_static(b"book file")),
            ("music", Bytes::from_static(b"song")),
        ]),
    )
    .await;
    let id = &ids[0];
    let chapter = QueueTrack {
        track_id: "book_ch_a_b_5".into(),
        title: "Chapter".into(),
        duration_ms: Some(10_000),
        stream_path: Some("/api/v1/books/a_b/audiobook/files/2/stream".into()),
        cover_url: Some("/api/v1/books/a_b/cover".into()),
        clip_start_ms: Some(10_000),
        clip_end_ms: Some(20_000),
        ..Default::default()
    };
    let music = QueueTrack {
        track_id: "music".into(),
        title: "Music".into(),
        ..Default::default()
    };
    let play = |start_index, position_ms| CommandAction::PlayQueue {
        tracks: vec![music.clone(), chapter.clone(), music.clone()],
        start_index,
        position_ms,
    };
    let command = |action| ServerCommand {
        command_id: 1,
        device_id: id.clone(),
        action,
    };
    fixture_command(&controller, id, play(0, None)).await;
    assert!(speaker.lock().unwrap().next_uri.is_empty());
    fixture_command(&controller, id, play(1, None)).await;
    let (stream_url, cover_url) = {
        let state = speaker.lock().unwrap();
        assert_eq!(state.rel_time, "0:00:10");
        assert!(state.next_uri.is_empty());
        let (_, body) = state
            .calls
            .iter()
            .rev()
            .find(|(act, _)| act == "SetAVTransportURI")
            .unwrap();
        assert!(!body.contains("cast_node_secret") && !body.contains("/api/v1/"));
        let didl = xml_tag_text(body, "CurrentURIMetaData").unwrap();
        (
            state.current_uri.clone(),
            xml_tag_text(&didl, "albumArtURI").unwrap(),
        )
    };
    let http = reqwest::Client::new();
    assert_fixture_audio(&http, &stream_url, b"book file").await;
    assert_fixture_audio(&http, &cover_url, b"book art").await;
    let sought = controller
        .execute_command(command(CommandAction::Seek { position_ms: 3_000 }))
        .await
        .unwrap();
    assert!(matches!(
        sought.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            position_ms: 3_000,
            ..
        }]
    ));
    assert_eq!(speaker.lock().unwrap().rel_time, "0:00:13");
    speaker.lock().unwrap().rel_time = "0:00:14".into();
    fixture_command(&controller, id, CommandAction::Pause).await;
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Paused,
            position_ms: 4_000,
            duration_ms: Some(10_000),
            ..
        }]
    ));
    fixture_command(&controller, id, CommandAction::Resume).await;
    assert_eq!(speaker.lock().unwrap().rel_time, "0:00:14");
    speaker.lock().unwrap().rel_time = "0:00:19.499".into();
    assert!(matches!(
        controller.poll_states().await.as_slice(),
        [NodeMessage::PlaybackStateUpdate {
            state: PlaybackState::Playing,
            position_ms: 9_499,
            duration_ms: Some(10_000),
            ..
        }]
    ));
    speaker.lock().unwrap().rel_time = "0:00:19.500".into();
    let updates = controller.poll_states().await;
    assert!(
        matches!(updates.as_slice(), [NodeMessage::PlaybackStateUpdate {
        state: PlaybackState::Stopped, position_ms: 10_000, duration_ms: Some(10_000), track_id: Some(track),
        stop_reason: Some(reason), queue_index: None, ..
    }] if track == "book_ch_a_b_5" && reason == "ended")
    );
    assert_eq!(speaker.lock().unwrap().calls.last().unwrap().0, "Stop");
    assert_eq!(proxy.active_sessions(), 0);
    assert!(controller.poll_states().await.is_empty());
    assert_eq!(
        http.get(&stream_url).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
    fixture_command(&controller, id, play(1, Some(5_000))).await;
    assert_eq!(speaker.lock().unwrap().rel_time, "0:00:15");
}

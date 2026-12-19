use std::collections::HashMap;
use std::time::Duration;

use cast_core::ensure_rustls_provider;
use roxmltree::Document;
use serde::{Deserialize, Serialize};
use url::Url;

use crate::description::{parse_protocol_info_codecs, DlnaDevice};
use crate::didl::{
    build_didl_lite, escape_xml, format_upnp_duration, parse_upnp_duration, DidlMetadata,
};
use crate::DlnaError;

pub const AV_TRANSPORT_SERVICE: &str = "urn:schemas-upnp-org:service:AVTransport:1";
pub const RENDERING_CONTROL_SERVICE: &str = "urn:schemas-upnp-org:service:RenderingControl:1";
pub const CONNECTION_MANAGER_SERVICE: &str = "urn:schemas-upnp-org:service:ConnectionManager:1";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TransportState {
    Stopped,
    Playing,
    PausedPlayback,
    Transitioning,
    NoMediaPresent,
    Unknown,
}

impl TransportState {
    pub fn from_upnp(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "STOPPED" => Self::Stopped,
            "PLAYING" => Self::Playing,
            "PAUSED_PLAYBACK" | "PAUSED_RECORDING" => Self::PausedPlayback,
            "TRANSITIONING" => Self::Transitioning,
            "NO_MEDIA_PRESENT" => Self::NoMediaPresent,
            _ => Self::Unknown,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransportInfo {
    pub state: TransportState,
    pub status: String,
    pub speed: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PositionInfo {
    pub track: u32,
    pub duration_ms: Option<u64>,
    pub rel_time_ms: Option<u64>,
    pub track_uri: String,
}

pub fn build_soap_envelope(service_type: &str, action: &str, args_xml: &str) -> String {
    let svc = escape_xml(service_type);
    let act = escape_xml(action);
    format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
         <s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
         s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\
         <s:Body>\
         <u:{act} xmlns:u=\"{svc}\">{args_xml}</u:{act}>\
         </s:Body>\
         </s:Envelope>"
    )
}

pub fn parse_soap_response(action: &str, xml: &str) -> Result<HashMap<String, String>, DlnaError> {
    let doc = Document::parse(xml)
        .map_err(|err| DlnaError::Xml(format!("invalid SOAP XML response for {action}: {err}")))?;

    if let Some(fault) = doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == "Fault")
    {
        let code = fault
            .descendants()
            .find(|n| n.is_element() && n.tag_name().name() == "errorCode")
            .or_else(|| {
                fault
                    .descendants()
                    .find(|n| n.is_element() && n.tag_name().name() == "faultcode")
            })
            .and_then(|n| n.text())
            .unwrap_or("500")
            .trim()
            .to_string();
        let desc = fault
            .descendants()
            .find(|n| n.is_element() && n.tag_name().name() == "errorDescription")
            .or_else(|| {
                fault
                    .descendants()
                    .find(|n| n.is_element() && n.tag_name().name() == "faultstring")
            })
            .and_then(|n| n.text())
            .unwrap_or("UPnP SOAP fault")
            .trim()
            .to_string();
        return Err(DlnaError::Soap {
            code,
            description: desc,
        });
    }

    let expected_name = format!("{action}Response");
    let response_el = doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == expected_name)
        .or_else(|| {
            doc.descendants()
                .find(|n| n.is_element() && n.tag_name().name().ends_with("Response"))
        })
        .ok_or_else(|| DlnaError::Xml(format!("missing SOAP {expected_name} element")))?;

    let mut out = HashMap::new();
    for child in response_el.children().filter(|n| n.is_element()) {
        out.insert(
            child.tag_name().name().to_string(),
            child.text().unwrap_or("").trim().to_string(),
        );
    }
    Ok(out)
}

#[derive(Clone)]
pub struct DlnaClient {
    http: reqwest::Client,
}

impl Default for DlnaClient {
    fn default() -> Self {
        Self::new()
    }
}

impl DlnaClient {
    pub fn new() -> Self {
        ensure_rustls_provider();
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(4))
            .timeout(Duration::from_secs(8))
            .user_agent(concat!("wildstring-cast/", env!("CARGO_PKG_VERSION")))
            .build()
            .expect("reqwest DLNA client initialization failed");
        Self { http }
    }

    pub fn with_http_client(http: reqwest::Client) -> Self {
        ensure_rustls_provider();
        Self { http }
    }

    pub fn http(&self) -> &reqwest::Client {
        &self.http
    }

    async fn call(
        &self,
        control_url: &Url,
        service_type: &str,
        action: &str,
        args_xml: &str,
    ) -> Result<HashMap<String, String>, DlnaError> {
        let envelope = build_soap_envelope(service_type, action, args_xml);
        let soap_action = format!("\"{service_type}#{action}\"");
        let resp = self
            .http
            .post(control_url.clone())
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPACTION", soap_action)
            .body(envelope)
            .send()
            .await?;

        let status = resp.status();
        let body = resp.text().await?;
        if let Ok(parsed) = parse_soap_response(action, &body) {
            if status.is_success() {
                return Ok(parsed);
            }
        } else if let Err(err @ DlnaError::Soap { .. }) = parse_soap_response(action, &body) {
            return Err(err);
        }

        if !status.is_success() {
            return Err(DlnaError::Soap {
                code: status.as_u16().to_string(),
                description: format!("HTTP {status} from {action}"),
            });
        }
        parse_soap_response(action, &body)
    }

    pub async fn get_protocol_info(&self, control_url: &Url) -> Result<String, DlnaError> {
        let fields = self
            .call(
                control_url,
                CONNECTION_MANAGER_SERVICE,
                "GetProtocolInfo",
                "",
            )
            .await?;
        Ok(fields.get("Sink").cloned().unwrap_or_default())
    }

    pub async fn set_av_transport_uri(
        &self,
        control_url: &Url,
        meta: &DidlMetadata,
    ) -> Result<(), DlnaError> {
        let didl = build_didl_lite(meta);
        let args = format!(
            "<InstanceID>0</InstanceID>\
             <CurrentURI>{}</CurrentURI>\
             <CurrentURIMetaData>{}</CurrentURIMetaData>",
            escape_xml(&meta.stream_url),
            escape_xml(&didl)
        );
        self.call(
            control_url,
            AV_TRANSPORT_SERVICE,
            "SetAVTransportURI",
            &args,
        )
        .await?;
        Ok(())
    }

    pub async fn set_next_av_transport_uri(
        &self,
        control_url: &Url,
        meta: &DidlMetadata,
    ) -> Result<(), DlnaError> {
        let didl = build_didl_lite(meta);
        let args = format!(
            "<InstanceID>0</InstanceID>\
             <NextURI>{}</NextURI>\
             <NextURIMetaData>{}</NextURIMetaData>",
            escape_xml(&meta.stream_url),
            escape_xml(&didl)
        );
        self.call(
            control_url,
            AV_TRANSPORT_SERVICE,
            "SetNextAVTransportURI",
            &args,
        )
        .await?;
        Ok(())
    }

    pub async fn play(&self, control_url: &Url) -> Result<(), DlnaError> {
        self.call(
            control_url,
            AV_TRANSPORT_SERVICE,
            "Play",
            "<InstanceID>0</InstanceID><Speed>1</Speed>",
        )
        .await?;
        Ok(())
    }

    pub async fn pause(&self, control_url: &Url) -> Result<(), DlnaError> {
        self.call(
            control_url,
            AV_TRANSPORT_SERVICE,
            "Pause",
            "<InstanceID>0</InstanceID>",
        )
        .await?;
        Ok(())
    }

    pub async fn stop(&self, control_url: &Url) -> Result<(), DlnaError> {
        self.call(
            control_url,
            AV_TRANSPORT_SERVICE,
            "Stop",
            "<InstanceID>0</InstanceID>",
        )
        .await?;
        Ok(())
    }

    pub async fn seek_rel_time(
        &self,
        control_url: &Url,
        position_ms: u64,
    ) -> Result<(), DlnaError> {
        let target = format_upnp_duration(position_ms);
        let args = format!(
            "<InstanceID>0</InstanceID>\
             <Unit>REL_TIME</Unit>\
             <Target>{target}</Target>"
        );
        self.call(control_url, AV_TRANSPORT_SERVICE, "Seek", &args)
            .await?;
        Ok(())
    }

    pub async fn get_transport_info(&self, control_url: &Url) -> Result<TransportInfo, DlnaError> {
        let fields = self
            .call(
                control_url,
                AV_TRANSPORT_SERVICE,
                "GetTransportInfo",
                "<InstanceID>0</InstanceID>",
            )
            .await?;
        let state = fields
            .get("CurrentTransportState")
            .map_or(TransportState::Unknown, |s| TransportState::from_upnp(s));
        Ok(TransportInfo {
            state,
            status: fields
                .get("CurrentTransportStatus")
                .cloned()
                .unwrap_or_else(|| "OK".to_string()),
            speed: fields
                .get("CurrentSpeed")
                .cloned()
                .unwrap_or_else(|| "1".to_string()),
        })
    }

    pub async fn get_position_info(&self, control_url: &Url) -> Result<PositionInfo, DlnaError> {
        let fields = self
            .call(
                control_url,
                AV_TRANSPORT_SERVICE,
                "GetPositionInfo",
                "<InstanceID>0</InstanceID>",
            )
            .await?;
        let track = fields
            .get("Track")
            .and_then(|s| s.parse::<u32>().ok())
            .unwrap_or(0);
        let duration_ms = fields
            .get("TrackDuration")
            .and_then(|s| parse_upnp_duration(s));
        let rel_time_ms = fields.get("RelTime").and_then(|s| parse_upnp_duration(s));
        let track_uri = fields.get("TrackURI").cloned().unwrap_or_default();
        Ok(PositionInfo {
            track,
            duration_ms,
            rel_time_ms,
            track_uri,
        })
    }

    pub async fn get_current_transport_actions(
        &self,
        control_url: &Url,
    ) -> Result<Vec<String>, DlnaError> {
        let fields = self
            .call(
                control_url,
                AV_TRANSPORT_SERVICE,
                "GetCurrentTransportActions",
                "<InstanceID>0</InstanceID>",
            )
            .await?;
        let raw = fields.get("Actions").cloned().unwrap_or_default();
        Ok(raw
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect())
    }

    pub async fn get_volume(&self, control_url: &Url) -> Result<u8, DlnaError> {
        let fields = self
            .call(
                control_url,
                RENDERING_CONTROL_SERVICE,
                "GetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            )
            .await?;
        let parsed = fields
            .get("CurrentVolume")
            .and_then(|s| s.parse::<u16>().ok())
            .ok_or_else(|| DlnaError::Xml("missing CurrentVolume in GetVolumeResponse".into()))?;
        Ok(parsed.min(100) as u8)
    }

    pub async fn set_volume(&self, control_url: &Url, volume: u8) -> Result<(), DlnaError> {
        let clamped = volume.min(100);
        let args = format!(
            "<InstanceID>0</InstanceID>\
             <Channel>Master</Channel>\
             <DesiredVolume>{clamped}</DesiredVolume>"
        );
        self.call(control_url, RENDERING_CONTROL_SERVICE, "SetVolume", &args)
            .await?;
        Ok(())
    }

    pub async fn get_mute(&self, control_url: &Url) -> Result<bool, DlnaError> {
        let fields = self
            .call(
                control_url,
                RENDERING_CONTROL_SERVICE,
                "GetMute",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            )
            .await?;
        let raw = fields
            .get("CurrentMute")
            .ok_or_else(|| DlnaError::Xml("missing CurrentMute in GetMuteResponse".into()))?;
        Ok(matches!(
            raw.trim().to_ascii_lowercase().as_str(),
            "1" | "true" | "yes"
        ))
    }

    pub async fn set_mute(&self, control_url: &Url, muted: bool) -> Result<(), DlnaError> {
        let val = u8::from(muted);
        let args = format!(
            "<InstanceID>0</InstanceID>\
             <Channel>Master</Channel>\
             <DesiredMute>{val}</DesiredMute>"
        );
        self.call(control_url, RENDERING_CONTROL_SERVICE, "SetMute", &args)
            .await?;
        Ok(())
    }

    pub async fn probe_capabilities(&self, device: &mut DlnaDevice) -> Result<(), DlnaError> {
        if let Some(cm_url) = &device.connection_manager_url {
            match self.get_protocol_info(cm_url).await {
                Ok(sink) => {
                    let codecs = parse_protocol_info_codecs(&sink);
                    device.protocol_info_sink = Some(sink);
                    device.supported_codecs = codecs.clone();
                    device.capabilities.codecs = codecs;
                }
                Err(err) => {
                    tracing::debug!(device = %device.friendly_name, "GetProtocolInfo failed: {err}");
                }
            }
        }
        if let Ok(actions) = self
            .get_current_transport_actions(&device.av_transport_control_url)
            .await
        {
            if !actions.is_empty() {
                let has_seek = actions.iter().any(|a| a.eq_ignore_ascii_case("Seek"));
                let has_pause = actions.iter().any(|a| a.eq_ignore_ascii_case("Pause"));
                device.capabilities.can_seek = has_seek;
                device.capabilities.can_pause = has_pause;
                if actions.iter().any(|a| a.eq_ignore_ascii_case("Next")) {
                    device.capabilities.can_next_uri = true;
                }
            }
        }
        Ok(())
    }
}

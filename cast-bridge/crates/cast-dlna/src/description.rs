use std::collections::BTreeSet;

use cast_core::{CastDevice, CastProtocol, DeviceCapabilities};
use roxmltree::{Document, Node};
use url::Url;

use crate::DlnaError;

const AV_TRANSPORT_PREFIX: &str = "urn:schemas-upnp-org:service:AVTransport:";
const RENDERING_CONTROL_PREFIX: &str = "urn:schemas-upnp-org:service:RenderingControl:";
const CONNECTION_MANAGER_PREFIX: &str = "urn:schemas-upnp-org:service:ConnectionManager:";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DlnaDevice {
    pub udn: String,
    pub friendly_name: String,
    pub manufacturer: String,
    pub model_name: String,
    pub model_description: String,
    pub location: Url,
    pub host: String,
    pub port: u16,
    pub av_transport_control_url: Url,
    pub rendering_control_url: Option<Url>,
    pub connection_manager_url: Option<Url>,
    pub protocol_info_sink: Option<String>,
    pub supported_codecs: Vec<String>,
    pub capabilities: DeviceCapabilities,
}

impl DlnaDevice {
    pub fn to_cast_device(&self) -> CastDevice {
        let mut caps = self.capabilities.clone();
        if caps.codecs.is_empty() && !self.supported_codecs.is_empty() {
            caps.codecs = self.supported_codecs.clone();
        }
        CastDevice {
            id: normalized_dlna_device_id(&self.udn),
            protocol: CastProtocol::Dlna,
            name: self.friendly_name.clone(),
            manufacturer: self.manufacturer.clone(),
            model: self.model_name.clone(),
            host: self.host.clone(),
            port: self.port,
            capabilities: caps,
        }
    }
}

pub fn normalized_dlna_device_id(udn: &str) -> String {
    let trimmed = udn.trim();
    let core = trimmed.strip_prefix("uuid:").unwrap_or(trimmed);
    format!("dlna:{core}")
}

pub async fn fetch_device_description(
    client: &reqwest::Client,
    location: &Url,
) -> Result<DlnaDevice, DlnaError> {
    let resp = client
        .get(location.clone())
        .send()
        .await?
        .error_for_status()?;
    let xml = resp.text().await?;
    parse_device_description(location, &xml)
}

pub fn parse_device_description(location: &Url, xml: &str) -> Result<DlnaDevice, DlnaError> {
    let doc = Document::parse(xml)
        .map_err(|err| DlnaError::Xml(format!("invalid UPnP device XML from {location}: {err}")))?;
    let root = doc.root_element();

    let url_base = direct_child_text(root, "URLBase")
        .and_then(|raw| Url::parse(raw.trim()).ok())
        .unwrap_or_else(|| location.clone());

    let root_device = direct_child(root, "device").ok_or_else(|| {
        DlnaError::InvalidDevice(format!("missing <device> element in {location}"))
    })?;

    let mut candidates = Vec::new();
    collect_devices(root_device, &mut candidates);

    let chosen = candidates
        .into_iter()
        .find(|dev| find_service_control_url(dev, AV_TRANSPORT_PREFIX).is_some())
        .ok_or_else(|| {
            DlnaError::InvalidDevice(format!(
                "no UPnP <device> with {AV_TRANSPORT_PREFIX} service found in {location}"
            ))
        })?;

    let av_rel = find_service_control_url(&chosen, AV_TRANSPORT_PREFIX)
        .ok_or_else(|| DlnaError::InvalidDevice("missing AVTransport controlURL".into()))?;
    let av_transport_control_url = resolve_upnp_url(&url_base, &av_rel)?;
    let rendering_control_url = find_service_control_url(&chosen, RENDERING_CONTROL_PREFIX)
        .and_then(|rel| resolve_upnp_url(&url_base, &rel).ok());
    let connection_manager_url = find_service_control_url(&chosen, CONNECTION_MANAGER_PREFIX)
        .and_then(|rel| resolve_upnp_url(&url_base, &rel).ok());

    let friendly_name = direct_child_text(chosen, "friendlyName")
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| {
            location
                .host_str()
                .map(str::to_string)
                .unwrap_or_else(|| "DLNA Renderer".to_string())
        });
    let udn = direct_child_text(chosen, "UDN")
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| location.as_str().to_string());
    let manufacturer = direct_child_text(chosen, "manufacturer").unwrap_or_default();
    let model_name = direct_child_text(chosen, "modelName").unwrap_or_default();
    let model_description = direct_child_text(chosen, "modelDescription").unwrap_or_default();

    let host = location
        .host_str()
        .ok_or_else(|| DlnaError::InvalidDevice("location URL has no host".into()))?
        .to_string();
    let port = location.port_or_known_default().unwrap_or(80);

    let has_rc = rendering_control_url.is_some();
    let capabilities = DeviceCapabilities {
        can_seek: true,
        can_pause: true,
        can_set_volume: has_rc,
        can_mute: has_rc,
        can_next_uri: false,
        codecs: Vec::new(),
    };

    Ok(DlnaDevice {
        udn,
        friendly_name,
        manufacturer,
        model_name,
        model_description,
        location: location.clone(),
        host,
        port,
        av_transport_control_url,
        rendering_control_url,
        connection_manager_url,
        protocol_info_sink: None,
        supported_codecs: Vec::new(),
        capabilities,
    })
}

pub fn parse_protocol_info_codecs(sink_csv: &str) -> Vec<String> {
    let mut codecs = BTreeSet::new();
    for entry in sink_csv.split(',') {
        let trimmed = entry.trim();
        if trimmed.is_empty() {
            continue;
        }
        let mut parts = trimmed.split(':');
        let _proto = parts.next();
        let _net = parts.next();
        let content_format = parts.next().unwrap_or("").trim().to_ascii_lowercase();
        let mime = content_format.split(';').next().unwrap_or("").trim();
        match mime {
            "audio/mpeg" | "audio/mp3" => {
                codecs.insert("mp3".to_string());
            }
            "audio/flac" | "audio/x-flac" => {
                codecs.insert("flac".to_string());
            }
            "audio/mp4"
            | "audio/x-m4a"
            | "audio/m4a"
            | "audio/aac"
            | "audio/aacp"
            | "audio/vnd.dlna.adts" => {
                codecs.insert("aac".to_string());
            }
            "audio/alac" => {
                codecs.insert("alac".to_string());
            }
            "audio/wav" | "audio/x-wav" | "audio/wave" | "audio/l16" => {
                codecs.insert("wav".to_string());
                codecs.insert("lpcm".to_string());
            }
            "audio/ogg" | "application/ogg" => {
                codecs.insert("ogg".to_string());
            }
            "audio/opus" => {
                codecs.insert("opus".to_string());
            }
            "audio/aiff" | "audio/x-aiff" => {
                codecs.insert("aiff".to_string());
            }
            _ => {}
        }
    }
    codecs.into_iter().collect()
}

pub fn dlna_features_for_mime(mime: &str) -> String {
    let base = mime
        .split(';')
        .next()
        .unwrap_or(mime)
        .trim()
        .to_ascii_lowercase();
    match base.as_str() {
        "audio/mpeg" | "audio/mp3" => {
            "DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                .to_string()
        }
        "audio/mp4" | "audio/m4a" | "audio/x-m4a" => {
            "DLNA.ORG_PN=AAC_ISO_320;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                .to_string()
        }
        "audio/aac" | "audio/vnd.dlna.adts" => {
            "DLNA.ORG_PN=AAC_ADTS_320;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                .to_string()
        }
        "audio/l16" => {
            "DLNA.ORG_PN=LPCM;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                .to_string()
        }
        _ => "DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000".to_string(),
    }
}

fn direct_child<'a, 'input>(node: Node<'a, 'input>, tag: &str) -> Option<Node<'a, 'input>> {
    node.children()
        .find(|child| child.is_element() && child.tag_name().name() == tag)
}

fn direct_child_text(node: Node<'_, '_>, tag: &str) -> Option<String> {
    direct_child(node, tag).map(|n| n.text().unwrap_or("").trim().to_string())
}

fn collect_devices<'a, 'input>(device: Node<'a, 'input>, out: &mut Vec<Node<'a, 'input>>) {
    out.push(device);
    if let Some(list) = direct_child(device, "deviceList") {
        for sub in list
            .children()
            .filter(|n| n.is_element() && n.tag_name().name() == "device")
        {
            collect_devices(sub, out);
        }
    }
}

fn find_service_control_url(device: &Node<'_, '_>, service_prefix: &str) -> Option<String> {
    let service_list = direct_child(*device, "serviceList")?;
    for service in service_list
        .children()
        .filter(|n| n.is_element() && n.tag_name().name() == "service")
    {
        let st = direct_child_text(service, "serviceType").unwrap_or_default();
        if st.starts_with(service_prefix) {
            if let Some(control) = direct_child_text(service, "controlURL") {
                if !control.is_empty() {
                    return Some(control);
                }
            }
        }
    }
    None
}

fn resolve_upnp_url(base: &Url, path_or_url: &str) -> Result<Url, DlnaError> {
    let trimmed = path_or_url.trim();
    if let Ok(abs) = Url::parse(trimmed) {
        return Ok(abs);
    }
    Ok(base.join(trimmed)?)
}

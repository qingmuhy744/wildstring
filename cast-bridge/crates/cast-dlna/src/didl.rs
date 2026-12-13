use crate::description::dlna_features_for_mime;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DidlMetadata {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_ms: Option<u64>,
    pub mime_type: String,
    pub stream_url: String,
    pub cover_url: Option<String>,
}

pub fn escape_xml(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 8);
    for ch in input.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            other => out.push(other),
        }
    }
    out
}

pub fn format_upnp_duration(ms: u64) -> String {
    let total_secs = ms / 1000;
    let hours = total_secs / 3600;
    let minutes = (total_secs % 3600) / 60;
    let seconds = total_secs % 60;
    format!("{hours}:{minutes:02}:{seconds:02}")
}

pub fn parse_upnp_duration(raw: &str) -> Option<u64> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || matches!(
            trimmed.to_ascii_uppercase().as_str(),
            "NOT_IMPLEMENTED" | "NONE"
        )
    {
        return None;
    }
    let (clean, fraction) = trimmed.split_once('.').unwrap_or((trimmed, ""));
    let millis = fraction
        .bytes()
        .take_while(u8::is_ascii_digit)
        .zip([100, 10, 1])
        .map(|(digit, weight)| u64::from(digit - b'0') * weight)
        .sum::<u64>();
    let parts: Vec<&str> = clean.split(':').collect();
    let secs = match parts.as_slice() {
        [h, m, s] => {
            let h: u64 = h.parse().ok()?;
            let m: u64 = m.parse().ok()?;
            let s: u64 = s.parse().ok()?;
            h.checked_mul(3600)?
                .checked_add(m.checked_mul(60)?)?
                .checked_add(s)?
        }
        [m, s] => {
            let m: u64 = m.parse().ok()?;
            let s: u64 = s.parse().ok()?;
            m.checked_mul(60)?.checked_add(s)?
        }
        [s] => s.parse().ok()?,
        _ => return None,
    };
    Some(secs.saturating_mul(1000).saturating_add(millis))
}

pub fn build_didl_lite(meta: &DidlMetadata) -> String {
    let id = escape_xml(&meta.id);
    let title = escape_xml(if meta.title.is_empty() {
        "WildString Track"
    } else {
        &meta.title
    });
    let artist = escape_xml(&meta.artist);
    let album = escape_xml(&meta.album);
    let stream_url = escape_xml(&meta.stream_url);
    let features = escape_xml(&dlna_features_for_mime(&meta.mime_type));
    let mime = escape_xml(if meta.mime_type.is_empty() {
        "audio/mpeg"
    } else {
        &meta.mime_type
    });

    let duration_attr = meta
        .duration_ms
        .filter(|ms| *ms > 0)
        .map(|ms| format!(" duration=\"{}\"", format_upnp_duration(ms)))
        .unwrap_or_default();

    let album_art_xml = meta
        .cover_url
        .as_deref()
        .filter(|u| !u.is_empty())
        .map(|u| format!("<upnp:albumArtURI>{}</upnp:albumArtURI>", escape_xml(u)))
        .unwrap_or_default();

    let artist_xml = if artist.is_empty() {
        String::new()
    } else {
        format!("<dc:creator>{artist}</dc:creator><upnp:artist>{artist}</upnp:artist>")
    };
    let album_xml = if album.is_empty() {
        String::new()
    } else {
        format!("<upnp:album>{album}</upnp:album>")
    };

    format!(
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" \
         xmlns:dc=\"http://purl.org/dc/elements/1.1/\" \
         xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">\
         <item id=\"{id}\" parentID=\"0\" restricted=\"1\">\
         <dc:title>{title}</dc:title>\
         {artist_xml}\
         {album_xml}\
         {album_art_xml}\
         <upnp:class>object.item.audioItem.musicTrack</upnp:class>\
         <res protocolInfo=\"http-get:*:{mime}:{features}\"{duration_attr}>{stream_url}</res>\
         </item>\
         </DIDL-Lite>"
    )
}

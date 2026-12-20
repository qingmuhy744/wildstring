use quick_xml::escape::escape;
use roxmltree::Document;
use serde::{Deserialize, Serialize};
use ws_core::{ApiError, ApiResult};

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ParsedEpisode {
    pub guid: String,
    pub title: String,
    pub description: String,
    pub audio_url: String,
    pub duration_seconds: i64,
    pub pub_date: String,
    pub episode_number: Option<i64>,
    pub season_number: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ParsedFeed {
    pub title: String,
    pub author: String,
    pub description: String,
    pub cover_url: String,
    pub show_type: String,
    pub episodes: Vec<ParsedEpisode>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OpmlEntry {
    pub title: String,
    pub feed_url: String,
    pub html_url: String,
}

pub fn parse_duration_seconds(raw: &str) -> i64 {
    let s = raw.trim();
    if s.is_empty() {
        return 0;
    }
    if let Ok(v) = s.parse::<f64>() {
        return v.max(0.0).round() as i64;
    }
    let parts: Vec<&str> = s.split(':').collect();
    match parts.len() {
        2 => {
            let m = parts[0].trim().parse::<i64>().unwrap_or(0);
            let sec = parts[1].trim().parse::<f64>().unwrap_or(0.0).round() as i64;
            (m * 60 + sec).max(0)
        }
        3 => {
            let h = parts[0].trim().parse::<i64>().unwrap_or(0);
            let m = parts[1].trim().parse::<i64>().unwrap_or(0);
            let sec = parts[2].trim().parse::<f64>().unwrap_or(0.0).round() as i64;
            (h * 3600 + m * 60 + sec).max(0)
        }
        _ => 0,
    }
}

pub fn parse_feed(bytes: &[u8]) -> ApiResult<ParsedFeed> {
    if let Ok(channel) = rss::Channel::read_from(bytes) {
        return Ok(parse_rss_channel(&channel, bytes));
    }
    if let Ok(feed) = atom_syndication::Feed::read_from(bytes) {
        return Ok(parse_atom_feed(&feed));
    }
    let text =
        std::str::from_utf8(bytes).map_err(|_| ApiError::unprocessable("invalid_feed_encoding"))?;
    parse_feed_fallback(text)
}

fn parse_rss_channel(channel: &rss::Channel, raw_bytes: &[u8]) -> ParsedFeed {
    let itunes = channel.itunes_ext();
    let author = itunes
        .and_then(|i| i.author())
        .or_else(|| channel.managing_editor())
        .unwrap_or("")
        .trim()
        .to_string();
    let cover_url = itunes
        .and_then(|i| i.image())
        .or_else(|| channel.image().map(|img| img.url()))
        .unwrap_or("")
        .trim()
        .to_string();
    let show_type = itunes
        .and_then(|i| i.r#type())
        .unwrap_or("")
        .trim()
        .to_lowercase();

    let mut episodes = Vec::new();
    for item in channel.items() {
        let Some(enc) = item.enclosure() else {
            continue;
        };
        let audio_url = enc.url().trim().to_string();
        if audio_url.is_empty() {
            continue;
        }
        let item_itunes = item.itunes_ext();
        let guid = item
            .guid()
            .map(|g| g.value().trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| audio_url.clone());
        let duration_seconds = item_itunes
            .and_then(|i| i.duration())
            .map(parse_duration_seconds)
            .unwrap_or(0);
        let episode_number = item_itunes
            .and_then(|i| i.episode())
            .and_then(|s| s.trim().parse::<i64>().ok());
        let season_number = item_itunes
            .and_then(|i| i.season())
            .and_then(|s| s.trim().parse::<i64>().ok());
        episodes.push(ParsedEpisode {
            guid,
            title: item.title().unwrap_or("Untitled").trim().to_string(),
            description: item.description().unwrap_or("").trim().to_string(),
            audio_url,
            duration_seconds,
            pub_date: item.pub_date().unwrap_or("").trim().to_string(),
            episode_number,
            season_number,
        });
    }

    // If `itunes:type` wasn't extracted by `rss`, check with roxmltree
    let show_type = if show_type.is_empty() {
        std::str::from_utf8(raw_bytes)
            .ok()
            .and_then(|s| Document::parse(s).ok())
            .and_then(|doc| {
                doc.descendants()
                    .find(|n| n.has_tag_name("type") && n.tag_name().namespace().is_some())
                    .and_then(|n| n.text())
                    .map(|t| t.trim().to_lowercase())
            })
            .unwrap_or_default()
    } else {
        show_type
    };

    ParsedFeed {
        title: channel.title().trim().to_string(),
        author,
        description: channel.description().trim().to_string(),
        cover_url,
        show_type,
        episodes,
    }
}

fn parse_atom_feed(feed: &atom_syndication::Feed) -> ParsedFeed {
    let author = feed
        .authors()
        .first()
        .map(|a| a.name().trim().to_string())
        .unwrap_or_default();
    let cover_url = feed
        .logo()
        .or_else(|| feed.icon())
        .unwrap_or("")
        .trim()
        .to_string();
    let mut episodes = Vec::new();
    for entry in feed.entries() {
        let audio_url = entry
            .links()
            .iter()
            .find(|l| {
                l.rel() == "enclosure"
                    || l.mime_type()
                        .map(|m| m.starts_with("audio/"))
                        .unwrap_or(false)
            })
            .map(|l| l.href().trim().to_string())
            .unwrap_or_default();
        if audio_url.is_empty() {
            continue;
        }
        let guid = if entry.id().trim().is_empty() {
            audio_url.clone()
        } else {
            entry.id().trim().to_string()
        };
        let description = entry
            .summary()
            .map(|t| t.as_str())
            .or_else(|| entry.content().and_then(|c| c.value()))
            .unwrap_or("")
            .trim()
            .to_string();
        let pub_date = entry
            .published()
            .or_else(|| Some(entry.updated()))
            .map(|d| d.to_rfc3339())
            .unwrap_or_default();
        episodes.push(ParsedEpisode {
            guid,
            title: entry.title().as_str().trim().to_string(),
            description,
            audio_url,
            duration_seconds: 0,
            pub_date,
            episode_number: None,
            season_number: None,
        });
    }
    ParsedFeed {
        title: feed.title().as_str().trim().to_string(),
        author,
        description: feed
            .subtitle()
            .map(|s| s.as_str().trim().to_string())
            .unwrap_or_default(),
        cover_url,
        show_type: String::new(),
        episodes,
    }
}

fn parse_feed_fallback(text: &str) -> ApiResult<ParsedFeed> {
    let doc = Document::parse(text).map_err(|_| ApiError::unprocessable("invalid_feed_xml"))?;
    let child_text = |parent: roxmltree::Node, name: &str| -> String {
        parent
            .children()
            .find(|n| n.is_element() && n.tag_name().name() == name)
            .and_then(|n| n.text())
            .unwrap_or("")
            .trim()
            .to_string()
    };
    let root = doc
        .descendants()
        .find(|n| {
            n.is_element() && (n.tag_name().name() == "channel" || n.tag_name().name() == "feed")
        })
        .ok_or_else(|| ApiError::unprocessable("invalid_feed_structure"))?;
    let mut episodes = Vec::new();
    for item in root.children().filter(|n| {
        n.is_element() && (n.tag_name().name() == "item" || n.tag_name().name() == "entry")
    }) {
        let audio_url = item
            .children()
            .find(|n| n.is_element() && n.tag_name().name() == "enclosure")
            .and_then(|n| n.attribute("url"))
            .unwrap_or("")
            .trim()
            .to_string();
        if audio_url.is_empty() {
            continue;
        }
        let guid = {
            let g = child_text(item, "guid");
            if g.is_empty() {
                audio_url.clone()
            } else {
                g
            }
        };
        episodes.push(ParsedEpisode {
            guid,
            title: child_text(item, "title"),
            description: child_text(item, "description"),
            audio_url,
            duration_seconds: parse_duration_seconds(&child_text(item, "duration")),
            pub_date: child_text(item, "pubDate"),
            episode_number: child_text(item, "episode").parse().ok(),
            season_number: child_text(item, "season").parse().ok(),
        });
    }
    Ok(ParsedFeed {
        title: child_text(root, "title"),
        author: child_text(root, "author"),
        description: child_text(root, "description"),
        cover_url: String::new(),
        show_type: String::new(),
        episodes,
    })
}

pub fn parse_opml(xml: &str) -> ApiResult<Vec<OpmlEntry>> {
    let doc = Document::parse(xml).map_err(|_| ApiError::unprocessable("invalid_opml_xml"))?;
    let mut entries = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for node in doc
        .descendants()
        .filter(|n| n.is_element() && n.tag_name().name() == "outline")
    {
        let Some(feed_url) = node
            .attribute("xmlUrl")
            .or_else(|| node.attribute("xmlurl"))
        else {
            continue;
        };
        let feed_url = feed_url.trim().to_string();
        if feed_url.is_empty() || !seen.insert(feed_url.clone()) {
            continue;
        }
        let title = node
            .attribute("title")
            .or_else(|| node.attribute("text"))
            .unwrap_or(&feed_url)
            .trim()
            .to_string();
        let html_url = node.attribute("htmlUrl").unwrap_or("").trim().to_string();
        entries.push(OpmlEntry {
            title,
            feed_url,
            html_url,
        });
    }
    Ok(entries)
}

pub fn render_opml(podcasts: &[(String, String)]) -> String {
    let mut out = String::from(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
         <opml version=\"2.0\">\n\
         <head><title>WildString Podcasts</title></head>\n\
         <body>\n",
    );
    for (title, feed_url) in podcasts {
        let t = escape(title);
        let u = escape(feed_url);
        out.push_str(&format!(
            "  <outline type=\"rss\" text=\"{t}\" title=\"{t}\" xmlUrl=\"{u}\" />\n"
        ));
    }
    out.push_str("</body>\n</opml>\n");
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_rss_feed_basic() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Test Show</title>
            <description>About test</description>
            <itunes:author>Host A</itunes:author>
            <itunes:image href="https://example.com/cover.jpg"/>
            <itunes:type>episodic</itunes:type>
            <item>
              <guid>ep-1</guid>
              <title>Episode 1</title>
              <description>First</description>
              <pubDate>Mon, 01 Jan 2024 00:00:00 GMT</pubDate>
              <enclosure url="https://example.com/ep1.mp3" type="audio/mpeg" length="12345"/>
              <itunes:duration>12:34</itunes:duration>
              <itunes:episode>1</itunes:episode>
            </item>
          </channel>
        </rss>"#;
        let feed = parse_feed(xml.as_bytes()).unwrap();
        assert_eq!(feed.title, "Test Show");
        assert_eq!(feed.author, "Host A");
        assert_eq!(feed.cover_url, "https://example.com/cover.jpg");
        assert_eq!(feed.show_type, "episodic");
        assert_eq!(feed.episodes.len(), 1);
        assert_eq!(feed.episodes[0].duration_seconds, 754);
        assert_eq!(feed.episodes[0].episode_number, Some(1));
    }

    #[test]
    fn parse_and_render_opml_roundtrip() {
        let entries = vec![
            (
                "Show One".to_string(),
                "https://example.com/1.xml".to_string(),
            ),
            (
                "A & B".to_string(),
                "https://example.com/2.xml?x=1&y=2".to_string(),
            ),
        ];
        let xml = render_opml(&entries);
        let parsed = parse_opml(&xml).unwrap();
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].title, "Show One");
        assert_eq!(parsed[1].title, "A & B");
        assert_eq!(parsed[1].feed_url, "https://example.com/2.xml?x=1&y=2");
    }

    #[test]
    fn duration_parsing() {
        assert_eq!(parse_duration_seconds("90"), 90);
        assert_eq!(parse_duration_seconds("05:30"), 330);
        assert_eq!(parse_duration_seconds("01:02:03"), 3723);
        assert_eq!(parse_duration_seconds(""), 0);
    }
}

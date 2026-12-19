use std::path::Path;

use lofty::config::ParseOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::{Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioMetadata {
    pub title: String,
    pub title_source: String,
    pub artists: Vec<String>,
    pub album: Option<String>,
    pub album_artists: Vec<String>,
    pub track_number: Option<i64>,
    pub disc_number: Option<i64>,
    pub duration_ms: i64,
    pub format: String,
    pub sample_rate: Option<i64>,
    pub channels: Option<i64>,
    pub bitrate_kbps: Option<i64>,
    pub has_cover: bool,
    pub lyrics: Option<String>,
    pub year: Option<i64>,
    pub genre: Option<String>,
    pub extra: serde_json::Value,
}

#[derive(Debug, Clone)]
pub struct EmbeddedCover {
    pub data: Vec<u8>,
    pub mime: String,
}

fn split_multi(raw: Vec<String>) -> Vec<String> {
    let mut out = Vec::new();
    for v in raw {
        let trimmed = v.trim();
        if !trimmed.is_empty() && !out.iter().any(|x: &String| x == trimmed) {
            out.push(trimmed.to_string());
        }
    }
    out
}

pub fn infer_format(path: &Path) -> String {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("mp3") => "mp3".to_string(),
        Some("flac") => "flac".to_string(),
        Some("m4a") | Some("mp4") | Some("aac") => "m4a".to_string(),
        Some("ogg") => "ogg".to_string(),
        Some("opus") => "opus".to_string(),
        Some("wav") => "wav".to_string(),
        Some("aiff") | Some("aif") => "aiff".to_string(),
        _ => "unknown".to_string(),
    }
}

pub fn read_audio_metadata(path: &Path, read_cover: bool) -> anyhow::Result<(AudioMetadata, Option<EmbeddedCover>)> {
    let parse_opts = if read_cover {
        ParseOptions::new()
    } else {
        ParseOptions::new().read_cover_art(true)
    };
    let tagged = Probe::open(path)?.options(parse_opts).read()?;
    let props = tagged.properties();
    let duration_ms = props.duration().as_millis() as i64;
    let sample_rate = props.sample_rate().map(|v| v as i64);
    let channels = props.channels().map(|v| v as i64);
    let bitrate_kbps = props.audio_bitrate().map(|v| v as i64);

    let tag = tagged.primary_tag().or_else(|| tagged.first_tag());
    let file_stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Unknown")
        .to_string();

    let (title, title_source, artists, album, album_artists, track_number, disc_number, lyrics, year, genre, cover_opt) =
        if let Some(t) = tag {
            let title_raw = t.title().map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
            let (title, title_source) = match title_raw {
                Some(s) => (s, "tag".to_string()),
                None => (file_stem, "filename".to_string()),
            };
            let artists = split_multi(
                t.get_strings(&ItemKey::TrackArtist)
                    .map(ToString::to_string)
                    .collect(),
            );
            let artists = if artists.is_empty() {
                t.artist()
                    .map(|a| vec![a.trim().to_string()])
                    .filter(|v| !v[0].is_empty())
                    .unwrap_or_default()
            } else {
                artists
            };
            let album = t
                .album()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            let album_artists = split_multi(
                t.get_strings(&ItemKey::AlbumArtist)
                    .map(ToString::to_string)
                    .collect(),
            );
            let track_number = t.track().map(|v| v as i64).filter(|&v| v > 0);
            let disc_number = t.disk().map(|v| v as i64).filter(|&v| v > 0);
            let lyrics = t
                .get_string(&ItemKey::Lyrics)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string);
            let year = t.year().map(|v| v as i64).filter(|&v| v > 0);
            let genre = t
                .genre()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());

            let pic = select_front_picture(t.pictures());
            let cover_opt = pic.map(|p| EmbeddedCover {
                data: p.data().to_vec(),
                mime: p
                    .mime_type()
                    .map(|m| m.as_str().to_string())
                    .unwrap_or_else(|| "image/jpeg".to_string()),
            });
            (
                title,
                title_source,
                artists,
                album,
                album_artists,
                track_number,
                disc_number,
                lyrics,
                year,
                genre,
                cover_opt,
            )
        } else {
            (
                file_stem,
                "filename".to_string(),
                vec![],
                None,
                vec![],
                None,
                None,
                None,
                None,
                None,
                None,
            )
        };

    let has_cover = cover_opt.is_some();
    let mut extra = serde_json::Map::new();
    if let Some(y) = year {
        extra.insert("year".to_string(), serde_json::json!(y));
    }
    if let Some(ref g) = genre {
        extra.insert("genre".to_string(), serde_json::json!(g));
    }
    if let Some(b) = bitrate_kbps {
        extra.insert("bitrate_kbps".to_string(), serde_json::json!(b));
    }

    let meta = AudioMetadata {
        title,
        title_source,
        artists,
        album,
        album_artists,
        track_number,
        disc_number,
        duration_ms: duration_ms.max(1),
        format: infer_format(path),
        sample_rate,
        channels,
        bitrate_kbps,
        has_cover,
        lyrics,
        year,
        genre,
        extra: serde_json::Value::Object(extra),
    };
    Ok((meta, if read_cover { cover_opt } else { None }))
}

pub fn read_embedded_cover(path: &Path) -> anyhow::Result<Option<EmbeddedCover>> {
    let tagged = Probe::open(path)?.read()?;
    for tag in tagged.tags() {
        if let Some(p) = select_front_picture(tag.pictures()) {
            return Ok(Some(EmbeddedCover {
                data: p.data().to_vec(),
                mime: p
                    .mime_type()
                    .map(|m| m.as_str().to_string())
                    .unwrap_or_else(|| "image/jpeg".to_string()),
            }));
        }
    }
    Ok(None)
}

fn select_front_picture(pics: &[Picture]) -> Option<&Picture> {
    pics.iter()
        .find(|p| p.pic_type() == PictureType::CoverFront)
        .or_else(|| pics.first())
}

pub fn file_sha256(path: &Path) -> std::io::Result<String> {
    use std::io::Read;
    let mut file = std::fs::File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

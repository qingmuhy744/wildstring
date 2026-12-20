use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::Path;

use roxmltree::{Document, Node};
use serde::{Deserialize, Serialize};
use ws_core::{ApiError, ApiResult};
use zip::ZipArchive;

use crate::txt::TextBlock;

/// Global hard cap on parsed blocks across an entire EPUB spine to prevent memory bombs.
pub const MAX_EPUB_TOTAL_BLOCKS: usize = 200_000;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EpubChapter {
    pub spine_index: usize,
    pub href: String,
    pub title: String,
    pub level: i64,
    pub block_count: usize,
    pub char_count: usize,
    pub start_global_char: usize,
    pub blocks: Vec<TextBlock>,
}

#[derive(Debug, Clone, Default)]
pub struct EpubMetadata {
    pub title: Option<String>,
    pub authors: Vec<String>,
    pub language: Option<String>,
    pub publisher: Option<String>,
    pub description: Option<String>,
    pub isbn: Option<String>,
    pub cover_href: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ParsedEpub {
    pub metadata: EpubMetadata,
    pub chapters: Vec<EpubChapter>,
    pub total_chars: usize,
    pub truncated_by_block_cap: bool,
    pub total_blocks: usize,
}

fn read_zip_entry(archive: &mut ZipArchive<std::fs::File>, name: &str) -> Option<Vec<u8>> {
    // Try exact match first, then case-insensitive / normalized match
    if let Ok(mut entry) = archive.by_name(name) {
        let mut buf = Vec::new();
        entry.read_to_end(&mut buf).ok()?;
        return Some(buf);
    }
    let target = normalize_zip_path(name);
    for i in 0..archive.len() {
        let Ok(mut entry) = archive.by_index(i) else {
            continue;
        };
        let Ok(entry_name) = entry.name() else {
            continue;
        };
        if normalize_zip_path(&entry_name) == target {
            let mut buf = Vec::new();
            entry.read_to_end(&mut buf).ok()?;
            return Some(buf);
        }
    }
    None
}

pub fn normalize_zip_path(path: &str) -> String {
    let decoded = path.split('#').next().unwrap_or(path);
    let mut parts: Vec<&str> = Vec::new();
    let replaced = decoded.replace('\\', "/");
    for seg in replaced.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            s => parts.push(s),
        }
    }
    parts.join("/")
}

fn resolve_relative_zip_path(base_dir: &str, href: &str) -> String {
    let clean_href = href.split('#').next().unwrap_or(href);
    let combined = if base_dir.is_empty() {
        clean_href.to_string()
    } else if clean_href.starts_with('/') {
        clean_href.trim_start_matches('/').to_string()
    } else {
        format!("{base_dir}/{clean_href}")
    };
    normalize_zip_path(&combined)
}

fn find_opf_path(archive: &mut ZipArchive<std::fs::File>) -> ApiResult<String> {
    if let Some(bytes) = read_zip_entry(archive, "META-INF/container.xml") {
        let text = String::from_utf8_lossy(&bytes);
        if let Ok(doc) = Document::parse(&text) {
            for node in doc.descendants() {
                if node.tag_name().name() == "rootfile" {
                    if let Some(path) = node.attribute("full-path") {
                        return Ok(normalize_zip_path(path));
                    }
                }
            }
        }
    }
    // Fallback: locate first .opf in archive
    for i in 0..archive.len() {
        if let Ok(entry) = archive.by_index(i) {
            if let Ok(entry_name) = entry.name() {
                if entry_name.to_ascii_lowercase().ends_with(".opf") {
                    return Ok(normalize_zip_path(&entry_name));
                }
            }
        }
    }
    Err(ApiError::bad_request("epub_missing_opf"))
}

type ParsedOpf = (EpubMetadata, Vec<(String, String)>, Option<String>);

fn parse_opf(xml: &str, opf_dir: &str) -> ApiResult<ParsedOpf> {
    let doc =
        Document::parse(xml).map_err(|e| ApiError::bad_request(format!("invalid_opf_xml: {e}")))?;
    let mut meta = EpubMetadata::default();
    let mut manifest: HashMap<String, (String, String, String)> = HashMap::new(); // id -> (href, media_type, properties)
    let mut spine_ids: Vec<String> = Vec::new();
    let mut cover_meta_id: Option<String> = None;
    let mut nav_href: Option<String> = None;

    for node in doc.descendants() {
        match node.tag_name().name() {
            "title" if meta.title.is_none() => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    meta.title = Some(t.to_string());
                }
            }
            "creator" => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    meta.authors.push(t.to_string());
                }
            }
            "language" if meta.language.is_none() => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    meta.language = Some(t.to_string());
                }
            }
            "publisher" if meta.publisher.is_none() => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    meta.publisher = Some(t.to_string());
                }
            }
            "description" if meta.description.is_none() => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    meta.description = Some(t.to_string());
                }
            }
            "identifier" if meta.isbn.is_none() => {
                if let Some(t) = node.text().map(str::trim).filter(|s| !s.is_empty()) {
                    let digits: String = t.chars().filter(|c| c.is_ascii_alphanumeric()).collect();
                    if digits.len() == 10 || digits.len() == 13 {
                        meta.isbn = Some(digits);
                    }
                }
            }
            "meta" => {
                if node.attribute("name") == Some("cover") {
                    cover_meta_id = node.attribute("content").map(str::to_string);
                }
            }
            "item" => {
                if let (Some(id), Some(href)) = (node.attribute("id"), node.attribute("href")) {
                    let media_type = node.attribute("media-type").unwrap_or("").to_string();
                    let props = node.attribute("properties").unwrap_or("").to_string();
                    let full_href = resolve_relative_zip_path(opf_dir, href);
                    if props.split_whitespace().any(|p| p == "cover-image") {
                        meta.cover_href = Some(full_href.clone());
                    }
                    if props.split_whitespace().any(|p| p == "nav") {
                        nav_href = Some(full_href.clone());
                    }
                    manifest.insert(id.to_string(), (full_href, media_type, props));
                }
            }
            "itemref" => {
                if let Some(idref) = node.attribute("idref") {
                    spine_ids.push(idref.to_string());
                }
            }
            _ => {}
        }
    }

    if meta.cover_href.is_none() {
        if let Some(cid) = cover_meta_id {
            if let Some((href, _, _)) = manifest.get(&cid) {
                meta.cover_href = Some(href.clone());
            }
        }
    }

    let spine: Vec<(String, String)> = spine_ids
        .into_iter()
        .filter_map(|id| {
            manifest
                .get(&id)
                .map(|(href, mt, _)| (href.clone(), mt.clone()))
        })
        .collect();

    Ok((meta, spine, nav_href))
}

fn collect_inline_text(node: Node<'_, '_>, out: &mut String) {
    if node.is_text() {
        if let Some(t) = node.text() {
            out.push_str(t);
        }
        return;
    }
    if node.is_element() {
        let name = node.tag_name().name();
        if matches!(name, "script" | "style" | "head" | "title") {
            return;
        }
        if name == "br" {
            out.push('\n');
            return;
        }
        for child in node.children() {
            collect_inline_text(child, out);
        }
    }
}

fn normalize_ws(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn extract_blocks_from_node(
    node: Node<'_, '_>,
    doc_dir: &str,
    blocks: &mut Vec<TextBlock>,
    remaining_budget: usize,
) {
    if blocks.len() >= remaining_budget {
        return;
    }
    if !node.is_element() {
        return;
    }
    let tag = node.tag_name().name().to_ascii_lowercase();
    if matches!(
        tag.as_str(),
        "script" | "style" | "head" | "svg" | "noscript"
    ) {
        return;
    }
    if matches!(tag.as_str(), "img" | "image") {
        let raw_src = node
            .attribute("src")
            .or_else(|| node.attribute("href"))
            .or_else(|| node.attribute(("http://www.w3.org/1999/xlink", "href")));
        if let Some(src) = raw_src {
            let resolved = resolve_relative_zip_path(doc_dir, src);
            let idx = blocks.len();
            blocks.push(TextBlock {
                index: idx,
                kind: "img".to_string(),
                text: node.attribute("alt").unwrap_or("").to_string(),
                src: Some(resolved),
                alt: node.attribute("alt").map(str::to_string),
            });
        }
        return;
    }
    if matches!(
        tag.as_str(),
        "h1" | "h2" | "h3" | "h4" | "p" | "li" | "blockquote" | "pre"
    ) {
        let mut text = String::new();
        collect_inline_text(node, &mut text);
        let cleaned = if tag == "pre" {
            text.trim().to_string()
        } else {
            normalize_ws(&text)
        };
        if !cleaned.is_empty() {
            let idx = blocks.len();
            blocks.push(TextBlock {
                index: idx,
                kind: tag,
                text: cleaned,
                src: None,
                alt: None,
            });
        }
        // Still extract nested images inside p/blockquote
        for desc in node.descendants().skip(1) {
            if blocks.len() >= remaining_budget {
                break;
            }
            if desc.is_element() && desc.tag_name().name().eq_ignore_ascii_case("img") {
                if let Some(src) = desc.attribute("src") {
                    let resolved = resolve_relative_zip_path(doc_dir, src);
                    let idx = blocks.len();
                    blocks.push(TextBlock {
                        index: idx,
                        kind: "img".to_string(),
                        text: desc.attribute("alt").unwrap_or("").to_string(),
                        src: Some(resolved),
                        alt: desc.attribute("alt").map(str::to_string),
                    });
                }
            }
        }
        return;
    }
    if tag == "hr" {
        let idx = blocks.len();
        blocks.push(TextBlock {
            index: idx,
            kind: "hr".to_string(),
            text: "---".to_string(),
            src: None,
            alt: None,
        });
        return;
    }
    for child in node.children() {
        if blocks.len() >= remaining_budget {
            break;
        }
        extract_blocks_from_node(child, doc_dir, blocks, remaining_budget);
    }
}

/// Parse an XHTML/HTML chapter document into blocks, stripping tags gracefully if XML fails.
pub fn parse_xhtml_blocks(
    bytes: &[u8],
    doc_dir: &str,
    remaining_budget: usize,
) -> (Option<String>, Vec<TextBlock>) {
    let text = String::from_utf8_lossy(bytes);
    if let Ok(doc) = Document::parse(&text) {
        let mut title = None;
        for n in doc.descendants() {
            if n.is_element() && n.tag_name().name().eq_ignore_ascii_case("title") {
                let t = n.text().map(normalize_ws).filter(|s| !s.is_empty());
                if t.is_some() {
                    title = t;
                    break;
                }
            }
        }
        let mut blocks = Vec::new();
        let body = doc
            .descendants()
            .find(|n| n.is_element() && n.tag_name().name().eq_ignore_ascii_case("body"))
            .unwrap_or_else(|| doc.root_element());
        extract_blocks_from_node(body, doc_dir, &mut blocks, remaining_budget);
        if title.is_none() {
            title = blocks
                .iter()
                .find(|b| matches!(b.kind.as_str(), "h1" | "h2" | "h3"))
                .map(|b| b.text.clone());
        }
        return (title, blocks);
    }

    // Fallback: regex tag strip for non-well-formed HTML
    let mut blocks = Vec::new();
    let stripped = strip_html_tags(&text);
    for line in stripped.split('\n') {
        if blocks.len() >= remaining_budget {
            break;
        }
        let c = normalize_ws(line);
        if !c.is_empty() {
            let idx = blocks.len();
            blocks.push(TextBlock {
                index: idx,
                kind: "p".to_string(),
                text: c,
                src: None,
                alt: None,
            });
        }
    }
    (None, blocks)
}

fn strip_html_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => {
                in_tag = true;
                out.push('\n');
            }
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out
}

pub fn parse_epub_file(path: &Path, fallback_title: &str) -> ApiResult<ParsedEpub> {
    parse_epub_with_limit(path, fallback_title, MAX_EPUB_TOTAL_BLOCKS)
}

pub fn parse_epub_with_limit(
    path: &Path,
    fallback_title: &str,
    max_total_blocks: usize,
) -> ApiResult<ParsedEpub> {
    let file = std::fs::File::open(path)?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| ApiError::bad_request(format!("invalid_epub_zip: {e}")))?;

    let opf_path = find_opf_path(&mut archive)?;
    let opf_dir = opf_path
        .rsplit_once('/')
        .map(|(d, _)| d.to_string())
        .unwrap_or_default();

    let opf_bytes = read_zip_entry(&mut archive, &opf_path)
        .ok_or_else(|| ApiError::bad_request("epub_opf_unreadable"))?;
    let opf_xml = String::from_utf8_lossy(&opf_bytes);
    let (metadata, spine, _nav_href) = parse_opf(&opf_xml, &opf_dir)?;

    let mut chapters: Vec<EpubChapter> = Vec::new();
    let mut parsed_docs: HashSet<String> = HashSet::new();
    let mut global_char = 0usize;
    let mut total_blocks = 0usize;
    let mut truncated = false;

    for (raw_href, _media_type) in spine {
        let doc_path = normalize_zip_path(&raw_href);
        // Deduplicate repeated spine entries pointing at the same document (`parsedDocs` dedup)
        if !parsed_docs.insert(doc_path.clone()) {
            continue;
        }
        if total_blocks >= max_total_blocks {
            truncated = true;
            break;
        }
        let Some(bytes) = read_zip_entry(&mut archive, &doc_path) else {
            continue;
        };
        let doc_dir = doc_path
            .rsplit_once('/')
            .map(|(d, _)| d.to_string())
            .unwrap_or_default();
        let remaining = max_total_blocks.saturating_sub(total_blocks);
        let (doc_title, blocks) = parse_xhtml_blocks(&bytes, &doc_dir, remaining);
        if total_blocks + blocks.len() >= max_total_blocks && remaining > 0 {
            truncated = true;
        }
        let block_count = blocks.len();
        total_blocks += block_count;
        let char_count: usize = blocks.iter().map(|b| b.text.chars().count()).sum();
        let start = global_char;
        global_char += char_count;
        let spine_index = chapters.len();
        let title = doc_title.unwrap_or_else(|| {
            if spine_index == 0 {
                metadata
                    .title
                    .clone()
                    .unwrap_or_else(|| fallback_title.to_string())
            } else {
                format!("Chapter {}", spine_index + 1)
            }
        });
        let level = if blocks
            .iter()
            .any(|b| matches!(b.kind.as_str(), "h1" | "h2"))
        {
            1
        } else {
            0
        };
        chapters.push(EpubChapter {
            spine_index,
            href: doc_path,
            title,
            level,
            block_count,
            char_count,
            start_global_char: start,
            blocks,
        });
    }

    Ok(ParsedEpub {
        metadata,
        chapters,
        total_chars: global_char,
        truncated_by_block_cap: truncated,
        total_blocks,
    })
}

pub fn read_epub_asset(path: &Path, asset_path: &str) -> ApiResult<(Vec<u8>, String)> {
    let cleaned = normalize_zip_path(asset_path);
    if cleaned.is_empty() || cleaned.contains("..") {
        return Err(ApiError::forbidden("invalid_asset_path"));
    }
    let file = std::fs::File::open(path)?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| ApiError::bad_request(format!("invalid_epub_zip: {e}")))?;
    let bytes = read_zip_entry(&mut archive, &cleaned)
        .ok_or_else(|| ApiError::not_found("epub_asset_not_found"))?;
    let mime = mime_guess::from_path(&cleaned)
        .first_or_octet_stream()
        .to_string();
    Ok((bytes, mime))
}

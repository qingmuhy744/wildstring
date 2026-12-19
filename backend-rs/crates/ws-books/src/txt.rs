use std::sync::LazyLock;
use encoding_rs::{GB18030, UTF_16BE, UTF_16LE, UTF_8};
use regex::Regex;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TextBlock {
    pub index: usize,
    pub kind: String, // "p", "h1", "h2", "h3", "blockquote", "pre", "li", "hr", "img"
    pub text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub src: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub alt: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TxtChapter {
    pub spine_index: usize,
    pub title: String,
    pub level: i64,
    pub block_count: usize,
    pub char_count: usize,
    pub start_global_char: usize,
    pub blocks: Vec<TextBlock>,
}

#[derive(Debug, Clone)]
pub struct ParsedTxt {
    pub encoding: String,
    pub chapters: Vec<TxtChapter>,
    pub total_chars: usize,
}

static CHAPTER_HEADING_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(?x)
        ^(?:
            第\s*[0-9零一二三四五六七八九十百千万两]+\s*[章节回卷部篇集]
            |Chapter\s+\d+
            |CHAPTER\s+\d+
            |Part\s+[0-9IVXLC]+
            |Book\s+[0-9IVXLC]+
            |Prologue|Epilogue|序章|序言|楔子|引子|尾声|后记|番外|前言
        )(?:[\s:：.\-—、].{0,80})?$
        ",
    )
    .expect("valid chapter regex")
});

/// Decode TXT bytes automatically detecting BOM, strict UTF-8, or falling back to GB18030.
pub fn decode_txt_bytes(bytes: &[u8]) -> (String, String) {
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        let (cow, _, _) = UTF_8.decode(&bytes[3..]);
        return (cow.into_owned(), "utf-8-sig".to_string());
    }
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let (cow, _, _) = UTF_16LE.decode(&bytes[2..]);
        return (cow.into_owned(), "utf-16le".to_string());
    }
    if bytes.starts_with(&[0xFE, 0xFF]) {
        let (cow, _, _) = UTF_16BE.decode(&bytes[2..]);
        return (cow.into_owned(), "utf-16be".to_string());
    }
    match std::str::from_utf8(bytes) {
        Ok(s) => (s.to_string(), "utf-8".to_string()),
        Err(_) => {
            let (cow, _, had_errors) = GB18030.decode(bytes);
            if !had_errors {
                (cow.into_owned(), "gb18030".to_string())
            } else {
                // Still prefer GB18030 replacement over crashing
                (cow.into_owned(), "gb18030-lossy".to_string())
            }
        }
    }
}

pub fn parse_txt_bytes(bytes: &[u8], fallback_title: &str) -> ParsedTxt {
    let (raw, encoding) = decode_txt_bytes(bytes);
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");

    let mut chapters: Vec<TxtChapter> = Vec::new();
    let mut cur_title = fallback_title.to_string();
    let mut cur_level: i64 = 0;
    let mut cur_blocks: Vec<TextBlock> = Vec::new();
    let mut global_char = 0usize;

    let flush = |chapters: &mut Vec<TxtChapter>,
                 title: String,
                 level: i64,
                 blocks: Vec<TextBlock>,
                 global_char: &mut usize| {
        if blocks.is_empty() && level == 0 {
            return;
        }
        let char_count: usize = blocks.iter().map(|b| b.text.chars().count()).sum();
        let block_count = blocks.len();
        let start = *global_char;
        *global_char += char_count;
        let idx = chapters.len();
        chapters.push(TxtChapter {
            spine_index: idx,
            title,
            level,
            block_count,
            char_count,
            start_global_char: start,
            blocks,
        });
    };

    for line in normalized.split('\n') {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.chars().count() <= 100 && CHAPTER_HEADING_RE.is_match(trimmed) {
            if !cur_blocks.is_empty() || cur_level > 0 {
                flush(
                    &mut chapters,
                    cur_title,
                    cur_level,
                    std::mem::take(&mut cur_blocks),
                    &mut global_char,
                );
            }
            cur_title = trimmed.to_string();
            cur_level = 1;
            cur_blocks.push(TextBlock {
                index: 0,
                kind: "h2".to_string(),
                text: trimmed.to_string(),
                src: None,
                alt: None,
            });
            continue;
        }
        let idx = cur_blocks.len();
        cur_blocks.push(TextBlock {
            index: idx,
            kind: "p".to_string(),
            text: trimmed.to_string(),
            src: None,
            alt: None,
        });
    }

    if !cur_blocks.is_empty() || chapters.is_empty() {
        flush(
            &mut chapters,
            cur_title,
            cur_level,
            cur_blocks,
            &mut global_char,
        );
    }

    // Fallback chunking if the whole file is a single giant chapter (> 120k chars)
    if chapters.len() == 1 && chapters[0].char_count > 120_000 {
        let single = chapters.remove(0);
        let mut chunk_blocks: Vec<TextBlock> = Vec::new();
        let mut chunk_chars = 0usize;
        let mut pos = 0usize;
        for b in single.blocks {
            let blen = b.text.chars().count();
            chunk_chars += blen;
            let idx = chunk_blocks.len();
            chunk_blocks.push(TextBlock { index: idx, ..b });
            if chunk_chars >= 40_000 {
                let part = chapters.len() + 1;
                chapters.push(TxtChapter {
                    spine_index: chapters.len(),
                    title: format!("{} ({})", single.title, part),
                    level: 1,
                    block_count: chunk_blocks.len(),
                    char_count: chunk_chars,
                    start_global_char: pos,
                    blocks: std::mem::take(&mut chunk_blocks),
                });
                pos += chunk_chars;
                chunk_chars = 0;
            }
        }
        if !chunk_blocks.is_empty() {
            let part = chapters.len() + 1;
            chapters.push(TxtChapter {
                spine_index: chapters.len(),
                title: format!("{} ({})", single.title, part),
                level: 1,
                block_count: chunk_blocks.len(),
                char_count: chunk_chars,
                start_global_char: pos,
                blocks: chunk_blocks,
            });
        }
    }

    ParsedTxt {
        encoding,
        chapters,
        total_chars: global_char,
    }
}

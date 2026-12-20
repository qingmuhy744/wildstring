//! Two-stage deterministic transcript-to-ebook anchor aligner.
//! Matches Python `wildstring/books/references.py`.

use std::collections::{HashMap, HashSet};
use std::path::Path;

use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use unicode_normalization::UnicodeNormalization;
use ws_core::{ApiError, ApiResult, AppState, AuthUser};

use crate::access::{require_book_row, sha256_hex};
use crate::epub::parse_epub_file;
use crate::txt::parse_txt_bytes;

#[derive(Debug, Clone)]
pub struct EbookEditionRow {
    pub format: String,
    pub managed_path: String,
    pub sha256: String,
    pub cache_key: String,
    pub spine_count: usize,
}

#[derive(Debug, Clone)]
pub struct ChapterBlock {
    pub block_index: i64,
    pub text: String,
}

#[derive(Debug, Clone)]
pub struct TranscriptSegment {
    pub start: f64,
    pub end: f64,
    pub text: String,
}

pub fn edition(
    conn: &Connection,
    user: &AuthUser,
    book_id: &str,
    expected_revision: Option<&str>,
) -> ApiResult<(EbookEditionRow, String)> {
    let _book = require_book_row(conn, user, book_id)?;
    let row: Option<EbookEditionRow> = conn
        .query_row(
            "SELECT format, managed_path, sha256, COALESCE(cache_key, ''), spine_count \
             FROM book_ebooks WHERE book_id = ?",
            params![book_id],
            |r| {
                Ok(EbookEditionRow {
                    format: r.get(0)?,
                    managed_path: r.get(1)?,
                    sha256: r.get(2)?,
                    cache_key: r.get(3)?,
                    spine_count: r.get::<_, i64>(4)?.max(0) as usize,
                })
            },
        )
        .optional()?;
    let Some(ebook) = row else {
        return Err(ApiError::not_found("ebook_not_found"));
    };
    let rev = sha256_hex(format!("{}:{}", ebook.sha256, ebook.cache_key).as_bytes());
    if let Some(exp) = expected_revision {
        if exp != rev {
            return Err(ApiError::conflict("reader_edition_changed"));
        }
    }
    Ok((ebook, rev))
}

/// Load chapter blocks from Python-compatible `book_cache/<cache_key>/<spine>.json`,
/// falling back to parsing the managed TXT/EPUB file directly if not cached on disk.
pub fn load_all_chapters_blocks(
    state: &AppState,
    ebook: &EbookEditionRow,
    book_title: &str,
) -> ApiResult<Vec<(usize, Vec<ChapterBlock>)>> {
    if ebook.format == "pdf" {
        return Err(ApiError::unprocessable("book_text_unavailable"));
    }
    let cache_dir = state
        .config
        .data_dir
        .join("book_cache")
        .join(&ebook.cache_key);
    let has_all_cached = !ebook.cache_key.is_empty()
        && ebook.spine_count > 0
        && (0..ebook.spine_count).all(|i| cache_dir.join(format!("{i}.json")).is_file());

    if has_all_cached {
        let mut out = Vec::with_capacity(ebook.spine_count);
        for i in 0..ebook.spine_count {
            let p = cache_dir.join(format!("{i}.json"));
            let data = std::fs::read_to_string(&p)
                .map_err(|_| ApiError::not_found("book_chapter_not_found"))?;
            let val: Value = serde_json::from_str(&data)
                .map_err(|_| ApiError::not_found("book_chapter_not_found"))?;
            let blocks = val
                .get("blocks")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|b| {
                            Some(ChapterBlock {
                                block_index: b.get("block_index")?.as_i64()?,
                                text: b.get("text")?.as_str().unwrap_or("").to_string(),
                            })
                        })
                        .collect()
                })
                .unwrap_or_default();
            out.push((i, blocks));
        }
        return Ok(out);
    }

    let path = Path::new(&ebook.managed_path);
    match ebook.format.as_str() {
        "txt" => {
            let bytes =
                std::fs::read(path).map_err(|_| ApiError::not_found("book_chapter_not_found"))?;
            let parsed = parse_txt_bytes(&bytes, book_title);
            Ok(parsed
                .chapters
                .into_iter()
                .map(|c| {
                    let blocks = c
                        .blocks
                        .into_iter()
                        .map(|b| ChapterBlock {
                            block_index: b.index as i64,
                            text: b.text,
                        })
                        .collect();
                    (c.spine_index, blocks)
                })
                .collect())
        }
        "epub" => {
            let parsed = parse_epub_file(path, book_title)?;
            Ok(parsed
                .chapters
                .into_iter()
                .map(|c| {
                    let blocks = c
                        .blocks
                        .into_iter()
                        .map(|b| ChapterBlock {
                            block_index: b.index as i64,
                            text: b.text,
                        })
                        .collect();
                    (c.spine_index, blocks)
                })
                .collect())
        }
        _ => Err(ApiError::unprocessable("book_text_unavailable")),
    }
}

pub fn normalize(text: &str) -> String {
    text.nfkc()
        .flat_map(|c| c.to_lowercase())
        .filter(|c| c.is_alphanumeric())
        .collect()
}

fn char_ngrams(chars: &[char], width: usize) -> HashSet<String> {
    let mut set = HashSet::new();
    if chars.len() < width {
        return set;
    }
    for w in chars.windows(width) {
        set.insert(w.iter().collect());
    }
    set
}

fn median(values: &mut [usize]) -> usize {
    values.sort_unstable();
    values[values.len() / 2]
}

fn lis(items: &[(usize, (usize, usize, usize))]) -> Vec<usize> {
    let mut tails: Vec<(usize, usize, usize)> = Vec::new();
    let mut ends: Vec<usize> = Vec::new();
    let mut links: Vec<Option<usize>> = vec![None; items.len()];

    for (pos, &(_, key)) in items.iter().enumerate() {
        let i = tails.partition_point(|&t| t < key);
        links[pos] = if i > 0 { Some(ends[i - 1]) } else { None };
        if i == tails.len() {
            tails.push(key);
            ends.push(pos);
        } else {
            tails[i] = key;
            ends[i] = pos;
        }
    }

    let mut selected = Vec::new();
    let mut cursor = ends.last().copied();
    while let Some(c) = cursor {
        selected.push(c);
        cursor = links[c];
    }
    selected.reverse();
    selected
}

type NormChapter = (usize, Vec<(i64, Vec<char>)>);

fn format_matches(matches: &[Value], sampled: usize) -> Value {
    let first_spine = matches[0]["spine"].as_u64().unwrap_or(0);
    let last_spine = matches[matches.len() - 1]["spine"].as_u64().unwrap_or(0);
    let step = matches.len().div_ceil(30).max(1);
    let anchors: Vec<Value> = matches.iter().step_by(step).cloned().collect();
    json!({
        "status": "matched",
        "sampled": sampled,
        "hits": matches.len(),
        "range": [first_spine, last_spine],
        "anchors": anchors,
    })
}

fn empty_match(sampled: usize) -> Value {
    json!({
        "status": "insufficient",
        "sampled": sampled,
        "hits": 0,
        "range": Value::Null,
        "anchors": [],
    })
}

fn stage1_exact(
    seg_norm: &[(usize, Vec<char>)],
    chapter_list: &[NormChapter],
) -> (Vec<Value>, usize) {
    let width = 8usize;
    let mut samples: Vec<(usize, HashSet<String>)> = Vec::new();
    let mut wanted: HashSet<String> = HashSet::new();

    for (index, chars) in seg_norm {
        if chars.len() < width {
            continue;
        }
        let last = chars.len() - width;
        let mut offsets: Vec<usize> = (0..last).step_by(4).collect();
        if offsets.last().copied() != Some(last) {
            offsets.push(last);
        }
        if offsets.len() > 12 {
            let step = (offsets.len() / 12).max(1);
            let mut trimmed: Vec<usize> = offsets.iter().step_by(step).take(11).copied().collect();
            trimmed.push(last);
            offsets = trimmed;
        }
        let mut phrases = HashSet::new();
        for o in offsets {
            let key: String = chars[o..o + width].iter().collect();
            wanted.insert(key.clone());
            phrases.insert(key);
        }
        samples.push((*index, phrases));
    }

    if samples.is_empty() {
        return (Vec::new(), 0);
    }

    // Map unique 8-gram -> Option<(spine, block_index, offset)> (None = ambiguous duplicate)
    let mut found: HashMap<String, Option<(usize, i64, usize)>> = HashMap::new();
    for (spine, blocks) in chapter_list {
        for (block_index, chars) in blocks {
            if chars.len() < width {
                continue;
            }
            for j in 0..=chars.len() - width {
                let key: String = chars[j..j + width].iter().collect();
                if wanted.contains(&key) {
                    found.entry(key).and_modify(|v| *v = None).or_insert(Some((
                        *spine,
                        *block_index,
                        j,
                    )));
                }
            }
        }
    }

    let mut candidates: Vec<(usize, (usize, usize, usize))> = Vec::new();
    let mut candidate_blocks: Vec<i64> = Vec::new();
    for (index, phrases) in &samples {
        let mut counts: HashMap<(usize, i64), usize> = HashMap::new();
        let mut earliest: HashMap<(usize, i64), usize> = HashMap::new();
        for key in phrases {
            if let Some(Some((sp, bi, off))) = found.get(key) {
                let sb = (*sp, *bi);
                *counts.entry(sb).or_insert(0) += 1;
                earliest
                    .entry(sb)
                    .and_modify(|e| {
                        if *off < *e {
                            *e = *off;
                        }
                    })
                    .or_insert(*off);
            }
        }
        if counts.is_empty() {
            continue;
        }
        let total_hits: usize = counts.values().sum();
        let (&best_sb, &best_n) = counts
            .iter()
            .max_by_key(|&(_, c)| *c)
            .expect("counts not empty");
        if counts.len() == 1 || (best_n >= 2 && best_n * 2 > total_hits) {
            let off = earliest[&best_sb];
            candidates.push((*index, (best_sb.0, best_sb.1.max(0) as usize, off)));
            candidate_blocks.push(best_sb.1);
        }
    }

    let matches = lis(&candidates)
        .into_iter()
        .map(|pos| {
            json!({
                "segment": candidates[pos].0,
                "spine": candidates[pos].1.0,
                "block": candidate_blocks[pos],
            })
        })
        .collect();
    (matches, samples.len())
}

fn stage2_fuzzy(
    seg_norm: &[(usize, Vec<char>)],
    chapter_list: &[NormChapter],
) -> (Vec<Value>, usize) {
    let mut eligible: Vec<(usize, &Vec<char>, HashSet<String>)> = Vec::new();
    let mut wanted3: HashSet<String> = HashSet::new();
    for (index, chars) in seg_norm {
        if chars.len() >= 6 {
            let grams = char_ngrams(chars, 3);
            wanted3.extend(grams.iter().cloned());
            eligible.push((*index, chars, grams));
        }
    }
    if eligible.is_empty() || wanted3.is_empty() {
        return (Vec::new(), eligible.len());
    }

    let mut spine_grams: HashMap<usize, HashSet<String>> = HashMap::new();
    let mut df: HashMap<String, usize> = HashMap::new();
    let mut spine_order: HashMap<usize, usize> = HashMap::new();
    for (pos, (spine, blocks)) in chapter_list.iter().enumerate() {
        spine_order.insert(*spine, pos);
        let mut found_in_spine = HashSet::new();
        for (_, chars) in blocks {
            if chars.len() < 3 {
                continue;
            }
            for w in chars.windows(3) {
                let g: String = w.iter().collect();
                if wanted3.contains(&g) {
                    found_in_spine.insert(g);
                }
            }
        }
        if !found_in_spine.is_empty() {
            for g in &found_in_spine {
                *df.entry(g.clone()).or_insert(0) += 1;
            }
            spine_grams.insert(*spine, found_in_spine);
        }
    }

    let max_df = 6usize.max(chapter_list.len() / 8);
    let idf: HashMap<String, f64> = df
        .into_iter()
        .filter(|(_, count)| *count <= max_df)
        .map(|(g, count)| (g, 1.0 / count as f64))
        .collect();
    if idf.is_empty() {
        return (Vec::new(), eligible.len());
    }

    let bucket_count = (eligible.len() / 10).clamp(1, 6);
    let bucket_size = eligible.len().div_ceil(bucket_count);
    let mut spine_scores: HashMap<usize, f64> = HashMap::new();
    let mut chosen: HashSet<usize> = HashSet::new();
    for b in 0..bucket_count {
        let start = b * bucket_size;
        let end = ((b + 1) * bucket_size).min(eligible.len());
        if start >= end {
            continue;
        }
        let mut chunk_grams: HashSet<&str> = HashSet::new();
        for (_, _, grams) in &eligible[start..end] {
            for g in grams {
                if idf.contains_key(g) {
                    chunk_grams.insert(g.as_str());
                }
            }
        }
        if chunk_grams.is_empty() {
            continue;
        }
        let mut scored: Vec<(f64, usize)> = spine_grams
            .iter()
            .filter_map(|(&spine, s_grams)| {
                let score: f64 = s_grams
                    .iter()
                    .filter(|g| chunk_grams.contains(g.as_str()))
                    .map(|g| idf[g])
                    .sum();
                if score > 0.0 {
                    Some((score, spine))
                } else {
                    None
                }
            })
            .collect();
        scored.sort_by(|a, b| {
            b.0.partial_cmp(&a.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| b.1.cmp(&a.1))
        });
        for (score, spine) in scored.into_iter().take(3) {
            spine_scores
                .entry(spine)
                .and_modify(|s| *s = s.max(score))
                .or_insert(score);
            if let Some(&idx_pos) = spine_order.get(&spine) {
                for delta in [-1isize, 0, 1] {
                    let nb = idx_pos as isize + delta;
                    if nb >= 0 && (nb as usize) < chapter_list.len() {
                        let nb_spine = chapter_list[nb as usize].0;
                        chosen.insert(nb_spine);
                        spine_scores.entry(nb_spine).or_insert(score * 0.25);
                    }
                }
            }
        }
    }

    if chosen.is_empty() {
        return (Vec::new(), eligible.len());
    }
    if chosen.len() > 12 {
        let mut sorted: Vec<usize> = chosen.into_iter().collect();
        sorted.sort_by(|a, b| {
            let sa = spine_scores.get(a).copied().unwrap_or(0.0);
            let sb = spine_scores.get(b).copied().unwrap_or(0.0);
            sb.partial_cmp(&sa)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| a.cmp(b))
        });
        sorted.truncate(12);
        chosen = sorted.into_iter().collect();
    }

    let mut local5: HashMap<String, Option<(usize, i64, usize)>> = HashMap::new();
    let mut inv3: HashMap<String, Vec<(usize, i64, usize)>> = HashMap::new();
    let mut block_3g: HashMap<(usize, i64), HashSet<String>> = HashMap::new();
    let mut dropped3: HashSet<String> = HashSet::new();
    let mut total_candidate_blocks = 0usize;

    for (spine, blocks) in chapter_list {
        if !chosen.contains(spine) {
            continue;
        }
        for (block_index, chars) in blocks {
            if chars.len() < 3 {
                continue;
            }
            total_candidate_blocks += 1;
            let sb = (*spine, *block_index);
            let b_grams = char_ngrams(chars, 3);
            block_3g.insert(sb, b_grams);
            if chars.len() >= 5 {
                for j in 0..=chars.len() - 5 {
                    let k5: String = chars[j..j + 5].iter().collect();
                    local5.entry(k5).and_modify(|v| *v = None).or_insert(Some((
                        *spine,
                        *block_index,
                        j,
                    )));
                }
            }
            for j in 0..=chars.len() - 3 {
                let k3: String = chars[j..j + 3].iter().collect();
                if !wanted3.contains(&k3) || dropped3.contains(&k3) {
                    continue;
                }
                let entry = inv3.entry(k3.clone()).or_default();
                if entry.len() >= 12 {
                    dropped3.insert(k3.clone());
                    inv3.remove(&k3);
                } else {
                    entry.push((*spine, *block_index, j));
                }
            }
        }
    }

    let mut candidates: Vec<(usize, (usize, usize, usize))> = Vec::new();
    let mut candidate_blocks: Vec<i64> = Vec::new();
    for (seg_index, seg_chars, seg_3g) in &eligible {
        let mut u5_counts: HashMap<(usize, i64), usize> = HashMap::new();
        let mut inv3_counts: HashMap<(usize, i64), usize> = HashMap::new();
        let mut positions: HashMap<(usize, i64), Vec<usize>> = HashMap::new();

        if seg_chars.len() >= 5 {
            let mut seen5 = HashSet::new();
            for j in 0..=seg_chars.len() - 5 {
                let k5: String = seg_chars[j..j + 5].iter().collect();
                if !seen5.insert(k5.clone()) {
                    continue;
                }
                if let Some(Some((sp, bi, off))) = local5.get(&k5) {
                    let sb = (*sp, *bi);
                    *u5_counts.entry(sb).or_insert(0) += 1;
                    positions.entry(sb).or_default().push(*off);
                }
            }
        }
        for k3 in seg_3g {
            if let Some(locs) = inv3.get(k3) {
                let mut seen_blocks = HashSet::new();
                for &(sp, bi, off) in locs {
                    let sb = (sp, bi);
                    if seen_blocks.insert(sb) {
                        *inv3_counts.entry(sb).or_insert(0) += 1;
                        positions.entry(sb).or_default().push(off);
                    }
                }
            }
        }

        let mut cand_blocks: HashSet<(usize, i64)> = u5_counts
            .iter()
            .filter(|&(_, c)| *c >= 1)
            .map(|(&sb, _)| sb)
            .collect();
        for (&sb, &c) in &inv3_counts {
            if c >= 2 {
                cand_blocks.insert(sb);
            }
        }
        if cand_blocks.is_empty() {
            continue;
        }

        let mut ranked: Vec<(f64, usize, f64, (usize, i64))> = cand_blocks
            .into_iter()
            .map(|sb| {
                let b3 = &block_3g[&sb];
                let denom = seg_3g.len().min(b3.len());
                let dice3 = if denom > 0 {
                    seg_3g.intersection(b3).count() as f64 / denom as f64
                } else {
                    0.0
                };
                let u5 = u5_counts.get(&sb).copied().unwrap_or(0);
                let score = dice3 + (u5.min(3) as f64) * 0.25;
                (score, u5, dice3, sb)
            })
            .collect();
        ranked.sort_by(|a, b| {
            b.0.partial_cmp(&a.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| b.1.cmp(&a.1))
                .then_with(|| b.2.partial_cmp(&a.2).unwrap_or(std::cmp::Ordering::Equal))
        });

        let (best_score, best_u5, best_dice, best_sb) = ranked[0];
        let runner = ranked.get(1).copied();
        let passes_quality =
            (best_u5 >= 1 && best_dice >= 0.25) || (best_dice >= 0.42 && seg_3g.len() >= 4);
        let clear_winner = match runner {
            None => true,
            Some((rs, ru5, _, _)) => (best_score - rs) >= 0.08 || (best_u5 >= 1 && ru5 == 0),
        };
        if passes_quality && clear_winner {
            let mut pos_list = positions.remove(&best_sb).unwrap_or_default();
            let med_pos = if pos_list.is_empty() {
                0
            } else {
                median(&mut pos_list)
            };
            candidates.push((*seg_index, (best_sb.0, best_sb.1.max(0) as usize, med_pos)));
            candidate_blocks.push(best_sb.1);
        }
    }

    let matches: Vec<Value> = lis(&candidates)
        .into_iter()
        .map(|pos| {
            json!({
                "segment": candidates[pos].0,
                "spine": candidates[pos].1.0,
                "block": candidate_blocks[pos],
            })
        })
        .collect();
    if matches.is_empty() {
        return (Vec::new(), eligible.len());
    }
    let min_hits = if eligible.len() <= 8 { 2 } else { 3 };
    let distinct_blocks: HashSet<(u64, i64)> = matches
        .iter()
        .map(|m| {
            (
                m["spine"].as_u64().unwrap_or(0),
                m["block"].as_i64().unwrap_or(0),
            )
        })
        .collect();
    let span = matches[matches.len() - 1]["spine"].as_u64().unwrap_or(0)
        - matches[0]["spine"].as_u64().unwrap_or(0);
    let supported = matches.len() >= min_hits
        && matches.len() * 10 >= eligible.len()
        && distinct_blocks.len() >= total_candidate_blocks.clamp(1, 2)
        && (span as usize) <= matches.len().max(8);

    if supported {
        (matches, eligible.len())
    } else {
        (Vec::new(), eligible.len())
    }
}

/// Two-stage deterministic aligner matching Python `references.locate`.
pub fn locate(segments: &[TranscriptSegment], chapters: &[(usize, Vec<ChapterBlock>)]) -> Value {
    let chapter_list: Vec<NormChapter> = chapters
        .iter()
        .map(|(spine, blocks)| {
            let norm_blocks = blocks
                .iter()
                .map(|b| {
                    (
                        b.block_index,
                        normalize(&b.text).chars().collect::<Vec<char>>(),
                    )
                })
                .collect();
            (*spine, norm_blocks)
        })
        .collect();
    if segments.is_empty() || chapter_list.is_empty() {
        return empty_match(0);
    }
    let stride = segments.len().div_ceil(1500).max(1);
    let seg_norm: Vec<(usize, Vec<char>)> = (0..segments.len())
        .step_by(stride)
        .map(|idx| {
            (
                idx,
                normalize(&segments[idx].text)
                    .chars()
                    .collect::<Vec<char>>(),
            )
        })
        .collect();

    let (matches, sampled) = stage1_exact(&seg_norm, &chapter_list);
    if matches.len() >= 2 && matches.len() * 10 >= sampled {
        return format_matches(&matches, sampled);
    }
    let (fuzzy_matches, fuzzy_sampled) = stage2_fuzzy(&seg_norm, &chapter_list);
    if !fuzzy_matches.is_empty() {
        return format_matches(&fuzzy_matches, fuzzy_sampled);
    }
    empty_match(if fuzzy_sampled > 0 {
        fuzzy_sampled
    } else {
        sampled
    })
}

/// Align transcript segments onto a single chapter's blocks without interpolating gaps.
pub fn align_chapter_blocks(segments: &[TranscriptSegment], blocks: &[ChapterBlock]) -> Vec<Value> {
    if segments.is_empty() || blocks.is_empty() {
        return Vec::new();
    }
    let mut u6: HashMap<String, Option<(usize, usize)>> = HashMap::new();
    let mut inv3: HashMap<String, Vec<(usize, usize)>> = HashMap::new();
    let mut dropped3: HashSet<String> = HashSet::new();
    let mut block_3g: HashMap<usize, HashSet<String>> = HashMap::new();
    let mut block_index_by_order: Vec<i64> = Vec::with_capacity(blocks.len());
    let mut any_norm = false;

    for (order_idx, block) in blocks.iter().enumerate() {
        block_index_by_order.push(block.block_index);
        let chars: Vec<char> = normalize(&block.text).chars().collect();
        if chars.len() < 3 {
            continue;
        }
        any_norm = true;
        block_3g.insert(order_idx, char_ngrams(&chars, 3));
        if chars.len() >= 6 {
            for j in 0..=chars.len() - 6 {
                let k6: String = chars[j..j + 6].iter().collect();
                u6.entry(k6)
                    .and_modify(|v| *v = None)
                    .or_insert(Some((order_idx, j)));
            }
        }
        for j in 0..=chars.len() - 3 {
            let k3: String = chars[j..j + 3].iter().collect();
            if dropped3.contains(&k3) {
                continue;
            }
            let entry = inv3.entry(k3.clone()).or_default();
            if entry.len() >= 12 {
                dropped3.insert(k3.clone());
                inv3.remove(&k3);
            } else {
                entry.push((order_idx, j));
            }
        }
    }

    if !any_norm {
        return Vec::new();
    }

    let mut candidates: Vec<(usize, (usize, usize, usize))> = Vec::new();
    for (seg_idx, seg) in segments.iter().enumerate() {
        let chars: Vec<char> = normalize(&seg.text).chars().collect();
        if chars.len() < 6 {
            continue;
        }
        let mut matched_target: Option<(usize, usize)> = None;
        let mut counts6: HashMap<usize, usize> = HashMap::new();
        let mut pos6: HashMap<usize, Vec<usize>> = HashMap::new();
        let mut seen6 = HashSet::new();
        for j in 0..=chars.len() - 6 {
            let k6: String = chars[j..j + 6].iter().collect();
            if !seen6.insert(k6.clone()) {
                continue;
            }
            if let Some(Some((ord, off))) = u6.get(&k6) {
                *counts6.entry(*ord).or_insert(0) += 1;
                pos6.entry(*ord).or_default().push(*off);
            }
        }
        if !counts6.is_empty() {
            let total6: usize = counts6.values().sum();
            let (&best_order, &best_n) = counts6.iter().max_by_key(|&(_, c)| *c).unwrap();
            if counts6.len() == 1 || (best_n >= 2 && best_n * 2 > total6) {
                let mut plist = pos6.remove(&best_order).unwrap_or_default();
                let med = if plist.is_empty() {
                    0
                } else {
                    median(&mut plist)
                };
                matched_target = Some((best_order, med));
            }
        }
        if matched_target.is_none() {
            let seg_3g = char_ngrams(&chars, 3);
            let mut inv3_counts: HashMap<usize, usize> = HashMap::new();
            let mut pos3: HashMap<usize, Vec<usize>> = HashMap::new();
            for k3 in &seg_3g {
                if let Some(locs) = inv3.get(k3) {
                    let mut seen_orders = HashSet::new();
                    for &(ord, off) in locs {
                        if seen_orders.insert(ord) {
                            *inv3_counts.entry(ord).or_insert(0) += 1;
                            pos3.entry(ord).or_default().push(off);
                        }
                    }
                }
            }
            let mut ranked: Vec<(f64, usize)> = inv3_counts
                .into_iter()
                .filter_map(|(ord, count)| {
                    if count < 2 {
                        return None;
                    }
                    let b3 = &block_3g[&ord];
                    let denom = seg_3g.len().min(b3.len());
                    let dice3 = if denom > 0 {
                        seg_3g.intersection(b3).count() as f64 / denom as f64
                    } else {
                        0.0
                    };
                    if dice3 >= 0.42 {
                        Some((dice3, ord))
                    } else {
                        None
                    }
                })
                .collect();
            if !ranked.is_empty() {
                ranked.sort_by(|a, b| {
                    b.0.partial_cmp(&a.0)
                        .unwrap_or(std::cmp::Ordering::Equal)
                        .then_with(|| b.1.cmp(&a.1))
                });
                let (best_dice, best_order) = ranked[0];
                if ranked.len() == 1 || (best_dice - ranked[1].0) >= 0.08 {
                    let mut plist = pos3.remove(&best_order).unwrap_or_default();
                    let med = if plist.is_empty() {
                        0
                    } else {
                        median(&mut plist)
                    };
                    matched_target = Some((best_order, med));
                }
            }
        }
        if let Some((ord, off)) = matched_target {
            candidates.push((seg_idx, (ord, off, 0)));
        }
    }

    if candidates.is_empty() {
        return Vec::new();
    }

    let mut aggregated: std::collections::BTreeMap<i64, (usize, i64, i64)> =
        std::collections::BTreeMap::new();
    for pos in lis(&candidates) {
        let seg_idx = candidates[pos].0;
        let ord = candidates[pos].1 .0;
        let block_index = block_index_by_order[ord];
        let seg = &segments[seg_idx];
        let start_ms = (seg.start * 1000.0).round() as i64;
        let end_ms = start_ms.max((seg.end * 1000.0).round() as i64);
        aggregated
            .entry(block_index)
            .and_modify(|(_, _, e)| {
                if end_ms > *e {
                    *e = end_ms;
                }
            })
            .or_insert((seg_idx, start_ms, end_ms));
    }

    aggregated
        .into_iter()
        .map(|(block_index, (seg_idx, start_ms, end_ms))| {
            json!({
                "block_index": block_index,
                "segment_index": seg_idx,
                "start_ms": start_ms,
                "end_ms": end_ms,
            })
        })
        .collect()
}

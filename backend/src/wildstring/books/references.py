"""Find ordered transcript anchors without linking or modifying either book."""

import hashlib
import re
import unicodedata
from bisect import bisect_left
from collections import Counter, defaultdict

from fastapi import HTTPException

from wildstring.books.access import book_record
from wildstring.books.recap import chapter_data


def edition(db, user, book_id, expected):
    book_record(db, book_id, user)
    ebook = db.execute("SELECT * FROM book_ebooks WHERE book_id=?", (book_id,)).fetchone()
    if not ebook:
        raise HTTPException(404, "ebook_not_found")
    revision = hashlib.sha256(f"{ebook['sha256']}:{ebook['cache_key']}".encode()).hexdigest()
    if expected and expected != revision:
        raise HTTPException(409, "reader_edition_changed")
    return ebook, revision


def normalize(text):
    return re.sub(r"[\W_]", "", unicodedata.normalize("NFKC", text).casefold())


def _ngrams(text: str, width: int) -> set[str]:
    if len(text) < width:
        return set()
    return {text[i : i + width] for i in range(len(text) - width + 1)}


def _median(values: list[int]) -> int:
    ordered = sorted(values)
    return ordered[len(ordered) // 2]


def _lis(items: list[tuple[int, tuple]]) -> list[int]:
    """Return strictly increasing subsequence indices keyed by comparable item tuples."""
    tails: list[tuple] = []
    ends: list[int] = []
    links: dict[int, int | None] = {}
    for pos, (_, key) in enumerate(items):
        i = bisect_left(tails, key)
        links[pos] = ends[i - 1] if i else None
        tails[i : i + 1] = [key]
        ends[i : i + 1] = [pos]
    selected: list[int] = []
    cursor = ends[-1] if ends else None
    while cursor is not None:
        selected.append(cursor)
        cursor = links[cursor]
    selected.reverse()
    return selected


def _format_matches(matches: list[dict], sampled: int) -> dict:
    return {
        "status": "matched",
        "sampled": sampled,
        "hits": len(matches),
        "range": [matches[0]["spine"], matches[-1]["spine"]],
        "anchors": matches[:: max(1, (len(matches) + 29) // 30)],
    }


def _empty_match(sampled: int) -> dict:
    return {
        "status": "insufficient",
        "sampled": sampled,
        "hits": 0,
        "range": None,
        "anchors": [],
    }


def _stage1_exact(
    seg_norm: list[tuple[int, str]], chapter_list: list[tuple[int, list[tuple[int, str]]]]
) -> tuple[list[dict], int]:
    """Fast global-unique 8-gram scan with majority-block voting and strict LIS."""
    width = 8
    samples: dict[int, set[str]] = {}
    for index, line in seg_norm:
        last = len(line) - width
        if last >= 0:
            offsets = list(range(0, last, 4))
            if not offsets or offsets[-1] != last:
                offsets.append(last)
            if len(offsets) > 12:
                step = max(1, len(offsets) // 12)
                offsets = offsets[::step][:11] + [last]
            samples[index] = {line[j : j + width] for j in offsets}
    if not samples:
        return [], 0
    wanted = set().union(*samples.values())
    found: dict[str, tuple[int, int, int] | None] = {}
    for spine, blocks in chapter_list:
        for block_index, line in blocks:
            limit = len(line) - width + 1
            for j in range(max(0, limit)):
                key = line[j : j + width]
                if key in wanted:
                    found[key] = None if key in found else (spine, block_index, j)
    candidates: list[tuple[int, tuple[int, int, int]]] = []
    for index, phrases in samples.items():
        counts: Counter[tuple[int, int]] = Counter()
        earliest: dict[tuple[int, int], int] = {}
        for key in phrases:
            loc = found.get(key)
            if loc:
                sb = loc[:2]
                counts[sb] += 1
                if sb not in earliest or loc[2] < earliest[sb]:
                    earliest[sb] = loc[2]
        if not counts:
            continue
        total_hits = sum(counts.values())
        best_sb, best_n = counts.most_common(1)[0]
        if len(counts) == 1 or (best_n >= 2 and best_n * 2 > total_hits):
            candidates.append((index, (best_sb[0], best_sb[1], earliest[best_sb])))
    matches = [
        {
            "segment": candidates[pos][0],
            "spine": candidates[pos][1][0],
            "block": candidates[pos][1][1],
        }
        for pos in _lis(candidates)
    ]
    return matches, len(samples)


def _stage2_fuzzy(
    seg_norm: list[tuple[int, str]], chapter_list: list[tuple[int, list[tuple[int, str]]]]
) -> tuple[list[dict], int]:
    """Coarse 3-gram IDF windowing + local 5-gram/3-gram fine alignment for typo-heavy ASR."""
    eligible = []
    wanted3: set[str] = set()
    for index, line in seg_norm:
        if len(line) >= 6:
            grams = _ngrams(line, 3)
            eligible.append((index, line, grams))
            wanted3.update(grams)
    if not eligible or not wanted3:
        return [], len(eligible)

    spine_grams: dict[int, set[str]] = {}
    df: Counter[str] = Counter()
    spine_order: dict[int, int] = {}
    for pos, (spine, blocks) in enumerate(chapter_list):
        spine_order[spine] = pos
        found_in_spine: set[str] = set()
        for _, line in blocks:
            limit = len(line) - 2
            for j in range(max(0, limit)):
                gram = line[j : j + 3]
                if gram in wanted3:
                    found_in_spine.add(gram)
        if found_in_spine:
            spine_grams[spine] = found_in_spine
            for gram in found_in_spine:
                df[gram] += 1

    max_df = max(6, len(chapter_list) // 8)
    idf = {gram: 1.0 / count for gram, count in df.items() if count <= max_df}
    if not idf:
        return [], len(eligible)

    bucket_count = min(6, max(1, len(eligible) // 10))
    bucket_size = (len(eligible) + bucket_count - 1) // bucket_count
    spine_scores: dict[int, float] = {}
    chosen: set[int] = set()
    for b in range(bucket_count):
        chunk = eligible[b * bucket_size : (b + 1) * bucket_size]
        chunk_grams: set[str] = set()
        for _, _, grams in chunk:
            chunk_grams.update(g for g in grams if g in idf)
        if not chunk_grams:
            continue
        scored = []
        for spine, s_grams in spine_grams.items():
            overlap = s_grams & chunk_grams
            if overlap:
                score = sum(idf[g] for g in overlap)
                scored.append((score, spine))
        scored.sort(reverse=True)
        for score, spine in scored[:3]:
            if score <= 0:
                continue
            spine_scores[spine] = max(spine_scores.get(spine, 0.0), score)
            idx_pos = spine_order[spine]
            for nb in (idx_pos - 1, idx_pos, idx_pos + 1):
                if 0 <= nb < len(chapter_list):
                    nb_spine = chapter_list[nb][0]
                    chosen.add(nb_spine)
                    spine_scores.setdefault(nb_spine, score * 0.25)

    if not chosen:
        return [], len(eligible)
    if len(chosen) > 12:
        chosen = set(sorted(chosen, key=lambda s: (-spine_scores.get(s, 0.0), s))[:12])
    chosen_sorted = sorted(chosen)
    chosen_set = set(chosen_sorted)

    # Local fine indexes inside candidate spines only.
    local5: dict[str, tuple[int, int, int] | None] = {}
    inv3: dict[str, list[tuple[int, int, int]]] = defaultdict(list)
    block_3g: dict[tuple[int, int], set[str]] = {}
    dropped3: set[str] = set()
    total_candidate_blocks = 0
    for spine, blocks in chapter_list:
        if spine not in chosen_set:
            continue
        for block_index, line in blocks:
            if len(line) < 3:
                continue
            total_candidate_blocks += 1
            sb = (spine, block_index)
            b_grams = _ngrams(line, 3)
            block_3g[sb] = b_grams
            for j in range(len(line) - 4):
                k5 = line[j : j + 5]
                local5[k5] = None if k5 in local5 else (spine, block_index, j)
            for j in range(len(line) - 2):
                k3 = line[j : j + 3]
                if k3 not in wanted3 or k3 in dropped3:
                    continue
                bucket = inv3[k3]
                if len(bucket) >= 12:
                    dropped3.add(k3)
                    del inv3[k3]
                else:
                    bucket.append((spine, block_index, j))

    candidates: list[tuple[int, tuple[int, int, int]]] = []
    for seg_index, seg_line, seg_3g in eligible:
        u5_counts: Counter[tuple[int, int]] = Counter()
        inv3_counts: Counter[tuple[int, int]] = Counter()
        positions: dict[tuple[int, int], list[int]] = defaultdict(list)
        if len(seg_line) >= 5:
            seen5: set[str] = set()
            for j in range(len(seg_line) - 4):
                k5 = seg_line[j : j + 5]
                if k5 in seen5:
                    continue
                seen5.add(k5)
                loc = local5.get(k5)
                if loc:
                    sb = loc[:2]
                    u5_counts[sb] += 1
                    positions[sb].append(loc[2])
        for k3 in seg_3g:
            locs = inv3.get(k3)
            if not locs:
                continue
            seen_blocks: set[tuple[int, int]] = set()
            for sp, bi, off in locs:
                sb = (sp, bi)
                if sb not in seen_blocks:
                    seen_blocks.add(sb)
                    inv3_counts[sb] += 1
                    positions[sb].append(off)
        cand_blocks = {sb for sb, c in u5_counts.items() if c >= 1} | {
            sb for sb, c in inv3_counts.items() if c >= 2
        }
        if not cand_blocks:
            continue
        ranked = []
        for sb in cand_blocks:
            b3 = block_3g[sb]
            denom = min(len(seg_3g), len(b3))
            dice3 = (len(seg_3g & b3) / denom) if denom > 0 else 0.0
            u5 = u5_counts[sb]
            score = dice3 + min(u5, 3) * 0.25
            ranked.append((score, u5, dice3, sb))
        ranked.sort(key=lambda item: (item[0], item[1], item[2]), reverse=True)
        best_score, best_u5, best_dice, best_sb = ranked[0]
        runner = ranked[1] if len(ranked) > 1 else None
        passes_quality = (best_u5 >= 1 and best_dice >= 0.25) or (
            best_dice >= 0.42 and len(seg_3g) >= 4
        )
        clear_winner = (
            runner is None or (best_score - runner[0]) >= 0.08 or (best_u5 >= 1 and runner[1] == 0)
        )
        if passes_quality and clear_winner:
            med_pos = _median(positions[best_sb])
            candidates.append((seg_index, (best_sb[0], best_sb[1], med_pos)))

    matches = [
        {
            "segment": candidates[pos][0],
            "spine": candidates[pos][1][0],
            "block": candidates[pos][1][1],
        }
        for pos in _lis(candidates)
    ]
    if not matches:
        return [], len(eligible)
    min_hits = 2 if len(eligible) <= 8 else 3
    distinct_blocks = len({(m["spine"], m["block"]) for m in matches})
    span = matches[-1]["spine"] - matches[0]["spine"]
    supported = (
        len(matches) >= min_hits
        and len(matches) * 10 >= len(eligible)
        and distinct_blocks >= min(2, max(1, total_candidate_blocks))
        and span <= max(8, len(matches))
    )
    return (matches if supported else []), len(eligible)


def locate(segments, chapters):
    """Two-stage deterministic aligner: exact unique anchors first, then typo-tolerant IDF windowing."""
    chapter_list = [
        (spine, [(block["block_index"], normalize(block["text"])) for block in blocks])
        for spine, blocks in chapters
    ]
    if not segments or not chapter_list:
        return _empty_match(0)
    stride = max(1, (len(segments) + 1499) // 1500)
    seg_norm = [
        (index, normalize(segments[index]["text"])) for index in range(0, len(segments), stride)
    ]

    matches, sampled = _stage1_exact(seg_norm, chapter_list)
    if len(matches) >= 2 and len(matches) * 10 >= sampled:
        return _format_matches(matches, sampled)

    fuzzy_matches, fuzzy_sampled = _stage2_fuzzy(seg_norm, chapter_list)
    if fuzzy_matches:
        return _format_matches(fuzzy_matches, fuzzy_sampled)
    return _empty_match(fuzzy_sampled or sampled)


def align_chapter_blocks(segments, blocks):
    """Align transcript segments onto a single chapter's blocks without interpolating gaps."""
    if not segments or not blocks:
        return []
    norm_blocks: list[tuple[int, int, str, set[str]]] = []
    u6: dict[str, tuple[int, int] | None] = {}
    inv3: dict[str, list[tuple[int, int]]] = defaultdict(list)
    dropped3: set[str] = set()
    block_3g: dict[int, set[str]] = {}
    block_index_by_order: list[int] = []

    for order_idx, block in enumerate(blocks):
        bi = block["block_index"]
        line = normalize(block["text"])
        block_index_by_order.append(bi)
        if len(line) < 3:
            continue
        grams = _ngrams(line, 3)
        block_3g[order_idx] = grams
        norm_blocks.append((order_idx, bi, line, grams))
        if len(line) >= 6:
            for j in range(len(line) - 5):
                k6 = line[j : j + 6]
                u6[k6] = None if k6 in u6 else (order_idx, j)
        for j in range(len(line) - 2):
            k3 = line[j : j + 3]
            if k3 in dropped3:
                continue
            bucket = inv3[k3]
            if len(bucket) >= 12:
                dropped3.add(k3)
                del inv3[k3]
            else:
                bucket.append((order_idx, j))

    if not norm_blocks:
        return []

    candidates: list[tuple[int, tuple[int, int]]] = []
    for seg_idx, segment in enumerate(segments):
        line = normalize(segment["text"])
        if len(line) < 6:
            continue
        matched_target: tuple[int, int] | None = None
        counts6: Counter[int] = Counter()
        pos6: dict[int, list[int]] = defaultdict(list)
        seen6: set[str] = set()
        for j in range(len(line) - 5):
            k6 = line[j : j + 6]
            if k6 in seen6:
                continue
            seen6.add(k6)
            loc = u6.get(k6)
            if loc:
                counts6[loc[0]] += 1
                pos6[loc[0]].append(loc[1])
        if counts6:
            total6 = sum(counts6.values())
            best_order, best_n = counts6.most_common(1)[0]
            if len(counts6) == 1 or (best_n >= 2 and best_n * 2 > total6):
                matched_target = (best_order, _median(pos6[best_order]))
        if matched_target is None:
            seg_3g = _ngrams(line, 3)
            inv3_counts: Counter[int] = Counter()
            pos3: dict[int, list[int]] = defaultdict(list)
            for k3 in seg_3g:
                locs = inv3.get(k3)
                if not locs:
                    continue
                seen_orders: set[int] = set()
                for ord_idx, off in locs:
                    if ord_idx not in seen_orders:
                        seen_orders.add(ord_idx)
                        inv3_counts[ord_idx] += 1
                        pos3[ord_idx].append(off)
            ranked = []
            for ord_idx, count in inv3_counts.items():
                if count < 2:
                    continue
                b3 = block_3g[ord_idx]
                denom = min(len(seg_3g), len(b3))
                dice3 = (len(seg_3g & b3) / denom) if denom > 0 else 0.0
                if dice3 >= 0.42:
                    ranked.append((dice3, ord_idx))
            if ranked:
                ranked.sort(reverse=True)
                best_dice, best_order = ranked[0]
                if len(ranked) == 1 or (best_dice - ranked[1][0]) >= 0.08:
                    matched_target = (best_order, _median(pos3[best_order]))
        if matched_target is not None:
            candidates.append((seg_idx, matched_target))

    if not candidates:
        return []

    aggregated: dict[int, dict] = {}
    for pos in _lis(candidates):
        seg_idx, (order_idx, _) = candidates[pos]
        block_index = block_index_by_order[order_idx]
        seg = segments[seg_idx]
        start_ms = int(round(seg["start"] * 1000))
        end_ms = max(start_ms, int(round(seg["end"] * 1000)))
        existing = aggregated.get(block_index)
        if existing is None:
            aggregated[block_index] = {
                "block_index": block_index,
                "segment_index": seg_idx,
                "start_ms": start_ms,
                "end_ms": end_ms,
            }
        else:
            existing["end_ms"] = max(existing["end_ms"], end_ms)
    return [aggregated[bi] for bi in sorted(aggregated)]


def reference(db, user, cache, body, segments):
    book_id = body.reference_book_id
    ebook, revision = edition(db, user, book_id, body.reference_revision)
    result = {
        "reference_book_id": book_id,
        "reference_revision": revision,
        "spine_count": ebook["spine_count"],
    }
    if body.reference_spine is None:
        chapters = (
            (i, chapter_data(cache, ebook, i)["blocks"]) for i in range(ebook["spine_count"])
        )
        return result | locate(segments, chapters)
    chapter = chapter_data(cache, ebook, body.reference_spine)
    text = "\n".join(b["text"] for b in chapter["blocks"])
    offset = body.reference_offset
    if offset > len(text):
        raise HTTPException(422, "reader_invalid_position")
    end = min(offset + 3000, len(text))
    return result | {
        "spine": body.reference_spine,
        "offset": offset,
        "text": text[offset:end],
        "total": len(text),
        "next_offset": end if end < len(text) else None,
    }

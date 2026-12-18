"""Find ordered transcript anchors without linking or modifying either book."""

import hashlib
import re
import unicodedata
from bisect import bisect_left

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


def locate(segments, chapters):
    """Only unique phrases qualify. Repeated audio cannot vote twice for a location."""
    width = 10
    samples = {}
    stride = max(1, (len(segments) + 1499) // 1500)
    for index in range(0, len(segments), stride):
        line = normalize(segments[index]["text"])
        last = len(line) - width
        if last >= 0:
            samples[index] = {line[j : j + width] for j in (0, last // 2, last)}
    wanted = set().union(*samples.values())
    found = {}
    if wanted:
        for spine, blocks in chapters:
            for block in blocks:
                line = normalize(block["text"])
                for j in range(len(line) - width + 1):
                    key = line[j : j + width]
                    if key in wanted:
                        found[key] = None if key in found else (spine, block["block_index"], j)
    # Longest strictly increasing sequence discounts repeated introductions and out-of-order edits.
    tails, ends, links = [], [], {}
    for index, phrases in samples.items():
        hits = sorted(found[key] for key in phrases if found.get(key))
        if not hits or hits[0][:2] != hits[-1][:2]:
            continue
        point = hits[0]
        i = bisect_left(tails, point)
        links[index] = (point, ends[i - 1] if i else None)
        tails[i : i + 1] = [point]
        ends[i : i + 1] = [index]
    matches = []
    cursor = ends[-1] if ends else None
    while cursor is not None:
        (spine, block, _), previous = links[cursor]
        matches.append({"segment": cursor, "spine": spine, "block": block})
        cursor = previous
    matches.reverse()
    supported = len(matches) >= 2 and len(matches) * 10 >= len(samples)
    return {
        "status": "matched" if supported else "insufficient",
        "sampled": len(samples),
        "hits": len(matches),
        "range": [matches[0]["spine"], matches[-1]["spine"]] if supported else None,
        "anchors": matches[:: max(1, (len(matches) + 29) // 30)] if supported else [],
    }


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

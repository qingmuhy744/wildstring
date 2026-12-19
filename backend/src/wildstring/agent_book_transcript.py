"""Versioned text corrections on completed chapters. ASR and timing remain read-only."""

import json

from fastapi import HTTPException

from wildstring.agent_book_models import BookTranscriptReview
from wildstring.agent_common import encoded, validate
from wildstring.agent_models import input_error
from wildstring.books.access import book_record
from wildstring.books.references import edition, reference
from wildstring.books.transcripts import CHAPTER, signature
from wildstring.permissions import require_scope

KIND = "book_transcript_review"


def _read(db, user, book_id, chapter_index, job_id, version):
    book = book_record(db, book_id, user)
    row = db.execute(
        """SELECT id,version,extra_options_json,result_json FROM compute_jobs
        WHERE book_id=? AND chapter_index=? AND status='completed' ORDER BY rowid DESC LIMIT 1""",
        (book_id, chapter_index),
    ).fetchone()
    chapter = db.execute(CHAPTER + " AND c.chapter_index=?", (book_id, chapter_index)).fetchone()
    if (
        not row
        or not chapter
        or signature(chapter) != signature(json.loads(row["extra_options_json"]))
    ):
        raise HTTPException(404, "book_transcript_not_found")
    if (job_id and job_id != row["id"]) or (version and version != row["version"]):
        raise HTTPException(409, "book_transcript_conflict")
    result = json.loads(row["result_json"])
    return book, row, result


def page(db, user, body, cache):
    if body.transcript_offset and (not body.transcript_version or not body.job_id):
        raise input_error(
            "transcript_offset", "value_error", "Continue with job_id and transcript_version"
        )
    book, row, result = _read(
        db, user, body.book_id, body.transcript_chapter, body.job_id, body.transcript_version
    )
    segments = result.get("polished") or result["raw"]
    start = body.transcript_offset
    items = [
        dict(
            segment,
            index=i,
            text=segment["text"][:2000],
            text_truncated=len(segment["text"]) > 2000,
        )
        for i, segment in enumerate(segments[start : start + 30], start)
    ]
    response = {
        "book_id": book["id"],
        "chapter_index": body.transcript_chapter,
        "job_id": row["id"],
        "transcript_version": row["version"],
        "total": len(segments),
        "offset": start,
        "items": items,
        "has_more": start + len(items) < len(segments),
    }
    if body.reference_book_id:
        response["reference"] = reference(db, user, cache, body, segments)
    return response


def read_for_edit(db, actor, payload, *, check_version=True):
    actor.require("books:review")
    user = require_scope({"id": actor.user_id, "profile": actor.profile}, "books:write")
    if check_version and payload.get("reference_book_id"):
        actor.require("books:text")
        edition(db, user, payload["reference_book_id"], payload["reference_revision"])
    book_id = payload["book_id"]
    if not check_version:
        # An applied review follows its original job across a same-library pair or split.
        job = db.execute(
            "SELECT book_id FROM compute_jobs WHERE id=?", (payload["job_id"],)
        ).fetchone()
        if not job:
            raise HTTPException(404, "book_transcript_not_found")
        book_id = job["book_id"]
    return _read(
        db,
        user,
        book_id,
        payload["chapter_index"],
        payload["job_id"],
        payload["transcript_version"] if check_version else None,
    )


def check(service, actor, payload):
    body = validate(BookTranscriptReview, payload)
    payload = body.model_dump(exclude_none=True)
    with service.database.connect() as db:
        book, _, result = read_for_edit(db, actor, payload)
        chapter = db.execute(
            "SELECT title FROM book_audiobook_chapters WHERE book_id=? AND chapter_index=?",
            (body.book_id, body.chapter_index),
        ).fetchone()
        ref_title = None
        if body.reference_book_id:
            ref_row = db.execute(
                "SELECT title FROM books WHERE id=?", (body.reference_book_id,)
            ).fetchone()
            if ref_row and ref_row["title"]:
                ref_title = ref_row["title"]
    segments = result.get("polished") or result["raw"]
    previous = []
    for i, patch in enumerate(body.patches):
        if patch.index >= len(segments):
            raise input_error(f"patches.{i}.index", "value_error", "Segment out of range")
        old = segments[patch.index]
        if not patch.text.strip() or old["text"] == patch.text or len(old["text"]) > 2000:
            raise input_error(
                f"patches.{i}.text", "value_error", "Blank, unchanged or truncated segment"
            )
        previous.append(old)
    before = {
        "library_id": book["library_id"],
        "book_title": book["title"],
        "chapter_title": chapter["title"],
        "patches": previous,
    }
    if ref_title:
        before["reference_book_title"] = ref_title
    return payload, before


def apply(db, actor, payload):
    book, row, result = read_for_edit(db, actor, payload)
    segments = result.get("polished") or [s.copy() for s in result["raw"]]
    snapshot = {
        "kind": KIND,
        "book_id": book["id"],
        "job_id": row["id"],
        "chapter_index": payload["chapter_index"],
        "before_version": row["version"],
        "applied_version": row["version"] + 1,
        "had_polished": "polished" in result,
        "patches": [],
    }
    for patch in payload["patches"]:
        segment = segments[patch["index"]]
        snapshot["patches"].append({"index": patch["index"], "text": segment["text"]})
        segment["text"] = patch["text"]
    result["polished"] = segments
    db.execute(
        "UPDATE compute_jobs SET version=version+1,result_json=? WHERE id=?",
        (encoded(result), row["id"]),
    )
    return {
        "book_id": book["id"],
        "chapter_index": payload["chapter_index"],
        "patch_count": len(payload["patches"]),
    }, snapshot

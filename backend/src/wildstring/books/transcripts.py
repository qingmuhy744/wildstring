"""Chapter-scoped ASR. Neither the ebook nor the file path leaves the server."""

import json
import re
from datetime import UTC, datetime
from pathlib import Path
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from pydantic import BaseModel, Field

from wildstring.books.access import book_record
from wildstring.books.reading_models import Index
from wildstring.books.recap import GUARD
from wildstring.permissions import dependency, scopes_for

CHAPTER = """SELECT c.chapter_index,c.duration_ms,c.start_file_ms,c.end_file_ms,
                    f.sha256,f.managed_path,f.file_size
             FROM book_audiobook_chapters c JOIN book_audiobook_files f USING(book_id,file_index)
             WHERE c.book_id=? AND NOT c.hidden"""


def signature(row):
    return {k: row[k] for k in ("sha256", "start_file_ms", "end_file_ms")}


def authorized_audio(db, job, worker_id):
    actor = db.execute(
        "SELECT id,profile FROM users WHERE id=? AND enabled=1", (job["requested_by_user_id"],)
    ).fetchone()
    if not actor or "books:write" not in scopes_for(actor):
        raise HTTPException(403, "book_access_revoked")
    book = book_record(db, job["book_id"], actor)
    if not db.execute(
        "SELECT 1 FROM worker_book_libraries WHERE worker_id=? AND library_id=?",
        (worker_id, book["library_id"]),
    ).fetchone():
        raise HTTPException(403, "worker_not_authorized")
    chapter = db.execute(
        CHAPTER + " AND c.chapter_index=?", (job["book_id"], job["chapter_index"])
    ).fetchone()
    if not chapter or signature(chapter) != signature(json.loads(job["extra_options_json"])):
        raise HTTPException(409, "book_chapter_changed")
    if book["storage_backend"] == "gdrive":
        raise HTTPException(409, "book_remote_audio_unavailable")
    root = Path(book["managed_root"]).resolve()
    path = (root / chapter["managed_path"]).resolve()
    if (
        not path.is_relative_to(root)
        or not path.is_file()
        or path.stat().st_size != chapter["file_size"]
    ):
        raise HTTPException(409, "book_chapter_changed")
    return path, chapter


ContentMode = Literal["podcast", "audiobook", "pingshu"]


class ChapterSelection(BaseModel):
    content_mode: ContentMode = "audiobook"
    force: bool = False
    chapters: list[Annotated[int, Field(ge=0)]] = Field(min_length=1, max_length=500)


def available(db, book):
    return (
        book["storage_backend"] != "gdrive"
        and db.execute(
            """SELECT 1 FROM worker_book_libraries g JOIN transcription_workers w ON w.id=g.worker_id
        WHERE g.library_id=? AND w.revoked_at IS NULL
        AND EXISTS (SELECT 1 FROM json_each(w.capabilities_json,'$.job_types')
                    WHERE value='audiobook') LIMIT 1""",
            (book["library_id"],),
        ).fetchone()
        is not None
    )


class RecapRequest(BaseModel, extra="forbid"):
    chapter_index: Index
    position_ms: Index
    connection_id: str = Field(min_length=1, max_length=128)
    question: str = Field(default="", max_length=500)
    locale: Literal["zh", "en"] = "zh"


def completed_segments(db, book_id, chapter):
    done = db.execute(
        """SELECT result_json,extra_options_json FROM compute_jobs WHERE book_id=?
           AND chapter_index=? AND status='completed' ORDER BY rowid DESC LIMIT 1""",
        (book_id, chapter["chapter_index"]),
    ).fetchone()
    if done and signature(json.loads(done["extra_options_json"])) == signature(chapter):
        result = json.loads(done["result_json"])
        return result.get("polished") or result["raw"]
    return None


def transcript_coverage(db, book_id):
    """Report availability for an already authorized book, without reading transcript text."""
    rows = db.execute(
        """SELECT f.sha256,c.start_file_ms,c.end_file_ms,j.extra_options_json
           FROM book_audiobook_chapters c JOIN book_audiobook_files f USING(book_id,file_index)
           LEFT JOIN compute_jobs j ON j.rowid=(
               SELECT rowid FROM compute_jobs WHERE book_id=c.book_id AND chapter_index=c.chapter_index
               AND status='completed' ORDER BY rowid DESC LIMIT 1
           ) WHERE c.book_id=? AND NOT c.hidden""",
        (book_id,),
    ).fetchall()
    ready = sum(
        signature(json.loads(row["extra_options_json"])) == signature(row)
        for row in rows
        if row["extra_options_json"]
    )
    return {"visible_chapters": len(rows), "ready_chapters": ready, "text_included": False}


def listening_evidence(db, book_id, body):
    chapters = db.execute(
        CHAPTER + " AND c.chapter_index<=? ORDER BY c.chapter_index DESC LIMIT 2",
        (book_id, body.chapter_index),
    ).fetchall()
    if not chapters or chapters[0]["chapter_index"] != body.chapter_index:
        raise HTTPException(404, "book_chapter_not_found")
    if body.position_ms > chapters[0]["duration_ms"]:
        raise HTTPException(422, "reader_invalid_position")
    # Count audio time, including silence, and keep the most recent complete lines.
    remaining_ms = 300_000
    remaining_chars = 3200
    passages = []
    for chapter in chapters:
        index = chapter["chapter_index"]
        cutoff = body.position_ms if index == body.chapter_index else chapter["duration_ms"]
        lines = completed_segments(db, book_id, chapter) or []
        for line in reversed(lines):
            if line["start"] * 1000 < max(0, cutoff - remaining_ms):
                break
            if not line["start"] < line["end"] <= cutoff / 1000:
                continue
            text = line["text"][:240]
            if len(text) > remaining_chars or len(passages) == 60:
                return passages[::-1]
            passages.append(
                {
                    "chapter_index": index,
                    "start_ms": int(line["start"] * 1000),
                    "text": text,
                }
            )
            remaining_chars -= len(text)
        remaining_ms -= cutoff
        if remaining_ms <= 0:
            break
    return passages[::-1]


# Keep numbered evidence in the request. Clients display time links separately.
CITATION = re.compile(r"\[\s*([0-9]+(?:\s*[,，、]\s*[0-9]+)*)\s*\]")


def listening_answer(content, passages):
    ids = {
        int(n)
        for citation in CITATION.findall(content)
        for n in re.findall(r"[0-9]+", citation)
        if len(n) <= 2
    }
    sources = [p for i, p in enumerate(passages, 1) if i in ids]
    answer = re.sub(r"[ \t]+([，。！？,.!?])", r"\1", CITATION.sub("", content)).strip()
    if not answer or not sources:
        return {"summary": None, "passages": passages}
    return {"summary": answer, "passages": sources}


def router(database, auth, cache_root=None):
    api = APIRouter(prefix="/books/{book_id}/audiobook")
    read = Annotated[dict, Depends(dependency(auth, "books:read"))]
    edit = Annotated[dict, Depends(dependency(auth, "books:write"))]

    @api.get("/transcripts/{chapter_index}")
    def read_chapter(book_id: str, chapter_index: int, user: read):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            row = db.execute(
                CHAPTER + " AND c.chapter_index=?", (book_id, chapter_index)
            ).fetchone()
            if not row:
                raise HTTPException(404, "book_chapter_not_found")
            job = db.execute(
                """SELECT id,status,stage,progress_chunk,total_chunks,version,extra_options_json
                FROM compute_jobs WHERE book_id=? AND chapter_index=? ORDER BY rowid DESC LIMIT 1""",
                (book_id, chapter_index),
            ).fetchone()
            response = {
                "can_transcribe": "books:write" in scopes_for(user),
                "configured": available(db, book),
                "remote": book["storage_backend"] == "gdrive",
                "job": None,
                "segments": None,
            }
            if job and signature(json.loads(job["extra_options_json"])) == signature(row):
                response["content_mode"] = json.loads(job["extra_options_json"])["content_mode"]
                response["job"] = {
                    k: job[k]
                    for k in ("id", "status", "stage", "progress_chunk", "total_chunks", "version")
                }
                response["segments"] = completed_segments(db, book_id, row)
            return response

    @api.get("/transcripts/{chapter_index}/reference")
    def match_reference(
        book_id: str,
        chapter_index: int,
        user: read,
        reference_book_id: str | None = None,
        reference_spine: int | None = Query(default=None, ge=0),
    ):
        from wildstring.books.recap import chapter_data
        from wildstring.books.references import align_chapter_blocks, edition, locate

        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            row = db.execute(
                CHAPTER + " AND c.chapter_index=?", (book_id, chapter_index)
            ).fetchone()
            if not row:
                raise HTTPException(404, "book_chapter_not_found")
            segments = completed_segments(db, book_id, row)
            if not segments:
                return {
                    "status": "no_transcript",
                    "chapters": [],
                    "aligned_spine": None,
                    "paragraph_anchors": [],
                }
            target_id = reference_book_id or book_id
            ref_book = book_record(db, target_id, user)
            try:
                ebook, revision = edition(db, user, target_id, None)
            except HTTPException as error:
                if error.status_code == 404 and reference_book_id is None:
                    return {
                        "status": "no_reference",
                        "chapters": [],
                        "aligned_spine": None,
                        "paragraph_anchors": [],
                    }
                raise
            if ebook["format"] == "pdf":
                return {
                    "reference_book_id": target_id,
                    "reference_book_title": ref_book["title"],
                    "reference_revision": revision,
                    "status": "unsupported",
                    "chapters": [],
                    "aligned_spine": None,
                    "paragraph_anchors": [],
                }
            chapter_rows = db.execute(
                "SELECT spine_index, title FROM book_ebook_chapters "
                "WHERE book_id=? ORDER BY spine_index",
                (target_id,),
            ).fetchall()
        chapters_meta = [
            {"spine_index": r["spine_index"], "title": r["title"]} for r in chapter_rows
        ]
        if cache_root is None:
            return {
                "reference_book_id": target_id,
                "reference_book_title": ref_book["title"],
                "reference_revision": revision,
                "status": "insufficient",
                "sampled": 0,
                "hits": 0,
                "range": None,
                "anchors": [],
                "chapters": chapters_meta,
                "aligned_spine": None,
                "paragraph_anchors": [],
            }
        chapter_iter = (
            (i, chapter_data(cache_root, ebook, i)["blocks"]) for i in range(ebook["spine_count"])
        )
        matched = locate(segments, chapter_iter)
        target_spine = (
            reference_spine
            if reference_spine is not None
            else (matched["range"][0] if matched.get("range") else None)
        )
        if target_spine is not None and 0 <= target_spine < ebook["spine_count"]:
            p_anchors = align_chapter_blocks(
                segments, chapter_data(cache_root, ebook, target_spine)["blocks"]
            )
        else:
            target_spine = None
            p_anchors = []
        return {
            "reference_book_id": target_id,
            "reference_book_title": ref_book["title"],
            "reference_revision": revision,
            "chapters": chapters_meta,
            "aligned_spine": target_spine,
            "paragraph_anchors": p_anchors,
        } | matched

    @api.post("/recap", dependencies=[Depends(auth.require_client)])
    def recap(book_id: str, body: RecapRequest, user: read, request: Request):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            passages = listening_evidence(db, book_id, body)
        service = request.app.state.agent_platform
        actor = service.current_actor(user["id"])
        config = service.connection_for(actor, body.connection_id)
        if not passages:
            return {"passages": [], "summary": None}
        question = body.question.strip()
        instruction = (
            GUARD
            + """
以下是按时间排列的有声书逐字稿。章节之间可能有跳跃，别把相隔的谈话推断成因果。
只用已有姓名或原文称呼，不把说话人编号当作人物名。不要逐句复述或堆砌细节。
写短段落，不要 Markdown，每段末尾只引一到两个最相关的编号，如 [1][2]。
"""
        )
        if question:
            instruction += "直接回答听众的问题。无法从片段确认时不要猜测。"
        else:
            instruction += (
                "先用一两句说清楚刚才谁做了什么、目前发生了什么变化。"
                "如有助理解，再另起一段简述关键人物与当前事件的关系。不要罗列无关对话。"
            )
        if body.locale == "en":
            instruction += " Reply in English."
        evidence = [
            {"id": i, "chapter": p["chapter_index"] + 1, "text": p["text"]}
            for i, p in enumerate(passages, 1)
        ]
        messages = [
            {"role": "system", "content": instruction},
            {
                "role": "user",
                "content": json.dumps(
                    {"question": question, "evidence": evidence}, ensure_ascii=False
                ),
            },
        ]
        result = service.model_request(actor, config, messages, allow_native_search=False)
        return listening_answer((result.get("content") or "")[:4000], passages)

    @api.post("/transcribe", dependencies=[Depends(auth.require_client)])
    def enqueue(book_id: str, body: ChapterSelection, user: edit):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book = book_record(db, book_id, user)
            if not available(db, book):
                raise HTTPException(409, "book_worker_unavailable")
            ids = list(dict.fromkeys(body.chapters))
            chapters = {
                r["chapter_index"]: r
                for r in db.execute(
                    CHAPTER + " AND c.chapter_index IN (SELECT value FROM json_each(?))",  # nosec B608: constant SQL, bound JSON
                    (book_id, json.dumps(ids)),
                )
            }
            if len(chapters) != len(ids):
                raise HTTPException(404, "book_chapter_not_found")
            now = datetime.now(UTC).isoformat()
            queued = 0
            for index in ids:
                snapshot = signature(chapters[index])
                current = db.execute(
                    """SELECT status,extra_options_json FROM compute_jobs WHERE book_id=? AND chapter_index=?
                       AND status IN ('queued','running','completed') ORDER BY rowid DESC LIMIT 1""",
                    (book_id, index),
                ).fetchone()
                if current and (
                    current["status"] in ("queued", "running")
                    or (
                        not body.force
                        and signature(json.loads(current["extra_options_json"])) == snapshot
                    )
                ):
                    continue
                db.execute(
                    """INSERT INTO compute_jobs(id,book_id,chapter_index,requested_by_user_id,job_type,
                       audio_fetch_mode,extract_voiceprints,extra_options_json,created_at,updated_at)
                       VALUES(?,?,?,?,'transcribe','nas_only',0,?,?,?)""",
                    (
                        uuid4().hex,
                        book_id,
                        index,
                        user["id"],
                        json.dumps(snapshot | {"content_mode": body.content_mode}),
                        now,
                        now,
                    ),
                )
                queued += 1
            return {"queued": queued, "skipped": len(ids) - queued}

    return api

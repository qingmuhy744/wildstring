"""Chapter-scoped ASR. Neither the ebook nor the file path leaves the server."""

import json
from datetime import UTC, datetime
from pathlib import Path
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field

from wildstring.books.access import book_record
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


def router(database, auth):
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
                """SELECT id,status,stage,progress_chunk,total_chunks,extra_options_json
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
                    k: job[k] for k in ("id", "status", "stage", "progress_chunk", "total_chunks")
                }
                done = db.execute(
                    """SELECT result_json,extra_options_json FROM compute_jobs WHERE book_id=?
                       AND chapter_index=? AND status='completed' ORDER BY rowid DESC LIMIT 1""",
                    (book_id, chapter_index),
                ).fetchone()
                if done and signature(json.loads(done["extra_options_json"])) == signature(row):
                    result = json.loads(done["result_json"])
                    response["segments"] = result.get("polished") or result["raw"]
            return response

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

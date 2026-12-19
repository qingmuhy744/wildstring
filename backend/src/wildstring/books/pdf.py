"""Fixed-layout pages with account-specific vector annotations."""

import base64
import json
import os
import subprocess  # nosec B404
import sys
import time
from functools import partial
from pathlib import Path
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from pydantic import BaseModel, Field, PrivateAttr, model_validator

from wildstring.books.access import book_record
from wildstring.books.ink_storage import decode_input_batch
from wildstring.books.notes import get_note_settings
from wildstring.library.fs import open_source
from wildstring.permissions import dependency


def render(stream, *args):
    stream.seek(0)
    try:
        result = subprocess.run(  # nosec B603
            [sys.executable, "-I", str(Path(__file__).with_name("pdf_render.py")), *args],
            stdin=stream,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=15,
            check=True,
        )
    except (subprocess.SubprocessError, OSError) as error:
        raise HTTPException(422, "ebook_invalid") from error
    return result.stdout


def parse_pdf(stream, limit):
    if os.fstat(stream.fileno()).st_size > limit:
        raise ValueError("ebook_too_large")
    count = int(render(stream))
    cover = render(stream, "0", "cover")
    stream.seek(0)
    pages = [
        {"title": str(page + 1), "level": 0, "blocks": [{"char_len": 0}]} for page in range(count)
    ]
    return {"authors": [], "cover_bytes": cover}, pages, {}, None


Normalized = Annotated[float, Field(ge=0, le=1, strict=True)]


class Stroke(BaseModel):
    tool: Literal["pen", "marker"]
    family: Literal["pressure_pen", "marker", "highlighter", "dashed_line"]
    color: int = Field(strict=True, ge=0, le=0xFFFFFF)
    size: float = Field(strict=True, ge=0.5, le=40)
    epsilon: float = Field(default=0.05, strict=True, ge=0.001, le=2.0)
    opacity: Normalized = 1.0
    inputs: str = Field(min_length=1, max_length=90000)
    _decoded: list[tuple[float, float, float]] = PrivateAttr(default_factory=list)

    @model_validator(mode="after")
    def validate_inputs(self):
        self._decoded = decode_input_batch(self.inputs)
        return self


class Ink(BaseModel):
    version: int = Field(ge=0)
    format: Literal["google_ink_v1"] = "google_ink_v1"
    strokes: list[Stroke] = Field(max_length=512)

    @model_validator(mode="after")
    def validate_size(self):
        if sum(len(stroke._decoded) for stroke in self.strokes) > 64000:
            raise ValueError("Too many points on this page")
        return self


class InkNoteUpdate(BaseModel):
    ink_version: int = Field(ge=1)
    language: Literal["zh-Hans", "en-US"] = "zh-Hans"
    mode: Literal["auto", "manual"]
    text: str = Field(default="", max_length=16000)
    clear_manual: bool = False
    bboxes: list[tuple[Normalized, Normalized, Normalized, Normalized]] | None = Field(
        default=None, max_length=256
    )


def _serialize_note(row) -> dict:
    manual = row["manual_text"]
    recognized = row["recognized_text"]
    return {
        "page": row["page"],
        "language": row["language"],
        "ink_version": row["ink_version"],
        "recognized_text": recognized,
        "manual_text": manual,
        "effective_text": manual if manual is not None else recognized,
        "edited": manual is not None,
        "bboxes": json.loads(row["bboxes_json"]) if row["bboxes_json"] else None,
        "updated_at": row["updated_at"],
    }


def router(database, auth, remote_storage, cache_root: Path | None = None):
    routes = APIRouter(prefix="/books/{book_id}/ebook/pdf/{sha256}")
    read = Annotated[dict, Depends(dependency(auth, "personal:read"))]
    write = Annotated[dict, Depends(dependency(auth, "personal:write"))]

    def document(db, book_id, user, sha256, page):
        book = book_record(db, book_id, user)
        item = db.execute(
            "SELECT * FROM book_ebooks WHERE book_id=? AND format='pdf' AND sha256=? AND ? BETWEEN 0 AND spine_count-1",
            (book_id, sha256, page),
        ).fetchone()
        if not item:
            raise HTTPException(404, "book_chapter_not_found")
        return book, item

    book_read = Annotated[dict, Depends(dependency(auth, "books:read"))]
    fraction = Annotated[float, Query(ge=0, le=1)]
    private = {"Cache-Control": "private, no-store"}

    def source_file(book_id, sha256, page, user):
        with database.connect(scoped=False) as db:
            book, item = document(db, book_id, user, sha256, page)
        if book["storage_backend"] == "gdrive":
            cache = remote_storage.cache
            row = cache.ref("book_ebook", book_id, library_id=book["library_id"])
            if row is None or not row["available"]:
                raise HTTPException(404, "remote_storage_file_not_found")
            drive = remote_storage.accounts.drive(row["account_id"])
            return drive.materialize(cache.object(row), partial(cache.materialize, row=row))
        return open_source(Path(book["managed_root"]), Path(item["managed_path"]))

    @routes.get("/outline")
    def outline(book_id: str, sha256: str, user: book_read):
        with source_file(book_id, sha256, 0, user) as stream:
            data = render(stream, "outline")
        return Response(data, media_type="application/json", headers=private)

    @routes.get("/{page}/page.jpg")
    def image(book_id: str, sha256: str, page: int, user: book_read):
        with source_file(book_id, sha256, page, user) as stream:
            data = render(stream, str(page))
        return Response(data, media_type="image/jpeg", headers=private)

    @routes.get("/{page}/detail.png")
    def detail(
        book_id: str,
        sha256: str,
        page: int,
        user: book_read,
        edge: Annotated[int, Query(ge=1, le=24576)],
        left: fraction,
        top: fraction,
        right: fraction,
        bottom: fraction,
    ):
        with source_file(book_id, sha256, page, user) as stream:
            area = map(str, (edge, left, top, right, bottom))
            data = render(stream, str(page), "detail", *area)
        return Response(data, media_type="image/png", headers=private)

    @routes.get("/{page}/lines")
    def lines(book_id: str, sha256: str, page: int, user: book_read):
        with source_file(book_id, sha256, page, user) as stream:
            data = render(stream, str(page), "lines")
        return Response(data, media_type="application/json", headers=private)

    def _cached_pdf_text(book_id, sha256, user) -> list[str]:
        cache_path = cache_root / "pdf-text" / f"{sha256}.json" if cache_root is not None else None
        if cache_path is not None and cache_path.is_file():
            try:
                cached = json.loads(cache_path.read_text(encoding="utf-8"))
                if isinstance(cached, list):
                    return cached
            except (OSError, ValueError):
                pass
        with source_file(book_id, sha256, 0, user) as stream:
            pages = json.loads(render(stream, "text"))
        if cache_path is not None:
            try:
                cache_path.parent.mkdir(parents=True, exist_ok=True)
                tmp = cache_path.with_suffix(".tmp")
                tmp.write_text(json.dumps(pages, ensure_ascii=False), encoding="utf-8")
                tmp.replace(cache_path)
            except OSError:
                pass
        return pages

    @routes.get("/search")
    def search(
        book_id: str,
        sha256: str,
        user: book_read,
        q: Annotated[str, Query(min_length=1, max_length=200)],
    ):
        term = q.strip()
        if not term:
            return {"items": []}
        needle = term.casefold()
        pages = _cached_pdf_text(book_id, sha256, user)
        matching = [i for i, text in enumerate(pages) if text and needle in text.casefold()][:50]
        if not matching:
            return {"items": []}
        encoded_q = base64.urlsafe_b64encode(term.encode("utf-8")).decode("ascii")
        with source_file(book_id, sha256, matching[0], user) as stream:
            hits = json.loads(render(stream, "search", ",".join(map(str, matching)), encoded_q))
        return {"items": hits}

    @routes.get("/ink-pages")
    def ink_pages(book_id: str, sha256: str, user: read):
        with database.connect(scoped=False) as db:
            document(db, book_id, user, sha256, 0)
            rows = db.execute(
                "SELECT page, version, json_array_length(strokes_json) AS count "
                "FROM book_pdf_ink WHERE book_id=? AND user_id=? AND sha256=? "
                "AND strokes_json!='[]' ORDER BY page",
                (book_id, user["id"], sha256),
            ).fetchall()
        return [dict(row) for row in rows]

    @routes.get("/ink-notes")
    def ink_notes(book_id: str, sha256: str, user: read):
        with database.connect(scoped=False) as db:
            document(db, book_id, user, sha256, 0)
            rows = db.execute(
                "SELECT n.page, n.language, n.ink_version, n.recognized_text, n.manual_text, "
                "n.bboxes_json, n.updated_at "
                "FROM book_pdf_ink_notes n "
                "JOIN book_pdf_ink i ON i.book_id=n.book_id AND i.user_id=n.user_id "
                "AND i.sha256=n.sha256 AND i.page=n.page AND i.strokes_json!='[]' "
                "WHERE n.book_id=? AND n.user_id=? AND n.sha256=? ORDER BY n.page",
                (book_id, user["id"], sha256),
            ).fetchall()
        return {"items": [_serialize_note(row) for row in rows]}

    @routes.get("/{page}/ink")
    def load(
        book_id: str,
        sha256: str,
        page: int,
        user: read,
        include_geometry: bool = False,
    ):
        with database.connect(scoped=False) as db:
            document(db, book_id, user, sha256, page)
            row = db.execute(
                "SELECT strokes_json,version,format FROM book_pdf_ink "
                "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                (book_id, user["id"], sha256, page),
            ).fetchone()
        strokes = json.loads(row["strokes_json"]) if row else []
        if include_geometry and strokes:
            enriched = []
            for stroke in strokes:
                decoded = decode_input_batch(stroke["inputs"])
                enriched.append(
                    stroke
                    | {
                        "points": [[x, y] for x, y, _ in decoded],
                        "pressures": [p for _, _, p in decoded],
                    }
                )
            strokes = enriched
        return {
            "format": row["format"] if row else "google_ink_v1",
            "strokes": strokes,
            "version": row["version"] if row else 0,
        }

    @routes.put("/{page}/ink", dependencies=[Depends(auth.require_client)])
    def save(book_id: str, sha256: str, page: int, user: write, body: Ink):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            document(db, book_id, user, sha256, page)
            key = (book_id, user["id"], sha256, page)
            current = db.execute(
                "SELECT version FROM book_pdf_ink WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                key,
            ).fetchone()
            if body.version != (current[0] if current else 0):
                raise HTTPException(409, "book_pdf_ink_conflict")
            db.execute(
                """INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,strokes_json,version,format)
                      VALUES(?,?,?,?,?,?,?) ON CONFLICT(book_id,user_id,sha256,page) DO UPDATE SET
                      strokes_json=excluded.strokes_json, version=excluded.version, format=excluded.format""",
                (
                    *key,
                    json.dumps(
                        body.model_dump(exclude_none=True)["strokes"], separators=(",", ":")
                    ),
                    body.version + 1,
                    body.format,
                ),
            )
            if not body.strokes:
                db.execute(
                    "DELETE FROM book_pdf_ink_notes "
                    "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                    key,
                )
        return {"version": body.version + 1}

    @routes.put("/{page}/ink-note", dependencies=[Depends(auth.require_client)])
    def save_note(book_id: str, sha256: str, page: int, user: write, body: InkNoteUpdate):
        now = time.time()
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            document(db, book_id, user, sha256, page)
            key = (book_id, user["id"], sha256, page)
            ink_row = db.execute(
                "SELECT version, strokes_json FROM book_pdf_ink "
                "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                key,
            ).fetchone()
            if not ink_row or ink_row["strokes_json"] == "[]":
                raise HTTPException(404, "book_pdf_ink_not_found")
            if body.ink_version > ink_row["version"]:
                raise HTTPException(422, "ink_note_version_invalid")

            existing = db.execute(
                "SELECT * FROM book_pdf_ink_notes "
                "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                key,
            ).fetchone()
            bboxes_json = (
                json.dumps(body.bboxes, separators=(",", ":")) if body.bboxes is not None else None
            )

            if body.mode == "auto":
                if not get_note_settings(db, user["id"])["sync_recognized_notes"]:
                    raise HTTPException(403, "ink_note_sync_disabled")
                if existing is not None and existing["ink_version"] > body.ink_version:
                    raise HTTPException(409, "ink_note_stale_version")
                if existing is None:
                    db.execute(
                        """INSERT INTO book_pdf_ink_notes(
                            book_id,user_id,sha256,page,language,ink_version,
                            recognized_text,manual_text,bboxes_json,updated_at
                        ) VALUES (?,?,?,?,?,?,?,NULL,?,?)""",
                        (
                            *key,
                            body.language,
                            body.ink_version,
                            body.text,
                            bboxes_json,
                            now,
                        ),
                    )
                else:
                    db.execute(
                        """UPDATE book_pdf_ink_notes
                           SET language=?, ink_version=?, recognized_text=?,
                               bboxes_json=COALESCE(?, bboxes_json), updated_at=?
                           WHERE book_id=? AND user_id=? AND sha256=? AND page=?""",
                        (
                            body.language,
                            body.ink_version,
                            body.text,
                            bboxes_json,
                            now,
                            *key,
                        ),
                    )
            else:
                manual_value = None if body.clear_manual else body.text
                if existing is None:
                    db.execute(
                        """INSERT INTO book_pdf_ink_notes(
                            book_id,user_id,sha256,page,language,ink_version,
                            recognized_text,manual_text,bboxes_json,updated_at
                        ) VALUES (?,?,?,?,?,?,'',?,?,?)""",
                        (
                            *key,
                            body.language,
                            body.ink_version,
                            manual_value,
                            bboxes_json,
                            now,
                        ),
                    )
                else:
                    db.execute(
                        """UPDATE book_pdf_ink_notes
                           SET manual_text=?,
                               language=?,
                               ink_version=MAX(ink_version, ?),
                               bboxes_json=COALESCE(?, bboxes_json),
                               updated_at=?
                           WHERE book_id=? AND user_id=? AND sha256=? AND page=?""",
                        (
                            manual_value,
                            body.language,
                            body.ink_version,
                            bboxes_json,
                            now,
                            *key,
                        ),
                    )
            saved = db.execute(
                "SELECT * FROM book_pdf_ink_notes "
                "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                key,
            ).fetchone()
        return _serialize_note(saved)

    @routes.delete("/{page}/ink-note", dependencies=[Depends(auth.require_client)], status_code=204)
    def delete_note(book_id: str, sha256: str, page: int, user: write):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            document(db, book_id, user, sha256, page)
            db.execute(
                "DELETE FROM book_pdf_ink_notes "
                "WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                (book_id, user["id"], sha256, page),
            )

    return routes

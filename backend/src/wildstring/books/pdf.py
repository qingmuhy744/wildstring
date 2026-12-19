"""Fixed-layout pages with account-specific vector annotations."""

import json
import os
import subprocess  # nosec B404
import sys
from functools import partial
from pathlib import Path
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from pydantic import BaseModel, Field, model_validator

from wildstring.books.access import book_record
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
    color: int | None = Field(None, strict=True, ge=0, le=0xFFFFFF)
    width: float | None = Field(None, strict=True, ge=0.5, le=40)
    opacity: Normalized | None = None
    widths: list[Annotated[float, Field(strict=True, ge=0.1, le=40)]] | None = Field(
        None, max_length=4096
    )
    points: list[tuple[Normalized, Normalized]] = Field(min_length=1, max_length=4096)

    @model_validator(mode="after")
    def validate_widths(self):
        if self.widths is not None and len(self.widths) != len(self.points):
            raise ValueError("Expected one width per point")
        return self


class Ink(BaseModel):
    version: int = Field(ge=0)
    strokes: list[Stroke] = Field(max_length=512)

    @model_validator(mode="after")
    def validate_size(self):
        if sum(len(stroke.points) for stroke in self.strokes) > 64000:
            raise ValueError("Too many points on this page")
        return self


def router(database, auth, remote_storage):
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

    @routes.get("/{page}/ink")
    def load(book_id: str, sha256: str, page: int, user: read):
        with database.connect(scoped=False) as db:
            document(db, book_id, user, sha256, page)
            row = db.execute(
                "SELECT strokes_json,version FROM book_pdf_ink WHERE book_id=? AND user_id=? AND sha256=? AND page=?",
                (book_id, user["id"], sha256, page),
            ).fetchone()
        return {
            "strokes": json.loads(row["strokes_json"]) if row else [],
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
                """INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,strokes_json,version)
                      VALUES(?,?,?,?,?,?) ON CONFLICT(book_id,user_id,sha256,page) DO UPDATE SET
                      strokes_json=excluded.strokes_json, version=excluded.version""",
                (
                    *key,
                    json.dumps(
                        body.model_dump(exclude_none=True)["strokes"], separators=(",", ":")
                    ),
                    body.version + 1,
                ),
            )
        return {"version": body.version + 1}

    return routes

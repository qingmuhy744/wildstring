"""Versioned reading and audiobook checkpoints, scoped to the authenticated user."""

import json
import time
from functools import lru_cache
from pathlib import Path
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, Header, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, field_validator

from wildstring.books.access import book_record
from wildstring.library.fs import open_source
from wildstring.permissions import dependency
from wildstring.playback_state import notify_handoff, record_pause

Index = Annotated[int, Field(strict=True, ge=0)]
BOOK_PROGRESS_FIELDS = """
    MAX(CASE WHEN r.completed=0 THEN r.updated_at ELSE 0 END,
        CASE WHEN a.completed=0 THEN a.updated_at ELSE 0 END) AS progress_at,
    CASE WHEN r.completed=0 AND (a.completed IS NOT 0 OR r.updated_at>=a.updated_at)
         THEN 'reading' WHEN a.completed=0 THEN 'listening' END AS resume_kind,
    CASE WHEN r.completed=0 OR a.completed=0 THEN 'in_progress'
         WHEN r.completed=1 OR a.completed=1 THEN 'finished' ELSE 'unread' END AS progress_status,
    CASE WHEN r.user_id IS NOT NULL THEN json_object(
        'spine_index', r.spine_index, 'chapter_title', r.chapter_title,
        'overall_ratio', r.overall_ratio, 'completed', json(iif(r.completed, 'true', 'false')),
        'updated_at', r.updated_at
    ) END AS reading_progress,
    CASE WHEN a.user_id IS NOT NULL THEN json_object(
        'chapter_index', a.chapter_index, 'chapter_title', ac.title,
        'chapter_position_ms', a.chapter_position_ms, 'book_position_ms', a.book_position_ms,
        'total_duration_ms', ab.total_duration_ms, 'overall_ratio',
        CASE WHEN ab.total_duration_ms>0 THEN
            MIN(1.0, 1.0*a.book_position_ms/ab.total_duration_ms) ELSE 0.0 END,
        'playback_rate', a.playback_rate, 'completed', json(iif(a.completed, 'true', 'false')),
        'updated_at', a.updated_at
    ) END AS listening_progress
"""
BOOK_PROGRESS_JOINS = """
    LEFT JOIN book_reading_progress r ON r.book_id=b.id AND r.user_id=? AND b.has_ebook=1
    LEFT JOIN book_listening_progress a ON a.book_id=b.id AND a.user_id=? AND b.has_audiobook=1
    LEFT JOIN book_audiobooks ab ON ab.book_id=a.book_id
    LEFT JOIN book_audiobook_chapters ac ON ac.book_id=a.book_id AND ac.chapter_index=a.chapter_index
"""


class Checkpoint(BaseModel):
    model_config = ConfigDict(extra="forbid")
    session_id: str = Field(min_length=16, max_length=128)
    device_id: str = Field(min_length=1, max_length=128)
    base_version: Index
    sequence: int = Field(strict=True, ge=1)
    intent: Literal["resume", "restart"] = "resume"
    completed: bool = Field(default=False, strict=True)


class Reading(Checkpoint):
    spine_index: Index
    block_index: Index
    char_offset: Index
    reading_mode: Literal["scroll", "paginated"] = "scroll"


class Listening(Checkpoint):
    chapter_index: Index
    chapter_position_ms: Index
    playback_rate: float = Field(default=1, ge=0.75, le=2.5, strict=True)


class Bookmark(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["ebook", "audio"]
    spine_index: Index | None = None
    block_index: Index | None = None
    char_offset: Index | None = None
    chapter_index: Index | None = None
    position_ms: Index | None = None
    excerpt: str | None = Field(default=None, max_length=2048)
    note: str | None = Field(default=None, max_length=4096)


class Annotation(BaseModel):
    model_config = ConfigDict(extra="forbid")
    spine_index: Index
    start_block_index: Index
    start_char_offset: Index
    end_block_index: Index
    end_char_offset: Index
    selected_text: str = Field(min_length=1, max_length=8192)
    note: str | None = Field(default=None, max_length=4096)
    color: Annotated[str, Field(pattern=r"^(amber|terracotta|sage|stone|#[0-9a-fA-F]{6})$")]

    @field_validator("color")
    @classmethod
    def normalize_color(cls, color: str) -> str:
        return color.lower()


@lru_cache(maxsize=4096)
def _epub_heading_only(cache_root, cache_key, spine_index):
    # Cache keys include the media digest and parser revision. Retain only a boolean.
    with open_source(cache_root, Path(cache_key) / f"{spine_index}.json") as stream:
        blocks = json.load(stream)["blocks"]
    return bool(blocks) and all(
        block["tag"] in {"h1", "h2", "h3", "h4", "h5", "h6"} for block in blocks
    )


def heading_only(chapter, cache_root):
    if chapter["format"] == "pdf":
        return False
    if chapter["format"] == "txt":
        # The TXT parser always emits the level 1/2 heading as the first block.
        return chapter["level"] in (1, 2) and chapter["block_count"] == 1
    if not chapter["block_count"] or not cache_root or not chapter["cache_key"]:
        return False
    try:
        return _epub_heading_only(cache_root, chapter["cache_key"], chapter["spine_index"])
    except (OSError, ValueError, KeyError, TypeError):
        # Keep a damaged or missing cache reachable for recovery.
        return False


def last_readable(db, book_id, cache_root):
    rows = db.execute(
        """SELECT c.*,e.format,e.cache_key FROM book_ebook_chapters c
           JOIN book_ebooks e USING(book_id) WHERE book_id=? ORDER BY spine_index DESC""",
        (book_id,),
    )
    fallback = None
    for chapter in rows:
        if fallback is None:
            fallback = chapter
        if chapter["block_count"] and not heading_only(chapter, cache_root):
            return chapter
    return fallback


def exact_chapter_chars(
    cache_root: Path | None,
    cache_key: str | None,
    spine_index: int,
    block_index: int,
    char_offset: int,
) -> int | None:
    if cache_root is None or not cache_key:
        return None
    try:
        with open_source(cache_root, Path(cache_key) / f"{spine_index}.json") as stream:
            data = json.load(stream)
        blocks = data.get("blocks", [])
        prefix = sum(int(block.get("char_len", 0)) for block in blocks[:block_index])
        return prefix + char_offset
    except (OSError, ValueError, KeyError, TypeError):
        return None


def clear_book_progress(db, book_id, user_id, kind=None):
    if kind in (None, "reading"):
        db.execute(
            "DELETE FROM book_reading_progress WHERE book_id=? AND user_id=?",
            (book_id, user_id),
        )
    if kind in (None, "listening"):
        db.execute(
            "DELETE FROM book_listening_progress WHERE book_id=? AND user_id=?",
            (book_id, user_id),
        )


def mark_book_complete(db, book_id, user_id, cache_root):
    timestamp = time.time()
    ebook = last_readable(db, book_id, cache_root)
    if ebook:
        block = max(0, ebook["block_count"] - 1)
        before = exact_chapter_chars(cache_root, ebook["cache_key"], ebook["spine_index"], block, 0)
        offset = max(0, ebook["char_count"] - before) if before is not None else 0
        db.execute(
            """INSERT INTO book_reading_progress(user_id,book_id,spine_index,block_index,
                char_offset,chapter_title,overall_ratio,completed,version,updated_at)
               VALUES (?,?,?,?,?,?,1,1,1,?)
               ON CONFLICT(user_id,book_id) DO UPDATE SET spine_index=excluded.spine_index,
                block_index=excluded.block_index,char_offset=excluded.char_offset,
                chapter_title=excluded.chapter_title,overall_ratio=1,completed=1,
                version=version+1,session_id='',device_id='',sequence=0,updated_at=excluded.updated_at""",
            (
                user_id,
                book_id,
                ebook["spine_index"],
                block,
                offset,
                ebook["title"],
                timestamp,
            ),
        )
    chapter = db.execute(
        "SELECT * FROM book_audiobook_chapters WHERE book_id=? ORDER BY chapter_index DESC LIMIT 1",
        (book_id,),
    ).fetchone()
    if chapter:
        db.execute(
            """INSERT INTO book_listening_progress(user_id,book_id,chapter_index,chapter_position_ms,
                book_position_ms,completed,version,updated_at) VALUES (?,?,?,?,?,1,1,?)
               ON CONFLICT(user_id,book_id) DO UPDATE SET chapter_index=excluded.chapter_index,
                chapter_position_ms=excluded.chapter_position_ms,book_position_ms=excluded.book_position_ms,
                completed=1,version=version+1,session_id='',device_id='',sequence=0,updated_at=excluded.updated_at""",
            (
                user_id,
                book_id,
                chapter["chapter_index"],
                chapter["duration_ms"],
                chapter["start_book_ms"] + chapter["duration_ms"],
                timestamp,
            ),
        )


def router(database, auth, settings=None, *, events):
    router = APIRouter()
    read = Annotated[dict, Depends(dependency(auth, "personal:read"))]
    write = Annotated[dict, Depends(dependency(auth, "personal:write"))]
    client = [Depends(auth.require_client)]
    cache_root = settings.data_dir / "book_cache" if settings is not None else None

    def current(db, table, book_id, user_id, kind):
        row = db.execute(
            f"""SELECT * FROM {table} WHERE book_id=? AND user_id=?""",  # nosec B608
            (book_id, user_id),
        ).fetchone()
        if row is None:
            defaults = (
                {
                    "spine_index": 0,
                    "block_index": 0,
                    "char_offset": 0,
                    "reading_mode": "scroll",
                }
                if kind == "reading"
                else {
                    "chapter_index": 0,
                    "chapter_position_ms": 0,
                    "book_position_ms": 0,
                    "playback_rate": 1.0,
                }
            )
            return {"book_id": book_id, "version": 0, "sequence": 0, "completed": False, **defaults}
        value = dict(row)
        value.pop("user_id")
        value["completed"] = bool(value["completed"])
        return value

    def require_carrier(book, kind):
        if kind == "reading" and not book["has_ebook"]:
            raise HTTPException(404, "ebook_not_found")
        if kind == "listening" and not book["has_audiobook"]:
            raise HTTPException(404, "audiobook_not_found")

    def get(book_id, user, kind):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            require_carrier(book, kind)
            return current(db, f"book_{kind}_progress", book_id, user["id"], kind)

    def validate_anchor(db, book_id, spine, block):
        return db.execute(
            "SELECT * FROM book_ebook_chapters WHERE book_id=? AND spine_index=? "
            "AND (block_count>? OR (block_count=0 AND ?=0))",
            (book_id, spine, block, block),
        ).fetchone()

    def update(book_id, user, body, kind, handoff=None):
        table = f"book_{kind}_progress"
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book = book_record(db, book_id, user)
            require_carrier(book, kind)
            saved = current(db, table, book_id, user["id"], kind)
            same = (
                saved.get("session_id") == body.session_id
                and saved.get("device_id") == body.device_id
            )
            if same and body.sequence <= saved["sequence"]:
                return saved
            if not same and body.base_version != saved["version"]:
                raise HTTPException(409, {"code": "book_progress_conflict", "current": saved})
            if isinstance(body, Reading):
                chapter = validate_anchor(db, book_id, body.spine_index, body.block_index)
                if chapter is None or body.char_offset > chapter["char_count"]:
                    raise HTTPException(422, "book_anchor_invalid")
                info = db.execute(
                    "SELECT total_chars,spine_count,cache_key,format FROM book_ebooks WHERE book_id=?",
                    (book_id,),
                ).fetchone()
                exact = (
                    0
                    if info["format"] == "pdf"
                    else exact_chapter_chars(
                        cache_root,
                        info["cache_key"],
                        chapter["spine_index"],
                        body.block_index,
                        body.char_offset,
                    )
                )
                if exact is not None:
                    in_chapter = min(chapter["char_count"], exact)
                elif chapter["block_count"] > 0:
                    in_chapter = min(
                        chapter["char_count"],
                        chapter["char_count"] * body.block_index / chapter["block_count"]
                        + body.char_offset,
                    )
                else:
                    in_chapter = 0
                chars_before = chapter["start_global_char"] + in_chapter
                fields = {
                    "spine_index": body.spine_index,
                    "block_index": body.block_index,
                    "char_offset": body.char_offset,
                    "chapter_title": chapter["title"],
                    "overall_ratio": min(1.0, chars_before / max(1, info["total_chars"])),
                    "reading_mode": body.reading_mode,
                }
                if info["format"] == "pdf":
                    fields["overall_ratio"] = (body.spine_index + 1) / info["spine_count"]
                last_non_empty = last_readable(db, book_id, cache_root) if body.completed else None
                if last_non_empty is not None:
                    at_end = body.spine_index > last_non_empty["spine_index"] or (
                        body.spine_index == last_non_empty["spine_index"]
                        and body.block_index + 1 >= last_non_empty["block_count"]
                    )
                else:
                    at_end = body.spine_index + 1 >= info["spine_count"]
            else:
                chapter = db.execute(
                    "SELECT * FROM book_audiobook_chapters WHERE book_id=? AND chapter_index=?",
                    (book_id, body.chapter_index),
                ).fetchone()
                if chapter is None:
                    raise HTTPException(422, "book_chapter_invalid")
                duration = db.execute(
                    "SELECT total_duration_ms FROM book_audiobooks WHERE book_id=?", (book_id,)
                ).fetchone()[0]
                offset = min(body.chapter_position_ms, chapter["duration_ms"])
                position = chapter["start_book_ms"] + offset
                fields = {
                    "chapter_index": body.chapter_index,
                    "chapter_position_ms": offset,
                    "book_position_ms": position,
                    "playback_rate": body.playback_rate,
                }
                tail_ms = min(120_000, max(2_000, round(duration * 0.05))) if duration > 0 else 0
                at_end = duration - position <= tail_ms
                if body.completed and not at_end and offset == chapter["duration_ms"]:
                    at_end = (
                        db.execute(
                            """SELECT 1 FROM book_audiobook_chapters
                           WHERE book_id=? AND chapter_index>? AND hidden=0 LIMIT 1""",
                            (book["id"], body.chapter_index),
                        ).fetchone()
                        is None
                    )
            if same:
                completed = bool(saved["completed"] or (body.completed and at_end))
            else:
                completed = bool(
                    (body.intent == "resume" and saved["completed"]) or (body.completed and at_end)
                )
            fields.update(
                completed=completed,
                version=saved["version"] + 1,
                session_id=body.session_id,
                device_id=body.device_id,
                sequence=body.sequence,
                updated_at=time.time(),
            )
            columns = ",".join(fields)
            markers = ",".join("?" for _ in fields)
            assignments = ",".join(f"{field}=excluded.{field}" for field in fields)
            db.execute(
                f"""INSERT INTO {table}(user_id,book_id,{columns}) VALUES (?,?,{markers})
                    ON CONFLICT(user_id,book_id) DO UPDATE SET {assignments}""",  # nosec B608
                (user["id"], book_id, *fields.values()),
            )
            # A seek or replay updates the last point, preserving previously reached ends.
            if isinstance(body, Reading):
                length = chapter["char_count"]
                fraction = in_chapter / length if length else 0.0
                finished = (body.completed and at_end) or (
                    length > 0
                    and body.block_index + 1 == chapter["block_count"]
                    and exact is not None
                    and exact >= length
                )
                db.execute(
                    """INSERT INTO book_reading_history
                        (user_id,book_id,spine_index,cache_key,block_index,char_offset,fraction,completed)
                        VALUES (?,?,?,?,?,?,?,?)
                        ON CONFLICT(user_id,book_id,spine_index) DO UPDATE SET
                        block_index=excluded.block_index,char_offset=excluded.char_offset,
                        fraction=excluded.fraction,cache_key=excluded.cache_key,
                        completed=excluded.completed OR
                           (cache_key=excluded.cache_key AND completed)""",
                    (
                        user["id"],
                        book_id,
                        body.spine_index,
                        info["cache_key"] or "",
                        body.block_index,
                        body.char_offset,
                        fraction,
                        finished,
                    ),
                )
            else:
                db.execute(
                    """INSERT INTO book_listening_history
                        (user_id,book_id,sha256,relative_name,start_file_ms,end_file_ms,position_ms,completed)
                        SELECT ?,book_id,sha256,relative_name,?,?,?,?
                        FROM book_audiobook_files WHERE book_id=? AND file_index=?
                        ON CONFLICT DO UPDATE SET position_ms=excluded.position_ms,
                        completed=completed OR excluded.completed""",
                    (
                        user["id"],
                        chapter["start_file_ms"],
                        chapter["end_file_ms"],
                        offset,
                        offset == chapter["duration_ms"] and offset > 0,
                        book_id,
                        chapter["file_index"],
                    ),
                )
            changed = kind == "listening" and record_pause(
                db,
                user["id"],
                "audiobook",
                book_id,
                body,
                fields["version"],
                handoff if not completed else None,
            )
        if changed:
            notify_handoff(events, user["id"], "audiobook", fields["version"])
        return {"book_id": book_id, **fields}

    @router.delete("/books/{book_id}/progress", dependencies=client, status_code=204)
    def clear_progress(
        book_id: str, user: write, kind: Literal["reading", "listening"] | None = None
    ):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book_record(db, book_id, user)
            clear_book_progress(db, book_id, user["id"], kind)
        return Response(status_code=204)

    @router.post("/books/{book_id}/progress/complete", dependencies=client, status_code=204)
    def complete_book(book_id: str, user: write):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book_record(db, book_id, user)
            mark_book_complete(db, book_id, user["id"], cache_root)
        return Response(status_code=204)

    @router.get("/books/{book_id}/chapter-progress")
    def chapter_progress(book_id: str, user: read):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            args = (user["id"], book_id)
            reading = db.execute(
                """SELECT h.spine_index AS idx,h.block_index,h.char_offset,h.fraction,h.completed,h.legacy
                   FROM book_reading_history h JOIN book_ebooks e USING(book_id)
                   JOIN book_ebook_chapters c USING(book_id,spine_index)
                   WHERE h.user_id=? AND h.book_id=? AND h.cache_key=COALESCE(e.cache_key,'')""",
                args,
            ).fetchall()
            # Chapter indexes change on reorder. Match the file and its exact interval.
            listening = db.execute(
                """SELECT c.chapter_index AS idx,h.position_ms,h.completed,h.legacy
                   FROM book_audiobook_chapters c JOIN book_audiobook_files f USING(book_id,file_index)
                   JOIN book_listening_history h ON h.book_id=c.book_id AND h.sha256=f.sha256
                     AND h.relative_name=f.relative_name AND h.start_file_ms=c.start_file_ms
                     AND h.end_file_ms=c.end_file_ms
                   WHERE h.user_id=? AND c.book_id=?""",
                args,
            ).fetchall()

            # An old manual completion or a replaced carrier can leave a checkpoint
            # without a single matching visit. Its other chapters are unknown too.
            checkpoints = db.execute(
                """SELECT 'reading' FROM book_reading_progress WHERE user_id=? AND book_id=?
                   UNION ALL
                   SELECT 'listening' FROM book_listening_progress WHERE user_id=? AND book_id=?""",
                args + args,
            ).fetchall()

        result = {}
        incomplete = []
        for kind, rows in (("reading", reading), ("listening", listening)):
            if any(row["legacy"] for row in rows) or (
                not rows and any(row[0] == kind for row in checkpoints)
            ):
                incomplete.append(kind)
            result[kind] = {
                row["idx"]: {
                    k: bool(row[k]) if k == "completed" else row[k]
                    for k in row.keys()
                    if k not in ("idx", "legacy")
                }
                for row in rows
            }
        return {**result, "incomplete": incomplete}

    @router.get("/books/{book_id}/reading-progress")
    def reading_progress(book_id: str, user: read):
        return get(book_id, user, "reading")

    @router.put("/books/{book_id}/reading-progress", dependencies=client)
    def save_reading(book_id: str, body: Reading, user: write):
        return update(book_id, user, body, "reading")

    @router.get("/books/{book_id}/listening-progress")
    def listening_progress(book_id: str, user: read):
        return get(book_id, user, "listening")

    @router.put("/books/{book_id}/listening-progress", dependencies=client)
    def save_listening(
        book_id: str,
        body: Listening,
        user: write,
        x_wildstring_handoff: Annotated[
            Literal["paused", "playing", "seek", "ended", "off"] | None, Header()
        ] = None,
    ):
        return update(book_id, user, body, "listening", x_wildstring_handoff)

    def items(table, book_id, user):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            rows = db.execute(
                f"SELECT * FROM {table} WHERE book_id=? AND user_id=? ORDER BY created_at,id",  # nosec B608
                (book_id, user["id"]),
            )
            return {
                "items": [{key: row[key] for key in row.keys() if key != "user_id"} for row in rows]
            }

    def save_item(table, book_id, user, body, identity=None):
        values = body.model_dump()
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book_record(db, book_id, user)
            if isinstance(body, Bookmark) and body.kind == "audio":
                chapter = db.execute(
                    """SELECT duration_ms FROM book_audiobook_chapters
                        WHERE book_id=? AND chapter_index=?""",
                    (book_id, body.chapter_index),
                ).fetchone()
                invalid = (
                    chapter is None
                    or body.position_ms is None
                    or body.position_ms > chapter[0]
                    or body.spine_index is not None
                    or body.block_index is not None
                    or body.char_offset is not None
                )
            elif isinstance(body, Bookmark):
                chapter = (
                    validate_anchor(db, book_id, body.spine_index, body.block_index)
                    if body.spine_index is not None and body.block_index is not None
                    else None
                )
                invalid = (
                    chapter is None
                    or body.char_offset is None
                    or body.char_offset > chapter["char_count"]
                    or body.chapter_index is not None
                    or body.position_ms is not None
                )
            else:
                end_chapter = validate_anchor(db, book_id, body.spine_index, body.end_block_index)
                invalid = (
                    (body.start_block_index, body.start_char_offset)
                    >= (body.end_block_index, body.end_char_offset)
                    or end_chapter is None
                    or body.end_char_offset > end_chapter["char_count"]
                )
            if invalid:
                raise HTTPException(422, "book_anchor_invalid")
            if identity is None:
                identity = uuid4().hex
                stamp = time.time()
                fields = ",".join(values)
                params = ",".join("?" for _ in values)
                db.execute(
                    f"""INSERT INTO {table}(id,user_id,book_id,created_at,updated_at,{fields})
                    VALUES (?,?,?,?,?,{params})""",  # nosec B608
                    (identity, user["id"], book_id, stamp, stamp, *values.values()),
                )
            else:
                values["updated_at"] = time.time()
                assignments = ",".join(f"{key}=?" for key in values)
                if not db.execute(
                    f"UPDATE {table} SET {assignments} WHERE id=? AND book_id=? AND user_id=?",  # nosec B608
                    (*values.values(), identity, book_id, user["id"]),
                ).rowcount:
                    raise HTTPException(404, "book_item_not_found")
        return {"id": identity, **values}

    def delete_item(table, book_id, identity, user):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            book_record(db, book_id, user)
            if not db.execute(
                f"DELETE FROM {table} WHERE id=? AND book_id=? AND user_id=?",  # nosec B608
                (identity, book_id, user["id"]),
            ).rowcount:
                raise HTTPException(404, "book_item_not_found")
        return {"id": identity}

    @router.get("/books/{book_id}/bookmarks")
    def bookmarks(book_id: str, user: read):
        return items("book_bookmarks", book_id, user)

    @router.post("/books/{book_id}/bookmarks", dependencies=client, status_code=201)
    def add_bookmark(book_id: str, user: write, body: Bookmark):
        return save_item("book_bookmarks", book_id, user, body)

    @router.put("/books/{book_id}/bookmarks/{identity}", dependencies=client)
    def edit_bookmark(book_id: str, identity: str, user: write, body: Bookmark):
        return save_item("book_bookmarks", book_id, user, body, identity)

    @router.delete("/books/{book_id}/bookmarks/{identity}", dependencies=client)
    def delete_bookmark(book_id: str, identity: str, user: write):
        return delete_item("book_bookmarks", book_id, identity, user)

    @router.get("/books/{book_id}/annotations")
    def annotations(book_id: str, user: read):
        return items("book_annotations", book_id, user)

    @router.post("/books/{book_id}/annotations", dependencies=client, status_code=201)
    def add_annotation(book_id: str, user: write, body: Annotation):
        return save_item("book_annotations", book_id, user, body)

    @router.put("/books/{book_id}/annotations/{identity}", dependencies=client)
    def edit_annotation(book_id: str, identity: str, user: write, body: Annotation):
        return save_item("book_annotations", book_id, user, body, identity)

    @router.delete("/books/{book_id}/annotations/{identity}", dependencies=client)
    def delete_annotation(book_id: str, identity: str, user: write):
        return delete_item("book_annotations", book_id, identity, user)

    return router

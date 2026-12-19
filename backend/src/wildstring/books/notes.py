"""Cross-book personal note search and user note privacy settings."""

import json
import time
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field

from wildstring.books.access import VISIBLE
from wildstring.permissions import dependency


class NoteSettings(BaseModel):
    model_config = ConfigDict(extra="forbid")
    sync_recognized_notes: bool = Field(strict=True)
    allow_worker_note_processing: bool = Field(strict=True)


def get_note_settings(db, user_id: str) -> dict:
    row = db.execute(
        "SELECT sync_recognized_notes, allow_worker_note_processing "
        "FROM user_note_settings WHERE user_id=?",
        (user_id,),
    ).fetchone()
    if row is None:
        return {"sync_recognized_notes": False, "allow_worker_note_processing": False}
    return {
        "sync_recognized_notes": bool(row["sync_recognized_notes"]),
        "allow_worker_note_processing": bool(row["allow_worker_note_processing"]),
    }


def _excerpt(text: str, needle: str, radius: int = 40) -> str:
    lower = text.casefold()
    pos = lower.find(needle)
    if pos < 0:
        return text[: radius * 2 + len(needle)]
    start = max(0, pos - radius)
    end = min(len(text), pos + len(needle) + radius * 2)
    return text[start:end]


def _escape_like(term: str) -> str:
    return "%" + term.lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"


def router(database, auth):
    api = APIRouter()
    read_personal = Annotated[dict, Depends(dependency(auth, "personal:read"))]
    write_personal = Annotated[dict, Depends(dependency(auth, "personal:write"))]
    read_books = Annotated[dict, Depends(dependency(auth, "books:read"))]

    @api.get("/books/note-settings")
    def read_settings(user: read_personal):
        with database.connect(scoped=False) as db:
            return get_note_settings(db, user["id"])

    @api.put("/books/note-settings", dependencies=[Depends(auth.require_client)])
    def update_settings(body: NoteSettings, user: write_personal):
        now = time.time()
        with database.connect(write=True) as db:
            db.execute(
                """INSERT INTO user_note_settings(
                    user_id, sync_recognized_notes, allow_worker_note_processing, updated_at
                ) VALUES (?,?,?,?)
                ON CONFLICT(user_id) DO UPDATE SET
                    sync_recognized_notes=excluded.sync_recognized_notes,
                    allow_worker_note_processing=excluded.allow_worker_note_processing,
                    updated_at=excluded.updated_at""",
                (
                    user["id"],
                    int(body.sync_recognized_notes),
                    int(body.allow_worker_note_processing),
                    now,
                ),
            )
        return body.model_dump()

    @api.get("/books/notes/search")
    def search_notes(
        user: read_books,
        _personal: read_personal,
        q: Annotated[str, Query(min_length=1, max_length=200)],
        library_id: str | None = None,
        mode: Literal["hybrid", "keyword"] = "hybrid",
        limit: Annotated[int, Query(ge=1, le=100)] = 50,
        offset: Annotated[int, Query(ge=0)] = 0,
    ):
        del mode  # Semantic worker backend is not yet enabled; keyword search always runs.
        term = q.strip()
        if not term:
            return {"items": [], "total": 0, "has_more": False, "semantic_available": False}
        needle = term.casefold()
        like = _escape_like(term)

        with database.connect(scoped=False) as db:
            if (
                library_id is not None
                and db.execute(
                    f"SELECT 1 FROM book_libraries l WHERE l.id=? AND {VISIBLE}",  # nosec B608
                    (library_id, user["profile"], user["id"]),
                ).fetchone()
                is None
            ):
                raise HTTPException(404, "book_library_not_found")

            items = []

            # 1. Text annotations (notes and highlights)
            ann_rows = db.execute(
                f"""SELECT a.id, a.book_id, a.spine_index, a.start_block_index, a.start_char_offset,
                           a.selected_text, a.note, a.color, a.updated_at,
                           b.title AS book_title, b.library_id, e.format AS book_format,
                           c.title AS chapter_title
                    FROM book_annotations a
                    JOIN books b ON b.id=a.book_id
                    JOIN book_libraries l ON l.id=b.library_id
                    LEFT JOIN book_ebooks e ON e.book_id=b.id
                    LEFT JOIN book_ebook_chapters c ON c.book_id=b.id AND c.spine_index=a.spine_index
                    WHERE a.user_id=? AND {VISIBLE} AND (? IS NULL OR l.id=?)
                      AND (LOWER(COALESCE(a.note,'')) LIKE ? ESCAPE '\\'
                           OR LOWER(COALESCE(a.selected_text,'')) LIKE ? ESCAPE '\\')
                    ORDER BY a.updated_at DESC""",  # nosec B608
                (user["id"], user["profile"], user["id"], library_id, library_id, like, like),
            ).fetchall()
            for row in ann_rows:
                note_text = row["note"] or ""
                selected = row["selected_text"] or ""
                in_note = needle in note_text.casefold()
                source_text = note_text if in_note else selected
                items.append(
                    {
                        "id": f"ann:{row['id']}",
                        "kind": "annotation_note" if in_note else "highlight",
                        "match_kind": "exact",
                        "book_id": row["book_id"],
                        "book_title": row["book_title"],
                        "library_id": row["library_id"],
                        "book_format": row["book_format"],
                        "spine_index": row["spine_index"],
                        "block_index": row["start_block_index"],
                        "char_offset": row["start_char_offset"],
                        "chapter_title": row["chapter_title"],
                        "page": None,
                        "sha256": None,
                        "ink_version": None,
                        "edited": False,
                        "bboxes": None,
                        "color": row["color"],
                        "excerpt": _excerpt(source_text, needle),
                        "updated_at": row["updated_at"],
                    }
                )

            # 2. Bookmarks (note / excerpt)
            mark_rows = db.execute(
                f"""SELECT m.id, m.book_id, m.kind, m.spine_index, m.block_index, m.char_offset,
                           m.chapter_index, m.position_ms, m.excerpt, m.note, m.updated_at,
                           b.title AS book_title, b.library_id, e.format AS book_format,
                           c.title AS chapter_title
                    FROM book_bookmarks m
                    JOIN books b ON b.id=m.book_id
                    JOIN book_libraries l ON l.id=b.library_id
                    LEFT JOIN book_ebooks e ON e.book_id=b.id
                    LEFT JOIN book_ebook_chapters c ON c.book_id=b.id AND c.spine_index=m.spine_index
                    WHERE m.user_id=? AND {VISIBLE} AND (? IS NULL OR l.id=?)
                      AND (LOWER(COALESCE(m.note,'')) LIKE ? ESCAPE '\\'
                           OR LOWER(COALESCE(m.excerpt,'')) LIKE ? ESCAPE '\\')
                    ORDER BY m.updated_at DESC""",  # nosec B608
                (user["id"], user["profile"], user["id"], library_id, library_id, like, like),
            ).fetchall()
            for row in mark_rows:
                note_text = row["note"] or ""
                excerpt_text = row["excerpt"] or ""
                source_text = note_text if needle in note_text.casefold() else excerpt_text
                items.append(
                    {
                        "id": f"mark:{row['id']}",
                        "kind": "bookmark",
                        "match_kind": "exact",
                        "book_id": row["book_id"],
                        "book_title": row["book_title"],
                        "library_id": row["library_id"],
                        "book_format": row["book_format"],
                        "spine_index": row["spine_index"],
                        "block_index": row["block_index"],
                        "char_offset": row["char_offset"],
                        "chapter_title": row["chapter_title"],
                        "page": row["spine_index"]
                        if row["book_format"] == "pdf" and row["spine_index"] is not None
                        else None,
                        "sha256": None,
                        "ink_version": None,
                        "edited": False,
                        "bboxes": None,
                        "color": None,
                        "excerpt": _excerpt(source_text, needle),
                        "updated_at": row["updated_at"],
                    }
                )

            # 3. Synced PDF handwriting notes (bound to current edition sha256 and non-empty ink)
            ink_rows = db.execute(
                f"""SELECT n.book_id, n.sha256, n.page, n.language, n.ink_version,
                           n.recognized_text, n.manual_text, n.bboxes_json, n.updated_at,
                           b.title AS book_title, b.library_id
                    FROM book_pdf_ink_notes n
                    JOIN books b ON b.id=n.book_id
                    JOIN book_libraries l ON l.id=b.library_id
                    JOIN book_ebooks e ON e.book_id=n.book_id AND e.format='pdf' AND e.sha256=n.sha256
                    JOIN book_pdf_ink i ON i.book_id=n.book_id AND i.user_id=n.user_id
                        AND i.sha256=n.sha256 AND i.page=n.page AND i.strokes_json!='[]'
                    WHERE n.user_id=? AND {VISIBLE} AND (? IS NULL OR l.id=?)
                      AND LOWER(COALESCE(n.manual_text, n.recognized_text)) LIKE ? ESCAPE '\\'
                    ORDER BY n.updated_at DESC""",  # nosec B608
                (user["id"], user["profile"], user["id"], library_id, library_id, like),
            ).fetchall()
            for row in ink_rows:
                effective = (
                    row["manual_text"] if row["manual_text"] is not None else row["recognized_text"]
                )
                items.append(
                    {
                        "id": f"ink:{row['book_id']}:{row['sha256']}:{row['page']}",
                        "kind": "pdf_ink",
                        "match_kind": "exact",
                        "book_id": row["book_id"],
                        "book_title": row["book_title"],
                        "library_id": row["library_id"],
                        "book_format": "pdf",
                        "spine_index": row["page"],
                        "block_index": 0,
                        "char_offset": 0,
                        "chapter_title": None,
                        "page": row["page"],
                        "sha256": row["sha256"],
                        "ink_version": row["ink_version"],
                        "edited": row["manual_text"] is not None,
                        "bboxes": json.loads(row["bboxes_json"]) if row["bboxes_json"] else None,
                        "color": None,
                        "excerpt": _excerpt(effective, needle),
                        "updated_at": row["updated_at"],
                    }
                )

        # Rank exact text matches with note hits before highlights, then newest first.
        kind_order = {"pdf_ink": 0, "annotation_note": 0, "bookmark": 1, "highlight": 2}
        items.sort(key=lambda item: (kind_order.get(item["kind"], 3), -(item["updated_at"] or 0)))
        total = len(items)
        page_items = items[offset : offset + limit]
        return {
            "items": page_items,
            "total": total,
            "has_more": offset + len(page_items) < total,
            "semantic_available": False,
        }

    return api

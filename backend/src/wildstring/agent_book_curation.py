"""Path-free bookshelf tools and reviewed book changes."""

import json
import time
from contextlib import contextmanager
from pathlib import Path

from fastapi import HTTPException

from wildstring.agent_book_models import (
    DEFINITIONS,
    SKIPPED_TOOL,
    BookCurationPayload,
    SkippedList,
)
from wildstring.agent_common import digest, encoded, validate
from wildstring.agent_models import DraftCreate
from wildstring.books.access import VISIBLE, book_record, library_record
from wildstring.books.content import SKIPPED_FIELDS
from wildstring.books.intake import (
    ignore_pending,
    unique_patterns,
    valid_ignore_pattern,
)
from wildstring.books.metadata import (
    public_metadata,
    write_metadata,
)
from wildstring.books.router import BOOK_FIELDS
from wildstring.books.service import Books
from wildstring.library.sidecar import clean_text, export_books
from wildstring.permissions import require_scope, scopes_for


def book_user(actor, capability):
    return require_scope({"id": actor.user_id, "profile": actor.profile}, capability)


def _summary(row):
    result = {
        key: row[key]
        for key in ("id", "library_id", "title", "subtitle", "series_name", "series_index")
    }
    return result | {
        "authors": json.loads(row["authors_json"]),
        "narrators": json.loads(row["narrators_json"]),
        "has_cover": bool(row["cover_path"]),
        "has_ebook": bool(row["has_ebook"]),
        "has_audiobook": bool(row["has_audiobook"]),
        "audiobook_summary": json.loads(row["audiobook_summary"] or "null"),
        "ebook_summary": json.loads(row["ebook_summary"] or "null"),
    }


def _pending_count(db, field, value):
    # The column is selected only from the two fixed literals here.
    column = "book_id" if field == "book_id" else "library_id"
    return db.execute(
        f"SELECT count(*) FROM book_scan_skipped_files WHERE {column}=? AND status='pending'",  # nosec B608
        (value,),
    ).fetchone()[0]


def _libraries(db, user, manage):
    rows = db.execute(
        f"""SELECT l.id,l.name,l.storage_backend,l.auto_pair,l.external_metadata_mode,
              (SELECT count(*) FROM books b WHERE b.library_id=l.id) AS book_count
            FROM book_libraries l WHERE {VISIBLE} ORDER BY l.name,l.id""",  # nosec B608
        (user["profile"], user["id"]),
    )
    items = []
    for row in rows:
        item = dict(row) | {"auto_pair": bool(row["auto_pair"])}
        if manage:
            item["pending_skipped_count"] = _pending_count(db, "library_id", row["id"])
        items.append(item)
    return {"items": items, "total": len(items)}


def _list(db, user, body, manage):
    if body.book_library_id is not None:
        library_record(db, body.book_library_id, user)
    where = f"""FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE {VISIBLE} AND (? IS NULL OR l.id=?)
        AND (? NOT IN ('ebook','both') OR b.has_ebook=1)
        AND (? NOT IN ('audiobook','both') OR b.has_audiobook=1)"""
    params = [
        user["profile"],
        user["id"],
        body.book_library_id,
        body.book_library_id,
        body.format,
        body.format,
    ]
    if body.q:
        where += """ AND (instr(lower(b.title),?) OR instr(lower(coalesce(b.subtitle,'')),?)
            OR instr(lower(coalesce(b.series_name,'')),?) OR instr(lower(b.authors_json),?)
            OR instr(lower(b.narrators_json),?))"""
        params.extend([body.q.lower()] * 5)
    total = db.execute(f"SELECT count(*) {where}", params).fetchone()[0]  # nosec B608
    rows = db.execute(
        f"SELECT {BOOK_FIELDS} {where} ORDER BY b.sort_title,b.id LIMIT ? OFFSET ?",  # nosec B608
        (*params, body.limit, body.offset),
    )
    items = []
    for row in rows:
        item = _summary(row)
        if manage:
            item["pending_skipped_count"] = _pending_count(db, "book_id", row["id"])
        items.append(item)
    return {"items": items, "total": total, "limit": body.limit, "offset": body.offset}


def _skipped(db, user, body):
    library_id = body.book_library_id
    if library_id is not None:
        library_record(db, library_id, user)
    if body.book_id is not None:
        book = book_record(db, body.book_id, user)
        if library_id is not None and book["library_id"] != library_id:
            raise HTTPException(404, "book_not_found")
        library_id = book["library_id"]
    where = f"""FROM book_scan_skipped_files s JOIN book_libraries l ON l.id=s.library_id
        WHERE {VISIBLE} AND (? IS NULL OR l.id=?) AND (? IS NULL OR s.book_id=?)
        AND (?='all' OR s.status=?)"""
    params = (
        user["profile"],
        user["id"],
        library_id,
        library_id,
        body.book_id,
        body.book_id,
        body.status,
        body.status,
    )
    total = db.execute(f"SELECT count(*) {where}", params).fetchone()[0]  # nosec B608
    fields = ", ".join(f"s.{field.strip()}" for field in SKIPPED_FIELDS.split(","))
    rows = db.execute(
        f"SELECT {fields} {where} ORDER BY s.updated_at DESC,s.id LIMIT ? OFFSET ?",  # nosec B608
        (*params, body.limit, body.offset),
    )
    return {
        "items": [dict(row) for row in rows],
        "total": total,
        "limit": body.limit,
        "offset": body.offset,
    }


def _state_digest(db, book):
    chapters = db.execute(
        """SELECT chapter_index,title,section_title,hidden,file_index,start_file_ms,end_file_ms
           FROM book_audiobook_chapters WHERE book_id=? ORDER BY chapter_index""",
        (book["id"],),
    )
    # Unassigned files are eligible targets too. Include their state before a draft selects them.
    skipped = db.execute(
        """SELECT id,book_id,status,file_size,source_mtime_ns FROM book_scan_skipped_files
           WHERE library_id=? AND (book_id=? OR book_id IS NULL) ORDER BY id""",
        (book["library_id"], book["id"]),
    )
    return digest(
        encoded(
            [
                public_metadata(book),
                book["overrides_json"],
                book["locked_fields_json"],
                [tuple(row) for row in chapters],
                [tuple(row) for row in skipped],
            ]
        )
    )


_CHAPTERS = """SELECT c.chapter_index,c.title,c.section_title,c.hidden,c.duration_ms,
                      c.file_index,f.relative_name
               FROM book_audiobook_chapters c JOIN book_audiobook_files f
               ON f.book_id=c.book_id AND f.file_index=c.file_index WHERE c.book_id=?"""


def _detail(db, user, body, manage):
    book = book_record(db, body.book_id, user)
    identity = book["id"]
    summary = db.execute(
        f"SELECT {BOOK_FIELDS} FROM books b WHERE b.id=?",  # nosec B608
        (identity,),
    ).fetchone()
    total = db.execute(
        "SELECT count(*) FROM book_audiobook_chapters WHERE book_id=?", (identity,)
    ).fetchone()[0]
    chapters = db.execute(
        _CHAPTERS + " ORDER BY c.chapter_index LIMIT ? OFFSET ?",
        (identity, body.chapter_limit, body.chapter_offset),
    )
    skipped = (
        _skipped(db, user, SkippedList(book_id=identity, limit=100))["items"] if manage else []
    )
    return {
        "book": _summary(summary)
        | public_metadata(book)
        | {"storage_backend": book["storage_backend"]},
        "state_digest": _state_digest(db, book),
        "chapters": [dict(row) | {"hidden": bool(row["hidden"])} for row in chapters],
        "chapters_total": total,
        "chapter_offset": body.chapter_offset,
        "chapter_limit": body.chapter_limit,
        "has_more_chapters": body.chapter_offset + body.chapter_limit < total,
        "skipped_files": skipped,
        "can_manage_skipped": manage,
    }


def execute(service, actor, name, arguments):
    _, scope, _, model = DEFINITIONS[name]
    actor.require(scope)
    manage = "books:manage_libraries" in scopes_for(actor)
    user = book_user(actor, "books:manage_libraries" if name == SKIPPED_TOOL else "books:read")
    body = validate(model, arguments)
    with service.database.connect(scoped=False) as db:
        if name == "list_book_libraries":
            return _libraries(db, user, manage)
        if name == "list_books":
            return _list(db, user, body, manage)
        if name == SKIPPED_TOOL:
            return _skipped(db, user, body)
        return _detail(db, user, body, manage)


def _book_for_change(db, actor, payload):
    book = book_record(db, payload["book_id"], book_user(actor, "books:write"))
    if payload.get("skipped_files"):
        book_user(actor, "books:manage_libraries")
        if book["storage_backend"] != "local":
            raise HTTPException(409, "remote_storage_local_operation")
    return book


def _resolutions(db, book, requests):
    result = []
    for change in requests:
        item = db.execute(
            """SELECT id,relative_path,status,cleaned_preview,preview_text
               FROM book_scan_skipped_files WHERE library_id=? AND id=?
               AND (book_id=? OR book_id IS NULL)""",
            (book["library_id"], change["item_id"], book["id"]),
        ).fetchone()
        if item is None:
            raise HTTPException(404, "book_skipped_file_not_found")
        if item["status"] != "pending":
            raise HTTPException(409, "book_skipped_file_resolved")
        if change["action"] == "absorb_description":
            description = (
                change.get("description") or item["cleaned_preview"] or item["preview_text"]
            )
            if not description or not description.strip() or not clean_text(description):
                raise HTTPException(422, "book_skipped_file_description_invalid")
            change["description"] = description
        if change.get("add_pattern") and not valid_ignore_pattern(
            item["relative_path"], change["add_pattern"]
        ):
            raise HTTPException(422, "book_ignore_pattern_invalid")
        result.append((item, change))
    return result


def _ignore_patterns(db, library_id, resolutions):
    added = [change["add_pattern"] for _, change in resolutions if change.get("add_pattern")]
    if not added:
        return [], None
    original = json.loads(
        db.execute(
            "SELECT ignore_patterns_json FROM book_libraries WHERE id=?", (library_id,)
        ).fetchone()[0]
    )
    merged = unique_patterns([*original, *added])
    if len(merged) > 64:
        raise HTTPException(422, "book_ignore_pattern_limit")
    return added, merged if merged != original else None


def check(service, actor, payload):
    body = validate(BookCurationPayload, payload)
    payload = body.model_dump(exclude_unset=True)
    with service.database.connect(scoped=False) as db:
        book = _book_for_change(db, actor, payload)
        current = _state_digest(db, book)
        if body.state_digest is not None and body.state_digest != current:
            raise HTTPException(409, "book_curation_conflict")
        payload["book_id"] = book["id"]
        payload["state_digest"] = current
        requested = {change.chapter_index for change in body.chapters}
        chapters = (
            [
                {
                    key: row[key]
                    for key in ("chapter_index", "title", "section_title", "relative_name")
                }
                | {"hidden": bool(row["hidden"])}
                for row in db.execute(_CHAPTERS + " ORDER BY c.chapter_index", (book["id"],))
                if row["chapter_index"] in requested
            ]
            if requested
            else []
        )
        if len(chapters) != len(requested):
            raise HTTPException(404, "book_chapter_not_found")
        resolutions = _resolutions(db, book, payload.get("skipped_files", []))
        _ignore_patterns(db, book["library_id"], resolutions)
        metadata_fields = set(payload.get("metadata") or {})
        if any(change["action"] == "absorb_description" for _, change in resolutions):
            metadata_fields.add("description")
        metadata = public_metadata(book)
        before = {
            "book_id": book["id"],
            "library_id": book["library_id"],
            "book_title": book["title"],
            "state_digest": current,
            "metadata": {key: metadata[key] for key in sorted(metadata_fields)},
            "chapters": chapters,
            "skipped_files": [
                {key: item[key] for key in ("id", "relative_path", "status", "cleaned_preview")}
                for item, _ in resolutions
            ],
        }
    return payload, before


def _books(service):
    settings = getattr(service, "settings", None) or service.management.settings
    return Books(service.database, settings)


@contextmanager
def write_lock(service, actor, record):
    with service.database.connect(scoped=False) as db:
        book = _book_for_change(db, actor, record["payload"])
    with _books(service).write(book["library_id"], operation="book_curation", book_id=book["id"]):
        yield


def apply(service, actor, db, payload):
    book = _book_for_change(db, actor, payload)
    if _state_digest(db, book) != payload["state_digest"]:
        raise HTTPException(409, "book_curation_conflict")
    resolutions = _resolutions(db, book, payload.get("skipped_files", []))
    library_id = book["library_id"]
    added, merged = _ignore_patterns(db, library_id, resolutions)
    stamp = time.time()
    values = dict(payload.get("metadata") or {})
    for item, change in resolutions:
        if change["action"] == "absorb_description":
            values["description"] = change["description"]
            db.execute(
                """UPDATE book_scan_skipped_files SET status='absorbed_description',
                   book_id=?,updated_at=? WHERE id=?""",
                (book["id"], stamp, item["id"]),
            )
        else:
            db.execute(
                "UPDATE book_scan_skipped_files SET status='ignored',updated_at=? WHERE id=?",
                (stamp, item["id"]),
            )
    if merged is not None:
        db.execute(
            """UPDATE book_libraries SET ignore_patterns_json=?,version=version+1,updated_at=?
               WHERE id=?""",
            (encoded(merged), stamp, library_id),
        )
    ignore_pending(db, library_id, added, stamp)
    if values:
        write_metadata(db, book, values)
    if payload.get("chapters"):
        _books(service).update_audio_chapters(
            db,
            book["id"],
            {
                row["chapter_index"]: {
                    key: value for key, value in row.items() if key != "chapter_index"
                }
                for row in payload["chapters"]
            },
        )
    return {"book_id": book["id"], "library_id": library_id}, book


def export(service, db, book):
    if book["storage_backend"] != "local":
        return
    try:
        export_books(
            service.database,
            Path(book["managed_root"]),
            book["library_id"],
            book["id"],
            connection=db,
        )
    except ValueError as error:
        if str(error) != "sidecar_manifest_too_large":
            raise
        raise HTTPException(422, "sidecar_manifest_too_large") from error


def generate(service, actor, book_id, body, trace_id):
    user = book_user(actor, "books:write")
    with service.database.connect(scoped=False) as db:
        book = book_record(db, book_id, user)
    target = book["id"]
    configuration = service.connection_for(actor, body.connection_id)
    tools = {"get_book_detail", "create_draft"}
    if "books:manage_libraries" in scopes_for(actor):
        tools.add(SKIPPED_TOOL)
    draft = None
    observed = None

    def dispatch(current, name, arguments):
        nonlocal draft, observed
        book_user(current, "books:write")
        if name == "create_draft":
            current.require("drafts:write")
            if draft is not None:
                return {"id": draft["id"], "status": draft["status"]}
            proposal = validate(DraftCreate, arguments)
            if proposal.kind != "book_curation" or proposal.payload.get("book_id") != target:
                raise HTTPException(403, "ai_tool_not_allowed")
            if observed is None or proposal.payload.get("state_digest") != observed:
                raise HTTPException(409, "book_curation_conflict")
            draft = service.create_draft(current, proposal, trace_id, auto_apply=False)
            return {"id": draft["id"], "status": draft["status"]}
        if arguments.get("book_id", target) != target:
            raise HTTPException(403, "ai_tool_not_allowed")
        if name == "get_book_detail":
            arguments.setdefault("chapter_limit", 40)
        result = execute(service, current, name, {**arguments, "book_id": target})
        if name == "get_book_detail":
            observed = result["state_digest"]
        return result

    outcome = service.model_loop(
        actor,
        configuration,
        [
            {
                "role": "system",
                "content": (
                    "只整理当前书目。先用 get_book_detail 核对资料，按需翻页；把返回的 state_digest 原样带入草案。"
                    "只建议有证据的书名、作者、演播者、系列和简介修正，可清理 BBCode 和免责段。"
                    "检查章节标题和 section_title 分组；只有明确为广告或非正片时才建议 hidden=true。"
                    "待确认文本只能建议吸收为简介或忽略，使用工具返回的 ID。列出依据。"
                    "有改动时创建一份 book_curation 草案，等待用户确认。无改动时直接给出说明。"
                    f"用 {'英文' if body.locale == 'en' else '中文'}回覆。"
                ),
            },
            {
                "role": "user",
                "content": encoded({"book_id": target, "instructions": body.instructions}),
            },
        ],
        max_calls=body.max_calls,
        allowed_tools=tools,
        tool_dispatch=dispatch,
        deadline=time.monotonic() + 150,
    )
    summary = outcome["content"] or (
        "Draft ready for review." if body.locale == "en" else "整理草案待确认。"
    )
    return {
        "draft": draft,
        "summary": summary,
        "tool_calls": outcome["tool_calls"],
        "trace_id": trace_id,
    }

"""Book media routes, sharing the same authorization as catalog reads."""

import hashlib
import json
import os
import re
import shutil
import time
from contextlib import nullcontext, suppress
from pathlib import Path
from typing import Annotated, Literal
from urllib.parse import quote
from uuid import uuid4

from fastapi import (
    APIRouter,
    Depends,
    File,
    Form,
    HTTPException,
    Query,
    Request,
    Response,
    UploadFile,
)
from pydantic import BaseModel, ConfigDict, Field

from wildstring.books import pdf, recap, transcripts
from wildstring.books.access import VISIBLE, book_record, library_record
from wildstring.books.batch import (
    BOOK_ACTION_SCOPES,
    BookBatch,
    IntakeAction,
    IntakeBatch,
    failure_reason,
)
from wildstring.books.ebooks import (
    IMAGE_SUFFIXES,
    MAX_EBOOK_BYTES,
    MAX_IMAGE_BYTES,
    normalized_image,
    validate_upload,
)
from wildstring.books.intake import (
    IgnorePattern,
    ignore_pending,
    unique_patterns,
    valid_ignore_pattern,
)
from wildstring.books.metadata import write_metadata
from wildstring.books.progress import clear_book_progress, heading_only, mark_book_complete
from wildstring.books.service import EBOOK_SUFFIXES, Books, audiobook_manifest
from wildstring.diagnostics import record_event
from wildstring.http_cache import private_image_response
from wildstring.library.fs import open_parent_directory, open_source
from wildstring.library.import_files import HardlinkError
from wildstring.library.sidecar import clean_text, export_books, write_asset
from wildstring.library.streaming import AudioResponse
from wildstring.library.upload import save_upload_to_temp
from wildstring.permissions import dependency, require_scope

SkippedStatus = Literal["pending", "ignored", "absorbed_description", "imported_ebook"]
SKIPPED_FIELDS = """id, book_id, relative_path, file_size, reason, status,
                    preview_text, cleaned_preview, updated_at"""


class SkippedFileResolution(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    action: IntakeAction
    book_id: str | None = Field(default=None, min_length=1, max_length=100)
    description: str | None = Field(default=None, min_length=1, max_length=16000)
    add_pattern: IgnorePattern | None = None


def ebook_record(db, identity):
    row = db.execute("SELECT * FROM book_ebooks WHERE book_id=?", (identity,)).fetchone()
    if row is None:
        raise HTTPException(404, "ebook_not_found")
    return row


def router(database, settings, auth, transcoding, remote_storage=None):
    router = APIRouter()
    service = Books(database, settings)
    router.include_router(transcripts.router(database, auth, cache_root=service.cache_root))
    router.include_router(pdf.router(database, auth, remote_storage, cache_root=service.cache_root))
    read = Annotated[dict, Depends(dependency(auth, "books:read"))]
    upload = Annotated[dict, Depends(dependency(auth, "books:upload_ebook"))]
    manage = Annotated[dict, Depends(dependency(auth, "books:manage_libraries"))]
    client = [Depends(auth.require_client)]
    temporary = settings.data_dir / "book_upload"

    def load_chapter(ebook, number):
        return recap.chapter_data(service.cache_root, ebook, number)

    def store_ebook(file, library, user, book_id=None):
        filename = file.filename or ""
        raw_suffix = validate_upload(filename, file.content_type or "", file.file.read(4096))
        suffix = next((ext for ext in sorted(EBOOK_SUFFIXES) if ext == raw_suffix), None)
        if suffix is None:
            raise HTTPException(422, "unsupported_ebook_format")
        file.file.seek(0)
        with service.write(library["id"], operation="ebook_upload", book_id=book_id):
            if library["storage_backend"] == "gdrive" and user["profile"] != "owner":
                raise HTTPException(403, "owner_required")
            if book_id is not None:
                with database.connect(scoped=False) as db:
                    existing = db.execute(
                        "SELECT has_ebook FROM books WHERE id=?", (book_id,)
                    ).fetchone()
                    if existing is None:
                        raise HTTPException(404, "book_not_found")
                    if existing["has_ebook"]:
                        raise HTTPException(409, "book_ebook_already_attached")
            if library["storage_backend"] == "gdrive":
                binding = remote_storage.binding("books", library["id"])
                return remote_storage.upload_book(binding, file, library, filename, book_id)
            path, _, _ = save_upload_to_temp(file, temporary, MAX_EBOOK_BYTES)
            try:
                with path.open("rb") as stream:
                    stored_id = service.ebook(
                        library, stream, filename, "managed_only", book_id=book_id
                    )
                export_books(database, Path(library["managed_root"]), library["id"], stored_id)
                return stored_id
            finally:
                path.unlink(missing_ok=True)

    def removal_path(path, sources, *, base=None, directory=None):
        # Registration deconflicts roots. Check again before deletion in case a path changed.
        if path.is_symlink() or (base is not None and base.is_symlink()):
            raise HTTPException(409, "book_managed_path_conflict")
        try:
            resolved = path.resolve()
            resolved_base = base.resolve() if base is not None else None
            resolved_directory = directory.resolve() if directory is not None else None
        except (OSError, RuntimeError) as error:
            raise HTTPException(409, "book_managed_path_conflict") from error
        if directory is not None and (
            directory.is_symlink()
            or resolved == resolved_directory
            or not resolved.is_relative_to(resolved_directory)
        ):
            raise HTTPException(409, "book_managed_path_conflict")
        if resolved_base is not None and (
            not resolved.is_relative_to(resolved_base) or resolved == resolved_base
        ):
            raise HTTPException(409, "book_managed_path_conflict")
        if any(
            resolved.is_relative_to(source) or source.is_relative_to(resolved) for source in sources
        ):
            raise HTTPException(409, "book_managed_path_conflict")
        # rmtree does not follow symlinks, but a bind mount can be a directory.
        mountinfo = Path("/proc/self/mountinfo")
        if mountinfo.is_file():
            for line in mountinfo.read_text().splitlines():
                mount = Path(
                    re.sub(r"\\([0-7]{3})", lambda part: chr(int(part[1], 8)), line.split()[4])
                )
                if mount.is_relative_to(resolved) or (
                    resolved_base is not None
                    and mount != resolved_base
                    and mount.is_relative_to(resolved_base)
                    and resolved.is_relative_to(mount)
                ):
                    raise HTTPException(409, "book_managed_path_conflict")
        return resolved

    def remove_tree(path, sources, *, base=None):
        resolved = removal_path(path, sources, base=base)
        with suppress(FileNotFoundError):
            shutil.rmtree(resolved)

    def source_roots(db):
        return {
            Path(row[0]).resolve()
            for row in db.execute(
                "SELECT root FROM book_library_sources UNION SELECT root FROM library_sources"
            )
        }

    def managed_component(value):
        path = Path(value)
        if path.name != str(path) or path.name in ("", ".."):
            raise HTTPException(409, "book_managed_path_conflict")
        return path

    def remove_remote_carriers(db, library_id, book_id, sources, carrier=None):
        cache = remote_storage.cache
        media = db.execute(
            """DELETE FROM remote_media_objects WHERE collection='books' AND library_id=?
               AND (entity_kind='book_ebook' AND entity_id=? AND (? IS NULL OR ?='ebook')
                 OR entity_kind='book_audiobook_file' AND substr(entity_id,1,instr(entity_id,':')-1)=?
                    AND (? IS NULL OR ?='audiobook'))
               RETURNING entity_kind, entity_id""",
            (library_id, book_id, carrier, carrier, book_id, carrier, carrier),
        ).fetchall()
        paths = []
        for obj in media:
            cached = db.execute(
                "DELETE FROM remote_media_cache WHERE cache_key=? RETURNING filename",
                (cache.key(obj),),
            ).fetchone()
            if cached:
                paths.append(
                    removal_path(
                        cache.root / managed_component(cached["filename"]), sources, base=cache.root
                    )
                )
        return paths

    def delete_records(db, library, book=None):
        identity = library["id"]
        root = Path(library["managed_root"])
        sources = source_roots(db)
        if book:
            remove_tree(root / managed_component(book["managed_dir"]), sources, base=root)
        else:
            if db.execute(
                "SELECT 1 FROM book_scan_jobs WHERE library_id=? AND status='running'",
                (identity,),
            ).fetchone():
                raise HTTPException(409, "scan_busy")
            remove_tree(root, sources)

        for row in db.execute(
            """SELECT e.cache_key FROM book_ebooks e JOIN books b ON b.id=e.book_id
               WHERE b.library_id=? AND (? IS NULL OR b.id=?)
               AND e.cache_key IS NOT NULL AND e.cache_key<>''
               AND NOT EXISTS (SELECT 1 FROM book_ebooks sibling
                               WHERE sibling.cache_key=e.cache_key AND sibling.book_id<>e.book_id)""",
            (identity, book["id"] if book else None, book["id"] if book else None),
        ):
            key = managed_component(row["cache_key"])
            remove_tree(service.cache_root / key, sources, base=service.cache_root)

        if library["storage_backend"] == "gdrive":
            cache = remote_storage.cache
            if book:
                for path in remove_remote_carriers(db, identity, book["id"], sources):
                    path.unlink(missing_ok=True)
            else:
                cache.trim(db, ("books", identity), 0)
                db.execute(
                    "DELETE FROM library_remote_storage WHERE collection='books' AND library_id=?",
                    (identity,),
                )
        if book:
            db.execute(
                "DELETE FROM agent_conversations WHERE scope='book' AND book_id=?",
                (book["id"],),
            )
            db.execute("DELETE FROM books WHERE id=?", (book["id"],))
        else:
            db.execute(
                "DELETE FROM agent_conversations WHERE scope='book' "
                "AND book_id IN (SELECT id FROM books WHERE library_id=?)",
                (identity,),
            )
            db.execute("DELETE FROM book_library_migrations WHERE library_id=?", (identity,))
            db.execute("DELETE FROM book_libraries WHERE id=?", (identity,))

    @router.delete("/books/{book_id}", dependencies=client, status_code=204)
    def delete_book(book_id: str, user: manage):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
        identity = book["library_id"]
        target_book_id = book["id"]
        with service.write(identity, operation="delete_book", book_id=target_book_id):
            cache_guard = (
                remote_storage.cache.guard if book["storage_backend"] == "gdrive" else nullcontext()
            )
            with cache_guard, database.connect(write=True) as db:
                db.execute("BEGIN IMMEDIATE")
                book = book_record(db, target_book_id, user)
                delete_records(db, library_record(db, identity, user), book)
        record_event("books.deleted", task_id=identity, batch_id=target_book_id, user_id=user["id"])
        return Response(status_code=204)

    @router.delete("/books/{book_id}/carriers/{carrier}", dependencies=client)
    def remove_carrier(book_id: str, carrier: Literal["ebook", "audiobook"], user: manage):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
        identity = book["library_id"]
        target_book_id = book["id"]
        requeued = False
        operation = f"remove_{carrier}"
        with service.write(identity, operation=operation, book_id=target_book_id):
            with database.connect(scoped=False) as db:
                library = library_record(db, identity, user)
            remote = library["storage_backend"] == "gdrive"
            cache_guard = remote_storage.cache.guard if remote else nullcontext()
            root = Path(library["managed_root"])
            with cache_guard, database.connect(write=True) as db:
                db.execute("BEGIN IMMEDIATE")
                book = book_record(db, target_book_id, user)
                if not (book["has_ebook"] and book["has_audiobook"]):
                    raise HTTPException(409, "book_carrier_removal_invalid")
                sources = source_roots(db)
                directory = root / managed_component(book["managed_dir"])
                paths = []
                cache_tree = None
                if carrier == "ebook":
                    ebook = ebook_record(db, target_book_id)
                    managed_paths = [ebook["managed_path"]]
                    if (
                        ebook["cache_key"]
                        and not db.execute(
                            "SELECT 1 FROM book_ebooks WHERE cache_key=? AND book_id<>?",
                            (ebook["cache_key"], target_book_id),
                        ).fetchone()
                    ):
                        cache_tree = removal_path(
                            service.cache_root / managed_component(ebook["cache_key"]),
                            sources,
                            base=service.cache_root,
                        )
                    if not remote:
                        requeued = service.requeue_removed_txt(db, library, ebook)
                    db.execute(
                        "DELETE FROM book_reading_progress WHERE book_id=?", (target_book_id,)
                    )
                    db.execute("DELETE FROM book_annotations WHERE book_id=?", (target_book_id,))
                    db.execute("DELETE FROM book_ebooks WHERE book_id=?", (target_book_id,))
                    bookmark_kind = "ebook"
                else:
                    managed_paths = [
                        row[0]
                        for row in db.execute(
                            "SELECT managed_path FROM book_audiobook_files WHERE book_id=?",
                            (target_book_id,),
                        )
                    ]
                    db.execute(
                        "DELETE FROM book_listening_progress WHERE book_id=?", (target_book_id,)
                    )
                    db.execute("DELETE FROM book_audiobooks WHERE book_id=?", (target_book_id,))
                    bookmark_kind = "audio"
                db.execute(
                    "DELETE FROM book_bookmarks WHERE book_id=? AND kind=?",
                    (target_book_id, bookmark_kind),
                )
                db.execute(
                    "UPDATE books SET has_ebook=?, has_audiobook=?, pair_key=NULL, updated_at=? WHERE id=?",
                    (carrier != "ebook", carrier != "audiobook", time.time(), target_book_id),
                )
                if remote:
                    paths = remove_remote_carriers(db, identity, target_book_id, sources, carrier)
                else:
                    paths = [
                        removal_path(root / Path(path), sources, base=root, directory=directory)
                        for path in managed_paths
                    ]
                if any(path.is_dir() for path in paths) or (
                    cache_tree is not None and cache_tree.exists() and not cache_tree.is_dir()
                ):
                    raise HTTPException(409, "book_managed_path_conflict")
                try:
                    for path in paths:
                        with suppress(FileNotFoundError):
                            with open_parent_directory(path.parent, Path(path.name)) as parent:
                                os.unlink(path.name if parent is not None else path, dir_fd=parent)
                    if cache_tree is not None:
                        remove_tree(cache_tree, sources, base=service.cache_root)
                except OSError as error:
                    raise HTTPException(409, "book_managed_path_conflict") from error
            if not remote:
                export_books(database, root, identity, target_book_id)
        record_event(
            "books.carrier_removed",
            task_id=identity,
            batch_id=target_book_id,
            user_id=user["id"],
            operation=operation,
            count=int(requeued),
        )
        return {"id": target_book_id, "removed_carrier": carrier, "requeued_skipped": requeued}

    @router.delete("/book-libraries/{library_id}", dependencies=client, status_code=204)
    def delete_library(library_id: str, owner: Annotated[dict, Depends(auth.require_owner)]):
        with database.connect(scoped=False) as db:
            target_library_id = library_record(db, library_id, owner)["id"]
        with service.write(target_library_id, timeout=0, operation="delete_library"):
            with database.connect(scoped=False) as db:
                library = library_record(db, target_library_id, owner)
            cache_guard = (
                remote_storage.cache.guard
                if library["storage_backend"] == "gdrive"
                else nullcontext()
            )
            with cache_guard, database.connect(write=True) as db:
                db.execute("BEGIN IMMEDIATE")
                delete_records(db, library)
        record_event("books.library_deleted", task_id=target_library_id, user_id=owner["id"])
        return Response(status_code=204)

    @router.post("/books/{book_id}/rescan", dependencies=client)
    def rescan_book(book_id: str, user: manage):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
        identity = book["library_id"]
        target_book_id = book["id"]
        with service.write(identity, operation="rescan_book", book_id=target_book_id):
            with database.connect(scoped=False) as db:
                book = book_record(db, target_book_id, user)
                library = library_record(db, identity, user)
            if library["storage_backend"] != "local":
                raise HTTPException(409, "remote_storage_local_operation")
            try:
                service.rescan_book(library, book["id"])
            except (OSError, ValueError) as error:
                raise HTTPException(422, "book_scan_file_unavailable") from error
        record_event("books.rescanned", task_id=identity, batch_id=book["id"], user_id=user["id"])
        return {"id": book["id"]}

    @router.post("/books/batch", dependencies=client)
    def batch_books(body: BookBatch, user: Annotated[dict, Depends(auth.require_session)]):
        require_scope(user, BOOK_ACTION_SCOPES[body.action])
        succeeded = []
        skipped = []
        failed = []
        requeued = 0
        for book_id in body.book_ids:
            try:
                if body.action == "delete":
                    delete_book(book_id, user)
                elif body.action == "remove_carrier":
                    requeued += int(remove_carrier(book_id, body.carrier, user)["requeued_skipped"])
                elif body.action == "rescan":
                    rescan_book(book_id, user)
                elif body.action == "metadata":
                    with database.connect(scoped=False) as db:
                        book = book_record(db, book_id, user)
                    identity = book["library_id"]
                    with service.write(identity, operation=body.action, book_id=book_id):
                        with database.connect(write=True) as db:
                            db.execute("BEGIN IMMEDIATE")
                            book = book_record(db, book_id, user)
                            values = body.metadata.model_dump(
                                exclude_unset=True, exclude={"tags_mode"}
                            )
                            if "tags" in values:
                                tags = values["tags"] or []
                                mode = body.metadata.tags_mode
                                if mode != "replace":
                                    current = json.loads(book["tags_json"])
                                    tags = (
                                        [*current, *tags]
                                        if mode == "add"
                                        else [tag for tag in current if tag not in tags]
                                    )
                                values["tags"] = list(dict.fromkeys(tags))
                            write_metadata(db, book, values)
                        if book["storage_backend"] == "local":
                            export_books(database, Path(book["managed_root"]), identity, book_id)
                else:
                    with database.connect(write=True) as db:
                        db.execute("BEGIN IMMEDIATE")
                        book_record(db, book_id, user)
                        if body.action == "mark_complete":
                            mark_book_complete(db, book_id, user["id"], service.cache_root)
                        else:
                            clear_book_progress(db, book_id, user["id"])
                succeeded.append(book_id)
            except Exception as error:
                reason = failure_reason(error)
                if body.action == "rescan" and reason == "remote_storage_local_operation":
                    skipped.append({"book_id": book_id, "reason": "remote_library"})
                elif body.action == "remove_carrier" and reason == "book_carrier_removal_invalid":
                    skipped.append({"book_id": book_id, "reason": "single_carrier"})
                else:
                    failed.append({"book_id": book_id, "reason": reason})
        return {
            "action": body.action,
            "total": len(body.book_ids),
            "succeeded": succeeded,
            "skipped": skipped,
            "failed": failed,
            "requeued_skipped_count": requeued,
        }

    @router.post("/book-libraries/{library_id}/repair", dependencies=client)
    def repair_library(library_id: str, user: manage):
        return scan(library_id, user, repair=True)

    @router.post("/book-libraries/{library_id}/scan", dependencies=client)
    def scan(library_id: str, user: manage, repair: bool = False):
        with database.connect(scoped=False) as db:
            library = library_record(db, library_id, user)
        if library["storage_backend"] == "gdrive":
            if repair:
                raise HTTPException(409, "remote_storage_local_operation")
            if user["profile"] != "owner":
                raise HTTPException(403, "owner_required")
            return remote_storage.synchronize("books", library["id"])
        return service.scan(library, repair=repair)

    @router.post("/book-libraries/{library_id}/export-sidecars", dependencies=client)
    def export_sidecars(library_id: str, user: manage):
        with database.connect(scoped=False) as db:
            library = library_record(db, library_id, user)
        if library["storage_backend"] == "gdrive":
            raise HTTPException(409, "remote_storage_local_operation")
        with service.write(library["id"]):
            return {
                "sidecars_written": export_books(
                    database, Path(library["managed_root"]), library["id"]
                )
            }

    @router.get("/book-libraries/{library_id}/scans")
    def scans(library_id: str, user: manage):
        with database.connect(scoped=False) as db:
            library_record(db, library_id, user)
            rows = db.execute(
                "SELECT * FROM book_scan_jobs WHERE library_id=? ORDER BY started_at DESC LIMIT 20",
                (library_id,),
            )
            return {"items": [dict(row) for row in rows]}

    @router.get("/book-libraries/{library_id}/skipped-files", dependencies=client)
    def skipped_files(
        library_id: str,
        user: manage,
        status: SkippedStatus | Literal["all"] = "pending",
        book_id: str | None = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 25,
        offset: Annotated[int, Query(ge=0)] = 0,
    ):
        with database.connect(scoped=False) as db:
            library = library_record(db, library_id, user)
            args = (library["id"], book_id, book_id)
            counts = {
                row["status"]: row["count"]
                for row in db.execute(
                    """SELECT status,COUNT(*) AS count FROM book_scan_skipped_files
                       WHERE library_id=? AND (? IS NULL OR book_id=?) GROUP BY status""",
                    args,
                )
            }
            rows = db.execute(
                f"""SELECT {SKIPPED_FIELDS} FROM book_scan_skipped_files
                    WHERE library_id=? AND (? IS NULL OR book_id=?) AND (?='all' OR status=?)
                    ORDER BY updated_at DESC,id LIMIT ? OFFSET ?""",  # nosec B608
                (*args, status, status, limit, offset),
            ).fetchall()
        return {
            "items": [dict(row) for row in rows],
            "total": sum(counts.values()) if status == "all" else counts.get(status, 0),
            "pending_count": counts.get("pending", 0),
        }

    @router.post(
        "/book-libraries/{library_id}/skipped-files/{item_id}/resolve", dependencies=client
    )
    def resolve_skipped_file(
        library_id: str, item_id: str, body: SkippedFileResolution, user: manage
    ):
        with database.connect(scoped=False) as db:
            library = library_record(db, library_id, user)
        identity = library["id"]
        if library["storage_backend"] != "local":
            raise HTTPException(409, "remote_storage_local_operation")
        with service.write(identity, operation="resolve_skipped_file"):
            return resolve_intake_item(identity, item_id, body, user)

    def resolve_intake_item(identity, item_id, body, user):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            library = library_record(db, identity, user)
            if library["storage_backend"] != "local":
                raise HTTPException(409, "remote_storage_local_operation")
            item = db.execute(
                "SELECT * FROM book_scan_skipped_files WHERE library_id=? AND id=?",
                (identity, item_id),
            ).fetchone()
            if item is None:
                raise HTTPException(404, "book_skipped_file_not_found")
            if item["status"] != "pending":
                raise HTTPException(409, "book_skipped_file_resolved")
            stamp = time.time()
            if body.action == "ignore":
                if body.add_pattern is not None:
                    pattern = body.add_pattern
                    if not valid_ignore_pattern(item["relative_path"], pattern):
                        raise HTTPException(422, "book_ignore_pattern_invalid")
                    old_patterns = json.loads(library["ignore_patterns_json"])
                    patterns = unique_patterns([*old_patterns, pattern])
                    if len(patterns) > 64:
                        raise HTTPException(422, "book_ignore_pattern_limit")
                    if patterns != old_patterns:
                        if not db.execute(
                            """UPDATE book_libraries SET ignore_patterns_json=?,version=version+1,updated_at=?
                               WHERE id=? AND version=?""",
                            (
                                json.dumps(patterns, ensure_ascii=False),
                                stamp,
                                identity,
                                library["version"],
                            ),
                        ).rowcount:
                            raise HTTPException(409, "library_version_conflict")
                    ignore_pending(db, identity, [pattern], stamp)
                db.execute(
                    "UPDATE book_scan_skipped_files SET status='ignored',updated_at=? WHERE id=?",
                    (stamp, item["id"]),
                )
                return {"id": item["id"], "status": "ignored", "book_id": item["book_id"]}

            target = body.book_id
            if body.action == "absorb_description":
                target = target or item["book_id"]
                if target is None:
                    raise HTTPException(422, "book_skipped_file_book_required")
            book = book_record(db, target, user) if target is not None else None
            if book is not None and book["library_id"] != identity:
                raise HTTPException(404, "book_not_found")
            book_id = book["id"] if book is not None else None

            if body.action == "absorb_description":
                description = body.description or item["cleaned_preview"] or item["preview_text"]
                if not description or not description.strip() or not clean_text(description):
                    raise HTTPException(422, "book_skipped_file_description_invalid")
                overrides = json.loads(book["overrides_json"]) | {"description": description}
                locks = set(json.loads(book["locked_fields_json"])) | {"description"}
                db.execute(
                    """UPDATE books SET description=?,overrides_json=?,locked_fields_json=?,updated_at=?
                       WHERE id=?""",
                    (
                        description,
                        json.dumps(overrides, ensure_ascii=False),
                        json.dumps(sorted(locks)),
                        stamp,
                        book_id,
                    ),
                )
            else:
                registered = db.execute(
                    "SELECT 1 FROM book_library_sources WHERE library_id=? AND root=?",
                    (identity, item["source_root"]),
                ).fetchone()
                if registered is None:
                    raise HTTPException(409, "book_skipped_file_source_changed")
                imported = db.execute(
                    """SELECT b.id FROM books b JOIN book_ebooks e ON e.book_id=b.id
                       WHERE b.library_id=? AND e.source_path=?""",
                    (identity, item["source_path"]),
                ).fetchone()

        managed = Path(library["managed_root"])
        if body.action == "import_ebook":
            source_root = Path(item["source_root"])
            relative = Path(item["relative_path"])
            if imported is not None:
                if book_id is not None and book_id != imported["id"]:
                    raise HTTPException(409, "book_ebook_already_attached")
                book_id = imported["id"]
            else:
                try:
                    with open_source(source_root, relative) as stream:
                        stat = os.fstat(stream.fileno())
                        if (stat.st_size, stat.st_mtime_ns) != (
                            item["file_size"],
                            item["source_mtime_ns"],
                        ):
                            raise HTTPException(409, "book_skipped_file_source_changed")
                        book_id = service.ebook(
                            library,
                            stream,
                            relative.name,
                            library["storage_mode"],
                            item["source_path"],
                            book_id,
                            source_root=source_root,
                            source_relative=relative,
                            allow_auto_pair=False,
                        )
                except HardlinkError as error:
                    raise HTTPException(422, error.code) from error
                except OSError as error:
                    raise HTTPException(409, "book_skipped_file_source_changed") from error
                except ValueError as error:
                    raise HTTPException(422, "book_scan_file_unavailable") from error
            service.apply_import_metadata(library, book_id, source_root, relative.parent)
            status = "imported_ebook"
        else:
            status = "absorbed_description"

        export_books(database, managed, identity, book_id)
        with database.connect(write=True) as db:
            db.execute(
                "UPDATE book_scan_skipped_files SET status=?,book_id=?,updated_at=? WHERE id=?",
                (status, book_id, time.time(), item["id"]),
            )
        return {"id": item["id"], "status": status, "book_id": book_id}

    @router.post("/book-libraries/{library_id}/skipped-files/batch-resolve", dependencies=client)
    def batch_resolve(library_id: str, body: IntakeBatch, user: manage):
        with database.connect(scoped=False) as db:
            library = library_record(db, library_id, user)
        if library["storage_backend"] != "local":
            raise HTTPException(409, "remote_storage_local_operation")
        succeeded = []
        skipped = []
        failed = []
        resolution = SkippedFileResolution(action=body.action)
        skip_reasons = {
            "book_skipped_file_resolved": "already_resolved",
            "book_skipped_file_book_required": "book_required",
            "book_skipped_file_description_invalid": "description_invalid",
        }
        with service.write(library["id"], operation="batch_resolve_skipped_files"):
            for item_id in body.item_ids:
                try:
                    resolve_intake_item(library["id"], item_id, resolution, user)
                    succeeded.append(item_id)
                except Exception as error:
                    reason = failure_reason(error)
                    if reason in skip_reasons:
                        skipped.append({"item_id": item_id, "reason": skip_reasons[reason]})
                    else:
                        failed.append({"item_id": item_id, "reason": reason})
        return {
            "action": body.action,
            "total": len(body.item_ids),
            "succeeded": succeeded,
            "skipped": skipped,
            "failed": failed,
        }

    def default_upload_library(db_user):
        with database.connect(scoped=False) as db:
            existing = db.execute(
                f"SELECT l.* FROM book_libraries l WHERE {VISIBLE} AND l.storage_mode='copy' AND l.storage_backend='local'"  # nosec B608
                " ORDER BY l.created_at,l.id LIMIT 1",
                (db_user["profile"], db_user["id"]),
            ).fetchone()
        if existing is not None:
            return existing
        if db_user["profile"] != "owner":
            raise HTTPException(403, "book_upload_library_required")
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            existing = db.execute(
                f"SELECT l.* FROM book_libraries l WHERE {VISIBLE} AND l.storage_mode='copy' AND l.storage_backend='local'"  # nosec B608
                " ORDER BY l.created_at,l.id LIMIT 1",
                (db_user["profile"], db_user["id"]),
            ).fetchone()
            if existing is not None:
                return existing
            identity = uuid4().hex
            target = (settings.data_dir / "books" / identity).resolve()
            try:
                target.mkdir(parents=True, exist_ok=True)
            except OSError:
                raise HTTPException(503, "library_storage_unavailable") from None
            stamp = time.time()
            db.execute(
                """INSERT INTO book_libraries(id,name,managed_root,storage_mode,default_access,auto_pair,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?)""",
                (identity, "默认书库", str(target), "copy", "restricted", 1, stamp, stamp),
            )
            return db.execute("SELECT * FROM book_libraries WHERE id=?", (identity,)).fetchone()

    @router.post("/books/upload", dependencies=client, status_code=201)
    def upload_ebook(
        user: upload,
        file: Annotated[UploadFile, File()],
        library_id: Annotated[str | None, Form()] = None,
    ):
        requested_id = (library_id or "").strip()
        if requested_id:
            with database.connect(scoped=False) as db:
                library = library_record(db, requested_id, user)
        else:
            library = default_upload_library(user)
        return {"id": store_ebook(file, library, user)}

    @router.post("/books/{book_id}/ebook", dependencies=client, status_code=201)
    def attach_ebook(book_id: str, user: upload, file: Annotated[UploadFile, File()]):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            library = library_record(db, book["library_id"], user)
            if book["has_ebook"]:
                raise HTTPException(409, "book_ebook_already_attached")
        return {"id": store_ebook(file, library, user, book["id"])}

    @router.get("/books/{book_id}/ebook/manifest")
    def manifest(book_id: str, user: read):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            ebook = ebook_record(db, book_id)
            rows = db.execute(
                """SELECT spine_index,title,level,block_count,char_count,start_global_char
                FROM book_ebook_chapters WHERE book_id=? ORDER BY spine_index DESC""",
                (book_id,),
            )
            chapters = []
            target = None
            last_readable = None
            for row in rows:
                chapter = dict(row)
                pure = heading_only(
                    chapter | {"format": ebook["format"], "cache_key": ebook["cache_key"]},
                    service.cache_root,
                )
                chapter["is_group"] = pure and target is not None
                chapter["target_spine_index"] = target if pure else None
                if not pure and chapter["block_count"]:
                    target = chapter["spine_index"]
                    if last_readable is None:
                        last_readable = target
                chapters.append(chapter)
            chapters.reverse()
            return {
                "book_id": book_id,
                "format": ebook["format"],
                "sha256": ebook["sha256"],
                "content_revision": (ebook["cache_key"] or "").rsplit("-", 1)[-1],
                "total_chars": ebook["total_chars"],
                "chapters": chapters,
                "last_readable_spine_index": last_readable,
            }

    @router.get("/books/{book_id}/ebook/chapters/{spine_index}")
    def chapter(book_id: str, spine_index: int, user: read):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            ebook = ebook_record(db, book_id)
        data = load_chapter(ebook, spine_index)
        return {"spine_index": spine_index, "title": data["title"], "blocks": data["blocks"]}

    @router.get("/books/{book_id}/ebook/search")
    def search(book_id: str, user: read, q: Annotated[str, Query(min_length=1, max_length=200)]):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            ebook = ebook_record(db, book_id)
        pattern = re.compile(re.escape(q), re.IGNORECASE)
        matches = []
        for spine in range(ebook["spine_count"]):
            for block in load_chapter(ebook, spine)["blocks"]:
                text = block["text"]
                for result in pattern.finditer(text):
                    matches.append(
                        {
                            "spine_index": spine,
                            "block_index": block["block_index"],
                            "char_offset": result.start(),
                            "excerpt": text[max(0, result.start() - 35) : result.end() + 55],
                        }
                    )
                    if len(matches) == 50:
                        return {"items": matches}
        return {"items": matches}

    @router.get("/books/{book_id}/ebook/assets/{asset_path}")
    def asset(book_id: str, asset_path: str, user: read, request: Request):
        with database.connect(scoped=False) as db:
            book_record(db, book_id, user)
            ebook = ebook_record(db, book_id)
        stem, dot, ext = asset_path.partition(".")
        if (
            dot != "."
            or ext != "jpg"
            or not stem.isascii()
            or not stem.isdigit()
            or len(stem) > 6
            or str(int(stem)) != stem
        ):
            raise HTTPException(404, "book_asset_not_found")
        target_name = f"{int(stem)}.jpg"
        cache_dir = service.cache_root / ebook["cache_key"]
        try:
            matched = next(
                (entry.name for entry in os.scandir(cache_dir) if entry.name == target_name),
                None,
            )
            if matched is None:
                raise HTTPException(404, "book_asset_not_found")
            with open_source(service.cache_root, Path(ebook["cache_key"]) / matched) as stream:
                return private_image_response(request, stream.read())
        except OSError as error:
            raise HTTPException(404, "book_asset_not_found") from error

    @router.get("/books/{book_id}/ebook/download")
    @router.head("/books/{book_id}/ebook/download")
    def download(book_id: str, user: read, request: Request):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            ebook = ebook_record(db, book_id)
        filename = quote(f"{book['title']}.{ebook['format']}", safe="")
        headers = {"Content-Disposition": f"attachment; filename*=UTF-8''{filename}"}
        if book["storage_backend"] == "gdrive":
            return remote_storage.response(
                "book_ebook",
                book_id,
                ebook["format"],
                request,
                library_id=book["library_id"],
                headers=headers,
            )
        return AudioResponse(
            Path(book["managed_root"]),
            {
                "path": ebook["managed_path"],
                "size_bytes": ebook["file_size"],
                "format": ebook["format"],
            },
            request,
            headers,
        )

    @router.get("/books/{book_id}/audiobook")
    def audiobook(book_id: str, user: read):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            return audiobook_manifest(db, book["id"])

    @router.get("/books/{book_id}/audiobook/files/{file_index}/stream")
    @router.head("/books/{book_id}/audiobook/files/{file_index}/stream")
    def audio(
        book_id: str,
        file_index: int,
        user: read,
        request: Request,
        format: Literal["aac"] | None = None,
        bitrate_kbps: int = 192,
        start_ms: Annotated[int, Query(ge=0)] = 0,
    ):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
            file = db.execute(
                "SELECT * FROM book_audiobook_files WHERE book_id=? AND file_index=?",
                (book["id"], file_index),
            ).fetchone()
        if file is None:
            raise HTTPException(404, "audio_not_found")
        root = Path(book["managed_root"])
        remote_id = f"{book['id']}:{file_index}"
        is_remote = book["storage_backend"] == "gdrive"
        if format == "aac":
            remote = (
                remote_storage.cache.ref(
                    "book_audiobook_file", remote_id, library_id=book["library_id"]
                )
                if is_remote
                else None
            )
            if is_remote and (remote is None or not remote["available"]):
                raise HTTPException(404, "audio_not_found")
            plan = transcoding.book_plan(
                book["id"], file_index, root, file, bitrate_kbps, start_ms, remote=remote
            )
            return transcoding.response(plan, request)
        if is_remote:
            return remote_storage.response(
                "book_audiobook_file",
                remote_id,
                file["codec"],
                request,
                library_id=book["library_id"],
            )
        return AudioResponse(
            root,
            {
                "path": file["managed_path"],
                "size_bytes": file["file_size"],
                "format": file["codec"],
            },
            request,
        )

    @router.post("/books/{book_id}/cover", dependencies=client)
    def cover_upload(book_id: str, user: upload, file: Annotated[UploadFile, File()]):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
        data = file.file.read(MAX_IMAGE_BYTES + 1)
        if len(data) > MAX_IMAGE_BYTES:
            raise HTTPException(413, "cover_too_large")
        suffix = validate_upload(file.filename or "", file.content_type or "", data)
        if suffix not in IMAGE_SUFFIXES:
            raise HTTPException(422, "book_image_invalid")
        try:
            jpeg = normalized_image(data)
        except (OSError, ValueError) as error:
            raise HTTPException(422, "book_image_invalid") from error
        relative = Path(book["managed_dir"]) / "cover.jpg"
        target_book_id = book["id"]
        record_event(
            "books.cover_upload",
            task_id=book["library_id"],
            batch_id=target_book_id,
            user_id=user["id"],
            operation="cover_upload",
            stage="started",
        )
        with service.write(book["library_id"], operation="cover_upload", book_id=target_book_id):
            write_asset(Path(book["managed_root"]), relative, jpeg)
            with database.connect(write=True) as db:
                db.execute(
                    "UPDATE books SET cover_path=?,cover_hash=?,updated_at=? WHERE id=?",
                    (
                        relative.as_posix(),
                        hashlib.sha256(jpeg).hexdigest(),
                        time.time(),
                        target_book_id,
                    ),
                )
            if book["storage_backend"] == "local":
                export_books(
                    database, Path(book["managed_root"]), book["library_id"], target_book_id
                )
        record_event(
            "books.cover_upload",
            task_id=book["library_id"],
            batch_id=target_book_id,
            user_id=user["id"],
            operation="cover_upload",
            stage="completed",
        )
        return {"id": target_book_id}

    @router.get("/books/{book_id}/cover")
    def cover(book_id: str, user: read, request: Request):
        with database.connect(scoped=False) as db:
            book = book_record(db, book_id, user)
        if book["cover_path"]:
            try:
                with open_source(Path(book["managed_root"]), Path(book["cover_path"])) as stream:
                    return private_image_response(request, stream.read())
            except OSError as error:
                raise HTTPException(404, "book_cover_not_found") from error
        raise HTTPException(404, "book_cover_not_found")

    return router

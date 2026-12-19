"""Library administration, read-only import roots and account access grants."""

import re
import shutil
from contextlib import nullcontext, suppress
from pathlib import Path
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from filelock import FileLock, Timeout
from pydantic import BaseModel, ConfigDict, Field

from wildstring.diagnostics import record_event
from wildstring.library.artwork_references import cleanup_artwork, referenced_artwork
from wildstring.library.folders import (
    FolderCreate,
    browse_folders,
    common_folder_listing,
    create_folder,
)
from wildstring.library.fs import normalize_absolute_path, registered_source_paths
from wildstring.library.import_files import HardlinkError, validate_hardlink_capability
from wildstring.library.metadata import SUPPORTED_SUFFIXES
from wildstring.library.scope import allowed_ids
from wildstring.library.storage import (
    LibraryStorage,
    MigrationInput,
    RebindInput,
    RebindPreview,
    busy,
    overlapping,
)

FolderPurpose = Literal["music_source", "music_managed", "book_source", "book_managed"]


def normalize_source_roots(values: list[str]) -> list[Path]:
    try:
        roots = [normalize_absolute_path(value) for value in values]
    except (OSError, RuntimeError, ValueError):
        raise HTTPException(422, "library_source_invalid") from None
    for index, root in enumerate(roots):
        if not root.is_dir():
            raise HTTPException(422, "library_source_invalid")
        if any(overlapping(root, other) for other in roots[:index]):
            raise HTTPException(422, "library_sources_overlap")
    return roots


class LibraryInput(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    name: str = Field(min_length=1, max_length=100)
    source_roots: list[Annotated[str, Field(min_length=1, max_length=4096)]] = Field(max_length=32)
    paused_source_roots: list[str] | None = Field(default=None, max_length=32)
    managed_root: str | None = Field(default=None, min_length=1, max_length=4096)
    storage_mode: Literal["copy", "hardlink"] | None = None
    default_access: bool | None = Field(default=None, strict=True)


class LibraryUpdate(LibraryInput):
    version: int = Field(ge=1, strict=True)
    enabled: bool = True


class AccessUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    version: int = Field(ge=1, strict=True)
    library_ids: list[str] = Field(max_length=1000)


class LibraryCatalog:
    def __init__(self, database, settings):
        self.database, self.settings = database, settings
        self.remote_storage = None

    def initialize(self):
        # Fresh instances start with zero music libraries (aligned with book libraries).
        return None

    def record(self, identity, *, user_id=None):
        with self.database.connect() as db:
            if user_id is not None and identity not in allowed_ids(db, user_id):
                raise HTTPException(404, "library_not_found")
            row = db.execute("SELECT * FROM libraries WHERE id=?", (identity,)).fetchone()
            if row is None:
                raise HTTPException(404, "library_not_found")
            result = dict(row)
            result["sources"] = [
                dict(r)
                for r in db.execute(
                    "SELECT id,root,watch_enabled FROM library_sources WHERE library_id=? ORDER BY id",
                    (identity,),
                )
            ]
            if row["storage_backend"] == "gdrive" and self.remote_storage is not None:
                remote = self.remote_storage.lookup(db, "music", identity)
                if remote is not None:
                    result["remote"] = self.remote_storage.binding_public(remote)
            return result

    def listing(self, user, include_disabled=False):
        with self.database.connect() as db:
            ids = allowed_ids(db, user["id"])
            rows = db.execute("SELECT id FROM libraries ORDER BY rowid").fetchall()
        all_libraries = include_disabled and user["profile"] == "owner"
        return [
            self.public(self.record(r[0]), owner=user["profile"] == "owner")
            for r in rows
            if all_libraries or r[0] in ids
        ]

    @staticmethod
    def public(record, *, owner=False):
        result = {k: record[k] for k in ("id", "name", "enabled", "version")}
        result["enabled"] = bool(result["enabled"])
        result["storage_backend"] = record.get("storage_backend", "local")
        if owner:
            if "remote" in record:
                result["remote"] = record["remote"]
            result["default_access"] = bool(record["default_access"])
            result["sources"] = record["sources"]
            result["managed_root"] = record["root"]
            result["storage_mode"] = record["storage_mode"]
        return result

    def roots(self, values, managed_root):
        roots = normalize_source_roots(values)
        with self.database.connect() as db:
            reserved = LibraryStorage.managed_roots(db)
            reserved.extend(
                Path(row[0]).resolve()
                for row in db.execute("SELECT root FROM book_library_sources")
            )
        storage = LibraryStorage(self)
        managed_resolved = Path(managed_root).resolve()
        data_resolved = self.settings.data_dir.resolve()
        for root in roots:
            if any(
                overlapping(root, other)
                for other in [
                    *reserved,
                    managed_resolved,
                    data_resolved,
                    *storage.reserved_roots(),
                ]
            ):
                raise HTTPException(422, "library_sources_overlap")
        return roots

    def save(self, body, identity=None):
        creating = identity is None
        identity = identity or uuid4().hex
        old = None if creating else self.record(identity)
        root = Path(old["root"]) if old else self.settings.data_dir / "libraries" / identity
        if old and old["storage_backend"] == "gdrive":
            if body.source_roots or body.managed_root or body.storage_mode == "hardlink":
                raise HTTPException(409, "remote_storage_local_operation")
        elif not body.source_roots:
            raise HTTPException(422, "library_source_invalid")
        if old and body.managed_root:
            try:
                requested_root = normalize_absolute_path(
                    Path(body.managed_root).absolute(), allow_missing=True
                )
            except (OSError, RuntimeError, ValueError):
                raise HTTPException(422, "library_target_invalid") from None
            if requested_root != root:
                raise HTTPException(409, "library_migration_required")
        if not old and body.managed_root:
            root = (
                LibraryStorage(self)
                .destination(body.managed_root, normalize_source_roots(body.source_roots))
                .path
            )
        roots = self.roots(body.source_roots, root)
        mode = old["storage_mode"] if old else (body.storage_mode or "copy")
        switching_mode = bool(old and body.storage_mode and body.storage_mode != mode)
        if switching_mode:
            with self.database.connect() as db:
                if not self._is_empty_library(db, identity, root):
                    raise HTTPException(409, "library_migration_required")
            mode = body.storage_mode
        if mode == "hardlink":
            try:
                validate_hardlink_capability(roots, root, SUPPORTED_SUFFIXES)
            except HardlinkError as error:
                raise HTTPException(422, error.code) from error
            except OSError as error:
                raise HTTPException(422, "hardlink_not_supported") from error

        try:
            paused = registered_source_paths(
                body.paused_source_roots or [], body.source_roots, roots, resolve_aliases=True
            )
        except (OSError, RuntimeError, ValueError):
            raise HTTPException(422, "library_source_invalid") from None
        try:
            root.mkdir(parents=True, exist_ok=True)
        except OSError:
            raise HTTPException(503, "library_storage_unavailable") from None
        with self.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            if busy(db, identity):
                raise HTTPException(409, "library_migration_busy")
            if switching_mode and not self._is_empty_library(db, identity, root):
                raise HTTPException(409, "library_migration_required")
            # A migration destination may have been reserved since the first check.
            self.roots(body.source_roots, root)
            if creating:
                LibraryStorage(self).available(db, root)
                db.execute(
                    "INSERT INTO libraries(id,root,name,default_access,storage_mode) VALUES (?,?,?,?,?)",
                    (identity, str(root), body.name, bool(body.default_access), mode),
                )
            elif not db.execute(
                "UPDATE libraries SET name=?,enabled=?,default_access=COALESCE(?,default_access),"
                "storage_mode=?,version=version+1 WHERE id=? AND version=?",
                (body.name, body.enabled, body.default_access, mode, identity, body.version),
            ).rowcount:
                raise HTTPException(409, "library_version_conflict")
            db.execute(
                "INSERT INTO library_preferences(library_id,name) VALUES (?,?) "
                "ON CONFLICT(library_id) DO UPDATE SET name=excluded.name,version=version+1",
                (identity, body.name),
            )
            previous = {
                r["root"]: dict(r)
                for r in db.execute(
                    "SELECT id,root,watch_enabled FROM library_sources WHERE library_id=?",
                    (identity,),
                )
            }
            db.execute("DELETE FROM library_sources WHERE library_id=?", (identity,))
            db.executemany(
                "INSERT INTO library_sources(library_id,id,root,watch_enabled) VALUES (?,?,?,?)",
                [
                    (
                        identity,
                        previous.get(str(p), {}).get("id", uuid4().hex),
                        str(p),
                        int(str(p) not in paused)
                        if body.paused_source_roots is not None
                        else previous.get(str(p), {}).get("watch_enabled", 1),
                    )
                    for p in roots
                ],
            )
            db.execute("UPDATE library_access_versions SET version=version+1")
        return self.public(self.record(identity), owner=True)

    @staticmethod
    def _is_empty_library(db, identity: str, root: Path) -> bool:
        return (
            db.execute("SELECT 1 FROM tracks WHERE library_id=? LIMIT 1", (identity,)).fetchone()
            is None
            and db.execute(
                "SELECT 1 FROM intake_items WHERE library_id=? LIMIT 1", (identity,)
            ).fetchone()
            is None
            and db.execute(
                "SELECT 1 FROM imported_files WHERE target_root=? LIMIT 1", (str(root),)
            ).fetchone()
            is None
            and not busy(db, identity)
        )

    def _safe_removal_path(self, db, identity: str, raw_root: str) -> Path:
        target = Path(raw_root)
        if target.is_symlink():
            raise HTTPException(409, "library_managed_path_conflict")
        try:
            resolved = target.resolve()
        except (OSError, RuntimeError) as error:
            raise HTTPException(409, "library_managed_path_conflict") from error
        data_dir = self.settings.data_dir.resolve()
        reserved = [
            self.settings.music_dir.resolve(),
            self.settings.podcasts_dir.resolve(),
            *([self.settings.web_dir.resolve()] if self.settings.web_dir is not None else []),
            *(
                Path(row[0]).resolve()
                for row in db.execute(
                    "SELECT root FROM library_sources "
                    "UNION SELECT root FROM book_library_sources "
                    "UNION SELECT root FROM libraries WHERE id<>? "
                    "UNION SELECT managed_root FROM book_libraries",
                    (identity,),
                )
            ),
        ]
        if (
            resolved == Path("/")
            or data_dir.is_relative_to(resolved)
            or resolved in {data_dir / "libraries", data_dir / "books"}
            or any(overlapping(resolved, item) for item in reserved)
        ):
            raise HTTPException(409, "library_managed_path_conflict")
        mountinfo = Path("/proc/self/mountinfo")
        if mountinfo.is_file():
            for line in mountinfo.read_text().splitlines():
                mount = Path(
                    re.sub(r"\\([0-7]{3})", lambda part: chr(int(part[1], 8)), line.split()[4])
                )
                if mount.is_relative_to(resolved) or (
                    mount != data_dir
                    and mount.is_relative_to(data_dir)
                    and resolved.is_relative_to(mount)
                ):
                    raise HTTPException(409, "library_managed_path_conflict")
        return resolved

    def delete(self, identity: str) -> None:
        self.record(identity)
        self.settings.data_dir.mkdir(parents=True, exist_ok=True)
        try:
            lock = FileLock(self.settings.data_dir / "library-scan.lock", timeout=0)
            with lock:
                old = self.record(identity)
                with self.database.connect() as db:
                    removal_target = self._safe_removal_path(db, identity, old["root"])
                cache_guard = (
                    self.remote_storage.cache.guard
                    if old["storage_backend"] == "gdrive" and self.remote_storage is not None
                    else nullcontext()
                )
                with cache_guard, self.database.connect(write=True) as db:
                    db.execute("BEGIN IMMEDIATE")
                    if busy(db, identity):
                        raise HTTPException(409, "library_migration_busy")
                    if db.execute(
                        "SELECT 1 FROM admin_jobs WHERE library_id=? AND status IN ('queued','running') LIMIT 1",
                        (identity,),
                    ).fetchone():
                        raise HTTPException(409, "scan_busy")
                    if db.execute(
                        "SELECT 1 FROM lyric_scan_batches WHERE library_id=? AND status IN ('running','paused') LIMIT 1",
                        (identity,),
                    ).fetchone():
                        raise HTTPException(409, "library_busy")
                    if old["storage_backend"] == "gdrive" and self.remote_storage is not None:
                        self.remote_storage.cache.trim(db, ("music", identity), 0)
                        db.execute(
                            "DELETE FROM library_remote_storage WHERE collection='music' AND library_id=?",
                            (identity,),
                        )
                    artwork = referenced_artwork(db, library_id=identity)
                    db.execute(
                        "DELETE FROM edit_history WHERE library_id=?",
                        (identity,),
                    )
                    db.execute(
                        "DELETE FROM track_credits WHERE person_id IN (SELECT id FROM people WHERE library_id=?)",
                        (identity,),
                    )
                    db.execute("DELETE FROM tracks WHERE library_id=?", (identity,))
                    db.execute("DELETE FROM people WHERE library_id=?", (identity,))
                    db.execute(
                        "DELETE FROM scan_errors WHERE run_id IN (SELECT id FROM scan_runs WHERE library_id=?)",
                        (identity,),
                    )
                    db.execute("DELETE FROM scan_runs WHERE library_id=?", (identity,))
                    db.execute("DELETE FROM imported_files WHERE target_root=?", (old["root"],))
                    db.execute(
                        "DELETE FROM agent_drafts WHERE kind NOT IN ('book_curation','book_curation_batch','book_rule') AND library_id=?",
                        (identity,),
                    )
                    for table in (
                        "agent_tasks",
                        "agent_schedules",
                        "admin_jobs",
                        "album_metadata",
                        "album_release_locks",
                        "intake_download_state",
                        "intake_items",
                        "intake_settings",
                        "library_job_owners",
                        "library_migrations",
                        "library_preferences",
                        "library_sources",
                        "library_trash",
                        "lyric_scan_batches",
                        "music_sidecar_states",
                        "provider_refresh_batches",
                        "recommendation_daily",
                        "recommendation_external",
                        "recommendation_external_feedback",
                        "recommendation_feedback",
                        "recommendation_preferences",
                        "user_library_access",
                    ):
                        # table comes strictly from the hardcoded internal tuple above.
                        db.execute(f"DELETE FROM {table} WHERE library_id=?", (identity,))  # nosec B608
                    db.execute(
                        "UPDATE playlists SET library_id=NULL WHERE library_id=?", (identity,)
                    )
                    db.execute("DELETE FROM libraries WHERE id=?", (identity,))
                    db.execute("UPDATE library_access_versions SET version=version+1")
                cleanup_artwork(self.database, artwork)
                with suppress(FileNotFoundError):
                    shutil.rmtree(removal_target)
        except Timeout:
            raise HTTPException(409, "scan_busy") from None
        record_event("library.deleted", task_id=identity)

    def access(self, user_id):
        with self.database.connect() as db:
            if db.execute("SELECT id FROM users WHERE id=?", (user_id,)).fetchone() is None:
                raise HTTPException(404, "user_not_found")
            row = db.execute(
                "SELECT version FROM library_access_versions WHERE user_id=?", (user_id,)
            ).fetchone()
            return {
                "version": row[0] if row else 1,
                "library_ids": sorted(allowed_ids(db, user_id)),
            }

    def set_access(self, user_id, body):
        self.access(user_id)
        with self.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            if (
                db.execute("SELECT profile FROM users WHERE id=?", (user_id,)).fetchone()[0]
                == "owner"
            ):
                raise HTTPException(409, "owner_library_access_implicit")
            db.execute(
                "INSERT OR IGNORE INTO library_access_versions(user_id) VALUES (?)", (user_id,)
            )
            if not db.execute(
                "UPDATE library_access_versions SET version=version+1 WHERE user_id=? AND version=?",
                (user_id, body.version),
            ).rowcount:
                raise HTTPException(409, "library_access_version_conflict")
            ids = set(body.library_ids)
            available = {r[0] for r in db.execute("SELECT id FROM libraries WHERE enabled=1")}
            if not ids <= available:
                raise HTTPException(404, "library_not_found")
            db.execute(
                "DELETE FROM user_library_access WHERE user_id=? "
                "AND library_id IN (SELECT id FROM libraries WHERE enabled=1)",
                (user_id,),
            )
            db.executemany(
                "INSERT INTO user_library_access VALUES (?,?)", [(user_id, i) for i in ids]
            )
        return self.access(user_id)

    def router(self, auth):
        router = APIRouter(prefix="/api/v1/libraries", tags=["libraries"])
        storage = LibraryStorage(self)

        @router.get("/folders", dependencies=[Depends(auth.require_owner)])
        def folders(
            path: Annotated[str | None, Query(max_length=4096)] = None,
            purpose: FolderPurpose | None = None,
        ):
            if path is None:
                return common_folder_listing(self.settings, purpose)
            return browse_folders(self.settings, self.database, path)

        @router.post(
            "/folders",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
            status_code=201,
        )
        def new_folder(body: FolderCreate):
            return create_folder(self.settings, self.database, body)

        @router.get("")
        def listing(
            user: Annotated[dict, Depends(auth.require_session)], include_disabled: bool = False
        ):
            return self.listing(user, include_disabled)

        @router.post(
            "",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
            status_code=201,
        )
        def create(body: LibraryInput):
            return self.save(body)

        @router.put(
            "/{identity}", dependencies=[Depends(auth.require_owner), Depends(auth.require_client)]
        )
        def update(identity: str, body: LibraryUpdate):
            return self.save(body, identity)

        @router.delete(
            "/{identity}",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
            status_code=204,
        )
        def delete(identity: str):
            self.delete(identity)
            return Response(status_code=204)

        @router.post(
            "/{identity}/rebind/preview",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
        )
        def preview_rebind(identity: str, body: RebindPreview):
            review = storage.rebind_review(identity, body)
            return {
                "items": [review.public(review.inspect(body.choice))]
                if body.choice
                else list(review.batch())
            }

        @router.post(
            "/{identity}/rebind", dependencies=[Depends(auth.require_client)], status_code=202
        )
        def rebind(
            identity: str, body: RebindInput, user: Annotated[dict, Depends(auth.require_owner)]
        ):
            return storage.submit_rebind(identity, body, user)

        @router.get("/{identity}/migrations", dependencies=[Depends(auth.require_owner)])
        def migrations(identity: str):
            return storage.listing(identity)

        @router.post(
            "/{identity}/migrations", dependencies=[Depends(auth.require_client)], status_code=202
        )
        def migrate(
            identity: str, body: MigrationInput, user: Annotated[dict, Depends(auth.require_owner)]
        ):
            return storage.submit(identity, body, user)

        @router.post(
            "/{identity}/migrations/{job_id}/retry",
            dependencies=[Depends(auth.require_client)],
            status_code=202,
        )
        def retry(identity: str, job_id: str, user: Annotated[dict, Depends(auth.require_owner)]):
            return storage.retry(identity, job_id, user)

        @router.get("/access/{user_id}", dependencies=[Depends(auth.require_owner)])
        def access(user_id: str):
            return self.access(user_id)

        @router.put(
            "/access/{user_id}",
            dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
        )
        def access_update(user_id: str, body: AccessUpdate):
            return self.set_access(user_id, body)

        return router

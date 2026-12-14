"""Authenticated management and a durable, single-consumer library task queue."""

import hashlib
import json
import logging
import os
import re
import shutil
import sqlite3
import time
from contextlib import nullcontext, suppress
from datetime import datetime
from pathlib import Path, PurePosixPath
from tempfile import NamedTemporaryFile
from threading import Event, Lock, Thread
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Body, Depends, File, Form, HTTPException, Query, Request, UploadFile
from filelock import FileLock, Timeout
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator
from starlette.concurrency import run_in_threadpool

from wildstring import get_app_version, get_build_info
from wildstring.album_release_locks import ReleaseLockInput
from wildstring.diagnostics import record_event, trace_context
from wildstring.library import album_metadata
from wildstring.library.assets import MAX_COVER_BYTES, TrackAssets
from wildstring.library.download_policy import partial
from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides
from wildstring.library.importer import import_music
from wildstring.library.intake import INPUT_SUFFIXES, Intake, IntakeApproval, IntakeSettings
from wildstring.library.lyric_edits import LyricsEditor, LyricsText, LyricsUpdate
from wildstring.library.repository import now
from wildstring.library.scanner import ScanBusyError, scan_library
from wildstring.library.sidecar import (
    album_folder,
    export_music,
    refresh_music_track,
    refresh_music_tracks,
    write_asset,
)
from wildstring.recommendations import DAY_ZONE, Recommendations
from wildstring.server_settings import ServerSettings
from wildstring.task_notifications import management_result

logger = logging.getLogger(__name__)


def _album_membership(track_ids):
    return hashlib.sha256(json.dumps(sorted(track_ids)).encode()).hexdigest()


class JobRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["import", "scan"]
    full: bool = Field(default=False, strict=True)
    path: str = "."
    source_id: str = Field(default="all", min_length=1, max_length=64)

    @field_validator("path")
    @classmethod
    def valid_path(cls, value: str) -> str:
        return validate_folder(value) if value != "." else "."


class PreferencesUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    name: str = Field(min_length=1, max_length=100)
    version: int = Field(ge=1, strict=True)


def validate_folder(value: str) -> str:
    path = PurePosixPath(value)
    if value.startswith("/") or ".." in path.parts:
        raise ValueError("invalid_folder")
    return path.as_posix()


class FolderTrackUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    track_id: str = Field(min_length=1, max_length=128)
    version: int = Field(ge=1, strict=True)


class FolderMetadataUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    folder: str = Field(min_length=1, max_length=4096)
    tracks: list[FolderTrackUpdate] = Field(min_length=1, max_length=1000)
    overrides: Overrides

    @field_validator("folder")
    @classmethod
    def valid_folder(cls, value: str) -> str:
        return validate_folder(value)


class AlbumMetadataUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    album_id: str = Field(min_length=1, max_length=128)
    tracks: list[FolderTrackUpdate] | None = Field(default=None, min_length=1)
    overrides: Overrides = Field(default_factory=Overrides)
    album_description: str | None = Field(default=None, max_length=album_metadata.MAX_DESCRIPTION)
    album_metadata_version: int | None = Field(default=None, ge=0, strict=True)

    @model_validator(mode="before")
    @classmethod
    def legacy_album_description(cls, data):
        if (
            isinstance(data, dict)
            and isinstance(data.get("overrides"), dict)
            and "description" in data["overrides"]
        ):
            if "album_description" in data:
                raise ValueError("duplicate_album_description")
            overrides = data["overrides"].copy()
            value = overrides.pop("description")
            return data | {
                "album_description": "" if value is None else value,
                "overrides": overrides,
            }
        return data


class SourcePathRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    source_id: str = Field(default="import", min_length=1, max_length=64)
    path: str = "."

    @field_validator("path")
    @classmethod
    def valid_path(cls, value: str) -> str:
        return validate_folder(value) if value != "." else "."


class TrackHistoryRestore(BaseModel):
    model_config = ConfigDict(extra="forbid")
    target: Literal["before", "after"] = "before"
    version: int = Field(ge=1, strict=True)
    file_version: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")


class Management:
    def __init__(self, settings, repository):
        self._settings, self.repository = settings, repository
        self.database = repository.database
        self.stopping = Event()
        self.thread = None
        self.worker_lock = FileLock(
            settings.data_dir / "admin-worker.lock", timeout=0, thread_local=False
        )
        self.storage_identity = None
        self.intake = Intake(settings, repository)
        from wildstring.library.catalog import LibraryCatalog
        from wildstring.library.storage import LibraryStorage

        self.storage = LibraryStorage(LibraryCatalog(self.database, settings))
        self.book_storage = LibraryStorage(self.storage.catalog, book=True)
        self.next_discovery = 0
        self.next_recommendation = 0
        self.discovery_due = {}
        self.book_watch_snapshots: dict[str, tuple] = {}
        self.remote_storage = None
        self._recommendation_lock = Lock()
        self.recommendation_thread: Thread | None = None
        self.recommendation_inflight: set[tuple[str, str]] = set()

    @property
    def settings(self):
        from wildstring.library.scope import scoped_settings

        return scoped_settings(self._settings, self.database)

    def start(self):
        from wildstring.library.catalog import LibraryCatalog

        LibraryCatalog(self.database, self._settings).initialize()
        info = self._settings.data_dir.stat()
        self.storage_identity = (info.st_dev, info.st_ino)
        # Acquire before exposing the API: FileLock otherwise may recreate a lost parent.
        try:
            self.worker_lock.acquire()
        except Timeout:
            logger.info("Library worker lock is held; waiting for the current owner")
        self.thread = Thread(target=self.work, name="wildstring-library-worker", daemon=True)
        self.thread.start()

    def stop(self):
        self.stopping.set()
        if self.thread is not None:
            self.thread.join(timeout=5)
        with self._recommendation_lock:
            rec_thread = self.recommendation_thread
        if rec_thread is not None:
            rec_thread.join(timeout=5)

    def preferences(self):
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT COALESCE(p.name,l.name) AS name,COALESCE(p.version,1) AS version "
                "FROM libraries l LEFT JOIN library_preferences p ON p.library_id=l.id WHERE l.id=?",
                (self.repository.library_id(),),
            ).fetchone()
        return dict(row) if row else {"name": "我的曲库", "version": 1}

    def update_preferences(self, body):
        library_id = self.repository.library_id()
        if library_id is None:
            raise HTTPException(409, "music_library_required")
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            connection.execute(
                "INSERT OR IGNORE INTO library_preferences(library_id) VALUES (?)",
                (library_id,),
            )
            result = connection.execute(
                "UPDATE library_preferences SET name=?, version=version+1 WHERE library_id=? AND version=?",
                (body.name, self.repository.library_id(), body.version),
            )
            if result.rowcount != 1:
                raise HTTPException(409, "settings_version_conflict")
            connection.execute(
                "UPDATE libraries SET name=?,version=version+1 WHERE id=?",
                (body.name, library_id),
            )
        return self.preferences()

    def submit(self, body, *, automatic=False, followup=False):
        from wildstring.library.scope import current_library
        from wildstring.library.storage import busy

        context = current_library.get()
        if (followup or body.source_id == "import") and context and context.source_id != "import":
            body = body.model_copy(update={"source_id": context.source_id})
        library_id = self.repository.library_id()
        if library_id is None:
            raise HTTPException(409, "music_library_required")
        remote = self.remote_storage and self.remote_storage.binding("music", library_id)
        if remote is not None:
            if body.kind != "scan":
                raise HTTPException(409, "remote_storage_local_operation")
            with self.database.connect(scoped=False) as db:
                user = db.execute(
                    "SELECT profile FROM users WHERE id=?", (self.request_user(),)
                ).fetchone()
            if user is None or user["profile"] != "owner":
                raise HTTPException(403, "owner_required")
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            if busy(connection, library_id):
                raise HTTPException(409, "library_migration_busy")
            pending = connection.execute(
                "SELECT * FROM admin_jobs WHERE library_id=? AND status IN ('queued','running')",
                (library_id,),
            ).fetchall()
            for active in pending:
                if (
                    active["kind"] == body.kind
                    and bool(active["full"]) == body.full
                    and active["scope_path"] == body.path
                    and active["source_id"] == body.source_id
                    and (not followup or active["status"] == "queued")
                ):
                    return self.job(active["id"])
            if pending and not followup:
                raise HTTPException(409, "library_task_busy")
            job_id = uuid4().hex
            connection.execute(
                "INSERT INTO admin_jobs(id,library_id,kind,full,status,created_at,automatic,scope_path,created_by,source_id) VALUES (?,?,?,?,'queued',?,?,?,?,?)",
                (
                    job_id,
                    library_id,
                    body.kind,
                    body.full,
                    now(),
                    automatic,
                    body.path,
                    self.request_user(),
                    body.source_id,
                ),
            )
        return self.job(job_id)

    def job(self, job_id):
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT * FROM admin_jobs WHERE id=? AND library_id=?",
                (job_id, self.repository.library_id()),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "task_not_found")
            result = dict(row)
            result.pop("library_id")
            result["full"] = bool(result["full"])
            result["result"] = json.loads(result["result"]) if result["result"] else None
            if row["import_id"]:
                imported = connection.execute(
                    "SELECT status, counts, errors FROM import_runs WHERE id=?", (row["import_id"],)
                ).fetchone()
                result["import"] = (
                    {
                        "status": imported["status"],
                        "counts": json.loads(imported["counts"]),
                        "errors": json.loads(imported["errors"]),
                    }
                    if imported
                    else None
                )
            else:
                result["import"] = None
        result["scan"] = self.repository.scan(row["scan_id"]) if row["scan_id"] else None
        return result

    def jobs(self, limit=20, offset=0):
        library_id = self.repository.library_id()
        if library_id is None:
            return {"items": [], "total": 0, "limit": limit, "offset": offset}
        with self.database.connect() as connection:
            parameters = (library_id,)
            total = connection.execute(
                "SELECT count(*) FROM admin_jobs WHERE library_id=?", parameters
            ).fetchone()[0]
            ids = connection.execute(
                "SELECT id FROM admin_jobs WHERE library_id=? ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
                (*parameters, limit, offset),
            ).fetchall()
        return {
            "items": [self.job(row["id"]) for row in ids],
            "total": total,
            "limit": limit,
            "offset": offset,
        }

    @staticmethod
    def _folder_path_filter(folder):
        if folder == ".":
            return " AND instr(t.path, '/')=0", ()
        # The binary range selects the directory prefix using the library/path index.
        # Reject descendants after restricting the range.
        return (
            " AND t.path>=? AND t.path<? AND instr(substr(t.path, ?), '/')=0",
            (folder + "/", folder + "0", len(folder) + 2),
        )

    def metadata_folders(self, limit=100, offset=0, folder=None):
        """Group managed tracks by their relative parent folder for batch editing."""
        library_id = self.repository.library_id()
        path_filter, paths = self._folder_path_filter(folder) if folder is not None else ("", ())
        with self.database.connect() as connection:
            rows = connection.execute(
                f"""SELECT t.id,t.path,t.title,t.album,t.album_artists,t.artists,t.track_number,
                t.disc_number,m.version,m.observed,m.overrides
                FROM tracks t JOIN track_metadata m ON m.track_id=t.id
                WHERE t.library_id=? AND t.status='available'{path_filter}
                ORDER BY t.path,t.id""",  # nosec B608
                (library_id, *paths),
            ).fetchall()
        grouped = {}
        for row in rows:
            parent = PurePosixPath(row["path"]).parent.as_posix()
            overrides = json.loads(row["overrides"])
            current = json.loads(row["observed"]) | overrides
            item = {
                "track_id": row["id"],
                "title": row["title"],
                "album": row["album"],
                "album_artists": json.loads(row["album_artists"]),
                "artists": json.loads(row["artists"]),
                "track_number": row["track_number"],
                "disc_number": row["disc_number"],
                "metadata_version": row["version"],
                "metadata": current,
                "overrides": overrides,
            }
            group = grouped.setdefault(
                parent,
                {"folder": parent, "tracks": [], "albums": set(), "album_artists": set()},
            )
            group["tracks"].append(item)
            group["albums"].add(row["album"] or "")
            group["album_artists"].update(json.loads(row["album_artists"]))
        values = []
        for group in grouped.values():
            albums = sorted(value for value in group.pop("albums") if value)
            artists = sorted(value for value in group.pop("album_artists") if value)
            group.update(
                {
                    "track_count": len(group["tracks"]),
                    "album_variants": albums,
                    "album_artist_variants": artists,
                    "warning": len(albums) > 1 or len(artists) > 1,
                }
            )
            values.append(group)
        values.sort(key=lambda item: item["folder"])
        if folder is not None:
            return values[0] if values else None
        return {
            "items": [
                {key: value for key, value in item.items() if key != "tracks"}
                for item in values[offset : offset + limit]
            ],
            "total": len(values),
            "limit": limit,
            "offset": offset,
        }

    def update_metadata_folder(self, body, *, user_id="admin"):
        requested = {item.track_id: item.version for item in body.tracks}
        editor = MetadataEditor(self.repository)
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            library_id = self.repository.library_id()
            path_filter, paths = self._folder_path_filter(body.folder)
            where = (
                " FROM tracks t JOIN track_metadata m ON m.track_id=t.id"
                " WHERE t.library_id=? AND t.status='available'" + path_filter
            )
            placeholders = ",".join("?" for _ in requested)
            available = {
                row["id"]
                for row in connection.execute(
                    f"SELECT t.id{where} AND t.id IN ({placeholders})",  # nosec B608
                    (library_id, *paths, *requested),
                )
            }
            if available != requested.keys():
                if (
                    not available
                    and connection.execute(
                        f"SELECT 1{where} LIMIT 1",
                        (library_id, *paths),  # nosec B608
                    ).fetchone()
                    is None
                ):
                    raise HTTPException(404, "folder_not_found")
                raise HTTPException(409, "folder_membership_changed")
            origins = {}
            for track_id, version_number in requested.items():
                editor.save_in_transaction(
                    connection,
                    track_id,
                    MetadataUpdate(version=version_number, overrides=body.overrides),
                    user_id=user_id,
                    source="folder-batch",
                    merge=True,
                    origins=origins,
                )
            album_metadata.finish_moves(connection, library_id, origins)
        refresh_music_tracks(self.repository, requested)
        updated_group = self.metadata_folders(folder=body.folder)
        return {
            "folder": body.folder,
            "updated": len(requested),
            "album_variants": updated_group["album_variants"] if updated_group else [],
        }

    def metadata_album(self, album_id, *, db=None):
        library_id = self.repository.library_id()
        with nullcontext(db) if db is not None else self.database.connect() as connection:
            rows = connection.execute(
                """SELECT t.id,t.path,t.title,t.album,t.album_artists,t.artists,t.track_number,
                t.disc_number,t.has_cover,m.version,m.observed,m.overrides,a.filename AS custom_cover
                FROM tracks t
                JOIN track_metadata m ON m.track_id=t.id
                LEFT JOIN artwork_choices a ON a.track_id=t.id
                WHERE t.library_id=? AND t.album_id=? AND t.status='available'
                ORDER BY coalesce(t.disc_number,1),coalesce(t.track_number,99999),t.path,t.id""",
                (library_id, album_id),
            ).fetchall()
            metadata = album_metadata.read(connection, library_id, album_id)
        if not rows:
            return None
        tracks = []
        albums = set()
        album_artists = set()
        discs = set()
        genres = set()
        cover_track_id = None
        has_custom_cover = False
        release_date = ""
        original_date = ""
        label = ""
        catalog_number = ""
        disc_total = 1

        for row in rows:
            overrides = json.loads(row["overrides"])
            current = json.loads(row["observed"]) | overrides
            if row["has_cover"] and cover_track_id is None:
                cover_track_id = row["id"]
            if row["custom_cover"]:
                has_custom_cover = True
            if row["disc_number"]:
                discs.add(row["disc_number"])
                if row["disc_number"] > disc_total:
                    disc_total = row["disc_number"]
            if current.get("disc_total") and current["disc_total"] > disc_total:
                disc_total = current["disc_total"]
            if not release_date and current.get("release_date"):
                release_date = current["release_date"]
            if not original_date and current.get("original_date"):
                original_date = current["original_date"]
            if not label and current.get("label"):
                label = current["label"]
            if not catalog_number and current.get("catalog_number"):
                catalog_number = current["catalog_number"]
            if current.get("genres"):
                genres.update(current["genres"])

            tracks.append(
                {
                    "track_id": row["id"],
                    "title": row["title"],
                    "album": row["album"],
                    "album_artists": json.loads(row["album_artists"]),
                    "artists": json.loads(row["artists"]),
                    "track_number": row["track_number"],
                    "disc_number": row["disc_number"],
                    "metadata_version": row["version"],
                    "metadata": current,
                    "overrides": overrides,
                    "has_cover": bool(row["has_cover"]),
                    "custom_cover": row["custom_cover"],
                }
            )
            if row["album"]:
                albums.add(row["album"])
            album_artists.update(json.loads(row["album_artists"]))

        if cover_track_id is None and tracks:
            cover_track_id = tracks[0]["track_id"]

        primary_title = (
            next(iter(albums), "") if len(albums) == 1 else (tracks[0]["album"] if tracks else "")
        )
        primary_artists = (
            list(album_artists)
            if len(album_artists) > 0
            else (tracks[0]["album_artists"] if tracks else [])
        )

        return {
            "album_id": album_id,
            "membership": _album_membership(row["id"] for row in rows),
            "primary_title": primary_title,
            "primary_artists": primary_artists,
            "cover_track_id": cover_track_id,
            "has_custom_cover": has_custom_cover,
            "release_date": release_date,
            "original_date": original_date,
            "label": label,
            "catalog_number": catalog_number,
            "disc_total": disc_total,
            "discs": sorted(discs) if discs else [1],
            "genres": sorted(genres),
            "description": metadata["description"],
            "album_metadata_version": metadata["version"],
            "tracks": tracks,
            "album_variants": sorted(albums),
            "album_artist_variants": sorted(album_artists),
            "warning": len(albums) > 1 or len(album_artists) > 1,
        }

    def _available_album_tracks(self, connection, album_id):
        return connection.execute(
            "SELECT id,path FROM tracks WHERE album_id=? AND library_id=? AND status='available'",
            (album_id, self.repository.library_id()),
        ).fetchall()

    def _album_tracks_for_cover(self, connection, album_id, expected_membership):
        tracks = self._available_album_tracks(connection, album_id)
        if expected_membership is not None and expected_membership != _album_membership(
            track["id"] for track in tracks
        ):
            raise HTTPException(409, "album_membership_changed")
        if not tracks:
            raise HTTPException(404, "album_not_found")
        return tracks

    def update_album_cover(
        self,
        album_id: str,
        file_bytes: bytes,
        filename: str,
        save_sidecar: bool = True,
        expected_membership: str | None = None,
    ):
        if len(file_bytes) > MAX_COVER_BYTES:
            raise HTTPException(413, "cover_too_large")
        from wildstring.books.ebooks import normalized_image

        try:
            jpeg_bytes = normalized_image(file_bytes)
        except (OSError, ValueError):
            raise HTTPException(422, "invalid_cover_image") from None
        assets = TrackAssets(self.repository)
        if assets.thumbnail(jpeg_bytes, 320) is None:
            raise HTTPException(422, "invalid_cover_image")

        key = hashlib.sha256(jpeg_bytes).hexdigest()
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            tracks = self._album_tracks_for_cover(connection, album_id, expected_membership)
            artwork_folder = self.database.path.parent / "artwork"
            artwork_folder.mkdir(parents=True, exist_ok=True)
            with NamedTemporaryFile(dir=artwork_folder, delete=False) as stream:
                temp_path = Path(stream.name)
                try:
                    stream.write(jpeg_bytes)
                    stream.flush()
                    os.fsync(stream.fileno())
                    temp_path.replace(artwork_folder / key)
                finally:
                    temp_path.unlink(missing_ok=True)

            for track in tracks:
                connection.execute(
                    "INSERT INTO artwork_choices(track_id,filename,source_url,mode) VALUES (?,?,'upload','chosen') "
                    "ON CONFLICT(track_id) DO UPDATE SET filename=excluded.filename,source_url=excluded.source_url,"
                    "mode='chosen',version=artwork_choices.version+1",
                    (track["id"], key),
                )
                connection.execute("UPDATE tracks SET has_cover=1 WHERE id=?", (track["id"],))
                connection.execute(
                    "UPDATE track_metadata SET version=version+1 WHERE track_id=?", (track["id"],)
                )

        if save_sidecar:
            self._save_album_sidecar_cover(tracks, jpeg_bytes)
        refresh_music_tracks(self.repository, (track["id"] for track in tracks))

        return {"album_id": album_id, "image_sha256": key, "tracks_updated": len(tracks)}

    def remove_album_cover(self, album_id: str, expected_membership: str | None = None):
        assets = TrackAssets(self.repository)
        with self.database.connect() as connection:
            tracks = self._available_album_tracks(connection, album_id)
        has_local: dict[str, int] = {}
        for track in tracks:
            try:
                has_local[track["id"]] = 1 if assets.local_cover(track["id"], 96) is not None else 0
            except HTTPException:
                has_local[track["id"]] = 0

        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            tracks = self._album_tracks_for_cover(connection, album_id, expected_membership)
            for track in tracks:
                tid = track["id"]
                connection.execute("DELETE FROM artwork_choices WHERE track_id=?", (tid,))
                # 重新判断是否有内嵌封面或者同目录本地封面，若无则设为 0
                connection.execute(
                    "UPDATE tracks SET has_cover=? WHERE id=?",
                    (has_local.get(tid, 0), tid),
                )
                connection.execute(
                    "UPDATE track_metadata SET version=version+1 WHERE track_id=?", (tid,)
                )
        refresh_music_tracks(self.repository, (track["id"] for track in tracks))
        return {"album_id": album_id, "cleared": True}

    def _save_album_sidecar_cover(self, tracks, file_bytes: bytes):
        import io

        from PIL import Image, ImageOps

        try:
            with Image.open(io.BytesIO(file_bytes)) as original:
                normalized = ImageOps.exif_transpose(original).convert("RGB")
                buf = io.BytesIO()
                normalized.save(buf, format="JPEG", quality=90, optimize=True)
                jpeg_bytes = buf.getvalue()
        except Exception:
            jpeg_bytes = file_bytes

        library_root = self.repository.root.resolve()
        dirs = set()
        for track in tracks:
            track_rel = Path(track["path"])
            parent = track_rel.parent
            if re.fullmatch(r"(?i)(cd|disc|disk)[\s_-]*\d+", parent.name):
                dirs.add(parent.parent)
            else:
                dirs.add(parent)
        for rel_dir in dirs:
            target_dir = (library_root / rel_dir).resolve()
            if target_dir.is_relative_to(library_root) and target_dir.is_dir():
                with suppress(OSError):
                    write_asset(library_root, rel_dir / "cover.jpg", jpeg_bytes)

    def source_roots(self):
        library_id = self.repository.library_id()
        if library_id is None:
            return []
        if self.remote_storage and self.remote_storage.binding("music", library_id):
            return []
        with self.database.connect() as db:
            sources = db.execute(
                "SELECT id,root FROM library_sources WHERE library_id=? ORDER BY id",
                (library_id,),
            ).fetchall()
        return [
            {
                "id": s["id"],
                "name": Path(s["root"]).name or "导入目录",
                "path": s["root"],
                "read_only": True,
            }
            for s in sources
        ]

    def source_root(self, source_id):
        sources = self.source_roots()
        source = next((item for item in sources if item["id"] == source_id), None)
        if source is None and source_id == "import" and sources:
            source = sources[0]
        if source is None:
            raise HTTPException(404, "source_not_found")
        return Path(source["path"]).resolve()

    def source_folders(self, source_id="import", path="."):
        relative = Path(".") if path == "." else Path(validate_folder(path))
        root = self.source_root(source_id)
        directory = (root / relative).resolve()
        if not directory.is_relative_to(root) or not directory.is_dir():
            raise HTTPException(404, "source_folder_not_found")
        policy = self.intake.preferences()["download_policy"]
        entries = []
        for entry in sorted(
            directory.iterdir(), key=lambda item: (not item.is_dir(), item.name.casefold())
        ):
            if entry.is_symlink() or entry.name.startswith("."):
                continue
            entry_path = (relative / entry.name).as_posix()
            if entry.is_dir():
                entries.append({"name": entry.name, "path": entry_path, "kind": "folder"})
                continue
            pending_download = partial(entry.name, policy)
            entries.append(
                {
                    "name": entry.name,
                    "path": entry_path,
                    "kind": "file",
                    "importable": entry.suffix.lower() in INPUT_SUFFIXES and not pending_download,
                    "pending": pending_download,
                }
            )
        return {"source_id": source_id, "path": path, "items": entries}

    def import_preview(self, body):
        folder = Path(".") if body.path == "." else Path(validate_folder(body.path))
        root = self.source_root(body.source_id)
        directory = (root / folder).resolve()
        if not directory.is_relative_to(root) or not directory.is_dir():
            raise HTTPException(404, "source_folder_not_found")
        files = [relative.as_posix() for relative in self.intake.paths(folder, source_root=root)]
        return {
            "source_id": body.source_id,
            "path": body.path,
            "files": files,
            "count": len(files),
            "pending_markers": [
                item["path"]
                for item in self.source_folders(body.source_id, body.path)["items"]
                if item.get("pending")
            ],
        }

    def trash_album(self, album_id, *, user_id):
        library_id = self.repository.library_id()
        with self.database.connect() as connection:
            rows = connection.execute(
                "SELECT id,path FROM tracks WHERE library_id=? AND album_id=? AND status='available' ORDER BY path",
                (library_id, album_id),
            ).fetchall()
        if not rows:
            raise HTTPException(404, "album_not_found")
        identity = uuid4().hex
        trash_root = self.settings.data_dir / "trash" / identity
        root = self.repository.root.resolve()
        entries = []
        moved: list[tuple[Path, Path]] = []
        trash_root.mkdir(parents=True, exist_ok=False)
        try:
            for row in rows:
                original = Path(row["path"])
                source = (root / original).resolve(strict=False)
                if not source.is_relative_to(root) or not source.is_file():
                    continue
                destination = trash_root / original
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(source), str(destination))
                moved.append((source, destination))
                entries.append({"track_id": row["id"], "path": original.as_posix()})
            if not entries:
                raise HTTPException(409, "managed_copy_missing")
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                connection.execute(
                    "INSERT INTO library_trash(id,library_id,album_id,entries,created_at,created_by) VALUES (?,?,?,?,?,?)",
                    (identity, library_id, album_id, json.dumps(entries), now(), user_id),
                )
                connection.executemany(
                    "UPDATE tracks SET status='missing' WHERE id=? AND library_id=?",
                    [(entry["track_id"], library_id) for entry in entries],
                )
        except BaseException:
            for source, destination in reversed(moved):
                if destination.exists() and not source.exists():
                    source.parent.mkdir(parents=True, exist_ok=True)
                    shutil.move(str(destination), str(source))
            if trash_root.exists():
                shutil.rmtree(trash_root, ignore_errors=True)
            raise
        folders = {album_folder(Path(entry["path"])) for entry in entries}
        export_music(self.database, root, library_id, folders)
        return {"id": identity, "album_id": album_id, "tracks": len(entries), "status": "trashed"}

    def restore_trash(self, identity):
        library_id = self.repository.library_id()
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT * FROM library_trash WHERE id=? AND library_id=? AND status='trashed'",
                (identity, library_id),
            ).fetchone()
        if row is None:
            raise HTTPException(404, "trash_not_found")
        root = self.repository.root.resolve()
        trash_root = self.settings.data_dir / "trash" / identity
        entries = json.loads(row["entries"])
        moved: list[tuple[Path, Path]] = []
        for entry in entries:
            source = trash_root / entry["path"]
            destination = (root / entry["path"]).resolve(strict=False)
            if not destination.is_relative_to(root) or not source.is_file() or destination.exists():
                raise HTTPException(409, "trash_restore_conflict")
        with self.database.connect(write=True) as connection:
            try:
                connection.execute("BEGIN IMMEDIATE")
                for entry in entries:
                    source = trash_root / entry["path"]
                    destination = root / entry["path"]
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    shutil.move(str(source), str(destination))
                    moved.append((source, destination))
                    connection.execute(
                        "UPDATE tracks SET status='available' WHERE id=? AND library_id=?",
                        (entry["track_id"], library_id),
                    )
                connection.execute(
                    "UPDATE library_trash SET status='restored' WHERE id=?", (identity,)
                )
            except BaseException:
                for source, destination in reversed(moved):
                    if destination.exists() and not source.exists():
                        source.parent.mkdir(parents=True, exist_ok=True)
                        shutil.move(str(destination), str(source))
                raise
        shutil.rmtree(trash_root, ignore_errors=True)
        refresh_music_tracks(self.repository, [entry["track_id"] for entry in entries])
        return {"id": identity, "status": "restored", "tracks": len(entries)}

    def purge_trash(self, identity):
        library_id = self.repository.library_id()
        root = self.repository.root.resolve()
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            row = connection.execute(
                "SELECT entries FROM library_trash WHERE id=? AND library_id=? AND status='trashed'",
                (identity, library_id),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "trash_not_found")
            entries = json.loads(row["entries"])
            connection.execute(
                "UPDATE library_trash SET status='purged' WHERE id=? AND library_id=?",
                (identity, library_id),
            )
            connection.executemany(
                "DELETE FROM imported_files WHERE target_root=? AND target_path=?",
                [(str(root), entry["path"]) for entry in entries],
            )
        shutil.rmtree(self.settings.data_dir / "trash" / identity, ignore_errors=True)
        return {"id": identity, "status": "purged"}

    def update_metadata_album(self, body, *, user_id="admin"):
        editor = MetadataEditor(self.repository)
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            group = self.metadata_album(body.album_id, db=connection)
            if group is None:
                raise HTTPException(404, "album_not_found")
            available = {item["track_id"]: item["metadata_version"] for item in group["tracks"]}
            requested = (
                available
                if body.tracks is None
                else {item.track_id: item.version for item in body.tracks}
            )
            if set(requested) - set(available):
                raise HTTPException(409, "album_membership_changed")
            library_id = self.repository.library_id()
            saved_description = None
            if body.album_description is not None:
                saved_description = album_metadata.save(
                    connection,
                    library_id,
                    body.album_id,
                    body.album_description,
                    body.album_metadata_version,
                )["description"]
            origins = {}
            updates = requested if body.overrides.model_fields_set else {}
            for track_id, version_number in updates.items():
                editor.save_in_transaction(
                    connection,
                    track_id,
                    MetadataUpdate(version=version_number, overrides=body.overrides),
                    user_id=user_id,
                    source="album-batch",
                    merge=True,
                    origins=origins,
                )
            moved = album_metadata.finish_moves(connection, library_id, origins)
            album_ids = [
                row["album_id"]
                for row in connection.execute(
                    """SELECT t.album_id FROM json_each(?) AS requested
                    JOIN tracks t ON t.id=requested.value
                    GROUP BY t.album_id ORDER BY min(requested.key)""",
                    (json.dumps(list(requested)),),
                )
            ]
            if body.album_description is not None and origins and not moved:
                safe_clear = (
                    saved_description == ""
                    and len(album_ids) == 1
                    and album_ids[0] != body.album_id
                    and not album_metadata.available(connection, library_id, body.album_id)
                    and not album_metadata.read(connection, library_id, album_ids[0])["description"]
                )
                if not safe_clear:
                    raise HTTPException(409, "album_metadata_version_conflict")
            destination_track_count = None
            destination_membership = None
            if len(album_ids) == 1:
                destination = self._available_album_tracks(connection, album_ids[0])
                destination_track_count = len(destination)
                destination_membership = _album_membership(track["id"] for track in destination)
            refresh = set(requested)
            if body.album_description is not None:
                refresh.update(available)
            for target in moved:
                refresh.update(album_metadata.track_ids(connection, library_id, target))
        refresh_music_tracks(self.repository, refresh)
        return {
            "album_id": album_ids[0],
            "album_ids": album_ids,
            "destination_track_count": destination_track_count,
            "destination_membership": destination_membership,
            "updated": len(updates),
        }

    def link(self, job_id, *, import_id=None, scan_id=None):
        with self.database.connect(write=True) as connection:
            connection.execute(
                "UPDATE admin_jobs SET import_id=COALESCE(?,import_id), scan_id=COALESCE(?,scan_id) WHERE id=?",
                (import_id, scan_id, job_id),
            )

    def claim(self):
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            row = connection.execute(
                "SELECT * FROM admin_jobs WHERE status='queued' ORDER BY created_at, id LIMIT 1",
            ).fetchone()
            if row:
                connection.execute(
                    "UPDATE admin_jobs SET status='running', started_at=?, error=NULL WHERE id=?",
                    (now(), row["id"]),
                )
        return dict(row) if row else None

    def execute(self, job) -> None:
        try:
            from wildstring.library.scope import allowed_ids, library_context
            from wildstring.permissions import require_scope

            with self.database.connect() as db:
                user = db.execute("SELECT * FROM users WHERE id=?", (job["created_by"],)).fetchone()
                if user is None or job["library_id"] not in allowed_ids(db, job["created_by"]):
                    raise HTTPException(403, "library_access_required")
                remote = self.remote_storage and self.remote_storage.binding(
                    "music", job["library_id"]
                )
                if remote is not None and user["profile"] != "owner":
                    raise HTTPException(403, "owner_required")
                require_scope(
                    dict(user), "library:import" if job["kind"] == "import" else "library:manage"
                )
            with library_context(job["created_by"], job["library_id"], job["source_id"]):
                self.execute_scoped(job)
        except Exception:
            logger.exception("Library management task no longer authorized")
            with self.database.connect(write=True) as db:
                db.execute(
                    "UPDATE admin_jobs SET status='failed',finished_at=?,error='library_access_required' WHERE id=?",
                    (now(), job["id"]),
                )

    @staticmethod
    def request_user():
        from wildstring.library.scope import current_library

        context = current_library.get()
        return context.user_id if context else "admin"

    def execute_scoped(self, job):
        try:

            def on_scan(run_id):
                self.link(job["id"], scan_id=run_id)

            remote = self.remote_storage and self.remote_storage.binding("music", job["library_id"])
            if remote is not None:
                if job["kind"] != "scan":
                    raise HTTPException(409, "remote_storage_local_operation")
                result = self.remote_storage.synchronize(
                    "music", job["library_id"], full=bool(job["full"]), on_start=on_scan
                )
            elif job["kind"] == "import":
                from wildstring.library.scope import library_context

                sources = (
                    self.source_roots() if job["source_id"] == "all" else [{"id": job["source_id"]}]
                )
                results = []
                for source in sources:
                    with library_context(job["created_by"], job["library_id"], source["id"]):
                        from wildstring.library.scope import require_current_library

                        require_current_library(self.database, "library:import")
                        results.append(
                            import_music(
                                self.settings,
                                full=bool(job["full"]),
                                relative_root=job.get("scope_path", "."),
                                on_import=lambda run_id: self.link(job["id"], import_id=run_id),
                                on_scan=on_scan,
                                automatic=bool(job["automatic"]),
                            )
                        )
                result = (
                    results[0]
                    if len(results) == 1
                    else {
                        "status": "completed"
                        if all(r["status"] == "completed" for r in results)
                        else "completed_with_errors",
                        "sources": results,
                    }
                )
            else:
                result = scan_library(self.settings, full=bool(job["full"]), on_start=on_scan)
            with self.database.connect(write=True) as connection:
                connection.execute(
                    "UPDATE admin_jobs SET status=?, finished_at=?, result=? WHERE id=?",
                    (result["status"], now(), json.dumps(result), job["id"]),
                )
                management_result(self, connection, job, result["status"])
        except ScanBusyError:
            with self.database.connect(write=True) as connection:
                connection.execute(
                    "UPDATE admin_jobs SET status='queued', started_at=NULL, error='waiting_for_library' WHERE id=?",
                    (job["id"],),
                )
        except Exception:
            logger.exception("Library management task failed")
            with self.database.connect(write=True) as connection:
                connection.execute(
                    "UPDATE admin_jobs SET status='failed', finished_at=?, error='task_failed' WHERE id=?",
                    (now(), job["id"]),
                )
                management_result(self, connection, job, "failed")

    def work(self):
        while not self.stopping.is_set():
            try:
                self.check_storage()
                if not self.worker_lock.is_locked:
                    self.worker_lock.acquire()
                try:
                    # This process owns the worker lock: previous running jobs lost their owner.
                    self.storage.recover()
                    self.book_storage.recover()
                    with self.database.connect(write=True) as db:
                        db.execute(
                            "UPDATE book_scan_jobs SET status='failed',error_message='scan_interrupted',finished_at=? WHERE status='running'",
                            (now(),),
                        )
                    with self.database.connect(write=True) as db:
                        for table, field in (
                            ("scan_runs", "scan_id"),
                            ("import_runs", "import_id"),
                        ):
                            db.execute(
                                f"UPDATE {table} SET status='interrupted',finished_at=? WHERE status='running' AND id IN (SELECT {field} FROM admin_jobs WHERE status='running')",  # nosec B608
                                (now(),),
                            )
                        db.execute(
                            "UPDATE admin_jobs SET status='interrupted',finished_at=?,error='worker_interrupted' WHERE status='running'",
                            (now(),),
                        )
                    with self.database.connect(write=True) as connection:
                        connection.execute("BEGIN IMMEDIATE")
                        connection.execute(
                            """UPDATE scan_runs SET status='interrupted', finished_at=?
                            WHERE status='running' AND id IN (SELECT scan_id FROM admin_jobs
                            WHERE library_id=? AND status='running')""",
                            (now(), self.repository.library_id()),
                        )
                        connection.execute(
                            """UPDATE import_runs SET status='interrupted', finished_at=?
                            WHERE status='running' AND id IN (SELECT import_id FROM admin_jobs
                            WHERE library_id=? AND status='running')""",
                            (now(), self.repository.library_id()),
                        )
                        connection.execute(
                            "UPDATE admin_jobs SET status='interrupted', finished_at=?, error='worker_interrupted' WHERE library_id=? AND status='running'",
                            (now(), self.repository.library_id()),
                        )
                    while not self.stopping.is_set():
                        self.check_storage()
                        if self.storage.step() or self.book_storage.step():
                            self.stopping.wait(0.5)
                            continue
                        job = self.claim()
                        if job:
                            with trace_context(
                                job["id"].replace("-", ""),
                                task_id=job["id"],
                                sink=getattr(self, "diagnostics", None),
                            ):
                                record_event("library.task.started", operation=job["kind"])
                                self.execute(job)
                                record_event("library.task.finished", task_id=job["id"])
                        if time.monotonic() >= self.next_discovery:
                            self.next_discovery = time.monotonic() + 15
                            try:
                                self.discover_sources(automatic=True)
                            except HTTPException as error:
                                if error.status_code != 409:
                                    raise
                                self.next_discovery = time.monotonic() + 1
                            except OSError:
                                logger.warning("Automatic import source is unavailable; will retry")
                        if time.monotonic() >= self.next_recommendation:
                            self.next_recommendation = time.monotonic() + 30
                            self._trigger_scheduled_recommendations()
                        self.stopping.wait(0.5)
                finally:
                    self.worker_lock.release(force=True)
            except Timeout:
                self.stopping.wait(0.5)
            except (OSError, sqlite3.Error):
                logger.exception("Library worker temporarily unavailable")
                self.stopping.wait(1)
        self.worker_lock.release(force=True)

    def discover_sources(self, *, automatic: bool = False):
        from wildstring.library.scope import library_context

        with self.database.connect() as db:
            owner = db.execute(
                "SELECT id FROM users WHERE profile='owner' AND enabled=1 ORDER BY id LIMIT 1"
            ).fetchone()
            sources = db.execute(
                "SELECT s.library_id,s.id FROM library_sources s JOIN libraries l ON l.id=s.library_id WHERE l.enabled=1 AND s.watch_enabled=1 AND NOT EXISTS(SELECT 1 FROM library_migrations m WHERE m.library_id=l.id AND m.status IN ('queued','running'))"
            ).fetchall()
        if owner is None:
            return
        for source in sources:
            key = (source["library_id"], source["id"])
            if time.monotonic() < self.discovery_due.get(key, 0):
                continue
            try:
                with library_context(owner[0], *key):
                    self.discovery_due[key] = (
                        time.monotonic() + self.intake.preferences()["interval_seconds"]
                    )
                    if self.intake.has_work():
                        try:
                            self.submit(
                                JobRequest(kind="import", source_id=source["id"]), automatic=True
                            )
                        except HTTPException as error:
                            if error.status_code != 409:
                                raise
                            self.discovery_due[key] = time.monotonic() + 1
                            raise
            except HTTPException as error:
                if error.status_code not in {403, 404}:
                    raise
                # A source may be removed or its library disabled after taking the snapshot.
                self.discovery_due.pop(key, None)

        self._discover_book_sources(automatic=automatic)

    def _discover_book_sources(self, *, automatic: bool = False):
        from wildstring.books.service import Books

        with self.database.connect(scoped=False) as db:
            book_libraries = [
                dict(row)
                for row in db.execute(
                    """SELECT l.* FROM book_libraries l
                    WHERE EXISTS(
                        SELECT 1 FROM book_library_sources s
                        WHERE s.library_id=l.id AND s.watch_enabled=1
                    )
                    AND NOT EXISTS(
                        SELECT 1 FROM book_library_migrations m
                        WHERE m.library_id=l.id AND m.status IN ('queued','running')
                    )"""
                ).fetchall()
            ]
        active_ids = {lib["id"] for lib in book_libraries}
        for stale_id in list(self.book_watch_snapshots):
            if stale_id not in active_ids:
                self.book_watch_snapshots.pop(stale_id, None)

        now_wall = time.time()
        now_ns = time.time_ns()
        books_service = Books(self.database, self._settings)
        for book_library in book_libraries:
            if automatic and now_wall - float(book_library.get("updated_at") or 0) < 5.0:
                continue
            lib_id = book_library["id"]
            has_unimported, snapshot = books_service.watch_probe(book_library)
            previous = self.book_watch_snapshots.get(lib_id)
            if previous is None:
                if not has_unimported:
                    self.book_watch_snapshots[lib_id] = snapshot
                    continue
            elif snapshot == previous:
                continue
            if automatic and any(
                now_ns - mtime_ns < 2_000_000_000 for _, _, mtime_ns in snapshot[1]
            ):
                continue

            try:
                books_service.scan(book_library, watched_only=True)
            except HTTPException as error:
                if error.status_code in (404, 409):
                    continue
                raise
            except OSError:
                logger.warning("Book library watch source is unavailable; will retry")
                continue
            _, post_snapshot = books_service.watch_probe(book_library)
            self.book_watch_snapshots[lib_id] = post_snapshot

    def _trigger_scheduled_recommendations(self):
        with self._recommendation_lock:
            if self.stopping.is_set():
                return
            if self.recommendation_thread is not None and self.recommendation_thread.is_alive():
                return
            self.recommendation_thread = Thread(
                target=self.generate_scheduled_recommendations,
                name="wildstring-recommendations",
                daemon=True,
            )
            self.recommendation_thread.start()

    def generate_scheduled_recommendations(self):
        """Generate each account's opted-in daily list after its local clock time."""
        platform = getattr(self, "platform", None)
        providers = getattr(platform, "providers", None) if platform else None
        if platform is None or providers is None:
            return
        current = datetime.now(DAY_ZONE)
        day = current.date().isoformat()
        clock = current.strftime("%H:%M")
        with self.database.connect() as connection:
            rows = connection.execute(
                """SELECT p.user_id,p.library_id,p.daily_time FROM recommendation_preferences p
                JOIN users u ON u.id=p.user_id
                WHERE p.daily_enabled=1 AND u.enabled=1""",
            ).fetchall()
        for row in rows:
            if self.stopping.is_set():
                break
            identity = (row["user_id"], row["library_id"])
            if clock < row["daily_time"]:
                continue
            with self._recommendation_lock:
                if identity in self.recommendation_inflight:
                    continue
                self.recommendation_inflight.add(identity)
            try:
                with self.database.connect() as connection:
                    cached = connection.execute(
                        "SELECT day FROM recommendation_daily WHERE user_id=? AND library_id=?",
                        (row["user_id"], row["library_id"]),
                    ).fetchone()
                if cached and cached["day"] == day:
                    continue
                from wildstring.library.scope import library_context, require_current_library

                with library_context(row["user_id"], row["library_id"]):
                    require_current_library(self.database)
                    repository = self.repository.for_user(row["user_id"])
                    Recommendations(repository, providers, platform).daily(repository, refresh=True)
            except Exception:
                logger.exception("Scheduled daily recommendation failed for account %s", identity)
            finally:
                with self._recommendation_lock:
                    self.recommendation_inflight.discard(identity)

    def check_storage(self):
        info = self.settings.data_dir.stat()
        if (info.st_dev, info.st_ino) != self.storage_identity:
            raise OSError("Runtime directory changed; restore it or restart the service")

    def overview(self, *, owner=False):
        def directory(path):
            try:
                with os.scandir(path) as entries:
                    next(entries, None)
                disk = shutil.disk_usage(path)
                return {
                    "path": str(path),
                    "available": True,
                    "free_bytes": disk.free,
                    "total_bytes": disk.total,
                }
            except OSError:
                return {
                    "path": str(path),
                    "available": False,
                    "free_bytes": None,
                    "total_bytes": None,
                }

        library_id = self.repository.library_id()
        base_settings = self._settings
        deployment = {
            "host": base_settings.host,
            "port": base_settings.port,
            "cookie_secure": base_settings.cookie_secure,
            "connection_policy": ServerSettings(self.database, base_settings).read()[
                "connection_policy"
            ],
            "source_readonly": True,
            "metadata_writeback": False,
        }
        if library_id is None:
            with self.database.connect() as connection:
                schema = connection.execute("PRAGMA user_version").fetchone()[0]
            unavailable = {
                "path": "",
                "available": False,
                "free_bytes": None,
                "total_bytes": None,
            }
            return {
                "library_configured": False,
                "active_job": None,
                "version": get_app_version(),
                "build": get_build_info(),
                "schema_version": schema,
                "preferences": {"name": "", "version": 1},
                "counts": {"tracks": 0, "size_bytes": 0, "unavailable": 0},
                "albums": 0,
                "artists": 0,
                "storage_backend": "local",
                "source": unavailable,
                "library": unavailable,
                "data": directory(base_settings.data_dir),
                "last_scan": None,
                "deployment": deployment,
            }

        settings = self.settings
        remote = self.remote_storage and self.remote_storage.binding("music", library_id)
        with self.database.connect() as connection:
            counts = connection.execute(
                "SELECT count(*) AS tracks, COALESCE(sum(size_bytes),0) AS size_bytes, sum(status != 'available') AS unavailable FROM tracks WHERE library_id=?",
                (library_id,),
            ).fetchone()
            schema = connection.execute("PRAGMA user_version").fetchone()[0]
            active = connection.execute(
                "SELECT id FROM admin_jobs WHERE library_id=? AND status IN ('queued','running')",
                (library_id,),
            ).fetchone()
        return {
            "library_configured": True,
            "active_job": active["id"] if active else None,
            "version": get_app_version(),
            "build": get_build_info(),
            "schema_version": schema,
            "preferences": self.preferences(),
            "counts": dict(counts),
            "albums": self.repository.albums(limit=1)["total"],
            "artists": self.repository.artists(limit=1)["total"],
            "storage_backend": "gdrive" if remote else "local",
            **({"remote": self.remote_storage.binding_public(remote)} if remote and owner else {}),
            "source": directory(settings.music_dir),
            "library": directory(settings.library_dir),
            "data": directory(settings.data_dir),
            "last_scan": next(iter(self.repository.scans(1)), None),
            "deployment": deployment,
        }


def management_router(service, auth):
    # The management shell is visible to librarian/editor profiles; sensitive
    # settings and account operations still have their own owner check.
    inspect = Depends(auth.require_permission("library:inspect"))
    router = APIRouter(prefix="/api/v1/manage", dependencies=[inspect])
    editor = MetadataEditor(service.repository)
    lyrics = LyricsEditor(service.repository)

    @router.get("/intake/settings")
    def intake_settings():
        return service.intake.preferences()

    @router.put(
        "/intake/settings",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def configure_intake(body: IntakeSettings):
        result = service.intake.configure(body)
        service.next_discovery = 0
        service.discovery_due.clear()
        return result

    @router.get("/intake/items")
    def intake_items(
        limit: Annotated[int, Query(ge=1, le=100)] = 50, offset: Annotated[int, Query(ge=0)] = 0
    ):
        return service.intake.items(limit, offset)

    @router.post(
        "/intake/items/{item_id}/approve",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def approve_intake(item_id: str, body: IntakeApproval):
        result = service.intake.approve(item_id, body)
        service.next_discovery = 0
        service.discovery_due.clear()
        try:
            service.submit(JobRequest(kind="import"), automatic=True, followup=True)
        except HTTPException as error:
            if error.status_code != 409:
                raise
        return result

    @router.post(
        "/intake/items/{item_id}/ignore",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def ignore_intake(item_id: str, body: Annotated[dict, Body()]):
        if set(body) != {"version"} or type(body["version"]) is not int or body["version"] < 1:
            raise HTTPException(422, "invalid_version")
        return service.intake.ignore(item_id, body["version"])

    @router.post(
        "/intake/items/{item_id}/retry",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def retry_intake(item_id: str, body: Annotated[dict, Body()]):
        if set(body) != {"version"} or type(body["version"]) is not int or body["version"] < 1:
            raise HTTPException(422, "invalid_version")
        with service.database.connect(write=True) as connection:
            result = connection.execute(
                "UPDATE intake_items SET state='retry',version=version+1 WHERE id=? AND library_id=? AND state='failed' AND version=?",
                (item_id, service.repository.library_id(), body["version"]),
            )
            if not result.rowcount:
                raise HTTPException(409, "metadata_version_conflict")
        service.next_discovery = 0
        service.discovery_due.clear()
        try:
            service.submit(JobRequest(kind="import"), automatic=True, followup=True)
        except HTTPException as error:
            if error.status_code != 409:
                raise
        return service.intake.public(service.intake.item(item_id))

    @router.get("/overview")
    def overview(request: Request):
        result = service.overview(owner=auth.require_session(request)["profile"] == "owner")
        address = request.scope.get("server")
        if address:
            result["deployment"].update(host=address[0], port=address[1])
        return result

    @router.put(
        "/preferences", dependencies=[Depends(auth.require_client), Depends(auth.require_owner)]
    )
    def preferences(body: PreferencesUpdate):
        return service.update_preferences(body)

    @router.get("/jobs")
    def jobs(
        limit: Annotated[int, Query(ge=1, le=100)] = 20, offset: Annotated[int, Query(ge=0)] = 0
    ):
        return service.jobs(limit, offset)

    @router.post(
        "/jobs",
        status_code=202,
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("tasks:control")),
        ],
    )
    def submit(body: JobRequest):
        return service.submit(body)

    @router.get("/jobs/{job_id}")
    def job(job_id: str):
        return service.job(job_id)

    @router.get("/library/sources")
    def library_sources():
        return {"items": service.source_roots()}

    @router.get("/library/folders")
    def library_folders(source_id: str = "import", path: str = "."):
        return service.source_folders(source_id, validate_folder(path) if path != "." else ".")

    @router.post(
        "/library/import/preview",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def library_import_preview(body: SourcePathRequest):
        return service.import_preview(body)

    @router.post(
        "/library/import",
        status_code=202,
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def library_import(body: SourcePathRequest):
        return service.submit(
            JobRequest(kind="import", path=body.path, source_id=body.source_id)
        ) | {
            "source_id": body.source_id,
            "path": body.path,
        }

    @router.post(
        "/library/upload",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def library_upload(
        request: Request,
        file: Annotated[UploadFile, File()],
        relative_path: Annotated[str, Form()] = "",
        auto_scan: Annotated[bool, Form()] = False,
        override_artist: Annotated[str, Form()] = "",
        override_album: Annotated[str, Form()] = "",
    ):
        from wildstring.library.upload import handle_upload, sanitize_relative_path

        library_id = service.repository.library_id()
        storage = service.remote_storage
        binding = storage.binding("music", library_id) if storage else None
        if binding is not None:
            auth.require_owner(request)
            with service.database.connect(scoped=False) as db:
                library = db.execute("SELECT * FROM libraries WHERE id=?", (library_id,)).fetchone()
            account = binding["account_id"]
            return storage.operate(
                account,
                lambda: storage.sync.upload_music(
                    storage.accounts.drive(account),
                    binding,
                    library,
                    file,
                    sanitize_relative_path(relative_path, file.filename),
                    artist=override_artist or None,
                    album=override_album or None,
                ),
            )

        target_settings = service.settings.model_copy(
            update={"library_dir": service.repository.root}
        )
        return handle_upload(
            target_settings,
            service.database,
            file,
            relative_path_raw=relative_path,
            override_artist=override_artist or None,
            override_album=override_album or None,
            auto_scan=auto_scan,
        )

    @router.post(
        "/library/scan",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def library_scan(request: Request):
        from wildstring.library.scanner import ScanBusyError, scan_library

        library_id = service.repository.library_id()
        if service.remote_storage and service.remote_storage.binding("music", library_id):
            auth.require_owner(request)
            return service.remote_storage.synchronize("music", library_id)
        target_settings = service.settings.model_copy(
            update={"library_dir": service.repository.root}
        )
        try:
            return scan_library(target_settings)
        except ScanBusyError:
            raise HTTPException(409, "scan_busy") from None

    @router.get("/library/trash")
    def library_trash():
        with service.database.connect() as connection:
            rows = connection.execute(
                "SELECT id,album_id,created_at,created_by,status,json_array_length(entries) AS tracks "
                "FROM library_trash WHERE library_id=? ORDER BY created_at DESC",
                (service.repository.library_id(),),
            ).fetchall()
        return {"items": [dict(row) for row in rows]}

    @router.post(
        "/albums/{album_id}/trash",
        status_code=202,
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:delete")),
        ],
    )
    def trash_album(
        album_id: str, user: Annotated[dict, Depends(auth.require_permission("library:delete"))]
    ):
        return service.trash_album(album_id, user_id=user["id"])

    @router.post(
        "/library/trash/{identity}/restore",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:delete")),
        ],
    )
    def restore_trash(identity: str):
        return service.restore_trash(identity)

    @router.delete(
        "/library/trash/{identity}",
        dependencies=[Depends(auth.require_client), Depends(auth.require_owner)],
    )
    def purge_trash(identity: str):
        return service.purge_trash(identity)

    @router.get("/metadata/folders")
    def metadata_folders(
        limit: Annotated[int, Query(ge=1, le=200)] = 100,
        offset: Annotated[int, Query(ge=0)] = 0,
        folder: str | None = None,
    ):
        if folder is not None:
            folder = validate_folder(folder)
        return service.metadata_folders(limit, offset, folder)

    @router.put(
        "/metadata/folders",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    def update_metadata_folder(
        body: FolderMetadataUpdate,
        user: Annotated[dict, Depends(auth.require_permission("metadata:write"))],
    ):
        return service.update_metadata_folder(body, user_id=user["id"])

    @router.get("/metadata/albums")
    def metadata_album(album_id: Annotated[str, Query(min_length=1, max_length=128)]):
        result = service.metadata_album(album_id)
        if result is None:
            raise HTTPException(404, "album_not_found")
        return result

    @router.put(
        "/metadata/albums",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    def update_metadata_album(
        body: AlbumMetadataUpdate,
        user: Annotated[dict, Depends(auth.require_permission("metadata:write"))],
    ):
        return service.update_metadata_album(body, user_id=user["id"])

    @router.post(
        "/albums/{album_id}/cover",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    async def upload_album_cover(
        album_id: str,
        file: Annotated[UploadFile, File()],
        save_sidecar: Annotated[bool, Form()] = True,
        expected_membership: Annotated[str | None, Form()] = None,
    ):
        buffer = bytearray()
        while chunk := await file.read(64 * 1024):
            if len(buffer) + len(chunk) > MAX_COVER_BYTES:
                raise HTTPException(413, "cover_too_large")
            buffer.extend(chunk)
        return await run_in_threadpool(
            service.update_album_cover,
            album_id,
            bytes(buffer),
            filename=file.filename or "cover.jpg",
            save_sidecar=save_sidecar,
            expected_membership=expected_membership,
        )

    @router.delete(
        "/albums/{album_id}/cover",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    def remove_album_cover(
        album_id: str, expected_membership: Annotated[str | None, Query()] = None
    ):
        return service.remove_album_cover(album_id, expected_membership)

    @router.get("/tracks/{track_id}/metadata")
    def metadata(track_id: str):
        return editor.read(track_id)

    @router.put(
        "/tracks/{track_id}/metadata",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    def update_metadata(
        track_id: str,
        body: MetadataUpdate,
        user: Annotated[dict, Depends(auth.require_permission("metadata:write"))],
    ):
        result = editor.save(track_id, body, user_id=user["id"])
        refresh_music_track(service.repository, track_id)
        return result

    @router.get("/tracks/{track_id}/file-info")
    def track_file_info(
        track_id: str,
        user: Annotated[dict, Depends(auth.require_permission("library:inspect"))],
    ):
        from wildstring.library.file_reorganizer import get_track_file_info

        return get_track_file_info(
            service.repository,
            track_id,
            include_host_paths=(user["profile"] == "owner"),
        )

    @router.post(
        "/tracks/{track_id}/reorganize-file",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("metadata:write")),
        ],
    )
    def reorganize_file(track_id: str):
        from wildstring.library.file_reorganizer import reorganize_track_file

        return reorganize_track_file(service.repository, track_id)

    @router.get("/albums/{album_id}/release-lock")
    def album_release_lock(album_id: str):
        with service.database.connect() as connection:
            from wildstring.album_release_locks import read

            result = read(connection, service.repository.library_id(), album_id)
        return result or {"album_id": album_id, "locked": False}

    @router.put(
        "/albums/{album_id}/release-lock",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("release-lock:write")),
        ],
    )
    def save_album_release_lock(album_id: str, body: ReleaseLockInput):
        with service.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            from wildstring.album_release_locks import save

            result = save(connection, service.repository.library_id(), album_id, body)
        return result | {"locked": True}

    @router.delete(
        "/albums/{album_id}/release-lock",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("release-lock:write")),
        ],
    )
    def clear_album_release_lock(album_id: str, version: Annotated[int | None, Query(ge=1)] = None):
        with service.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            from wildstring.album_release_locks import clear

            return clear(connection, service.repository.library_id(), album_id, version)

    @router.post(
        "/export-sidecars",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("library:import")),
        ],
    )
    def export_sidecars():
        identity = service.repository.library_id()
        if identity is None:
            raise HTTPException(404, "library_not_found")
        try:
            with FileLock(service.settings.data_dir / "library-scan.lock", timeout=0):
                return {
                    "sidecars_written": export_music(
                        service.database, service.repository.root, identity
                    )
                }
        except Timeout as error:
            raise HTTPException(409, "scan_busy") from error

    @router.get("/tracks/{track_id}/lyrics")
    def read_lyrics(track_id: str):
        return lyrics.read(track_id)

    @router.post(
        "/tracks/{track_id}/lyrics/preview",
        dependencies=[
            Depends(auth.require_client),
            Depends(auth.require_permission("lyrics:write")),
        ],
    )
    def preview_lyrics(track_id: str, body: LyricsText):
        return lyrics.preview(track_id, body)

    @router.put(
        "/tracks/{track_id}/lyrics",
        dependencies=[Depends(auth.require_client)],
    )
    def update_lyrics(
        track_id: str,
        body: LyricsUpdate,
        user: Annotated[dict, Depends(auth.require_permission("lyrics:write"))],
    ):
        result = lyrics.save(track_id, body, user_id=user["id"])
        refresh_music_track(service.repository, track_id)
        return result

    @router.get("/tracks/{track_id}/history")
    def track_history(
        track_id: str,
        kind: Annotated[Literal["track_metadata", "track_lyrics"] | None, Query()] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 20,
        offset: Annotated[int, Query(ge=0)] = 0,
    ):
        from wildstring.library.edit_history import TRACK_OBJECT_KINDS, list_history

        editor.read(track_id)
        kinds = (kind,) if kind is not None else TRACK_OBJECT_KINDS
        return list_history(
            service.database,
            service.repository.library_id(),
            object_kinds=kinds,
            object_id=track_id,
            limit=limit,
            offset=offset,
        )

    @router.get("/tracks/{track_id}/history/{entry_id}")
    def track_history_detail(track_id: str, entry_id: str):
        from wildstring.library.edit_history import TRACK_OBJECT_KINDS, get_history_entry

        editor.read(track_id)
        return get_history_entry(
            service.database,
            service.repository.library_id(),
            object_kinds=TRACK_OBJECT_KINDS,
            object_id=track_id,
            entry_id=entry_id,
        )

    @router.post(
        "/tracks/{track_id}/history/{entry_id}/restore",
        dependencies=[Depends(auth.require_client)],
    )
    def restore_track_history_entry(
        track_id: str,
        entry_id: str,
        body: TrackHistoryRestore,
        user: Annotated[dict, Depends(auth.require_session)],
    ):
        from wildstring.library.edit_history import restore_track_history

        return restore_track_history(
            service.repository,
            track_id=track_id,
            entry_id=entry_id,
            target=body.target,
            version=body.version,
            file_version=body.file_version,
            user=user,
        )

    return router

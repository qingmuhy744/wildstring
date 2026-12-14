"""Content-addressed cover choices shared by manual UI and approved Agent drafts."""

import hashlib
import json
import os
from collections import defaultdict
from contextlib import suppress
from dataclasses import dataclass
from pathlib import Path
from tempfile import NamedTemporaryFile

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.library.assets import MAX_COVER_BYTES, TrackAssets
from wildstring.library.edit_history import record_change
from wildstring.library.sidecar_io import read_asset


class CoverTarget(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    track_id: str = Field(min_length=1, max_length=128)
    metadata_version: int = Field(ge=1)


class CoverProposal(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    suggestion_id: str | None = Field(default=None, min_length=1, max_length=128)
    metadata_version: int | None = Field(default=None, ge=1)
    source_track_id: str | None = Field(default=None, min_length=1, max_length=128)
    source_metadata_version: int | None = Field(default=None, ge=1)
    targets: list[CoverTarget] | None = Field(default=None, min_length=1, max_length=500)

    @model_validator(mode="after")
    def validate_source(self):
        suggestion_mode = self.suggestion_id is not None or self.metadata_version is not None
        reuse_mode = self.source_track_id is not None or self.source_metadata_version is not None
        if suggestion_mode == reuse_mode:
            raise ValueError("invalid_cover_source")
        if suggestion_mode and (self.suggestion_id is None or self.metadata_version is None):
            raise ValueError("invalid_cover_source")
        if reuse_mode and (
            self.source_track_id is None or self.source_metadata_version is None or not self.targets
        ):
            raise ValueError("invalid_cover_source")
        return self


class CoverSelection(CoverProposal):
    image_sha256: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    candidate_key: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")


@dataclass(frozen=True)
class CoverChoice:
    filename: str | None
    source_url: str | None = None
    mode: str = "chosen"
    has_cover: bool = True


class CoverStore:
    def __init__(self, repository):
        self.repository = repository
        self.database = repository.database
        self.folder = self.database.path.parent / "artwork"
        self.assets = TrackAssets(repository)

    def store(self, data):
        key = hashlib.sha256(data).hexdigest()
        self.folder.mkdir(parents=True, exist_ok=True)
        with NamedTemporaryFile(dir=self.folder, delete=False) as stream:
            temporary = Path(stream.name)
            try:
                stream.write(data)
                stream.flush()
                os.fsync(stream.fileno())
                temporary.replace(self.folder / key)
            finally:
                temporary.unlink(missing_ok=True)
        return key

    def image(self, key, size=768):
        import re

        if not isinstance(key, str) or not re.fullmatch(r"[0-9a-f]{64}", key):
            raise HTTPException(422, "invalid_cover_snapshot")
        data = read_asset(self.folder, Path(key), MAX_COVER_BYTES)
        if data is None or hashlib.sha256(data).hexdigest() != key:
            raise HTTPException(409, "cover_snapshot_unavailable")
        thumbnail = self.assets.thumbnail(data, size)
        if thumbnail is None:
            raise HTTPException(409, "cover_snapshot_unavailable")
        return data, thumbnail

    def preserve(self, path, filename):
        # Prior to cover history, exported uploads could live only in the portable sidecar.
        data = read_asset(self.folder, Path(filename), MAX_COVER_BYTES)
        if data is not None and hashlib.sha256(data).hexdigest() == filename:
            return
        data = self.assets._sidecar_cover_bytes(Path(path), filename)
        if data is not None:
            self.store(data)

    def local_choice(self, track_id):
        with suppress(HTTPException):
            return CoverChoice(None, has_cover=self.assets.local_cover(track_id, 96) is not None)
        return CoverChoice(None, has_cover=False)

    def apply(
        self,
        connection,
        choices: dict[str, CoverChoice],
        *,
        user_id: str,
        source: str,
        source_ref: str | None = None,
        metadata_changed=frozenset(),
    ):
        """Apply validated choices and record just their changes, grouped by effective album."""
        if not choices:
            return
        library_id = self.repository.library_id(connection=connection)
        rows = connection.execute(
            """SELECT t.id,t.path,t.album_id,a.filename
               FROM tracks t LEFT JOIN artwork_choices a ON a.track_id=t.id
               WHERE t.library_id=? AND t.id IN (SELECT value FROM json_each(?))
               ORDER BY t.id""",
            (library_id, json.dumps(list(choices))),
        ).fetchall()
        if len(rows) != len(choices):
            raise HTTPException(404, "track_not_found")
        changes = defaultdict(dict)
        preserved = set()
        for row in rows:
            tid = row["id"]
            choice = choices[tid]
            previous = row["filename"]
            if previous != choice.filename:
                if previous and previous not in preserved:
                    self.preserve(row["path"], previous)
                    preserved.add(previous)
                changes[row["album_id"]][tid] = previous
            if choice.filename:
                connection.execute(
                    """INSERT INTO artwork_choices(track_id,filename,source_url,mode)
                       VALUES (?,?,?,?) ON CONFLICT(track_id) DO UPDATE SET
                       filename=excluded.filename,source_url=excluded.source_url,
                       mode=excluded.mode,version=artwork_choices.version+1""",
                    (tid, choice.filename, choice.source_url, choice.mode),
                )
            else:
                connection.execute("DELETE FROM artwork_choices WHERE track_id=?", (tid,))
            connection.execute("UPDATE tracks SET has_cover=? WHERE id=?", (choice.has_cover, tid))
            if tid not in metadata_changed:
                connection.execute(
                    "UPDATE track_metadata SET version=version+1 WHERE track_id=?", (tid,)
                )
        for album_id, previous_keys in changes.items():
            record_change(
                connection,
                library_id=library_id,
                object_kind="cover",
                object_id=album_id,
                user_id=user_id,
                source=source,
                source_ref=source_ref,
                before_snapshot={
                    "tracks": [
                        {"track_id": tid, "filename": key} for tid, key in previous_keys.items()
                    ]
                },
                after_snapshot={
                    "tracks": [
                        {"track_id": tid, "filename": choices[tid].filename}
                        for tid in previous_keys
                    ]
                },
                summary={"tracks_updated": len(previous_keys)},
            )


class CoverSelections(CoverStore):
    def __init__(self, providers):
        super().__init__(providers.repository)
        self.providers = providers

    def candidate(self, connection, identity, version=None):
        row = connection.execute(
            "SELECT s.*,m.version AS current_version,t.title,t.has_cover "
            "FROM metadata_suggestions s JOIN tracks t ON t.id=s.track_id "
            "JOIN track_metadata m ON m.track_id=t.id "
            "WHERE s.id=? AND t.library_id=? AND t.status='available'",
            (identity, self.repository.library_id()),
        ).fetchone()
        if row is None or not row["cover_url"] or row["status"] == "ignored":
            raise HTTPException(404, "suggestion_not_found")
        if version is not None and (
            row["metadata_version"] != version or row["current_version"] != version
        ):
            raise HTTPException(409, "metadata_version_conflict")
        return row

    def source_track(self, connection, identity: str, version: int):
        row = connection.execute(
            "SELECT t.id,t.title,t.album_id,t.has_cover,m.version AS current_version "
            "FROM tracks t JOIN track_metadata m ON m.track_id=t.id "
            "WHERE t.id=? AND t.library_id=? AND t.status='available'",
            (identity, self.repository.library_id()),
        ).fetchone()
        if row is None:
            raise HTTPException(404, "track_not_found")
        if row["current_version"] != version:
            raise HTTPException(409, "metadata_version_conflict")
        if not row["album_id"]:
            raise HTTPException(409, "album_membership_changed")
        return row

    @staticmethod
    def key(row):
        value = [
            row[key]
            for key in (
                "id",
                "track_id",
                "metadata_version",
                "provider",
                "source_url",
                "cover_url",
                "fields",
                "match",
            )
        ]
        return hashlib.sha256(json.dumps(value, ensure_ascii=False).encode()).hexdigest()

    @staticmethod
    def source_key(track_id: str, metadata_version: int, image_sha256: str) -> str:
        return hashlib.sha256(
            json.dumps(
                ["album_track", track_id, metadata_version, image_sha256], ensure_ascii=False
            ).encode()
        ).hexdigest()

    def _resolve_targets(self, connection, album: str, targets: list[CoverTarget]) -> list[dict]:
        records = []
        for item in targets:
            row = connection.execute(
                "SELECT t.id,t.title,t.has_cover,t.album_id,m.version,a.filename FROM tracks t JOIN track_metadata m ON m.track_id=t.id LEFT JOIN artwork_choices a ON a.track_id=t.id WHERE t.id=? AND t.library_id=? AND t.status='available'",
                (item.track_id, self.repository.library_id()),
            ).fetchone()
            if row is None or row["album_id"] != album:
                raise HTTPException(409, "album_membership_changed")
            if row["version"] != item.metadata_version:
                raise HTTPException(409, "metadata_version_conflict")
            records.append(
                {
                    "track_id": row["id"],
                    "title": row["title"],
                    "metadata_version": row["version"],
                    "has_cover": bool(row["has_cover"]),
                    "current_image_sha256": row["filename"],
                }
            )
        return records

    def targets(self, connection, body, source):
        targets = body.targets or [
            CoverTarget(track_id=source["track_id"], metadata_version=body.metadata_version)
        ]
        identities = [t.track_id for t in targets]
        if len(set(identities)) != len(identities) or source["track_id"] not in identities:
            raise HTTPException(422, "invalid_cover_targets")
        album = connection.execute(
            "SELECT album_id FROM tracks WHERE id=?", (source["track_id"],)
        ).fetchone()[0]
        return targets, self._resolve_targets(connection, album, targets)

    def reuse_targets(self, connection, body, source):
        targets = body.targets or []
        identities = [t.track_id for t in targets]
        if not targets or len(set(identities)) != len(identities) or source["id"] in identities:
            raise HTTPException(422, "invalid_cover_targets")
        return targets, self._resolve_targets(connection, source["album_id"], targets)

    def prepare(self, body):
        if body.source_track_id is not None:
            with self.database.connect() as connection:
                source = self.source_track(
                    connection, body.source_track_id, body.source_metadata_version
                )
                self.reuse_targets(connection, body, source)
            raw = self.assets.raw_cover(source["id"])
            if raw is None:
                raise HTTPException(409, "source_track_has_no_cover")
            actual_sha = hashlib.sha256(raw).hexdigest()
            candidate_key = self.source_key(source["id"], body.source_metadata_version, actual_sha)
            if body.candidate_key is not None and body.candidate_key != candidate_key:
                raise HTTPException(409, "cover_candidate_changed")
            if body.image_sha256 is None:
                if body.candidate_key is not None:
                    raise HTTPException(422, "invalid_cover_snapshot")
                image_sha256 = self.store(raw)
            else:
                if body.candidate_key is None or body.image_sha256 != actual_sha:
                    raise HTTPException(422, "invalid_cover_snapshot")
                self.image(body.image_sha256)
                image_sha256 = body.image_sha256
            with self.database.connect() as connection:
                latest = self.source_track(
                    connection, body.source_track_id, body.source_metadata_version
                )
                targets_list, targets_before = self.reuse_targets(connection, body, latest)
            return {
                "source_track_id": source["id"],
                "source_metadata_version": body.source_metadata_version,
                "image_sha256": image_sha256,
                "candidate_key": candidate_key,
                "targets": [target.model_dump() for target in targets_list],
            }, {
                "track_id": targets_before[0]["track_id"],
                "title": targets_before[0]["title"],
                "has_cover": targets_before[0]["has_cover"],
                "source_track_id": source["id"],
                "source_title": source["title"],
                "provider": "album_track",
                "source_url": None,
                "items": targets_before,
            }

        with self.database.connect() as connection:
            row = self.candidate(connection, body.suggestion_id, body.metadata_version)
        candidate_key = self.key(row)
        if body.candidate_key is not None and body.candidate_key != candidate_key:
            raise HTTPException(409, "cover_candidate_changed")
        if body.image_sha256 is None:
            if body.candidate_key is not None:
                raise HTTPException(422, "invalid_cover_snapshot")
            data, _ = self.providers.cover_data(row["cover_url"])
            image_sha256 = self.store(data)
        else:
            # Only a complete server snapshot can be reused during a draft edit.
            if body.candidate_key is None:
                raise HTTPException(422, "invalid_cover_snapshot")
            self.image(body.image_sha256)
            image_sha256 = body.image_sha256
        # Recheck after network I/O; no stale snapshot is silently made reviewable.
        with self.database.connect() as connection:
            latest = self.candidate(connection, body.suggestion_id, body.metadata_version)
            if self.key(latest) != candidate_key:
                raise HTTPException(409, "cover_candidate_changed")
            _, targets_before = self.targets(connection, body, latest)
            old = connection.execute(
                "SELECT filename FROM artwork_choices WHERE track_id=?", (row["track_id"],)
            ).fetchone()
        return {
            "suggestion_id": row["id"],
            "metadata_version": body.metadata_version,
            "image_sha256": image_sha256,
            "candidate_key": candidate_key,
            **(
                {"targets": [target.model_dump() for target in body.targets]}
                if body.targets is not None
                else {}
            ),
        }, {
            "track_id": row["track_id"],
            "title": row["title"],
            "has_cover": bool(row["has_cover"]),
            "current_image_sha256": old[0] if old else None,
            "provider": row["provider"],
            "source_url": row["source_url"],
            "match": json.loads(row["match"]),
            "fields": json.loads(row["fields"]),
            "items": targets_before,
        }

    def validate_in_transaction(self, connection, body):
        if body.source_track_id is not None:
            source = self.source_track(
                connection, body.source_track_id, body.source_metadata_version
            )
            raw = self.assets.raw_cover(source["id"])
            if (
                raw is None
                or self.source_key(
                    source["id"], body.source_metadata_version, hashlib.sha256(raw).hexdigest()
                )
                != body.candidate_key
            ):
                raise HTTPException(409, "cover_candidate_changed")
            self.image(body.image_sha256)
            targets, _ = self.reuse_targets(connection, body, source)
            return None, targets
        row = self.candidate(connection, body.suggestion_id, body.metadata_version)
        if self.key(row) != body.candidate_key:
            raise HTTPException(409, "cover_candidate_changed")
        self.image(body.image_sha256)
        targets, _ = self.targets(connection, body, row)
        return row, targets

    def save_in_transaction(
        self,
        connection,
        body,
        *,
        user_id,
        source,
        source_ref,
        cover_plan=None,
        metadata_changed=frozenset(),
    ):
        row, targets = cover_plan or self.validate_in_transaction(connection, body)
        cover_url = row["cover_url"] if row is not None else None
        self.apply(
            connection,
            {target.track_id: CoverChoice(body.image_sha256, cover_url) for target in targets},
            user_id=user_id,
            source=source,
            source_ref=source_ref,
            metadata_changed=metadata_changed,
        )
        if row is None:
            return {
                "track_id": targets[0].track_id,
                "source_track_id": body.source_track_id,
                "metadata_version": targets[0].metadata_version + 1,
                "image_sha256": body.image_sha256,
                "track_ids": [target.track_id for target in targets],
            }
        return {
            "track_id": row["track_id"],
            "metadata_version": body.metadata_version + 1,
            "image_sha256": body.image_sha256,
            "track_ids": [target.track_id for target in targets],
        }

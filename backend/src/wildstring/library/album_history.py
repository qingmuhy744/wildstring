"""Album history is scoped to the library and its currently available members."""

import hashlib
import json
from typing import Annotated, Literal

from fastapi import Depends, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field

from wildstring.library import album_metadata
from wildstring.library.artwork import CoverChoice, CoverStore
from wildstring.library.edit_history import ALBUM_OBJECT_KINDS, get_history_entry, list_history
from wildstring.library.sidecar import refresh_music_tracks

Target = Literal["before", "after"]


class AlbumHistoryRestore(BaseModel):
    model_config = ConfigDict(extra="forbid")
    target: Target = "before"
    version: int | None = Field(default=None, strict=True, ge=0)
    cover_version: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")


def cover_version(rows):
    members = sorted((row["id"], row["version"], row["custom_cover"]) for row in rows)
    return hashlib.sha256(json.dumps(members).encode()).hexdigest()


def album_history_routes(router, repository, auth):
    database = repository.database

    def album_library(album_id):
        with database.connect() as db:
            library_id = repository.library_id(connection=db)
            if not album_metadata.available(db, library_id, album_id):
                raise HTTPException(404, "album_not_found")
        return library_id

    @router.get("/albums/{album_id}/history")
    def album_history(
        album_id: str,
        kind: Annotated[Literal["album_metadata", "cover"] | None, Query()] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 20,
        offset: Annotated[int, Query(ge=0)] = 0,
    ):
        return list_history(
            database,
            album_library(album_id),
            object_kinds=(kind,) if kind else ALBUM_OBJECT_KINDS,
            object_id=album_id,
            limit=limit,
            offset=offset,
        )

    @router.get("/albums/{album_id}/history/{entry_id}")
    def album_history_detail(album_id: str, entry_id: str):
        return get_history_entry(
            database,
            album_library(album_id),
            object_kinds=ALBUM_OBJECT_KINDS,
            object_id=album_id,
            entry_id=entry_id,
        )

    @router.get("/albums/{album_id}/history/{entry_id}/cover")
    def album_history_cover(
        album_id: str, entry_id: str, target: Target, track_id: str | None = None
    ):
        entry = get_history_entry(
            database,
            album_library(album_id),
            object_kinds=("cover",),
            object_id=album_id,
            entry_id=entry_id,
        )
        for track in entry[f"{target}_snapshot"]["tracks"]:
            if track["filename"] and (track_id is None or track["track_id"] == track_id):
                _, thumbnail = CoverStore(repository).image(track["filename"], 320)
                return Response(
                    thumbnail,
                    media_type="image/jpeg",
                    headers={
                        "Cache-Control": "private, no-store",
                        "X-Content-Type-Options": "nosniff",
                    },
                )
        raise HTTPException(404, "cover_not_found")

    @router.post(
        "/albums/{album_id}/history/{entry_id}/restore",
        dependencies=[Depends(auth.require_client)],
    )
    def restore_album_history(
        album_id: str,
        entry_id: str,
        body: AlbumHistoryRestore,
        user: Annotated[dict, Depends(auth.require_permission("metadata:write"))],
    ):
        entry = album_history_detail(album_id, entry_id)
        snapshot = entry[f"{body.target}_snapshot"]
        library_id = repository.library_id()
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            if entry["object_kind"] == "album_metadata":
                if body.version is None:
                    raise HTTPException(422, "album_metadata_version_required")
                album_metadata.save(
                    db,
                    library_id,
                    album_id,
                    snapshot["description"],
                    body.version,
                    user_id=user["id"],
                    source="restore",
                    source_ref=entry_id,
                )
                updated = album_metadata.track_ids(db, library_id, album_id)
            else:
                if body.cover_version is None:
                    raise HTTPException(422, "cover_version_required")
                rows = db.execute(
                    """SELECT t.id,m.version,a.filename AS custom_cover FROM tracks t
                       JOIN track_metadata m ON m.track_id=t.id
                       LEFT JOIN artwork_choices a ON a.track_id=t.id
                       WHERE t.library_id=? AND t.album_id=? AND t.status='available'""",
                    (library_id, album_id),
                ).fetchall()
                files = {t["track_id"]: t["filename"] for t in snapshot["tracks"]}
                if files.keys() - {row["id"] for row in rows}:
                    raise HTTPException(409, "album_membership_changed")
                if cover_version(rows) != body.cover_version:
                    raise HTTPException(409, "cover_version_conflict")
                covers = CoverStore(repository)
                for filename in set(files.values()) - {None}:
                    covers.image(filename, 320)
                choices = {
                    tid: CoverChoice(key, "upload") if key else covers.local_choice(tid)
                    for tid, key in files.items()
                }
                covers.apply(db, choices, user_id=user["id"], source="restore", source_ref=entry_id)
                updated = list(choices)
        refresh_music_tracks(repository, updated)
        return {"restored": True, "object_kind": entry["object_kind"], "album_id": album_id}

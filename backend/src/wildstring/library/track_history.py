"""Track history restores use the same editors and permissions as manual writes."""

from typing import Annotated, Literal

from fastapi import Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field

from wildstring.library.edit_history import (
    TRACK_OBJECT_KINDS,
    get_history_entry,
    list_history,
    write_lyrics,
)
from wildstring.library.edits import MetadataUpdate, Overrides
from wildstring.library.sidecar import refresh_music_track
from wildstring.permissions import require_scope


class TrackHistoryRestore(BaseModel):
    model_config = ConfigDict(extra="forbid")
    target: Literal["before", "after"] = "before"
    version: int = Field(ge=1, strict=True)
    file_version: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")


def track_history_routes(router, auth, editor, lyrics):
    repository = editor.repository

    @router.get("/tracks/{track_id}/history")
    def track_history(
        track_id: str,
        kind: Annotated[Literal["track_metadata", "track_lyrics"] | None, Query()] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 20,
        offset: Annotated[int, Query(ge=0)] = 0,
    ):
        editor.read(track_id)
        kinds = (kind,) if kind is not None else TRACK_OBJECT_KINDS
        return list_history(
            repository.database,
            repository.library_id(),
            object_kinds=kinds,
            object_id=track_id,
            limit=limit,
            offset=offset,
        )

    @router.get("/tracks/{track_id}/history/{entry_id}")
    def track_history_detail(track_id: str, entry_id: str):
        editor.read(track_id)
        return get_history_entry(
            repository.database,
            repository.library_id(),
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
        library_id = repository.library_id()
        entry = get_history_entry(
            repository.database,
            library_id,
            object_kinds=TRACK_OBJECT_KINDS,
            object_id=track_id,
            entry_id=entry_id,
        )
        snapshot = entry["before_snapshot"] if body.target == "before" else entry["after_snapshot"]
        if entry["object_kind"] == "track_metadata":
            require_scope(user, "metadata:write")
            overrides = Overrides.model_validate(snapshot.get("overrides", {}))
            record = editor.save(
                track_id,
                MetadataUpdate(version=body.version, overrides=overrides),
                user_id=user["id"],
                source="restore",
                source_ref=entry_id,
            )
            refresh_music_track(repository, track_id)
            return {
                "restored": True,
                "object_kind": "track_metadata",
                "track_id": track_id,
                "record": record,
            }

        require_scope(user, "lyrics:write")
        if body.file_version is None:
            raise HTTPException(422, "invalid_file_version")

        with repository.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            _, signature = lyrics.observed(track_id)
            row = connection.execute(
                "SELECT version, text, selected_candidate, portable_bundle FROM track_lyrics WHERE track_id=?",
                (track_id,),
            ).fetchone()
            current_ver = row["version"] if row else 1
            if signature != body.file_version or current_ver != body.version:
                raise HTTPException(409, "lyrics_version_conflict")
            write_lyrics(
                connection,
                library_id=library_id,
                track_id=track_id,
                user_id=user["id"],
                source="restore",
                source_ref=entry_id,
                previous=row,
                version=body.version + 1,
                **snapshot,
            )
        refresh_music_track(repository, track_id)
        return {
            "restored": True,
            "object_kind": "track_lyrics",
            "track_id": track_id,
            "record": lyrics.read(track_id),
        }

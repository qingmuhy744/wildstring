"""Bounded, per-object edit version history and restore-as-new-edit helpers."""

from __future__ import annotations

import json
from datetime import UTC, datetime
from typing import Literal
from uuid import uuid4

from fastapi import HTTPException

MAX_VERSIONS_PER_OBJECT = 20
DEFAULT_RETENTION_DAYS = 180
TRACK_OBJECT_KINDS = ("track_metadata", "track_lyrics")
ALBUM_OBJECT_KINDS = ("album_metadata", "cover")


def _preview_lines(text: str | None) -> tuple[int, list[str]]:
    if text is None:
        return 0, []
    non_empty = [line.strip() for line in text.splitlines() if line.strip()]
    preview = [line[:120] + ("..." if len(line) > 120 else "") for line in non_empty[:3]]
    return len(non_empty), preview


def record_change(
    connection,
    *,
    library_id: str,
    object_kind: str,
    object_id: str,
    user_id: str,
    source: str,
    before_snapshot: dict,
    after_snapshot: dict,
    before_version: int | None = None,
    after_version: int | None = None,
    source_ref: str | None = None,
    summary: dict | None = None,
) -> str | None:
    """Insert an edit_history entry unless the normalized before/after snapshots are identical."""
    if before_snapshot == after_snapshot:
        return None
    entry_id = uuid4().hex
    created_at = datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
    connection.execute(
        """INSERT INTO edit_history(
               id, library_id, object_kind, object_id, user_id, source, source_ref,
               before_version, after_version, before_snapshot, after_snapshot, summary, created_at
           ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        (
            entry_id,
            library_id,
            object_kind,
            object_id,
            user_id,
            source,
            source_ref,
            before_version,
            after_version,
            json.dumps(before_snapshot, ensure_ascii=False),
            json.dumps(after_snapshot, ensure_ascii=False),
            json.dumps(summary or {}, ensure_ascii=False),
            created_at,
        ),
    )
    connection.execute(
        """DELETE FROM edit_history
           WHERE library_id=? AND object_kind=? AND object_id=?
             AND id NOT IN (
                 SELECT id FROM edit_history
                 WHERE library_id=? AND object_kind=? AND object_id=?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
             )""",
        (
            library_id,
            object_kind,
            object_id,
            library_id,
            object_kind,
            object_id,
            MAX_VERSIONS_PER_OBJECT,
        ),
    )
    return entry_id


def record_metadata_change(
    connection,
    *,
    library_id: str,
    track_id: str,
    user_id: str,
    source: str,
    before_overrides: dict,
    after_overrides: dict,
    before_version: int,
    after_version: int,
    source_ref: str | None = None,
) -> str | None:
    """Record a track_metadata overrides transition when at least one key changed."""
    changed_fields = sorted(
        key
        for key in (set(before_overrides) | set(after_overrides))
        if (key in before_overrides) != (key in after_overrides)
        or before_overrides.get(key) != after_overrides.get(key)
    )
    return record_change(
        connection,
        library_id=library_id,
        object_kind="track_metadata",
        object_id=track_id,
        user_id=user_id,
        source=source,
        source_ref=source_ref,
        before_version=before_version,
        after_version=after_version,
        before_snapshot={"overrides": before_overrides},
        after_snapshot={"overrides": after_overrides},
        summary={"changed_fields": changed_fields},
    )


def write_lyrics(
    connection,
    *,
    library_id: str,
    track_id: str,
    user_id: str,
    source: str,
    previous,
    version: int,
    text: str | None,
    selected_candidate: str | None = None,
    portable_bundle: str | None = None,
    source_ref: str | None = None,
) -> None:
    """Persist the exact override and its history in the caller's transaction."""
    after_state = {
        "text": text,
        "selected_candidate": selected_candidate,
        "portable_bundle": portable_bundle,
    }
    before_state = {key: previous[key] if previous else None for key in after_state}
    connection.execute(
        """INSERT INTO track_lyrics(track_id,text,version,selected_candidate,portable_bundle)
           VALUES (?,?,?,?,?) ON CONFLICT(track_id) DO UPDATE SET
           text=excluded.text,version=excluded.version,
           selected_candidate=excluded.selected_candidate,portable_bundle=excluded.portable_bundle""",
        (track_id, text, version, selected_candidate, portable_bundle),
    )
    if before_state == after_state:
        return
    before_lines, before_preview = _preview_lines(before_state.get("text"))
    after_lines, after_preview = _preview_lines(after_state.get("text"))
    record_change(
        connection,
        library_id=library_id,
        object_kind="track_lyrics",
        object_id=track_id,
        user_id=user_id,
        source=source,
        source_ref=source_ref,
        before_version=previous["version"] if previous else 1,
        after_version=version,
        before_snapshot=before_state,
        after_snapshot=after_state,
        summary={
            "before_line_count": before_lines,
            "after_line_count": after_lines,
            "before_is_null": before_state.get("text") is None,
            "after_is_null": after_state.get("text") is None,
            "before_preview": before_preview,
            "after_preview": after_preview,
        },
    )


def _format_entry(row, *, include_snapshots: bool) -> dict:
    item = {
        "id": row["id"],
        "object_kind": row["object_kind"],
        "object_id": row["object_id"],
        "user_id": row["user_id"],
        "username": row["username"] or row["user_id"],
        "source": row["source"],
        "source_ref": row["source_ref"],
        "before_version": row["before_version"],
        "after_version": row["after_version"],
        "summary": json.loads(row["summary"] or "{}"),
        "created_at": row["created_at"],
    }
    if include_snapshots:
        item["before_snapshot"] = json.loads(row["before_snapshot"])
        item["after_snapshot"] = json.loads(row["after_snapshot"])
    return item


def list_history(
    database,
    library_id: str,
    *,
    object_kinds: tuple[str, ...],
    object_id: str,
    limit: int = 20,
    offset: int = 0,
) -> dict:
    """List edit history entries for one track or album in newest-first order."""
    placeholders = ",".join("?" for _ in object_kinds)
    where = f"h.library_id=? AND h.object_id=? AND h.object_kind IN ({placeholders})"  # nosec B608
    params = (library_id, object_id, *object_kinds)
    with database.connect() as connection:
        total = connection.execute(
            f"SELECT count(*) FROM edit_history h WHERE {where}",  # nosec B608
            params,
        ).fetchone()[0]
        rows = connection.execute(
            f"""SELECT h.id, h.object_kind, h.object_id, h.user_id, h.source, h.source_ref,
                       h.before_version, h.after_version, h.summary, h.created_at, u.username
                FROM edit_history h LEFT JOIN users u ON u.id = h.user_id
                WHERE {where}
                ORDER BY h.created_at DESC, h.id DESC
                LIMIT ? OFFSET ?""",  # nosec B608
            (*params, limit, offset),
        ).fetchall()
    return {
        "items": [_format_entry(row, include_snapshots=False) for row in rows],
        "total": total,
        "limit": limit,
        "offset": offset,
    }


def get_history_entry(
    database,
    library_id: str,
    *,
    object_kinds: tuple[str, ...],
    object_id: str,
    entry_id: str,
) -> dict:
    """Fetch a single library-scoped edit history entry with full snapshots."""
    placeholders = ",".join("?" for _ in object_kinds)
    with database.connect() as connection:
        row = connection.execute(
            f"""SELECT h.*, u.username FROM edit_history h
                LEFT JOIN users u ON u.id = h.user_id
                WHERE h.id=? AND h.library_id=? AND h.object_id=?
                  AND h.object_kind IN ({placeholders})""",  # nosec B608
            (entry_id, library_id, object_id, *object_kinds),
        ).fetchone()
    if row is None:
        raise HTTPException(404, "history_entry_not_found")
    return _format_entry(row, include_snapshots=True)


def restore_track_history(
    repository,
    *,
    track_id: str,
    entry_id: str,
    target: Literal["before", "after"],
    version: int,
    file_version: str | None,
    user: dict,
) -> dict:
    """Restore track metadata or lyrics from a history snapshot as a new edit."""
    from wildstring.library.edits import MetadataEditor, MetadataUpdate, Overrides
    from wildstring.library.lyric_edits import LyricsEditor
    from wildstring.library.sidecar import refresh_music_track
    from wildstring.permissions import require_scope

    library_id = repository.library_id()
    entry = get_history_entry(
        repository.database,
        library_id,
        object_kinds=TRACK_OBJECT_KINDS,
        object_id=track_id,
        entry_id=entry_id,
    )
    snapshot = entry["before_snapshot"] if target == "before" else entry["after_snapshot"]
    if entry["object_kind"] == "track_metadata":
        require_scope(user, "metadata:write")
        overrides = Overrides.model_validate(snapshot.get("overrides", {}))
        record = MetadataEditor(repository).save(
            track_id,
            MetadataUpdate(version=version, overrides=overrides),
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
    if file_version is None:
        raise HTTPException(422, "invalid_file_version")

    lyrics_editor = LyricsEditor(repository)
    with repository.database.connect(write=True) as connection:
        connection.execute("BEGIN IMMEDIATE")
        _, signature = lyrics_editor.observed(track_id)
        row = connection.execute(
            "SELECT version, text, selected_candidate, portable_bundle FROM track_lyrics WHERE track_id=?",
            (track_id,),
        ).fetchone()
        current_ver = row["version"] if row else 1
        if signature != file_version or current_ver != version:
            raise HTTPException(409, "lyrics_version_conflict")
        write_lyrics(
            connection,
            library_id=library_id,
            track_id=track_id,
            user_id=user["id"],
            source="restore",
            source_ref=entry_id,
            previous=row,
            version=version + 1,
            **snapshot,
        )
    refresh_music_track(repository, track_id)
    return {
        "restored": True,
        "object_kind": "track_lyrics",
        "track_id": track_id,
        "record": lyrics_editor.read(track_id),
    }

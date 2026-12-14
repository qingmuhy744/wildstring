"""Versioned proposals for intake metadata and exact lyric candidates."""

import json

from fastapi import HTTPException

from wildstring.agent_music_models import IntakePayload, LyricsBatchPayload, LyricsPayload
from wildstring.library.intake import IntakeApproval
from wildstring.library.lyric_edits import LyricsEditor
from wildstring.lyric_quality import preview, quality
from wildstring.lyric_scans import signature
from wildstring.source_models import LyricChoice


def _validated_lyrics_batch(
    db,
    repository,
    body: LyricsBatchPayload,
    *,
    for_apply: bool = False,
    observed_versions: dict[str, str] | None = None,
):
    library_id = repository.library_id()
    item_ids = [item.item_id for item in body.items]
    if len(set(item_ids)) != len(item_ids):
        raise HTTPException(422, "duplicate_scan_item")
    if (
        db.execute(
            "SELECT 1 FROM lyric_scan_batches WHERE id=? AND library_id=?",
            (body.scan_id, library_id),
        ).fetchone()
        is None
    ):
        raise HTTPException(404, "lyric_scan_not_found")
    editor = LyricsEditor(repository)
    seen_tracks: set[str] = set()
    entries = []
    for item in body.items:
        item_row = db.execute(
            "SELECT * FROM lyric_scan_items WHERE id=? AND batch_id=?",
            (item.item_id, body.scan_id),
        ).fetchone()
        if item_row is None:
            raise HTTPException(404, "lyric_scan_item_not_found")
        track_id = item_row["track_id"]
        if track_id in seen_tracks:
            raise HTTPException(422, "duplicate_track_id")
        seen_tracks.add(track_id)
        if item_row["status"] != "ready" or item_row["candidate_id"] != item.candidate_id:
            raise HTTPException(409, "lyric_scan_item_not_ready")
        locked = db.execute(
            "SELECT locked FROM lyric_locks WHERE track_id=?", (track_id,)
        ).fetchone()
        if locked and locked[0]:
            raise HTTPException(409, "lyrics_locked")
        cand = db.execute(
            "SELECT c.*, t.title, t.artists, t.album, t.duration_ms "
            "FROM lyric_candidates c JOIN tracks t ON t.id=c.track_id "
            "WHERE c.id=? AND t.library_id=? AND t.status='available'",
            (item.candidate_id, library_id),
        ).fetchone()
        if cand is None or cand["track_id"] != track_id:
            raise HTTPException(404, "lyric_candidate_not_found")
        if for_apply:
            if observed_versions is not None and track_id in observed_versions:
                file_version = observed_versions[track_id]
            else:
                _, file_version = editor.observed(track_id)
            prev = db.execute(
                "SELECT version FROM track_lyrics WHERE track_id=?", (track_id,)
            ).fetchone()
            current_version = prev["version"] if prev else 1
            effective = None
        else:
            record = editor.read(track_id)
            current_version = record["version"]
            file_version = record["file_version"]
            effective = record["effective"]
        track = {
            "title": cand["title"],
            "artists": json.loads(cand["artists"]),
            "album": cand["album"],
            "duration_ms": cand["duration_ms"],
        }
        if (
            current_version != cand["lyrics_version"]
            or file_version != cand["file_version"]
            or item_row["fingerprint"]
            != signature(track, {"file_version": file_version, "version": current_version})
        ):
            raise HTTPException(409, "lyrics_version_conflict")
        entries.append((item, cand, effective, file_version, track))
    return entries


def check(service, actor, kind, payload):
    from wildstring.agent_common import validate

    actor.require("library:manage", admin=True)
    if kind == "intake":
        body = validate(IntakePayload, payload)
        intake = service.management.intake
        item = intake.item(body.item_id)
        intake.approval(item, IntakeApproval(version=body.version, overrides=body.overrides))
        return body.model_dump(exclude_unset=True), item["metadata"] | item["overrides"] | {
            "source_path": item["source_path"]
        }
    repository = service.repository_for(actor)
    if kind == "lyrics_batch":
        body = validate(LyricsBatchPayload, payload)
        with service.database.connect() as db:
            entries = _validated_lyrics_batch(db, repository, body, for_apply=False)
        before_items = []
        for item, cand, effective, _, _ in entries:
            candidate = json.loads(cand["normalized"])
            before_items.append(
                {
                    "item_id": item.item_id,
                    "track_id": cand["track_id"],
                    "title": cand["title"],
                    "candidate_id": item.candidate_id,
                    "offset_ms": item.offset_ms,
                    "provider": cand["plugin_id"],
                    "match": json.loads(cand["match"]),
                    "current_quality": quality(effective),
                    "candidate_quality": quality(candidate),
                    "current_lines": preview(effective, 5),
                    "candidate_lines": preview(candidate, 5),
                }
            )
        return body.model_dump(), {
            "scan_id": body.scan_id,
            "count": len(before_items),
            "items": before_items,
        }
    body = validate(LyricsPayload, payload)
    with service.database.connect() as db:
        row = db.execute(
            "SELECT c.* FROM lyric_candidates c JOIN tracks t ON t.id=c.track_id "
            "WHERE c.id=? AND t.library_id=? AND t.status='available'",
            (body.candidate_id, repository.library_id()),
        ).fetchone()
    if row is None:
        raise HTTPException(404, "lyric_candidate_not_found")
    record = LyricsEditor(repository).read(row["track_id"])
    if (
        record["version"] != body.version
        or row["lyrics_version"] != body.version
        or row["file_version"] != body.file_version
        or record["file_version"] != body.file_version
    ):
        raise HTTPException(409, "lyrics_version_conflict")

    candidate = json.loads(row["normalized"])
    return body.model_dump(), {
        "track_id": row["track_id"],
        "title": repository.track(row["track_id"])["title"],
        "current_quality": quality(record["effective"]),
        "candidate_quality": quality(candidate),
        "provider": row["plugin_id"],
        "match": json.loads(row["match"]),
        "current_lines": preview(record["effective"], 5),
        "candidate_lines": preview(candidate, 5),
    }


def apply(
    service,
    actor,
    connection,
    kind,
    payload,
    *,
    observed_versions: dict[str, str] | None = None,
    source_ref: str | None = None,
):
    from wildstring.agent_common import validate

    actor.require("library:manage", admin=True)
    if kind == "intake":
        body = validate(IntakePayload, payload)
        item = service.management.intake.approve(
            body.item_id,
            IntakeApproval(version=body.version, overrides=body.overrides),
            connection=connection,
        )
        service.management.next_discovery = 0
        return {"item_id": item["id"], "version": item["version"], "state": item["state"]}
    if kind == "lyrics_batch":
        body = validate(LyricsBatchPayload, payload)
        repository = service.repository_for(actor)
        entries = _validated_lyrics_batch(
            connection,
            repository,
            body,
            for_apply=True,
            observed_versions=observed_versions,
        )
        track_ids: list[str] = []
        versions: dict[str, int] = {}
        for item, cand, _, file_version, track in entries:
            applied = service.providers.sources.apply_in_transaction(
                connection,
                item.candidate_id,
                LyricChoice(
                    version=cand["lyrics_version"],
                    file_version=cand["file_version"],
                    offset_ms=item.offset_ms,
                ),
                scan_item=item.item_id,
                require_version=True,
                file_version=file_version,
                track_summary=track,
                user_id=actor.user_id,
                source="agent_draft",
                source_ref=source_ref,
            )
            track_ids.append(applied["track_id"])
            versions[applied["track_id"]] = applied["version"]
        return {"scan_id": body.scan_id, "track_ids": track_ids, "versions": versions}
    body = validate(LyricsPayload, payload)
    file_version = None
    if observed_versions:
        row = connection.execute(
            "SELECT track_id FROM lyric_candidates WHERE id=?", (body.candidate_id,)
        ).fetchone()
        if row is not None:
            file_version = observed_versions.get(row["track_id"])
    return service.providers.sources.apply_in_transaction(
        connection,
        body.candidate_id,
        LyricChoice(**body.model_dump(exclude={"candidate_id"})),
        require_version=True,
        file_version=file_version,
        user_id=actor.user_id,
        source="agent_draft",
        source_ref=source_ref,
    )

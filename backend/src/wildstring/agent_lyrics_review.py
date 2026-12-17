"""Scoped lyric excerpts and line patches requiring a human session."""

import json

from fastapi import HTTPException

from wildstring.agent_application import record_application
from wildstring.agent_common import digest, encoded, input_error, validate
from wildstring.agent_music_models import LyricsRevision
from wildstring.agent_notifications import Notifications
from wildstring.library.edit_history import write_lyrics
from wildstring.library.lyric_edits import LyricsEditor, lyrics_snapshot, portable_lyrics
from wildstring.library.lyrics import (
    META,
    OFFSET,
    lyric_text,
    validate_lyrics_text,
)

KIND = "lyrics_revision"


def read(repository, body):
    record = LyricsEditor(repository).read(body.track_id)
    source_digest, lines = lyrics_snapshot(record["effective"])
    if (body.version is not None and body.version != record["version"]) or (
        body.source_digest is not None and source_digest != body.source_digest
    ):
        raise HTTPException(409, "lyrics_version_conflict")
    items = [
        {
            "index": index,
            "line_id": line["line_id"],
            "sung": line["sung"],
            "time_ms": line["time_ms"],
            "text": line["text"][:512],
            "text_truncated": len(line["text"]) > 512,
        }
        for index, line in enumerate(lines[body.offset : body.offset + body.limit], body.offset)
    ]
    return {
        "track_id": body.track_id,
        "version": record["version"],
        "file_version": record["file_version"],
        "source_digest": source_digest,
        "items": items,
        "total": len(lines),
        "offset": body.offset,
        "limit": body.limit,
        "has_more": body.offset + len(items) < len(lines),
    }


def check_current(repository, payload):
    record = LyricsEditor(repository).read(payload["track_id"])
    if any(record[key] != payload[key] for key in ("version", "file_version", "source_digest")):
        raise HTTPException(409, "lyrics_version_conflict")
    return record


def _revision(repository, payload):
    record = check_current(repository, payload)
    effective = record["effective"]
    _, lines = lyrics_snapshot(effective)
    available = {line["line_id"]: (i, line) for i, line in enumerate(lines) if line["sung"]}
    before = []
    for i, patch in enumerate(payload["patches"]):
        target = available.pop(patch["line_id"], None)
        if not target:
            raise input_error(
                f"patches.{i}.line_id", "value_error", "Expected a distinct sung line"
            )
        index, line = target
        if len(line["text"]) > 512 or line["text"] != patch["before"]:
            raise input_error(
                f"patches.{i}.before", "value_error", "Original text truncated or changed"
            )
        after = patch["after"]
        if after == line["text"]:
            raise input_error(f"patches.{i}.after", "value_error", "Line unchanged")
        original = effective["lines"][index]
        before.append(
            {
                "index": index,
                "time_ms": line["time_ms"],
                "text": line["text"],
                "word_timed": bool(original.get("words")),
            }
        )
        original.pop("words", None)
        _, separator, translation = original["text"].partition("\n")
        original["text"] = after + separator + translation
    # The normalized line times already include the source LRC offset.
    headers = [
        line
        for line in record["text"].splitlines()
        if META.fullmatch(line.strip()) and not OFFSET.fullmatch(line.strip())
    ]
    text = "\n".join([*headers, lyric_text(effective)])
    try:
        validate_lyrics_text(text)
    except ValueError as exc:
        raise input_error("patches", "value_error", str(exc)) from None
    return effective, text, before


def check(repository, payload):
    proposal = validate(LyricsRevision, payload).model_dump()
    track = repository.track(proposal["track_id"])
    if (
        not track
        or track["library_id"] != repository.library_id()
        or track["status"] != "available"
    ):
        raise HTTPException(404, "track_not_found")
    _, _, before = _revision(repository, proposal)
    return proposal, {"title": track["title"], "artists": track["artists"], "patches": before}


def _result(payload, previous, version):
    return {
        "track_id": payload["track_id"],
        "version": version,
        "patch_count": len(payload["patches"]),
    }, {
        "kind": KIND,
        "track_id": payload["track_id"],
        "before_version": payload["version"],
        "file_version": payload["file_version"],
        "applied_version": version,
        "text": previous["text"] if previous else None,
        "selected_candidate": previous["selected_candidate"] if previous else None,
        "portable_bundle": previous["portable_bundle"] if previous else None,
    }


def apply(db, repository, user_id, draft_id, payload):
    effective, text, _ = _revision(repository, payload)
    previous = db.execute(
        "SELECT version,text,selected_candidate,portable_bundle FROM track_lyrics WHERE track_id=?",
        (payload["track_id"],),
    ).fetchone()
    version = payload["version"] + 1
    write_lyrics(
        db,
        library_id=repository.library_id(connection=db),
        track_id=payload["track_id"],
        user_id=user_id,
        source="agent_draft",
        source_ref=draft_id,
        previous=previous,
        version=version,
        text=text,
        portable_bundle=encoded(portable_lyrics(effective)),
    )
    return _result(payload, previous, version)


def _approved(db, repository, user_id, draft_id, draft_version, preview_digest):
    row = db.execute(
        """SELECT id,title,trace_id,version,status,approved_version,payload FROM agent_drafts
           WHERE id=? AND kind=? AND user_id=? AND library_id=?""",
        (draft_id, KIND, user_id, repository.library_id(connection=db)),
    ).fetchone()
    if not row:
        raise HTTPException(404, "draft_not_found")
    if (
        row["status"] != "approved"
        or row["approved_version"] != draft_version
        or row["version"] != draft_version
    ):
        raise HTTPException(409, "draft_approval_required")
    if digest(row["payload"]) != preview_digest:
        raise HTTPException(409, "draft_preview_required")
    return row, json.loads(row["payload"])


def revised_for_alignment(
    db, repository, user_id, track_id, draft_id, draft_version, preview_digest
):
    _, payload = _approved(db, repository, user_id, draft_id, draft_version, preview_digest)
    if payload["track_id"] != track_id:
        raise HTTPException(404, "draft_not_found")
    return _revision(repository, payload)[0]


def finish_alignment(
    db,
    repository,
    user_id,
    draft_id,
    draft_version,
    preview_digest,
    previous,
    version,
    file_version,
):
    row, payload = _approved(db, repository, user_id, draft_id, draft_version, preview_digest)
    if payload["file_version"] != file_version or payload["version"] + 1 != version:
        raise HTTPException(409, "lyrics_version_conflict")
    result, snapshot = _result(payload, previous, version)
    result.update(application_mode="manual", realigned=True)
    record_application(
        Notifications(),
        db,
        user_id,
        row,
        [payload["track_id"]],
        result,
        snapshot,
        idempotency_key=f"alignment:{draft_id}:{draft_version}",
        read=True,
    )

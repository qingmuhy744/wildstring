"""Reviewable lyric timing candidates. Workers supply timing, never replacement lyrics."""

import json
from bisect import bisect_left
from copy import deepcopy
from statistics import median
from typing import Annotated, Literal

from fastapi import Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.compute import Schedule, enqueue_lyrics, lyric_job
from wildstring.library.edit_history import write_lyrics
from wildstring.library.lyric_edits import (
    LyricsUpdate,
    lyric_digest,
    lyrics_snapshot,
    portable_lyrics,
)
from wildstring.library.lyrics import META, OFFSET, lyric_text, parse_lyrics, validate_lyrics_text
from wildstring.library.online_lyrics import normalize_bundle
from wildstring.library.sidecar import refresh_music_track

Digest = Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")]
Strategy = Literal["align", "shift"]
Offset = Annotated[int, Field(ge=-86_400_000, le=86_400_000)]


class Revision(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    draft_id: str = Field(min_length=1, max_length=128)
    draft_version: int = Field(ge=1)
    preview_digest: Digest


class AlignmentRequest(LyricsUpdate):
    source_digest: Digest
    text: str | None = None
    revision: Revision | None = None
    mode: Literal["align", "calibrate"]
    schedule: Schedule = Field(default_factory=Schedule)

    @model_validator(mode="after")
    def single_source(self):
        if self.text is not None and self.revision:
            raise ValueError("Choose either a text draft or a reviewed revision")
        return self


class Apply(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    version: int = Field(ge=1)
    file_version: Digest
    source_digest: Digest
    strategy: Strategy
    offset_ms: Offset | None = None
    preview_digest: Digest
    idempotency_key: str = Field(min_length=1, max_length=128)


def _base(record):
    return {key: record[key] for key in ("version", "file_version", "source_digest")}


def _input(record, effective, track, text, revision):
    _, lines = lyrics_snapshot(effective)
    if revision:
        # Keep the review IDs even though some text was just amended.
        _, original = lyrics_snapshot(record["effective"])
        for line, previous in zip(lines, original, strict=True):
            line.update(line_id=previous["line_id"], sung=previous["sung"])
    sung = [line for line in lines if line["sung"]]
    if not sung:
        raise HTTPException(422, "lyrics_required")
    return {
        "lyrics_mode": "calibrate" if effective["kind"] == "synced" else "align",
        "lyrics_text": lyric_text({"lines": sung}),
        "lyrics_line_ids": [line["line_id"] for line in sung],
        "lyrics_lead_ms": 0,
        "track_title": track["title"],
        "track_artists": track["artists"],
        "snapshot": {
            **_base(record),
            "effective": effective,
            "draft_digest": lyric_digest(effective),
            "draft_text": text if text != record["text"] else None,
            "duration_ms": track["duration_ms"],
            "revision": revision,
            "headers": [
                s
                for s in text.splitlines()
                if META.fullmatch(s.strip()) and not OFFSET.fullmatch(s.strip())
            ],
            "lines": lines,
        },
    }


def validate_result(payload: dict, result: dict) -> None:
    """Validate once on worker completion, including the ordered line ID binding."""
    invalid = HTTPException(422, "invalid_lyrics_result")
    raw = result.get("bundle")
    diagnostics = result.get("line_diagnostics")
    if (
        not isinstance(raw, dict)
        or raw.get("kind") != "synced"
        or not isinstance(diagnostics, list)
    ):
        raise invalid
    try:
        aligned = normalize_bundle({"normalized": dict(raw)}, "worker")["lines"]
    except ValueError:
        raise invalid from None
    snapshot = payload["snapshot"]
    sung = [line for line in snapshot["lines"] if line["sung"]]
    if not sung or len(aligned) != len(sung) or len(diagnostics) != len(sung):
        raise invalid
    previous = 0
    for expected, line, diag in zip(sung, aligned, diagnostics, strict=True):
        start, end = line["time_ms"], line.get("end_ms")
        if (
            not isinstance(diag, dict)
            or diag.get("line_id") != expected["line_id"]
            or line["text"] != expected["text"]
            or diag.get("text", line["text"]) != line["text"]
            or diag.get("time_ms", start) != start
            or diag.get("end_ms", end) != end
            or type(diag.get("low_confidence")) is not bool
            or type(diag.get("confidence")) not in (int, float)
            or not 0 <= diag["confidence"] <= 1
            or start < previous
            or end is None
            or end > snapshot["duration_ms"]
        ):
            raise invalid
        previous = start
        cursor, boundary = 0, start
        for word in line.get("words", []):
            index = line["text"].find(word["text"], cursor)
            if (
                not word["text"]
                or index < 0
                or not boundary <= word["start_ms"] <= word["end_ms"] <= end
            ):
                raise invalid
            cursor, boundary = index + len(word["text"]), word["end_ms"]


def _shift(line, delta):
    for item, start in [(line, "time_ms"), *((word, "start_ms") for word in line.get("words", []))]:
        for key in (start, "end_ms"):
            if item.get(key) is not None:
                item[key] += delta
                if item[key] < 0:
                    raise HTTPException(422, "lyrics_negative_time")


def _move_layers(original, new_lines, layers):
    # Use the same nearest-start association as display_lyrics, including LRC rounding.
    timed = sorted(
        (row["time_ms"], i) for i, row in enumerate(original) if row["time_ms"] is not None
    )
    if not timed:
        return
    starts = [start for start, _ in timed]
    for layer in layers.values():
        for extra in layer:
            at = extra["time_ms"]
            if at is None:
                continue
            pos = bisect_left(starts, at)
            start, index = min(timed[max(pos - 1, 0) : pos + 1], key=lambda item: abs(item[0] - at))
            if abs(start - at) <= 250:
                _shift(extra, new_lines[index]["time_ms"] - start)


def _edited_source(effective, text):
    edited = parse_lyrics(text, "user")
    if edited["kind"] != effective["kind"] or len(edited["lines"]) != len(effective["lines"]):
        return edited
    draft = deepcopy(effective)
    _move_layers(effective["lines"], edited["lines"], draft.get("layers", {}))
    for row, update in zip(draft["lines"], edited["lines"], strict=True):
        if row["text"] != update["text"]:
            row.pop("words", None)
            row["text"] = update["text"]
        if row["time_ms"] != update["time_ms"]:
            _shift(row, update["time_ms"] - row["time_ms"])
    return draft


def _preview(record, payload, result, strategy, offset):
    snap = payload["snapshot"]
    if _base(record) != _base(snap):
        raise HTTPException(409, "lyrics_version_conflict")
    effective = snap["effective"]
    candidate = deepcopy(effective)
    rows = candidate["lines"]
    diagnostics = {d["line_id"]: d for d in result["line_diagnostics"]} if result else {}
    aligned = iter(result["bundle"]["lines"]) if result else iter(())
    deltas = []
    previous = 0
    for info, row in zip(snap["lines"], rows, strict=True):
        if info["sung"] and result:
            match = next(aligned)
            if info["time_ms"] is not None and not diagnostics[info["line_id"]]["low_confidence"]:
                deltas.append(match["time_ms"] - info["time_ms"])
            if strategy == "align":
                row.update(time_ms=match["time_ms"], end_ms=match["end_ms"])
                row.pop("words", None)
                if match.get("words"):
                    row["words"] = [
                        {key: w[key] for key in ("text", "start_ms", "end_ms")}
                        for w in match["words"]
                    ]
        elif strategy == "align" and row["time_ms"] is None:
            row["time_ms"] = previous
        previous = row["time_ms"]
    suggestion = round(median(deltas)) if deltas else None
    if strategy == "shift":
        if offset is None:
            offset = suggestion
        if effective["kind"] != "synced" or offset is None:
            raise HTTPException(422, "lyrics_offset_required")
        for row in rows:
            _shift(row, offset)
        for layer in candidate.get("layers", {}).values():
            for extra in layer:
                _shift(extra, offset)
    else:
        if not result or offset is not None:
            raise HTTPException(422, "invalid_alignment_strategy")
        _move_layers(effective["lines"], rows, candidate.get("layers", {}))
    candidate["kind"] = "synced"
    diff = []
    original = record["effective"]["lines"]
    for index, (info, row) in enumerate(zip(snap["lines"], rows, strict=True)):
        diag = diagnostics.get(info["line_id"], {})
        before = original[index] if index < len(original) else None
        diff.append(
            {
                **info,
                "text": row["text"],
                "before_text": before["text"] if before else None,
                "time_ms": before["time_ms"] if before else None,
                "new_time_ms": row["time_ms"],
                "end_ms": row.get("end_ms"),
                "words": row.get("words", []),
                "confidence": diag.get("confidence"),
                "low_confidence": diag.get("low_confidence", False),
                "listen_start_ms": max(0, row["time_ms"] - 800),
                "listen_end_ms": min(
                    snap["duration_ms"], (row.get("end_ms") or row["time_ms"] + 2500) + 500
                ),
            }
        )
    rows.sort(key=lambda row: row["time_ms"])
    try:
        bundle = portable_lyrics(candidate)
        text = validate_lyrics_text("\n".join([*snap["headers"], lyric_text(bundle)]))
    except ValueError:
        raise HTTPException(422, "invalid_lyrics_result") from None
    changes = {"strategy": strategy, "offset_ms": offset, "text": text, "bundle": bundle}
    preview = {
        **_base(snap),
        "draft_digest": snap["draft_digest"],
        "strategy": strategy,
        "offset_ms": offset,
        "suggested_offset_ms": suggestion,
        "preview_digest": lyric_digest(changes),
        "lines": diff,
        "removed_lines": [
            {"text": row["text"], "time_ms": row["time_ms"]} for row in original[len(rows) :]
        ],
        "median_absolute_error_ms": median(map(abs, deltas)) if deltas else None,
        "corrected_error_ms": median(abs(d - suggestion) for d in deltas) if deltas else None,
    }
    return preview, text, bundle


def alignment_routes(router, auth, lyrics):
    repository = lyrics.repository
    root = "/tracks/{track_id}/lyrics/alignments"
    writer = Annotated[dict, Depends(auth.require_permission("lyrics:write"))]
    client = [Depends(auth.require_client)]

    @router.post(root, status_code=202, dependencies=client)
    def create_alignment(track_id: str, body: AlignmentRequest, user: writer):
        with repository.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            record = lyrics.read(track_id)
            if _base(record) != _base(body.model_dump()):
                raise HTTPException(409, "lyrics_version_conflict")
            track = repository.track(track_id)
            if not track or track["status"] != "available":
                raise HTTPException(404, "track_not_found")
            effective = record["effective"]
            text = record["text"]
            revision = None
            if body.revision:
                from wildstring.agent_lyrics_review import revised_for_alignment

                revision = body.revision.model_dump()
                effective = revised_for_alignment(db, repository, user["id"], track_id, **revision)
            elif body.text is not None and body.text != text:
                text = body.text
                effective = _edited_source(effective, text)
            payload = _input(record, effective, track, text, revision)
            if body.mode != payload["lyrics_mode"]:
                raise HTTPException(422, "invalid_alignment_mode")
            job_id = enqueue_lyrics(db, track_id, user["id"], body.schedule, payload)
        return {"job_id": job_id, "draft_digest": payload["snapshot"]["draft_digest"]}

    @router.get(root)
    def latest_alignment(track_id: str, user: writer, draft_id: str | None = None):
        record = lyrics.read(track_id)
        with repository.database.connect() as db:
            row = db.execute(
                """SELECT j.id FROM compute_jobs j
                   LEFT JOIN lyric_alignment_applications a ON a.job_id=j.id
                   WHERE j.track_id=? AND j.requested_by_user_id=? AND a.job_id IS NULL
                   AND j.status IN ('queued','running','completed')
                   ORDER BY j.created_at DESC LIMIT 1""",
                (track_id, user["id"]),
            ).fetchone()
            if row:
                job = lyric_job(db, track_id, row["id"], user["id"])
                snap = job["payload"]["snapshot"]
                if (
                    _base(record) == _base(snap)
                    and (snap["revision"] or {}).get("draft_id") == draft_id
                ):
                    return {
                        "job_id": row["id"],
                        "draft_digest": snap["draft_digest"],
                        "draft_text": snap["draft_text"],
                    }
        return {"job_id": None}

    def review(db, record, job_id, user_id, strategy, offset):
        track_id = record["track_id"]
        if job_id == "manual":
            payload = _input(
                record, record["effective"], repository.track(track_id), record["text"], None
            )
            return _preview(record, payload, None, strategy, offset), None
        job = lyric_job(db, track_id, job_id, user_id)
        if job["status"] != "completed":
            raise HTTPException(409, "lyrics_alignment_not_ready")
        payload = job["payload"]
        revision = payload["snapshot"]["revision"]
        if revision:
            from wildstring.agent_lyrics_review import revised_for_alignment

            revised = revised_for_alignment(db, repository, user_id, track_id, **revision)
            if lyric_digest(revised) != payload["snapshot"]["draft_digest"]:
                raise HTTPException(409, "lyrics_version_conflict")
        return _preview(record, payload, job["result"], strategy, offset), revision

    @router.get(root + "/{job_id}")
    def preview_alignment(
        track_id: str,
        job_id: str,
        user: writer,
        strategy: Strategy = "align",
        offset_ms: Annotated[Offset | None, Query()] = None,
    ):
        record = lyrics.read(track_id)
        with repository.database.connect() as db:
            (preview, _, _), _ = review(db, record, job_id, user["id"], strategy, offset_ms)
        return preview

    @router.post(root + "/{job_id}/apply", dependencies=client)
    def apply_alignment(track_id: str, job_id: str, body: Apply, user: writer):
        digest = lyric_digest([track_id, job_id, user["id"], body.model_dump()])
        with repository.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            record = lyrics.read(track_id)
            applied = db.execute(
                "SELECT applied_version FROM lyric_alignment_applications WHERE request_digest=?",
                (digest,),
            ).fetchone()
            if applied:
                return {"applied_version": applied[0]}
            if _base(record) != _base(body.model_dump()):
                raise HTTPException(409, "lyrics_version_conflict")
            (preview, text, bundle), revision = review(
                db, record, job_id, user["id"], body.strategy, body.offset_ms
            )
            if body.preview_digest != preview["preview_digest"]:
                raise HTTPException(409, "lyrics_preview_changed")
            previous = db.execute(
                "SELECT version,text,selected_candidate,portable_bundle FROM track_lyrics WHERE track_id=?",
                (track_id,),
            ).fetchone()
            version = body.version + 1
            write_lyrics(
                db,
                track_id=track_id,
                library_id=repository.library_id(connection=db),
                user_id=user["id"],
                source="alignment",
                source_ref=job_id,
                previous=previous,
                version=version,
                text=text,
                portable_bundle=json.dumps(bundle, ensure_ascii=False),
            )
            if revision:
                from wildstring.agent_lyrics_review import finish_alignment

                finish_alignment(
                    db,
                    repository,
                    user["id"],
                    **revision,
                    previous=previous,
                    version=version,
                    file_version=body.file_version,
                )
            db.execute(
                """INSERT INTO lyric_alignment_applications(request_digest,track_id,job_id,applied_version)
                   VALUES(?,?,?,?)""",
                (digest, track_id, None if job_id == "manual" else job_id, version),
            )
        refresh_music_track(repository, track_id)
        return {"applied_version": version}

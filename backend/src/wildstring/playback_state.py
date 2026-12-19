"""Explicit, versioned playback snapshots; reading never controls another device."""

import json
from datetime import datetime
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from wildstring.books.access import book_record
from wildstring.library.repository import now
from wildstring.podcast_access import require_episode

HANDOFF_MAX_AGE_SECONDS = 30 * 60


class PlaybackState(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    version: int = Field(ge=0, strict=True)
    device_id: str = Field(min_length=1, max_length=128)
    track_ids: list[str] = Field(max_length=10_000)
    index: int = Field(ge=0, strict=True)
    position_ms: int = Field(ge=0, le=86_400_000, strict=True)
    mode: Literal["sequential", "repeat_all", "repeat_one", "shuffle"] = "sequential"

    playback_state: Literal["unknown", "playing", "paused", "ended"] = "unknown"

    @model_validator(mode="after")
    def valid_queue(self):
        if any(not identity or len(identity) > 128 for identity in self.track_ids):
            raise ValueError("Invalid track ID")
        if (self.track_ids and self.index >= len(self.track_ids)) or (
            not self.track_ids and (self.index or self.position_ms)
        ):
            raise ValueError("Invalid queue position")
        if any(ord(character) < 32 for character in self.device_id):
            raise ValueError("Invalid device ID")
        return self


def handoff_details(playback_state, paused_at, *, has_tracks, at):
    eligible = False
    if playback_state == "paused" and paused_at and has_tracks:
        try:
            paused, current = datetime.fromisoformat(paused_at), datetime.fromisoformat(at)
            if paused.tzinfo is not None and current.tzinfo is not None:
                eligible = 0 <= (current - paused).total_seconds() <= HANDOFF_MAX_AGE_SECONDS
        except (ValueError, TypeError):
            # Malformed legacy timestamps allow manual restore, never a prompt.
            eligible = False
    return {
        "playback_state": playback_state,
        "paused_at": paused_at,
        "handoff_supported": True,
        "handoff_eligible": eligible,
    }


def available_tracks(repository, connection, identities):
    """Validate in chunks below SQLite's portable parameter limit."""
    found = {}
    unique = list(dict.fromkeys(identities))
    for offset in range(0, len(unique), 400):
        batch = unique[offset : offset + 400]
        rows = connection.execute(
            "SELECT id,duration_ms FROM tracks WHERE library_visible(library_id) AND status='available' "
            "AND id IN (SELECT value FROM json_each(?))",
            (json.dumps(batch),),
        ).fetchall()
        found.update({row["id"]: row["duration_ms"] for row in rows})
    return found


def notify_handoff(events, user_id, kind, version):
    # A version is local to a single resource. Clients re-read the authorized snapshot.
    events.publish(user_id, "playback.changed", {"kind": kind, "version": version})


def record_pause(db, user_id, kind, content_id, body, version, event, source=None):
    # One pointer per account. A newer checkpoint automatically invalidates it,
    # except for seeks or repeated pauses in the original session.
    if event not in ("pause", "paused", "seek"):
        # Only the first write invalidating a pause needs to wake the other devices.
        return (
            db.execute(
                "SELECT 1 FROM long_form_pauses WHERE user_id=? AND kind=? AND content_id=? AND version=?",
                (user_id, kind, content_id, version - 1),
            ).fetchone()
            is not None
        )
    updated = db.execute(
        """UPDATE long_form_pauses SET version=?, source=?
           WHERE user_id=? AND kind=? AND content_id=? AND device_id=? AND session_id=? AND version=?""",
        (version, source, user_id, kind, content_id, body.device_id, body.session_id, version - 1),
    )
    if not updated.rowcount and event != "seek":
        db.execute(
            """INSERT OR REPLACE INTO long_form_pauses
               (user_id,kind,content_id,device_id,session_id,version,paused_at,source)
               VALUES (?,?,?,?,?,?,?,?)""",
            (user_id, kind, content_id, body.device_id, body.session_id, version, now(), source),
        )
    return bool(updated.rowcount) or event != "seek"


def long_form_pause(db, user, music_pause):
    pause = db.execute("SELECT * FROM long_form_pauses WHERE user_id=?", (user["id"],)).fetchone()
    if not pause or (music_pause and music_pause >= pause["paused_at"]):
        return None
    if not handoff_details("paused", pause["paused_at"], has_tracks=True, at=now())[
        "handoff_eligible"
    ]:
        return None
    identity = pause["content_id"]
    podcast = pause["kind"] == "podcast"
    try:
        if podcast:
            require_episode(db, user["id"], identity)
        else:
            book = book_record(db, identity, user)
            if not book["has_audiobook"]:
                return None
    except HTTPException as error:
        if error.status_code == 404:
            return None
        raise
    if podcast:
        row = db.execute(
            """SELECT p.title,e.title AS subtitle,g.position_seconds*1000 AS position_ms,
                      NULL AS chapter_index,1.0 AS playback_rate
               FROM podcast_progress g JOIN podcast_episodes e ON e.id=g.episode_id
               JOIN podcasts p ON p.id=e.podcast_id
               WHERE g.user_id=:user_id AND g.episode_id=:content_id AND g.completed=0
                 AND g.version=:version AND g.session_id=:session_id AND g.device_id=:device_id""",
            dict(pause),
        ).fetchone()
    else:
        row = db.execute(
            """SELECT b.title,c.title AS subtitle,g.chapter_position_ms AS position_ms,
                      g.chapter_index,g.playback_rate
               FROM book_listening_progress g JOIN books b ON b.id=g.book_id
               JOIN book_audiobook_chapters c ON c.book_id=b.id AND c.chapter_index=g.chapter_index
               WHERE g.user_id=:user_id AND g.book_id=:content_id AND g.completed=0 AND c.hidden=0
                 AND g.version=:version AND g.session_id=:session_id AND g.device_id=:device_id""",
            dict(pause),
        ).fetchone()
    if row is None:
        return None
    return dict(row) | {
        key: pause[key]
        for key in ("kind", "content_id", "device_id", "version", "paused_at", "source")
    }


def get_state(repository, user):
    initial = {
        "version": 0,
        "device_id": "",
        "track_ids": [],
        "index": 0,
        "position_ms": 0,
        "mode": "sequential",
        "updated_at": None,
    } | handoff_details("unknown", None, has_tracks=False, at=now())
    with repository.database.connect() as connection:
        row = connection.execute(
            "SELECT * FROM playback_states WHERE user_id=?",
            (repository.database.user_id,),
        ).fetchone()
        if not row:
            long_form = long_form_pause(connection, user, None)
            return initial | ({"long_form": long_form} if long_form else {})
        identities = json.loads(row["track_ids"])
        available = available_tracks(repository, connection, identities)
        # An unusable music queue cannot supersede a playable episode or chapter.
        music = handoff_details(
            row["playback_state"], row["paused_at"], has_tracks=bool(available), at=now()
        )
        long_form = long_form_pause(
            connection, user, row["paused_at"] if music["handoff_eligible"] else None
        )
        if long_form:
            music.update(handoff_eligible=False, long_form=long_form)
    # A rescan or deletion may invalidate a saved queue. Keep the same playing song if possible.
    original_index = row["position_index"]
    filtered = [identity for identity in identities if identity in available]
    before = sum(identity in available for identity in identities[:original_index])
    index = min(before, max(0, len(filtered) - 1))
    same = bool(identities and identities[original_index] in available)
    return {
        "version": row["version"],
        "device_id": row["device_id"],
        "track_ids": filtered,
        "index": index,
        "position_ms": min(row["position_ms"], available.get(filtered[index], 0))
        if same and filtered
        else 0,
        "mode": row["mode"],
        "updated_at": row["updated_at"],
        **music,
    }


def put_state(repository, body, *, events=None):
    updated_at = now()
    with repository.database.connect(write=True) as connection:
        connection.execute("BEGIN IMMEDIATE")
        row = connection.execute(
            "SELECT * FROM playback_states WHERE user_id=?",
            (repository.database.user_id,),
        ).fetchone()
        version = row["version"] if row else 0
        if body.version != version:
            raise HTTPException(409, "playback_version_conflict")
        available = available_tracks(repository, connection, body.track_ids)
        if any(identity not in available for identity in body.track_ids):
            raise HTTPException(422, "playback_track_unavailable")
        if body.track_ids and body.position_ms > available[body.track_ids[body.index]]:
            raise HTTPException(422, "playback_position_invalid")
        paused_at = None
        if body.playback_state == "paused":
            same_pause = (
                row is not None
                and row["device_id"] == body.device_id
                and row["playback_state"] == "paused"
                and row["paused_at"]
            )
            paused_at = row["paused_at"] if same_pause else updated_at
        connection.execute(
            """INSERT INTO playback_states
            (user_id,version,device_id,track_ids,position_index,position_ms,mode,
             updated_at,playback_state,paused_at) VALUES (?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,
            device_id=excluded.device_id,track_ids=excluded.track_ids,
            position_index=excluded.position_index,position_ms=excluded.position_ms,
            mode=excluded.mode,updated_at=excluded.updated_at,
            playback_state=excluded.playback_state,paused_at=excluded.paused_at""",
            (
                repository.database.user_id,
                version + 1,
                body.device_id,
                json.dumps(body.track_ids),
                body.index,
                body.position_ms,
                body.mode,
                updated_at,
                body.playback_state,
                paused_at,
            ),
        )
    if events and (paused_at or (row and row["paused_at"])):
        notify_handoff(events, repository.database.user_id, "music", version + 1)
    return (
        body.model_dump()
        | {"version": body.version + 1, "updated_at": updated_at}
        | handoff_details(
            body.playback_state, paused_at, has_tracks=bool(body.track_ids), at=updated_at
        )
    )

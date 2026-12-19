"""Durable episode bookmarks, independent of the live music queue.

A new listening session compares the revision it observed. Subsequent checkpoints
are ordered within that session; retrying an old session cannot acquire ownership.
"""

from typing import Literal
from uuid import uuid4

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field

from wildstring.library.repository import now
from wildstring.playback_state import notify_handoff, record_pause
from wildstring.podcast_access import admit, require_episode

# Five percent of the episode, never less than 30 seconds and never more than
# 2 minutes. Stopping inside this tail counts as listened. A shorter episode
# still finishes only on a real end event.
_TAIL_FLOOR_SECONDS = 30
_TAIL_CAP_SECONDS = 120


def completion_tail_seconds(duration: int) -> int:
    if duration <= 0:
        return 0
    return max(_TAIL_FLOOR_SECONDS, min(_TAIL_CAP_SECONDS, duration * 5 // 100))


def stopped_in_completion_tail(position: int, duration: int) -> bool:
    tail = completion_tail_seconds(duration)
    return bool(tail) and duration > tail and duration - position <= tail


SCHEMA = """
BEGIN IMMEDIATE;
ALTER TABLE podcast_progress ADD COLUMN version INTEGER NOT NULL DEFAULT 0;
ALTER TABLE podcast_progress ADD COLUMN session_id TEXT NOT NULL DEFAULT '';
ALTER TABLE podcast_progress ADD COLUMN device_id TEXT NOT NULL DEFAULT '';
ALTER TABLE podcast_progress ADD COLUMN sequence INTEGER NOT NULL DEFAULT 0;
PRAGMA user_version = 34;
COMMIT;
"""


class ProgressWrite(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    session_id: str = Field(min_length=16, max_length=128)
    device_id: str = Field(min_length=1, max_length=128)
    base_version: int = Field(ge=0, strict=True)
    sequence: int = Field(ge=1, strict=True)
    position_seconds: int = Field(ge=0, le=31_536_000, strict=True)
    duration_seconds: int = Field(ge=0, le=31_536_000, strict=True)
    event: Literal["play", "progress", "pause", "seek", "stop", "ended"]
    intent: Literal["resume", "restart"] | None = None


class ProgressState(BaseModel):
    episode_id: str
    version: int = 0
    session_id: str = ""
    device_id: str = ""
    sequence: int = 0
    position_seconds: int = 0
    duration_seconds: int = 0
    completed: bool = False
    updated_at: str | None = None


def _read_state(connection, user_id, episode_id):
    row = connection.execute(
        "SELECT * FROM podcast_progress WHERE user_id=? AND episode_id=?", (user_id, episode_id)
    ).fetchone()
    if row is None:
        return ProgressState(episode_id=episode_id)
    return ProgressState(**dict(row), updated_at=row["last_listened_at"])


def get_progress(database, user_id, episode_id):
    with database.connect() as connection:
        require_episode(connection, user_id, episode_id)
        return _read_state(connection, user_id, episode_id)


def save_progress(manager, user_id, episode_id, body: ProgressWrite, source=None, *, events=None):
    with manager.database.connect(write=True) as connection:
        connection.execute("BEGIN IMMEDIATE")
        podcast_id = require_episode(connection, user_id, episode_id)
        current = _read_state(connection, user_id, episode_id)
        admit(connection, user_id, podcast_id)
        result = _write_progress(connection, user_id, episode_id, current, body)
        changed = result.version != current.version and record_pause(
            connection,
            user_id,
            "podcast",
            episode_id,
            body,
            result.version,
            body.event if source in ("queue", "show") and not result.completed else None,
            source,
        )
    if changed and events:
        notify_handoff(events, user_id, "podcast", result.version)
    if current.completed != result.completed:
        manager.auto_downloads.reconcile(user_id, podcast_id)
    return result


def _write_progress(connection, user_id, episode_id, current, body: ProgressWrite):
    same_session = current.session_id == body.session_id and current.device_id == body.device_id
    if not same_session and body.base_version != current.version:
        raise HTTPException(
            409, {"code": "podcast_progress_conflict", "current": current.model_dump()}
        )
    if same_session and body.sequence <= current.sequence:
        return current
    # Position is intentionally not monotonic: a newer seek can rewind.
    duration = body.duration_seconds or current.duration_seconds
    position = min(body.position_seconds, duration) if duration else body.position_seconds
    finished_at_end = body.event == "ended" and (not duration or position >= duration - 2)
    finished_in_tail = body.event in ("pause", "stop", "ended") and stopped_in_completion_tail(
        position, duration
    )
    completed = finished_at_end or finished_in_tail
    if same_session and current.completed and body.event in ("pause", "stop", "progress"):
        completed = completed or position == current.position_seconds
    if body.intent == "resume" and current.completed:
        completed = True
    connection.execute(
        """INSERT INTO podcast_progress
        (user_id,episode_id,position_seconds,duration_seconds,completed,last_listened_at,
         version,session_id,device_id,sequence) VALUES (?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(user_id,episode_id) DO UPDATE SET
          position_seconds=excluded.position_seconds,duration_seconds=excluded.duration_seconds,
          completed=excluded.completed,last_listened_at=excluded.last_listened_at,
          version=excluded.version,session_id=excluded.session_id,
          device_id=excluded.device_id,sequence=excluded.sequence""",
        (
            user_id,
            episode_id,
            position,
            duration,
            int(completed),
            now(),
            current.version + 1,
            body.session_id,
            body.device_id,
            body.sequence,
        ),
    )
    return _read_state(connection, user_id, episode_id)


def mark_episodes(connection, user_id, rows, versions, device_id, completed):
    changed = []
    conflicts = {}
    for row in rows:
        identity = row["id"]
        current = _read_state(connection, user_id, identity)
        if current.completed == completed:
            continue
        if versions.get(identity) != current.version:
            conflicts[identity] = current.version
            continue
        duration = max(1, row["duration_seconds"] or current.duration_seconds)
        body = ProgressWrite(
            session_id=uuid4().hex,
            device_id=device_id,
            base_version=current.version,
            sequence=1,
            position_seconds=duration if completed else 0,
            duration_seconds=duration,
            event="ended" if completed else "stop",
            intent="resume" if completed else "restart",
        )
        changed.append(_write_progress(connection, user_id, identity, current, body))
    return changed, conflicts

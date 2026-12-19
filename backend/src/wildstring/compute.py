"""Shared compute scheduling. Audio and draft access remain scoped to the original request."""

import json
from datetime import UTC, datetime, timedelta
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field

from wildstring.books import transcripts
from wildstring.books.access import book_record
from wildstring.library.scope import visible_libraries
from wildstring.permissions import require_scope, scopes_for
from wildstring.podcast_access import catalog_manager, require_episode, require_programme

PROTOCOL_VERSION = 1
WORKER_ONLINE_WINDOW_SEC = 120


class Schedule(BaseModel):
    model_config = ConfigDict(extra="forbid")
    mode: Literal["after_episode", "after_chunk", "dedicated"] = "after_episode"
    worker_id: str | None = None


class Reschedule(Schedule):
    version: int = Field(ge=1)


def _track(db, track_id):
    row = db.execute(
        "SELECT library_id,size_bytes,mtime_ns FROM tracks WHERE id=? AND library_visible(library_id)",
        (track_id,),
    ).fetchone()
    if not row:
        raise HTTPException(404, "track_not_found")
    return dict(row)


def _workers(db, library_id):
    cutoff = (datetime.now(UTC) - timedelta(seconds=WORKER_ONLINE_WINDOW_SEC)).isoformat()
    return [
        dict(row) | {"online": bool(row["online"]), "after_chunk": bool(row["after_chunk"])}
        for row in db.execute(
            """SELECT w.id,w.name,w.last_seen_at>=? AS online,
               json_extract(w.capabilities_json,'$.after_chunk') AS after_chunk
               FROM transcription_workers w JOIN worker_libraries g ON g.worker_id=w.id
               JOIN users u ON u.id=w.owner_user_id
               WHERE g.library_id=? AND w.revoked_at IS NULL AND w.protocol_version=?
               AND u.enabled=1 AND u.profile='owner'
               AND EXISTS (SELECT 1 FROM json_each(w.capabilities_json,'$.job_types')
                           WHERE value='lyrics_align') ORDER BY w.name""",
            (cutoff, library_id, PROTOCOL_VERSION),
        )
    ]


def _target(db, track, schedule):
    workers = _workers(db, track["library_id"])
    if schedule.mode == "dedicated":
        if not any(w["id"] == schedule.worker_id for w in workers):
            raise HTTPException(409, "worker_unavailable")
        return schedule.worker_id
    if not workers:
        raise HTTPException(409, "lyrics_worker_required")
    if schedule.mode == "after_chunk" and not any(w["after_chunk"] for w in workers):
        raise HTTPException(409, "after_chunk_unavailable")
    return None


def enqueue_lyrics(db, track_id, user_id, schedule, payload):
    track = _track(db, track_id)
    target = _target(db, track, schedule)
    job_id = uuid4().hex
    now = datetime.now(UTC).isoformat()
    inserted = db.execute(
        """INSERT INTO compute_jobs
        (id,track_id,requested_by_user_id,job_type,mode,target_worker,
         audio_fetch_mode,extra_options_json,created_at,updated_at)
        VALUES (?,?,?,'lyrics_align',?,?,'nas_only',?,?,?)
        ON CONFLICT(track_id) WHERE status IN ('queued','running') DO NOTHING""",
        (
            job_id,
            track_id,
            user_id,
            schedule.mode,
            target,
            json.dumps(payload | {"audio": track}, ensure_ascii=False),
            now,
            now,
        ),
    )
    if not inserted.rowcount:
        raise HTTPException(409, "lyrics_job_active")
    return job_id


def lyric_job(db, track_id, job_id, user_id):
    row = db.execute(
        """SELECT status,extra_options_json,result_json FROM compute_jobs
           WHERE id=? AND track_id=? AND requested_by_user_id=?""",
        (job_id, track_id, user_id),
    ).fetchone()
    if not row:
        raise HTTPException(404, "job_not_found")
    return {
        "status": row["status"],
        "payload": json.loads(row["extra_options_json"]),
        "result": json.loads(row["result_json"]) if row["result_json"] else None,
    }


def authorized_audio(db, job, worker_id):
    """Verify the original requester, grant and audio snapshot at each worker boundary."""
    from wildstring.library.repository import TRACK_SOURCE

    uid = job["requested_by_user_id"]
    actor = db.execute("SELECT profile FROM users WHERE id=? AND enabled=1", (uid,)).fetchone()
    source = db.execute(TRACK_SOURCE + " WHERE t.id=?", (job["track_id"],)).fetchone()
    if (
        not actor
        or "lyrics:write" not in scopes_for(actor)
        or not source
        or source["library_id"] not in visible_libraries(db, uid)
    ):
        raise HTTPException(403, "lyrics_access_revoked")
    if not db.execute(
        "SELECT 1 FROM worker_libraries WHERE worker_id=? AND library_id=?",
        (worker_id, source["library_id"]),
    ).fetchone():
        raise HTTPException(403, "worker_not_authorized")
    audio = json.loads(job["extra_options_json"])["audio"]
    if source["status"] != "available" or any(source[k] != v for k, v in audio.items()):
        raise HTTPException(409, "track_changed")
    return dict(source)


def next_job(db, worker_id, caps, now):
    """One ordered queue, including restricted claims for prefetch and safe interruption."""
    rows = db.execute(
        """SELECT j.* FROM compute_jobs j LEFT JOIN compute_batches b ON b.id=j.batch_id
           LEFT JOIN tracks t ON t.id=j.track_id
           WHERE j.status='queued' AND COALESCE(b.paused,0)=0
           AND (j.retry_at IS NULL OR j.retry_at<=:now)
           AND CASE WHEN j.book_id IS NOT NULL THEN 'audiobook' ELSE j.job_type END
               IN (SELECT value FROM json_each(:types))
           AND (:prefetch=0 OR (j.job_type='transcribe' AND
                (j.book_id IS NOT NULL OR j.batch_id IS NOT NULL)))
           AND (:priority=0 OR j.mode='after_chunk')
           AND (j.mode!='after_chunk' OR :can_switch)
           AND (j.mode!='dedicated' OR j.target_worker=:worker)
           AND (j.book_id IS NULL OR EXISTS (
                SELECT 1 FROM worker_book_libraries g JOIN books bk ON bk.library_id=g.library_id
                WHERE g.worker_id=:worker AND bk.id=j.book_id))
           AND (j.track_id IS NULL OR EXISTS (SELECT 1 FROM worker_libraries g
                WHERE g.worker_id=:worker AND g.library_id=t.library_id))
           ORDER BY (j.batch_id IS NOT NULL),j.created_at,j.rowid""",
        {
            "types": json.dumps(caps["job_types"]),
            "worker": worker_id,
            "now": now,
            "prefetch": caps.get("prefetch_only") is True,
            "priority": caps.get("priority_only") is True,
            "can_switch": caps.get("after_chunk") is True,
        },
    )
    for job in rows:
        if job["track_id"] or job["book_id"]:
            try:
                if job["book_id"]:
                    transcripts.authorized_audio(db, job, worker_id)
                else:
                    authorized_audio(db, job, worker_id)
            except HTTPException as error:
                db.execute(
                    """UPDATE compute_jobs SET status='failed',stage='failed',retryable=0,
                           error_code=?,completed_at=?,updated_at=? WHERE id=?""",
                    (error.detail, now, now, job["id"]),
                )
                continue
        return job
    return None


def _job(db, job_id, user):
    row = db.execute(
        """SELECT id,version,status,job_type,worker_name,stage,progress_chunk,total_chunks,
        elapsed_sec,error_code,retryable,created_at,started_at,completed_at,track_id,episode_id,book_id,chapter_index,
        batch_id,target_worker,switch_chunk,requested_by_user_id,mode,retry_at,lease_expires_at,
        json_extract(metrics_json,'$.stage_seconds') AS stage_seconds
        FROM compute_jobs WHERE id=?""",
        (job_id,),
    ).fetchone()
    if not row:
        raise HTTPException(404, "job_not_found")
    if row["book_id"]:
        book_record(db, row["book_id"], user)
        require_scope(user, "books:write")
    elif row["episode_id"]:
        require_episode(db, user["id"], row["episode_id"])
        if not catalog_manager(db, user["id"]):
            raise HTTPException(403, "transcription_forbidden")
    else:
        require_scope(user, "lyrics:write")
        if row["requested_by_user_id"] != user["id"]:
            raise HTTPException(404, "job_not_found")
        _track(db, row["track_id"])
    return row


def _status(db, row):
    result = {
        key: row[key]
        for key in (
            "id",
            "version",
            "status",
            "job_type",
            "worker_name",
            "stage",
            "progress_chunk",
            "total_chunks",
            "elapsed_sec",
            "error_code",
            "retryable",
            "created_at",
            "started_at",
            "completed_at",
            "track_id",
            "episode_id",
            "book_id",
            "chapter_index",
            "batch_id",
            "target_worker",
            "switch_chunk",
        )
    }
    mode = row["mode"] if row["track_id"] else None
    estimate = None
    reason = None
    if row["status"] == "queued":
        reason = "queued"
        if row["retry_at"] and row["retry_at"] > datetime.now(UTC).isoformat():
            reason = "retry_backoff"
        elif row["track_id"]:
            workers = _workers(db, _track(db, row["track_id"])["library_id"])
            online = [
                w["id"]
                for w in workers
                if w["online"]
                and (not row["target_worker"] or w["id"] == row["target_worker"])
                and (mode != "after_chunk" or w["after_chunk"])
            ]
            if not online:
                reason = "worker_offline"
            else:
                active = db.execute(
                    """SELECT worker_id,stage,started_at,progress_chunk,total_chunks,chunk_finished_at
                    FROM compute_jobs WHERE status='running' AND episode_id IS NOT NULL
                    AND prefetched=0 AND worker_id IN (SELECT value FROM json_each(?))""",
                    (json.dumps(online),),
                ).fetchall()
                if len({item["worker_id"] for item in active}) == len(online):
                    reason = "after_chunk" if mode == "after_chunk" else "after_episode"
                    # Only project from completed chunks. Heartbeats between boundaries do not move the estimate.
                    for item in active:
                        done, total = item["progress_chunk"], item["total_chunks"]
                        if (
                            item["stage"] != "transcribing"
                            or not 2 <= done < total
                            or not item["chunk_finished_at"]
                        ):
                            continue
                        end = datetime.fromisoformat(item["chunk_finished_at"])
                        average = (end - datetime.fromisoformat(item["started_at"])) / done
                        due = end + average * (1 if mode == "after_chunk" else total - done)
                        if due > datetime.now(UTC) and (
                            estimate is None or due.isoformat() < estimate
                        ):
                            estimate = due.isoformat()
        elif (
            row["batch_id"]
            and db.execute(
                "SELECT paused FROM compute_batches WHERE id=?", (row["batch_id"],)
            ).fetchone()[0]
        ):
            reason = "paused"
    result.update(
        requested_mode=mode,
        effective_mode=mode,
        waiting_reason=reason,
        estimated_start_at=row["retry_at"] if reason == "retry_backoff" else estimate,
        stage_seconds=json.loads(row["stage_seconds"] or "{}"),
    )
    return result


class BatchAction(BaseModel):
    action: Literal["pause", "resume", "cancel_waiting", "retry_failed"]


def _batch(db, batch_id, user):
    batch = db.execute("SELECT * FROM compute_batches WHERE id=?", (batch_id,)).fetchone()
    if not batch:
        raise HTTPException(404, "batch_not_found")
    require_programme(db, user["id"], batch["podcast_id"])
    if not catalog_manager(db, user["id"]):
        raise HTTPException(403, "transcription_forbidden")
    return batch


def _summary(db, batch):
    counts = dict.fromkeys(("queued", "running", "failed", "completed", "cancelled"), 0)
    remaining = unknown = elapsed = 0
    for row in db.execute(
        """SELECT j.status,COUNT(*) AS n,SUM(e.duration_seconds) AS seconds,
        SUM((julianday(j.completed_at)-julianday(j.started_at))*86400) AS elapsed,
        SUM(COALESCE(e.duration_seconds,0)=0) AS unknown FROM compute_jobs j
        JOIN podcast_episodes e ON e.id=j.episode_id WHERE j.batch_id=? GROUP BY j.status""",
        (batch["id"],),
    ):
        counts[row["status"]] = row["n"]
        if row["status"] == "completed":
            elapsed = row["elapsed"] or 0
        if row["status"] in ("queued", "running"):
            remaining += row["seconds"] or 0
            unknown += row["unknown"]
    stats = db.execute(
        """SELECT COUNT(*),SUM(audio),SUM(elapsed) FROM (
        SELECT e.duration_seconds AS audio,(julianday(j.completed_at)-julianday(j.started_at))*86400 AS elapsed
        FROM compute_jobs j JOIN podcast_episodes e ON e.id=j.episode_id
        WHERE j.batch_id=? AND j.status='completed' AND e.duration_seconds>0 AND j.completed_at>j.started_at
        ORDER BY j.completed_at DESC LIMIT 20)""",
        (batch["id"],),
    ).fetchone()
    eta = (
        round(remaining * stats[2] / stats[1])
        if remaining and not unknown and stats[0] >= 3 and not batch["paused"]
        else None
    )
    return (
        dict(batch)
        | counts
        | {
            "total": sum(counts.values()) + batch["skipped"],
            "paused": bool(batch["paused"]),
            "remaining_seconds": remaining,
            "unknown": unknown,
            "eta_seconds": eta,
            "compute_seconds": round(elapsed),
        }
    )


def router(service, auth):
    api = APIRouter(prefix="/api/v1/compute", tags=["compute"])
    client = [Depends(auth.require_client)]
    connect = service.database.connect
    session = Annotated[dict, Depends(auth.require_session)]

    @api.get("/workers", dependencies=[Depends(auth.require_permission("lyrics:write"))])
    def workers(track_id: str):
        with connect() as db:
            return {"workers": _workers(db, _track(db, track_id)["library_id"])}

    @api.get("/jobs/{job_id}")
    def get_job(job_id: str, user: session):
        now = datetime.now(UTC).isoformat()
        with connect() as db:
            row = _job(db, job_id, user)
            if (
                row["status"] != "running"
                or not row["lease_expires_at"]
                or row["lease_expires_at"] >= now
            ):
                return _status(db, row)
        # The last worker may be offline. The requester must still be able to reschedule.
        with connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            service._reclaim_expired_leases(db, now, job_id=job_id)
            return _status(db, _job(db, job_id, user))

    @api.patch("/jobs/{job_id}/schedule", dependencies=client)
    def reschedule(job_id: str, body: Reschedule, user: session):
        with connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            job = _job(db, job_id, user)
            if job["status"] != "queued" or job["version"] != body.version or not job["track_id"]:
                raise HTTPException(409, "job_changed")
            target = _target(db, _track(db, job["track_id"]), body)
            db.execute(
                "UPDATE compute_jobs SET version=version+1,mode=?,target_worker=?,updated_at=? WHERE id=?",
                (body.mode, target, datetime.now(UTC).isoformat(), job_id),
            )
            return _status(db, _job(db, job_id, user))

    @api.post("/jobs/{job_id}/cancel", dependencies=client)
    def cancel(job_id: str, user: session):
        with connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            job = _job(db, job_id, user)
            if job["status"] not in ("queued", "running"):
                raise HTTPException(409, "job_changed")
            now = datetime.now(UTC).isoformat()
            db.execute(
                """UPDATE compute_jobs SET status='cancelled',stage='cancelled',version=version+1,
                       updated_at=?,completed_at=?,lease_expires_at=NULL WHERE id=?""",
                (now, now, job_id),
            )
            result = _status(db, _job(db, job_id, user))
        service._emit_job_event(job["episode_id"], result)
        return result

    @api.get("/batches")
    def list_batches(podcast_id: str, user: session):
        with connect() as db:
            require_programme(db, user["id"], podcast_id)
            if not catalog_manager(db, user["id"]):
                raise HTTPException(403, "transcription_forbidden")
            return {
                "batches": [
                    _summary(db, b)
                    for b in db.execute(
                        """SELECT * FROM compute_batches
                WHERE podcast_id=? ORDER BY created_at DESC LIMIT 20""",
                        (podcast_id,),
                    )
                ]
            }

    @api.get("/batches/{batch_id}")
    def get_batch(batch_id: str, user: session, offset: int = 0):
        with connect() as db:
            summary = _summary(db, _batch(db, batch_id, user))
            rows = db.execute(
                """SELECT j.id,j.episode_id,e.title,j.status,j.stage,j.progress_chunk,j.total_chunks,
                j.worker_name,j.error_code,j.started_at,j.completed_at,j.prefetched FROM compute_jobs j
                JOIN podcast_episodes e ON e.id=j.episode_id WHERE j.batch_id=?
                ORDER BY j.status='running' DESC,j.status='failed' DESC,j.rowid LIMIT 50 OFFSET ?""",
                (batch_id, offset),
            )
            return summary | {"jobs": [dict(r) for r in rows]}

    @api.post("/batches/{batch_id}/actions", dependencies=client)
    def act(batch_id: str, body: BatchAction, user: session):
        with connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            _batch(db, batch_id, user)
            now = datetime.now(UTC).isoformat()
            if body.action in ("pause", "resume"):
                db.execute(
                    "UPDATE compute_batches SET paused=? WHERE id=?",
                    (body.action == "pause", batch_id),
                )
            elif body.action == "cancel_waiting":
                db.execute(
                    """UPDATE compute_jobs SET status='cancelled',stage='cancelled',
                    completed_at=?,updated_at=?,version=version+1 WHERE batch_id=? AND status='queued'""",
                    (now, now, batch_id),
                )
            else:
                db.execute(
                    """UPDATE compute_jobs AS j SET status='queued',stage='queued',attempt_count=0,
                    error_code=NULL,error_detail=NULL,worker_id=NULL,worker_name=NULL,progress_chunk=0,total_chunks=0,
                    started_at=NULL,completed_at=NULL,retry_at=NULL,updated_at=?,version=version+1
                    WHERE batch_id=? AND status='failed' AND NOT EXISTS (SELECT 1 FROM compute_jobs newer
                    WHERE newer.episode_id=j.episode_id AND newer.rowid>j.rowid)""",
                    (now, batch_id),
                )
            return _summary(db, _batch(db, batch_id, user))

    return api

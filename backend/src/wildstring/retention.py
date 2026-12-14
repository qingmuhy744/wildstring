"""Instance-wide history retention for the owner and the hourly worker."""

import json
import os
import re
import sqlite3
import stat
import threading
import time
from contextlib import suppress

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict

from wildstring.agent_revert import MCP_REVERT_WINDOW
from wildstring.library.artwork_references import ARTWORK_GRACE_SECONDS, referenced_artwork
from wildstring.library.edit_history import DEFAULT_RETENTION_DAYS, MAX_VERSIONS_PER_OBJECT
from wildstring.provider_tasks import RETENTION_DAYS as PROVIDER_DAYS

_LOCK = threading.Lock()
_DAY = 86400


class CleanupRequest(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    preview: bool


def _ids(db, query, *params):
    return [row[0] for row in db.execute(query, params)]


def _expired_runs(db, cutoff):
    # Import rows have no library_id. A linked run follows its parent job, and
    # standalone CLI imports share one history. A track's seen_run is a real FK.
    rows = db.execute(
        """WITH finished(kind,id,library_id,stamp) AS (
             SELECT 'admin_jobs',id,library_id,julianday(coalesce(finished_at,started_at,created_at)) FROM admin_jobs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted','cancelled')
             UNION ALL
             SELECT 'import_runs',id,NULL,julianday(coalesce(finished_at,started_at)) FROM import_runs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted')
               AND id NOT IN (SELECT import_id FROM admin_jobs WHERE import_id IS NOT NULL)
             UNION ALL
             SELECT 'scan_runs',id,library_id,julianday(coalesce(finished_at,started_at)) FROM scan_runs
             WHERE status IN ('completed','completed_with_errors','failed','interrupted')
             UNION ALL
             SELECT 'book_scan_jobs',id,library_id,julianday(coalesce(finished_at,started_at),'unixepoch') FROM book_scan_jobs
             WHERE status IN ('completed','completed_with_errors','failed','cancelled')
             UNION ALL
             SELECT 'agent_tasks',id,library_id,julianday(updated_at) FROM agent_tasks
             WHERE status IN ('succeeded','partial','failed','cancelled')
           ), ranked AS (
             SELECT *,row_number() OVER (
               PARTITION BY kind,library_id ORDER BY stamp DESC,id DESC
             ) AS position FROM finished
           ), expired AS (
             SELECT kind,id FROM ranked WHERE position>20 OR stamp<julianday(?,'unixepoch')
           )
           SELECT kind,id FROM expired
           WHERE (kind<>'scan_runs' OR (
             id NOT IN (SELECT seen_run FROM tracks)
             AND id NOT IN (SELECT scan_id FROM admin_jobs
                           WHERE scan_id IS NOT NULL AND status IN ('queued','running'))))
             -- The latest completed scan is part of the book rule preview digest.
             AND (kind<>'book_scan_jobs' OR id NOT IN (
               SELECT first_value(id) OVER (PARTITION BY library_id ORDER BY finished_at DESC,id DESC)
               FROM book_scan_jobs WHERE status='completed' AND library_id IN (
                 SELECT library_id FROM agent_drafts
                 WHERE kind='book_rule' AND status IN ('pending','approved','preview')
               )
             ))
           UNION ALL
           SELECT 'import_runs',i.id FROM import_runs i JOIN admin_jobs j ON i.id=j.import_id
           WHERE i.status IN ('completed','completed_with_errors','failed','interrupted')
             AND j.id IN (SELECT id FROM expired WHERE kind='admin_jobs')""",
        (cutoff,),
    )
    # scan_errors must be removed before their parent runs.
    runs = {"scan_errors": []}
    for table, identity in rows:
        runs.setdefault(table, []).append(identity)
    runs["scan_errors"] = _ids(
        db,
        "SELECT id FROM scan_errors WHERE run_id IN (SELECT value FROM json_each(?))",
        json.dumps(runs.get("scan_runs", [])),
    )
    return runs


def _expired_inbox(db, now):
    notices = _ids(
        db,
        """SELECT n.id FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
           LEFT JOIN agent_drafts d ON d.id=e.draft_id
           LEFT JOIN agent_tasks t ON t.id=e.task_id
           WHERE (d.id IS NULL OR d.status IN ('applied','rejected','reverted'))
             AND (t.id IS NULL OR t.status IN ('succeeded','partial','failed','cancelled'))
             AND CASE WHEN n.read_at IS NULL THEN unixepoch(n.created_at)<?
                      ELSE unixepoch(n.read_at)<? END""",
        now - 90 * _DAY,
        now - 30 * _DAY,
    )
    deliveries = _ids(
        db,
        """SELECT d.id FROM agent_deliveries d JOIN agent_events e ON e.id=d.event_id
           LEFT JOIN agent_notifications n ON n.event_id=e.id
           WHERE d.status IN ('sent','failed','unknown','cancelled')
             AND (n.id IN (SELECT value FROM json_each(?))
                  OR (n.id IS NULL AND unixepoch(e.created_at)<?))""",
        json.dumps(notices),
        now - 90 * _DAY,
    )
    events = _ids(
        db,
        """SELECT id FROM agent_events WHERE id NOT IN (
             SELECT event_id FROM agent_notifications WHERE id NOT IN (SELECT value FROM json_each(?))
             UNION ALL
             SELECT event_id FROM agent_deliveries WHERE id NOT IN (SELECT value FROM json_each(?))
           )""",
        json.dumps(notices),
        json.dumps(deliveries),
    )
    return {"agent_notifications": notices, "agent_deliveries": deliveries, "agent_events": events}


def _expire_cursors(db, rows):
    # Preserve a new high watermark even for an empty inbox. Existing clients
    # must reload to drop cached items deleted by retention.
    drafts, notices = rows["agent_drafts"], rows["agent_notifications"]
    tasks = rows.get("agent_tasks", []) + rows.get("admin_jobs", [])
    if not (notices or drafts or tasks):
        return
    # Removing a scoped parent also hides its notification until the latter
    # expires: the inbox can no longer verify access to the former library.
    users = db.execute(
        """SELECT DISTINCT n.user_id FROM agent_notifications n JOIN agent_events e ON e.id=n.event_id
           WHERE n.id IN (SELECT value FROM json_each(?))
              OR e.draft_id IN (SELECT value FROM json_each(?))
              OR e.task_id IN (SELECT value FROM json_each(?))""",
        (json.dumps(notices), json.dumps(drafts), json.dumps(tasks)),
    ).fetchall()
    db.execute(
        "DELETE FROM agent_notification_changes WHERE notification_id IN (SELECT value FROM json_each(?))",
        (json.dumps(notices),),
    )
    for (user_id,) in users:
        db.execute(
            "DELETE FROM agent_notification_changes WHERE user_id=? AND notification_id GLOB 'retention*'",
            (user_id,),
        )
        boundary = db.execute(
            "INSERT INTO agent_notification_changes(notification_id,user_id) VALUES ('retention',?)",
            (user_id,),
        ).lastrowid
        db.execute(
            """INSERT INTO agent_inbox_state(user_id,expired_through) VALUES (?,?)
               ON CONFLICT(user_id) DO UPDATE SET expired_through=excluded.expired_through""",
            (user_id, boundary),
        )


def _expired_rows(db, now):
    drafts = _ids(
        db,
        """WITH expired AS (
             SELECT id FROM agent_drafts
             WHERE (status IN ('rejected','reverted') AND unixepoch(coalesce(reverted_at,updated_at))<?)
                OR (status='applied' AND unixepoch(updated_at)<?
                    AND unixepoch(coalesce(json_extract(revert_values,'$.applied_at'),updated_at))<?)
           )
           SELECT id FROM expired WHERE id NOT IN (
             SELECT json_extract(payload,'$.cover_draft_id') FROM agent_drafts
             WHERE kind='metadata_batch' AND status='applied' AND id NOT IN (SELECT id FROM expired)
               AND json_extract(payload,'$.cover_draft_id') IS NOT NULL
           )""",
        now - 30 * _DAY,
        now - 90 * _DAY,
        now - MCP_REVERT_WINDOW.total_seconds(),
    )
    audits = _ids(
        db,
        """SELECT id FROM agent_audit WHERE unixepoch(created_at)<?
           OR draft_id IN (SELECT value FROM json_each(?))""",
        now - 180 * _DAY,
        json.dumps(drafts),
    )
    batches = _ids(
        db,
        """WITH ranked AS (
             SELECT id,updated_at,row_number() OVER (
               PARTITION BY library_id ORDER BY updated_at DESC,id DESC
             ) AS position FROM lyric_scan_batches WHERE status IN ('completed','cancelled','failed')
           )
           SELECT id FROM ranked WHERE (position>10 OR updated_at<?)
             AND id NOT IN (SELECT batch_id FROM lyric_scan_items WHERE status IN ('queued','running'))
             AND id NOT IN (
               SELECT json_extract(payload,'$.scan_id') FROM agent_drafts
               WHERE kind='lyrics_batch' AND status IN ('pending','approved','preview')
                 AND json_extract(payload,'$.scan_id') IS NOT NULL
             )""",
        now - 30 * _DAY,
    )
    jobs = _ids(
        db,
        """WITH draft_refs AS (
             SELECT j.value FROM agent_drafts d,json_tree(d.payload) j
             WHERE d.status IN ('pending','approved','preview')
               AND d.kind IN ('metadata','metadata_batch','cover')
               AND j.key IN ('suggestion_id','source_suggestion_id')
           )
           SELECT id FROM provider_jobs
           WHERE status IN ('completed','failed','no_match','stale','cancelled') AND updated_at<?
             AND id NOT IN (
               SELECT s.job_id FROM metadata_suggestions s LEFT JOIN track_metadata m ON m.track_id=s.track_id
               WHERE (s.status='pending' AND s.metadata_version=m.version
                      AND (s.fields<>'{}' OR s.cover_url IS NOT NULL))
                  OR s.id IN (SELECT value FROM draft_refs)
             )
             AND id NOT IN (
               SELECT job_id FROM provider_refresh_members WHERE batch_id IN (
                 SELECT m.batch_id FROM provider_refresh_members m JOIN provider_jobs j ON j.id=m.job_id
                 WHERE j.status IN ('queued','running')
               )
             )""",
        now - PROVIDER_DAYS * _DAY,
    )
    history = _ids(
        db,
        """WITH ranked AS (
             SELECT id,created_at,row_number() OVER (
               PARTITION BY library_id,object_kind,object_id ORDER BY created_at DESC,id DESC
             ) AS position FROM edit_history
           )
           SELECT id FROM ranked WHERE position>? OR unixepoch(created_at)<?""",
        MAX_VERSIONS_PER_OBJECT,
        now - DEFAULT_RETENTION_DAYS * _DAY,
    )
    runs = _expired_runs(db, now - 90 * _DAY)
    inbox = _expired_inbox(db, now)
    counts = {
        "drafts": len(drafts),
        "audits": len(audits),
        "lyric_scans": len(batches),
        "provider_jobs": len(jobs),
        "runs": sum(map(len, runs.values())),
        "notifications": sum(map(len, inbox.values())),
        "edit_history": len(history),
    }
    return counts, {
        "agent_drafts": drafts,
        "agent_audit": audits,
        "lyric_scan_batches": batches,
        "provider_jobs": jobs,
        "edit_history": history,
        **inbox,
        **runs,
    }


def _artwork(db, folder, rows, preview, now):
    if folder.is_symlink() or not folder.is_dir():
        return 0, 0
    protected = referenced_artwork(
        db,
        excluded_drafts=rows["agent_drafts"] if preview else (),
        excluded_history=rows["edit_history"] if preview else (),
    )
    count = size = 0
    with os.scandir(folder) as entries:
        for entry in entries:
            if entry.name in protected or not re.fullmatch("[0-9a-f]{64}", entry.name):
                continue
            with suppress(FileNotFoundError):
                info = entry.stat(follow_symlinks=False)
                if not stat.S_ISREG(info.st_mode) or info.st_mtime >= now - ARTWORK_GRACE_SECONDS:
                    continue
                if not preview:
                    os.unlink(entry.path)
                count += 1
                size += info.st_size
    return count, size


def cleanup_history(database, *, preview: bool):
    if not _LOCK.acquire(blocking=False):
        return None
    try:
        now = int(time.time())
        with database.connect(write=not preview) as db:
            if not preview:
                db.execute("BEGIN IMMEDIATE")
            counts, rows = _expired_rows(db, now)
            if not preview:
                _expire_cursors(db, rows)
                for table, ids in rows.items():
                    if not ids:
                        continue
                    encoded = json.dumps(ids)
                    if table in ("lyric_scan_batches", "provider_jobs"):
                        db.execute(
                            "DELETE FROM library_job_owners WHERE kind=? AND id IN (SELECT value FROM json_each(?))",
                            (table, encoded),
                        )
                    # All identifiers are fixed by the SQL and mapping in _expired_rows.
                    db.execute(
                        f"DELETE FROM {table} WHERE id IN (SELECT value FROM json_each(?))",  # nosec B608
                        (encoded,),
                    )
                # Never unlink a blob before the rows releasing it have committed.
                db.commit()
                db.execute("BEGIN IMMEDIATE")
            counts["artwork"], size = _artwork(
                db, database.path.parent / "artwork", rows, preview, now
            )
        return {"preview": preview, "counts": counts, "artwork_bytes": size}
    finally:
        _LOCK.release()


def retention_router(database, auth):
    router = APIRouter()

    @router.post(
        "/api/v1/manage/history/cleanup",
        dependencies=[Depends(auth.require_owner), Depends(auth.require_client)],
    )
    def cleanup(body: CleanupRequest):
        try:
            report = cleanup_history(database, preview=body.preview)
        except (OSError, sqlite3.Error) as error:
            raise HTTPException(503, "history_cleanup_unavailable") from error
        if report is None:
            raise HTTPException(409, "history_cleanup_busy")
        return report

    return router

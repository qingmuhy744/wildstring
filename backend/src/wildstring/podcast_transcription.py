"""Podcast transcription worker protocol v1, job queue, and transcript API."""

import hashlib
import json
import logging
import math
import mimetypes
import secrets
import shutil
import sqlite3
import subprocess
from collections.abc import Iterator
from contextlib import suppress
from datetime import UTC, datetime, timedelta
from functools import lru_cache
from pathlib import Path
from typing import Annotated, Any, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel, Field
from starlette.background import BackgroundTask

from wildstring import compute, worker_load
from wildstring.auth import Auth, token_hash
from wildstring.books import transcripts as book_transcripts
from wildstring.compute import PROTOCOL_VERSION, WORKER_ONLINE_WINDOW_SEC
from wildstring.database import Database
from wildstring.library.streaming import AudioResponse
from wildstring.podcast_access import catalog_manager, require_episode, require_programme
from wildstring.podcast_catalog import EpisodeBatch

LOGGER = logging.getLogger(__name__)

DEFAULT_LEASE_SEC = 600
MAX_JOB_ATTEMPTS = 3
WORKER_TOKEN_PREFIX = "wstw_"
_ALLOWED_JOB_TYPES = frozenset({"transcribe", "voiceprint_only", "lyrics_align"})
_ALLOWED_FETCH_MODES = frozenset({"source_first", "nas_only"})
_ALLOWED_STAGES = frozenset(
    {
        "queued",
        "downloading",
        "chunking",
        "transcribing",
        "voiceprint",
        "separating",
        "aligning",
        "completed",
        "failed",
        "cancelled",
    }
)


def _now_utc() -> datetime:
    return datetime.now(UTC)


def _now_iso(dt: datetime | None = None) -> str:
    return (dt or _now_utc()).isoformat()


def _parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError:
        return None
    return parsed if parsed.tzinfo is not None else parsed.replace(tzinfo=UTC)


def _safe_json_loads(raw: str | None, fallback: Any) -> Any:
    if not raw:
        return fallback
    try:
        return json.loads(raw)
    except (TypeError, ValueError):
        return fallback


@lru_cache(maxsize=4)
def _ffmpeg_supports_libopus(ffmpeg_bin: str) -> bool:
    try:
        proc = subprocess.run(
            [ffmpeg_bin, "-v", "error", "-encoders"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=5,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return False
    return proc.returncode == 0 and "libopus" in proc.stdout


def _file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(262144)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _to_unit_vector(values: Any) -> list[float] | None:
    if not isinstance(values, list) or not values:
        return None
    floats: list[float] = []
    sq_sum = 0.0
    for item in values:
        try:
            v = float(item)
        except (TypeError, ValueError):
            return None
        if not math.isfinite(v):
            return None
        floats.append(v)
        sq_sum += v * v
    norm = math.sqrt(sq_sum)
    if not math.isfinite(norm) or norm <= 1e-12:
        return None
    return [v / norm for v in floats]


def _dot(a: list[float], b: list[float]) -> float:
    if len(a) != len(b):
        return -1.0
    return sum(x * y for x, y in zip(a, b, strict=True))


def segment_cluster_id(seg: dict[str, Any]) -> str:
    cid = seg.get("cluster_id")
    if isinstance(cid, str) and cid.strip():
        return cid.strip()
    chunk = seg.get("chunk")
    speaker = str(seg.get("speaker") or "说话人").strip() or "说话人"
    if isinstance(chunk, int):
        return f"{chunk}:{speaker}"
    return speaker


def validate_protocol_segments(raw_segments: Any) -> list[dict[str, Any]]:
    """Validate and sort segments while preserving optional chunk/cluster/confidence metadata."""
    if not isinstance(raw_segments, list):
        return []
    cleaned: list[dict[str, Any]] = []
    for row in raw_segments:
        if not isinstance(row, dict):
            continue
        try:
            start = float(row["start"])
            end = float(row["end"])
        except (KeyError, TypeError, ValueError):
            continue
        if not (math.isfinite(start) and math.isfinite(end)):
            continue
        start = round(max(0.0, start), 3)
        end = round(end, 3)
        if end <= start:
            continue
        text = str(row.get("text") or "").strip()
        if not text:
            continue
        speaker = str(row.get("speaker") or "").strip() or "说话人"
        item: dict[str, Any] = {
            "start": start,
            "end": end,
            "speaker": speaker,
            "text": text,
        }
        if isinstance(row.get("chunk"), int) and not isinstance(row.get("chunk"), bool):
            item["chunk"] = row["chunk"]
        if isinstance(row.get("cluster_id"), str) and row["cluster_id"].strip():
            item["cluster_id"] = row["cluster_id"].strip()
        if row.get("confidence") is not None:
            with suppress(TypeError, ValueError):
                conf = float(row["confidence"])
                if math.isfinite(conf):
                    item["confidence"] = round(conf, 4)
        cleaned.append(item)
    cleaned.sort(key=lambda s: (s["start"], s["end"]))
    return cleaned


def resolve_local_speaker_map(
    segments: list[dict[str, Any]],
    cluster_embeddings: dict[str, Any],
    cue_seeds: list[dict[str, Any]],
    *,
    seed_threshold: float = 0.60,
    cluster_threshold: float = 0.68,
) -> dict[str, str]:
    """Map local chunk clusters to cue seed names or episode-stable fallback labels."""
    seed_vecs: list[tuple[str, list[float], str | None]] = []
    for seed in cue_seeds:
        if not isinstance(seed, dict):
            continue
        name = str(seed.get("name") or "").strip()
        vec = _to_unit_vector(seed.get("embedding"))
        if name and vec is not None:
            seed_vecs.append((name, vec, seed.get("embedding_model")))

    cluster_entries: list[tuple[str, float, list[float]]] = []
    for cid, row in cluster_embeddings.items():
        if not isinstance(row, dict):
            continue
        vec = _to_unit_vector(row.get("embedding"))
        if vec is None:
            continue
        try:
            dur = max(0.5, float(row.get("duration") or 0.5))
        except (TypeError, ValueError):
            dur = 0.5
        cluster_entries.append((str(cid), dur, vec))

    cluster_map: dict[str, str] = {}
    if seed_vecs:
        for cid, _dur, vec in cluster_entries:
            scores = {}
            for name, seed_vec, model in seed_vecs:
                if model == cluster_embeddings[cid].get("embedding_model"):
                    scores[name] = max(scores.get(name, -1.0), _dot(vec, seed_vec))
            top = sorted(scores.items(), key=lambda pair: pair[1], reverse=True)
            if (
                top
                and top[0][1] >= seed_threshold
                and (len(top) == 1 or top[0][1] - top[1][1] >= 0.15)
            ):
                cluster_map[cid] = top[0][0]

    unmatched = [entry for entry in cluster_entries if entry[0] not in cluster_map]
    unmatched.sort(key=lambda item: (-item[1], item[0]))

    unnamed_groups: list[tuple[str, list[float], float]] = []
    next_idx = 1
    for cid, weight, vec in unmatched:
        best_idx = -1
        best_score = -1.0
        for g_idx, (_label, g_vec, _gw) in enumerate(unnamed_groups):
            score = _dot(vec, g_vec)
            if score > best_score:
                best_score = score
                best_idx = g_idx

        if best_idx >= 0 and best_score >= cluster_threshold:
            label, g_vec, g_weight = unnamed_groups[best_idx]
            cluster_map[cid] = label
            combined = [
                g_val * g_weight + v_val * weight for g_val, v_val in zip(g_vec, vec, strict=True)
            ]
            unit = _to_unit_vector(combined) or g_vec
            unnamed_groups[best_idx] = (label, unit, g_weight + weight)
        else:
            label = f"说话人 {next_idx}"
            next_idx += 1
            cluster_map[cid] = label
            unnamed_groups.append((label, vec, weight))

    for seg in segments:
        cid = segment_cluster_id(seg)
        if cid not in cluster_map:
            cluster_map[cid] = f"说话人 {next_idx}"
            next_idx += 1

    return cluster_map


def player_speaker(seg: dict[str, Any], speaker_map: dict[str, str]) -> str:
    return (
        seg.get("speaker_override")
        or speaker_map.get(segment_cluster_id(seg))
        or str(seg.get("speaker") or "说话人")
    )


def render_player_segments(
    raw_segments: list[dict[str, Any]],
    speaker_map: dict[str, str],
) -> list[dict[str, Any]]:
    """Project stored protocol segments into strict Web/Android player format."""
    out: list[dict[str, Any]] = []
    for seg in raw_segments:
        speaker = player_speaker(seg, speaker_map)
        out.append(
            {
                "start": seg["start"],
                "end": seg["end"],
                "speaker": speaker,
                "text": seg["text"],
            }
        )
    return out


class WorkerCreateRequest(BaseModel):
    name: str = Field(..., min_length=1, max_length=80)


class LibraryGrants(BaseModel):
    library_ids: set[str]


class TranscriptionBatch(EpisodeBatch):
    content_mode: book_transcripts.ContentMode = "podcast"


class EnqueueTranscriptionRequest(BaseModel):
    content_mode: book_transcripts.ContentMode = "podcast"
    job_type: Literal["transcribe", "voiceprint_only"] = "transcribe"
    force: bool = False
    audio_fetch_mode: str | None = None
    hotwords: list[str] = Field(default_factory=list)
    prompt: str | None = None
    language: str | None = None
    extract_voiceprints: bool = True


class ClaimJobRequest(BaseModel):
    worker_name: str | None = None
    protocol_version: int = PROTOCOL_VERSION
    capabilities: worker_load.Capabilities = Field(default_factory=worker_load.Capabilities)
    telemetry: worker_load.Sample | None = None


class ProgressRequest(BaseModel):
    telemetry: worker_load.Sample | None = None
    worker_name: str | None = None
    stage: str = "transcribing"
    chunk: int = 0
    total_chunks: int = 0
    elapsed_sec: float = 0.0


class CompleteJobRequest(BaseModel):
    protocol_version: int = PROTOCOL_VERSION
    job_type: str = "transcribe"
    worker_name: str | None = None
    transcription_model: str | None = None
    embedding_model: str | None = None
    segments: list[dict[str, Any]] = Field(default_factory=list)
    cluster_embeddings: dict[str, Any] = Field(default_factory=dict)
    cue_seeds: list[dict[str, Any]] = Field(default_factory=list)
    lyrics_result: dict[str, Any] | None = None
    metrics: dict[str, Any] = Field(default_factory=dict)


class FailJobRequest(BaseModel):
    worker_name: str | None = None
    error_code: str = "worker_internal_error"
    error: str = ""
    retryable: bool = True


def _insert_job(
    db: sqlite3.Connection,
    episode_id: str,
    user_id: str,
    body: EnqueueTranscriptionRequest,
    fetch_mode: str,
    batch_id: str | None = None,
) -> dict:
    hotwords = [w.strip() for w in body.hotwords if w and w.strip()][:80]
    now = _now_iso()
    return dict(
        db.execute(
            """
        INSERT INTO compute_jobs (
            id, episode_id, requested_by_user_id, job_type, status, stage,
            audio_fetch_mode, extract_voiceprints, hotwords_json, prompt,
            language, extra_options_json, created_at, updated_at,batch_id
        ) VALUES (?, ?, ?, ?, 'queued', 'queued', ?, ?, ?, ?, ?, ?, ?, ?, ?)
        RETURNING id, status, stage, progress_chunk, total_chunks
        """,
            (
                uuid4().hex,
                episode_id,
                user_id,
                body.job_type,
                fetch_mode,
                int(body.extract_voiceprints and body.content_mode == "podcast"),
                json.dumps(hotwords, ensure_ascii=False),
                body.prompt.strip() if body.prompt else None,
                body.language.strip() if body.language else None,
                json.dumps({"content_mode": body.content_mode}),
                now,
                now,
                batch_id,
            ),
        ).fetchone()
    )


def _batch_states(db: sqlite3.Connection, podcast_id: str, user_id: str, body: EpisodeBatch):
    require_programme(db, user_id, podcast_id)
    if not catalog_manager(db, user_id):
        raise HTTPException(403, "transcription_forbidden")
    ids = list(dict.fromkeys(body.episode_ids))
    rows = db.execute(
        """
        SELECT e.id, e.duration_seconds, CASE
            WHEN t.status = 'ready' THEN 'ready'
            WHEN EXISTS (SELECT 1 FROM compute_jobs j
                         WHERE j.episode_id=e.id AND j.status IN ('queued','running')) THEN 'busy'
            ELSE 'available' END AS state
        FROM json_each(?) item JOIN podcast_episodes e ON e.id=item.value
        LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id
        WHERE e.podcast_id=? ORDER BY item.key
        """,
        (json.dumps(ids), podcast_id),
    ).fetchall()
    if len(rows) != len(ids):
        raise HTTPException(404, "episode_not_found")
    return rows


class PodcastTranscriptionService:
    """Stateless-worker job coordinator and episode transcript storage service."""

    def __init__(self, database: Database, podcasts: Any, *, events: Any = None):
        self.database = database
        self.podcasts = podcasts
        self.events = events

    def _episode_audience_user_ids(self, db: sqlite3.Connection, episode_id: str) -> set[str]:
        rows = db.execute(
            """
            SELECT c.user_id AS uid
            FROM podcast_user_catalog c
            JOIN podcast_episodes e ON e.podcast_id = c.podcast_id
            WHERE e.id = ?
            UNION
            SELECT id AS uid
            FROM users
            WHERE enabled = 1 AND profile IN ('owner', 'librarian')
            """,
            (episode_id,),
        ).fetchall()
        return {str(row["uid"]) for row in rows if row["uid"]}

    def _emit_job_event(
        self,
        episode_id: str,
        job_row: dict[str, Any] | None,
        *,
        audience_user_ids: set[str] | None = None,
    ) -> None:
        if not episode_id or self.events is None or not hasattr(self.events, "publish_many"):
            return
        if audience_user_ids is None:
            with self.database.connect() as db:
                audience_user_ids = self._episode_audience_user_ids(db, episode_id)
        if not audience_user_ids:
            return
        payload: dict[str, Any] = {
            "episode_id": episode_id,
            "job_id": job_row["id"] if job_row else None,
            "status": job_row["status"] if job_row else "none",
            "stage": job_row["stage"] if job_row else "none",
            "progress_chunk": int(job_row["progress_chunk"]) if job_row else 0,
            "total_chunks": int(job_row["total_chunks"]) if job_row else 0,
        }
        self.events.publish_many(audience_user_ids, "podcast.transcription", payload)

    @staticmethod
    def _public_worker(
        row: sqlite3.Row | dict[str, Any], *, now: datetime | None = None
    ) -> dict[str, Any]:
        current = now or _now_utc()
        last_seen_dt = _parse_iso(row["last_seen_at"])
        online = bool(
            row["protocol_version"] == PROTOCOL_VERSION
            and last_seen_dt is not None
            and (current - last_seen_dt).total_seconds() <= WORKER_ONLINE_WINDOW_SEC
        )
        return {
            "id": row["id"],
            "name": row["name"],
            "token_prefix": row["token_prefix"],
            "protocol_version": int(row["protocol_version"]),
            "capabilities": _safe_json_loads(row["capabilities_json"], {}),
            "online": online,
            "created_at": row["created_at"],
            "last_seen_at": row["last_seen_at"],
        }

    @staticmethod
    def _public_job(
        row: sqlite3.Row | dict[str, Any] | None,
        *,
        include_error_detail: bool = True,
    ) -> dict[str, Any] | None:
        if row is None:
            return None
        return {
            "id": row["id"],
            "episode_id": row["episode_id"],
            "job_type": row["job_type"],
            "status": row["status"],
            "stage": row["stage"],
            "worker_name": row["worker_name"],
            "progress_chunk": int(row["progress_chunk"] or 0),
            "total_chunks": int(row["total_chunks"] or 0),
            "elapsed_sec": round(float(row["elapsed_sec"] or 0.0), 2),
            "error_code": row["error_code"],
            "error_detail": row["error_detail"] if include_error_detail else None,
            "retryable": bool(row["retryable"]),
            "attempt_count": int(row["attempt_count"] or 0),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
            "started_at": row["started_at"],
            "completed_at": row["completed_at"],
        }

    # --- Worker Token Management ---

    def list_workers(self) -> list[dict[str, Any]]:
        now = _now_utc()
        with self.database.connect() as db:
            rows = db.execute(
                """
                SELECT id, name, token_prefix, protocol_version, capabilities_json,
                       created_at, last_seen_at
                FROM transcription_workers
                WHERE revoked_at IS NULL
                ORDER BY created_at DESC
                """
            ).fetchall()
        return [self._public_worker(row, now=now) for row in rows]

    def create_worker(self, owner_user_id: str, name: str) -> dict[str, Any]:
        cleaned_name = name.strip()
        if not cleaned_name:
            raise HTTPException(422, "worker_name_required")
        raw_token = f"{WORKER_TOKEN_PREFIX}{secrets.token_urlsafe(32)}"
        worker_id = uuid4().hex
        now = _now_iso()
        with self.database.connect(write=True) as db:
            db.execute(
                """
                INSERT INTO transcription_workers (
                    id, owner_user_id, name, token_prefix, token_hash,
                    capabilities_json, protocol_version, created_at
                ) VALUES (?, ?, ?, ?, ?, '{}', ?, ?)
                """,
                (
                    worker_id,
                    owner_user_id,
                    cleaned_name,
                    raw_token[:12],
                    token_hash(raw_token),
                    PROTOCOL_VERSION,
                    now,
                ),
            )
            row = db.execute(
                """
                SELECT id, name, token_prefix, protocol_version, capabilities_json,
                       created_at, last_seen_at
                FROM transcription_workers WHERE id = ?
                """,
                (worker_id,),
            ).fetchone()
        return {
            "worker": self._public_worker(row),
            "token": raw_token,
        }

    def revoke_worker(self, worker_id: str) -> dict[str, Any]:
        now = _now_iso()
        with self.database.connect(write=True) as db:
            cur = db.execute(
                """
                UPDATE transcription_workers
                SET revoked_at = ?
                WHERE id = ? AND revoked_at IS NULL
                """,
                (now, worker_id),
            )
            if cur.rowcount == 0:
                raise HTTPException(404, "worker_not_found")
            db.execute("DELETE FROM worker_samples WHERE worker_id=?", (worker_id,))
        return {"status": "revoked", "id": worker_id}

    def authenticate_worker(self, request: Request) -> dict[str, Any]:
        raw_auth = (request.headers.get("authorization") or "").strip()
        scheme, _, token = raw_auth.partition(" ")
        token = token.strip()
        if scheme.lower() != "bearer" or not token or len(token) > 128:
            raise HTTPException(401, "worker_auth_required")
        digest = token_hash(token)
        with self.database.connect() as db:
            row = db.execute(
                """
                SELECT w.id, w.owner_user_id, w.name, w.token_prefix,
                       w.capabilities_json, w.protocol_version
                FROM transcription_workers w
                JOIN users u ON u.id = w.owner_user_id
                WHERE w.token_hash = ?
                  AND w.revoked_at IS NULL
                  AND u.enabled = 1 AND u.profile='owner'
                  AND u.password_hash IS NOT NULL
                """,
                (digest,),
            ).fetchone()
        if row is None:
            raise HTTPException(401, "invalid_worker_token")
        if request.headers.get("X-WildString-Worker-Protocol") != str(PROTOCOL_VERSION):
            raise HTTPException(426, "unsupported_worker_protocol_version")
        return dict(row)

    # --- Client Transcript & Job Control ---

    def _worker_counts(self, db: sqlite3.Connection) -> tuple[int, int]:
        rows = db.execute(
            """SELECT last_seen_at FROM transcription_workers WHERE revoked_at IS NULL
               AND protocol_version=? AND (last_seen_at IS NULL OR EXISTS(
               SELECT 1 FROM json_each(capabilities_json,'$.job_types') WHERE value='transcribe'))""",
            (PROTOCOL_VERSION,),
        ).fetchall()
        now = _now_utc()
        online = 0
        for row in rows:
            ts = _parse_iso(row["last_seen_at"])
            if ts is not None and (now - ts).total_seconds() <= WORKER_ONLINE_WINDOW_SEC:
                online += 1
        return len(rows), online

    def get_episode_transcript(self, episode_id: str, user: dict[str, Any]) -> dict[str, Any]:
        reclaimed_event: tuple[dict[str, Any], set[str]] | None = None
        with self.database.connect() as db:
            require_episode(db, user["id"], episode_id)
            can_transcribe = catalog_manager(db, user["id"])
            configured_workers, online_workers = self._worker_counts(db)
            job_row = db.execute(
                """
                SELECT id, episode_id, job_type, status, stage, worker_name,
                       progress_chunk, total_chunks, elapsed_sec, lease_expires_at,
                       error_code, error_detail, retryable, attempt_count,
                       created_at, updated_at, started_at, completed_at
                FROM compute_jobs
                WHERE episode_id = ?
                ORDER BY created_at DESC
                LIMIT 1
                """,
                (episode_id,),
            ).fetchone()
            tr_row = db.execute(
                """
                SELECT status, transcription_model, embedding_model, audio_source,
                       updated_at, raw_segments_json, polished_segments_json, speaker_map_json
                FROM podcast_episode_transcripts
                WHERE episode_id = ?
                """,
                (episode_id,),
            ).fetchone()

        if (
            job_row is not None
            and job_row["status"] == "running"
            and job_row["lease_expires_at"]
            and job_row["lease_expires_at"] < _now_iso()
        ):
            now_iso = _now_iso()
            with self.database.connect(write=True) as db:
                self._reclaim_expired_leases(db, now_iso, episode_id=episode_id)
                job_row = db.execute(
                    """
                    SELECT id, episode_id, job_type, status, stage, worker_name,
                           progress_chunk, total_chunks, elapsed_sec, lease_expires_at,
                           error_code, error_detail, retryable, attempt_count,
                           created_at, updated_at, started_at, completed_at
                    FROM compute_jobs
                    WHERE episode_id = ?
                    ORDER BY created_at DESC
                    LIMIT 1
                    """,
                    (episode_id,),
                ).fetchone()
                if job_row is not None:
                    reclaimed_event = (
                        dict(job_row),
                        self._episode_audience_user_ids(db, episode_id),
                    )

        if reclaimed_event is not None:
            self._emit_job_event(
                episode_id,
                reclaimed_event[0],
                audience_user_ids=reclaimed_event[1],
            )

        job_public = self._public_job(job_row, include_error_detail=can_transcribe)
        transcript_public: dict[str, Any] | None = None
        if tr_row is not None and tr_row["status"] == "ready":
            polished = _safe_json_loads(tr_row["polished_segments_json"], None)
            raw_segments = _safe_json_loads(tr_row["raw_segments_json"], [])
            speaker_map = _safe_json_loads(tr_row["speaker_map_json"], {})
            source_segments = polished if isinstance(polished, list) and polished else raw_segments
            segments = render_player_segments(source_segments, speaker_map)
            transcript_public = {
                "transcription_model": tr_row["transcription_model"],
                "embedding_model": tr_row["embedding_model"],
                "segment_count": len(segments),
                "speaker_count": len({s["speaker"] for s in segments if s.get("speaker")}),
                "audio_source": tr_row["audio_source"],
                "updated_at": tr_row["updated_at"],
                "segments": segments,
            }

        if job_public is not None and job_public["status"] in {"queued", "running"}:
            status = job_public["status"]
        elif transcript_public is not None:
            status = "ready"
        elif job_public is not None and job_public["status"] == "failed":
            status = "failed"
        else:
            status = "none"

        return {
            "episode_id": episode_id,
            "status": status,
            "can_transcribe": can_transcribe,
            "configured_workers": configured_workers,
            "online_workers": online_workers,
            "job": job_public,
            "transcript": transcript_public,
        }

    def preview_batch(self, podcast_id: str, user_id: str, body: EpisodeBatch) -> dict:
        with self.database.connect() as db:
            rows = _batch_states(db, podcast_id, user_id, body)
            configured, online = self._worker_counts(db)
        available = [row for row in rows if row["state"] == "available"]
        return {
            "episode_ids": [row["id"] for row in available],
            "duration_seconds": sum(row["duration_seconds"] for row in available),
            "unknown": sum(not row["duration_seconds"] for row in available),
            "ready": sum(row["state"] == "ready" for row in rows),
            "busy": sum(row["state"] == "busy" for row in rows),
            "configured_workers": configured,
            "online_workers": online,
        }

    def enqueue_batch(self, podcast_id: str, user_id: str, body: TranscriptionBatch) -> dict:
        with self.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            rows = _batch_states(db, podcast_id, user_id, body)
            if not self._worker_counts(db)[0]:
                raise HTTPException(409, "transcription_worker_required")
            options = EnqueueTranscriptionRequest(content_mode=body.content_mode)
            queued = [row["id"] for row in rows if row["state"] == "available"]
            batch_id = uuid4().hex if queued else None
            if batch_id:
                db.execute(
                    "INSERT INTO compute_batches(id,podcast_id,created_by,skipped,created_at) VALUES(?,?,?,?,?)",
                    (batch_id, podcast_id, user_id, len(rows) - len(queued), _now_iso()),
                )
                for key in queued:
                    _insert_job(db, key, user_id, options, "source_first", batch_id)
            # Single programme, single notification so a batch cannot flood the shared SSE queue.
            audience = self._episode_audience_user_ids(db, queued[0]) if queued else set()
        if audience and self.events is not None:
            self.events.publish_many(
                audience, "podcast.transcription", {"episode_ids": queued, "status": "queued"}
            )
        return {"queued": len(queued), "skipped": len(rows) - len(queued), "batch_id": batch_id}

    def enqueue_transcription(
        self,
        episode_id: str,
        user: dict[str, Any],
        body: EnqueueTranscriptionRequest,
    ) -> dict[str, Any]:
        fetch_mode = (body.audio_fetch_mode or "source_first").strip().lower()
        if fetch_mode not in _ALLOWED_FETCH_MODES:
            raise HTTPException(422, "invalid_audio_fetch_mode")

        with self.database.connect(write=True) as db:
            require_episode(db, user["id"], episode_id)
            if not catalog_manager(db, user["id"]):
                raise HTTPException(403, "transcription_forbidden")
            existing = db.execute(
                """
                SELECT * FROM compute_jobs
                WHERE episode_id = ? AND status IN ('queued', 'running')
                LIMIT 1
                """,
                (episode_id,),
            ).fetchone()
            if existing is not None:
                job_dict = dict(existing)
            else:
                ready = db.execute(
                    "SELECT 1 FROM podcast_episode_transcripts WHERE episode_id=? AND status='ready'",
                    (episode_id,),
                ).fetchone()
                if body.job_type == "voiceprint_only" and not ready:
                    raise HTTPException(409, "transcript_required")
                if ready and body.job_type == "transcribe" and not body.force:
                    return self.get_episode_transcript(episode_id, user)
                job_dict = _insert_job(db, episode_id, user["id"], body, fetch_mode)

        self._emit_job_event(episode_id, job_dict)
        return self.get_episode_transcript(episode_id, user)

    def cancel_transcription(self, episode_id: str, user: dict[str, Any]) -> dict[str, Any]:
        now = _now_iso()
        cancelled_job: dict[str, Any] | None = None
        with self.database.connect(write=True) as db:
            require_episode(db, user["id"], episode_id)
            if not catalog_manager(db, user["id"]):
                raise HTTPException(403, "transcription_forbidden")
            row = db.execute(
                """
                SELECT id FROM compute_jobs
                WHERE episode_id = ? AND status IN ('queued', 'running')
                LIMIT 1
                """,
                (episode_id,),
            ).fetchone()
            if row is not None:
                db.execute(
                    """
                    UPDATE compute_jobs
                    SET status = 'cancelled', stage = 'cancelled',
                        updated_at = ?, completed_at = ?
                    WHERE id = ?
                    """,
                    (now, now, row["id"]),
                )
                cancelled_job = dict(
                    db.execute("SELECT * FROM compute_jobs WHERE id = ?", (row["id"],)).fetchone()
                )
        if cancelled_job is not None:
            self._emit_job_event(episode_id, cancelled_job)
        return self.get_episode_transcript(episode_id, user)

    # --- Worker Protocol v1 Endpoints ---

    def _reclaim_expired_leases(
        self,
        db: sqlite3.Connection,
        now_iso: str,
        *,
        episode_id: str | None = None,
        job_id: str | None = None,
    ) -> list[tuple[str, dict[str, Any], set[str]]]:
        expired = db.execute(
            """SELECT id, episode_id, attempt_count FROM compute_jobs
                WHERE status='running' AND lease_expires_at < ?
                AND (? IS NULL OR episode_id=?) AND (? IS NULL OR id=?)""",
            (now_iso, episode_id, episode_id, job_id, job_id),
        ).fetchall()
        events: list[tuple[str, dict[str, Any], set[str]]] = []
        for row in expired:
            if int(row["attempt_count"] or 0) < MAX_JOB_ATTEMPTS:
                db.execute(
                    """
                    UPDATE compute_jobs
                    SET status = 'queued', stage = 'queued', worker_id = NULL,
                        worker_name = NULL, lease_expires_at = NULL, updated_at = ?,version=version+1,
                        prefetched=0,switch_chunk=NULL,progress_chunk=0,total_chunks=0
                    WHERE id = ?
                    """,
                    (now_iso, row["id"]),
                )
            else:
                db.execute(
                    """
                    UPDATE compute_jobs
                    SET status = 'failed', stage = 'failed',
                        error_code = 'lease_expired',
                        error_detail = 'Worker lease expired repeatedly',
                        retryable = 0, updated_at = ?, completed_at = ?
                    WHERE id = ?
                    """,
                    (now_iso, now_iso, row["id"]),
                )
            updated = db.execute("SELECT * FROM compute_jobs WHERE id = ?", (row["id"],)).fetchone()
            if updated is not None and row["episode_id"]:
                events.append(
                    (
                        str(row["episode_id"]),
                        dict(updated),
                        self._episode_audience_user_ids(db, str(row["episode_id"])),
                    )
                )
        return events

    def claim_job(self, worker: dict[str, Any], body: ClaimJobRequest) -> dict[str, Any] | None:
        if body.protocol_version != PROTOCOL_VERSION:
            raise HTTPException(426, "unsupported_worker_protocol_version")
        now_dt = _now_utc()
        now_iso = _now_iso(now_dt)
        lease_iso = _now_iso(now_dt + timedelta(seconds=DEFAULT_LEASE_SEC))
        caps = body.capabilities.model_dump(exclude_unset=True, exclude_none=True)
        caps_json = json.dumps(caps, ensure_ascii=False)
        if len(caps_json) > 16384:
            raise HTTPException(413, "capabilities_payload_too_large")
        types = caps.get("job_types")
        if not types or not set(types).issubset(_ALLOWED_JOB_TYPES | {"audiobook"}):
            raise HTTPException(422, "invalid_worker_job_types")
        temporary = any(
            caps.get(flag) is True for flag in ("priority_only", "before_prefetch", "prefetch_only")
        )
        if temporary:
            if caps.get("before_prefetch") and types != ["lyrics_align"]:
                raise HTTPException(422, "invalid_worker_job_types")
            declared = json.loads(worker["capabilities_json"])
            if not set(types).issubset(declared.get("job_types", [])) or (
                caps.get("priority_only") and not declared.get("after_chunk")
            ):
                raise HTTPException(409, "worker_capability_required")
            caps["after_chunk"] = declared.get("after_chunk")
        worker_name = ((body.worker_name or worker["name"]).strip() or worker["name"])[:80]
        prefer_compact = bool(caps.get("prefer_compact_nas_audio", True))

        claimed_row: dict[str, Any] | None = None
        ep_row: dict[str, Any] | None = None
        input_segments: list[dict[str, Any]] = []
        reclaimed_events: list[tuple[str, dict[str, Any], set[str]]] = []

        with self.database.connect(write=True) as db:
            db.execute(
                """
                UPDATE transcription_workers
                SET last_seen_at = ?, capabilities_json = COALESCE(?,capabilities_json), protocol_version = ?
                WHERE id = ?
                """,
                (
                    now_iso,
                    None if temporary else caps_json,
                    body.protocol_version,
                    worker["id"],
                ),
            )
            worker_load.record(db, worker["id"], body.telemetry, now_iso)
            reclaimed_events = self._reclaim_expired_leases(db, now_iso)
            candidate = compute.next_job(db, worker["id"], caps, now_iso)
            if candidate is None:
                return None

            switched = None
            if caps.get("priority_only"):
                switched = db.execute(
                    """SELECT progress_chunk FROM compute_jobs
                    WHERE worker_id=? AND status='running' AND stage='transcribing'
                    AND episode_id IS NOT NULL AND progress_chunk>0 AND progress_chunk<total_chunks
                    ORDER BY updated_at DESC LIMIT 1""",
                    (worker["id"],),
                ).fetchone()
            db.execute(
                """
                UPDATE compute_jobs
                SET status = 'running', stage = 'downloading',
                    switch_chunk=?,prefetched=?,chunk_finished_at=NULL,
                    total_chunks=0,progress_chunk=0,elapsed_sec=0,
                    worker_id = ?, worker_name = ?, lease_expires_at = ?,
                    attempt_count = attempt_count + 1, version=version+1,
                    fail_idempotency_key=NULL,retry_at=NULL,error_code=NULL,error_detail=NULL,
                    started_at = COALESCE(started_at, ?), updated_at = ?
                WHERE id = ? AND status = 'queued'
                """,
                (
                    switched[0] if switched else None,
                    caps.get("prefetch_only") is True,
                    worker["id"],
                    worker_name,
                    lease_iso,
                    now_iso,
                    now_iso,
                    candidate["id"],
                ),
            )
            claimed = db.execute(
                "SELECT * FROM compute_jobs WHERE id = ?", (candidate["id"],)
            ).fetchone()
            if claimed is None or claimed["worker_id"] != worker["id"]:
                return None
            claimed_row = dict(claimed)
            if claimed["book_id"]:
                snapshot = json.loads(claimed["extra_options_json"])
                return {
                    "job_id": claimed["id"],
                    "job_type": "transcribe",
                    "book_id": claimed["book_id"],
                    "chapter_index": claimed["chapter_index"],
                    "extra_options": {"content_mode": snapshot["content_mode"]},
                    "extract_voiceprints": False,
                    "audio_fetch_mode": "nas_only",
                    "nas_audio_url": f"/api/v1/podcasts/transcription-jobs/{claimed['id']}/audio",
                    "audio_duration_sec": (snapshot["end_file_ms"] - snapshot["start_file_ms"])
                    / 1000,
                    "lease_sec": DEFAULT_LEASE_SEC,
                }
            if claimed["track_id"]:
                payload = json.loads(claimed["extra_options_json"])
                return {
                    "job_id": claimed["id"],
                    "job_type": "lyrics_align",
                    "track_id": claimed["track_id"],
                    "lease_sec": DEFAULT_LEASE_SEC,
                    "audio_fetch_mode": "nas_only",
                    "nas_audio_url": f"/api/v1/podcasts/transcription-jobs/{claimed['id']}/audio",
                    "audio_duration_sec": (payload["snapshot"]["duration_ms"] or 0) / 1000,
                    **{
                        k: payload[k]
                        for k in (
                            "lyrics_text",
                            "lyrics_line_ids",
                            "lyrics_lead_ms",
                            "lyrics_mode",
                            "track_title",
                            "track_artists",
                        )
                    },
                }
            ep_row = dict(
                db.execute(
                    """SELECT id,podcast_id,title,audio_url,duration_seconds,local_path
                FROM podcast_episodes WHERE id=?""",
                    (claimed["episode_id"],),
                ).fetchone()
            )

            if claimed_row["job_type"] == "voiceprint_only":
                tr = db.execute(
                    "SELECT COALESCE(polished_segments_json,raw_segments_json) AS raw_segments_json FROM podcast_episode_transcripts WHERE episode_id = ?",
                    (ep_row["id"],),
                ).fetchone()
                if tr is not None:
                    input_segments = _safe_json_loads(tr["raw_segments_json"], [])

        for rec_ep_id, rec_job, rec_audience in reclaimed_events:
            if claimed_row is None or rec_job["id"] != claimed_row["id"]:
                self._emit_job_event(rec_ep_id, rec_job, audience_user_ids=rec_audience)

        if claimed_row is None or ep_row is None:
            return None
        self._emit_job_event(ep_row["id"], claimed_row)

        cached = self.podcasts.resources.cached_path(ep_row.get("local_path"))
        audio_sha256: str | None = None
        if cached is not None:
            try:
                audio_sha256 = _file_sha256(cached)
            except OSError:
                audio_sha256 = None

        compact_q = "1" if prefer_compact else "0"
        duration_val = float(ep_row["duration_seconds"]) if ep_row.get("duration_seconds") else None
        return {
            "job_id": claimed_row["id"],
            "episode_id": ep_row["id"],
            "job_type": claimed_row["job_type"],
            "extract_voiceprints": bool(claimed_row["extract_voiceprints"]),
            "audio_fetch_mode": claimed_row["audio_fetch_mode"],
            "source_audio_url": ep_row["audio_url"] or None,
            "nas_audio_url": f"/api/v1/podcasts/transcription-jobs/{claimed_row['id']}/audio?compact={compact_q}",
            "audio_sha256": audio_sha256,
            "audio_duration_sec": duration_val,
            "hotwords": _safe_json_loads(claimed_row["hotwords_json"], []),
            "chunk_target_sec": None,
            "lease_sec": DEFAULT_LEASE_SEC,
            "prompt": claimed_row["prompt"],
            "language": claimed_row["language"],
            "extra_options": _safe_json_loads(claimed_row["extra_options_json"], {}),
            "input_segments": input_segments,
        }

    def stream_job_audio(
        self, job_id: str, worker: dict[str, Any], *, request: Request, compact: bool = True
    ) -> Response:
        now_dt = _now_utc()
        lease_token: str | None = None
        local_path: Path | None = None
        remote_url: str | None = None
        ep_title: str = "episode"

        with self.database.connect(write=True) as db:
            job = db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            if job is None:
                raise HTTPException(404, "job_not_found")
            if job["worker_id"] != worker["id"]:
                raise HTTPException(403, "job_owned_by_other_worker")
            if job["status"] != "running":
                raise HTTPException(409, "job_not_running")
            expires = _parse_iso(job["lease_expires_at"])
            if expires is not None and expires < now_dt:
                raise HTTPException(409, "job_lease_expired")

            if job["book_id"]:
                path, chapter = book_transcripts.authorized_audio(db, job, worker["id"])
                ffmpeg = shutil.which("ffmpeg")
                if not ffmpeg or not _ffmpeg_supports_libopus(ffmpeg):
                    raise HTTPException(503, "chapter_encoder_unavailable")
                return self._stream_compact_opus(path, ffmpeg, None, chapter=chapter)
            if job["track_id"]:
                source = compute.authorized_audio(db, job, worker["id"])
                if source["storage_backend"] == "gdrive":
                    return request.app.state.remote_storage.response(
                        "track",
                        job["track_id"],
                        source["format"],
                        request,
                        library_id=source["library_id"],
                    )
                return AudioResponse(
                    Path(source["library_root"]), source, request
                ).with_small_range()
            ep = db.execute(
                "SELECT id, title, audio_url, local_path FROM podcast_episodes WHERE id = ?",
                (job["episode_id"],),
            ).fetchone()
            if ep is None:
                raise HTTPException(404, "episode_not_found")
            ep_title = ep["title"] or "episode"
            remote_url = ep["audio_url"] or None
            cached = self.podcasts.resources.cached_path(ep["local_path"])
            if cached is not None:
                lease_token = self.podcasts.resources.acquire(db, ep["id"])
                local_path = cached

        if local_path is not None and lease_token is not None:
            ffmpeg_bin = shutil.which("ffmpeg") if compact else None
            if compact and ffmpeg_bin and _ffmpeg_supports_libopus(ffmpeg_bin):
                return self._stream_compact_opus(local_path, ffmpeg_bin, lease_token)
            media_type = mimetypes.guess_type(local_path.name)[0] or "application/octet-stream"
            return FileResponse(
                path=str(local_path),
                media_type=media_type,
                headers={
                    "X-Wildstring-Audio-Mode": "original",
                    "X-Content-Type-Options": "nosniff",
                },
                background=BackgroundTask(self.podcasts.resources.release_lease, lease_token),
            )

        if not remote_url:
            raise HTTPException(404, "episode_audio_unavailable")
        resp = self.podcasts.stream_remote_audio(remote_url, None, download_title=ep_title)
        resp.headers["X-Wildstring-Audio-Mode"] = "original"
        return resp

    def _stream_compact_opus(
        self,
        local_path: Path,
        ffmpeg_bin: str,
        lease_token: str | None,
        *,
        chapter: sqlite3.Row | None = None,
    ) -> StreamingResponse:
        cmd = [
            ffmpeg_bin,
            "-v",
            "error",
            *(["-ss", str(chapter["start_file_ms"] / 1000)] if chapter else []),
            "-i",
            str(local_path),
            *(
                ["-t", str((chapter["end_file_ms"] - chapter["start_file_ms"]) / 1000)]
                if chapter
                else []
            ),
            "-vn",
            "-ac",
            "1",
            "-ar",
            "16000",
            "-c:a",
            "libopus",
            "-b:a",
            "32k",
            "-f",
            "ogg",
            "pipe:1",
        ]
        try:
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        except Exception:
            if lease_token:
                self.podcasts.resources.release_lease(lease_token)
            raise

        def _iter_chunks() -> Iterator[bytes]:
            try:
                stdout = proc.stdout
                if stdout is None:
                    return
                while True:
                    chunk = stdout.read(65536)
                    if not chunk:
                        break
                    yield chunk
            finally:
                if proc.stdout is not None:
                    proc.stdout.close()
                if proc.poll() is None:
                    proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
                if lease_token:
                    self.podcasts.resources.release_lease(lease_token)

        return StreamingResponse(
            _iter_chunks(),
            media_type="audio/ogg",
            headers={
                "X-Wildstring-Audio-Mode": "compact",
                "X-Content-Type-Options": "nosniff",
            },
        )

    def report_progress(
        self,
        job_id: str,
        worker: dict[str, Any],
        body: ProgressRequest,
    ) -> dict[str, Any]:
        now_dt = _now_utc()
        now_iso = _now_iso(now_dt)
        lease_iso = _now_iso(now_dt + timedelta(seconds=DEFAULT_LEASE_SEC))
        stage = body.stage.strip().lower()
        if stage not in _ALLOWED_STAGES:
            stage = "transcribing"

        job_dict: dict[str, Any] | None = None
        with self.database.connect(write=True) as db:
            db.execute(
                "UPDATE transcription_workers SET last_seen_at = ? WHERE id = ?",
                (now_iso, worker["id"]),
            )
            job = db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            if job is None:
                raise HTTPException(404, "job_not_found")
            if job["status"] == "cancelled":
                return {"ok": False, "cancelled": True}
            if (
                job["worker_id"] != worker["id"]
                or job["status"] != "running"
                or job["lease_expires_at"] < now_iso
            ):
                raise HTTPException(409, "job_lease_lost")

            worker_load.record(db, worker["id"], body.telemetry, now_iso)
            # Background preparation sends chunking heartbeats before the worker
            # switches to this job. It still owns only the prefetch slot.
            preparing = stage in {"downloading", "chunking"} and (
                not body.telemetry or body.telemetry.active_job_id != job_id
            )
            db.execute(
                """
                UPDATE compute_jobs
                SET chunk_finished_at = CASE WHEN ?='transcribing' AND ?>progress_chunk
                           THEN ? ELSE chunk_finished_at END,
                    prefetched=CASE WHEN ? THEN prefetched ELSE 0 END,
                    stage = ?, progress_chunk = ?, total_chunks = ?,
                    elapsed_sec = ?, lease_expires_at = ?, updated_at = ?
                WHERE id = ?
                """,
                (
                    stage,
                    body.chunk,
                    now_iso,
                    preparing,
                    stage,
                    max(0, int(body.chunk)),
                    max(0, int(body.total_chunks)),
                    max(0.0, float(body.elapsed_sec)),
                    lease_iso,
                    now_iso,
                    job_id,
                ),
            )
            job_dict = dict(
                db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            )

            caps = json.loads(worker["capabilities_json"])
            priority_pending = bool(
                job["episode_id"]
                and caps.get("after_chunk") is True
                and "lyrics_align" in caps["job_types"]
                and compute.next_job(db, worker["id"], caps | {"priority_only": True}, now_iso)
            )
        self._emit_job_event(job_dict["episode_id"], job_dict)
        return {
            "ok": True,
            "cancelled": False,
            "lease_expires_at": lease_iso,
            "priority_pending": priority_pending,
        }

    def complete_job(
        self,
        job_id: str,
        worker: dict[str, Any],
        body: CompleteJobRequest,
        idempotency_key: str | None,
    ) -> dict[str, Any]:
        if body.protocol_version != PROTOCOL_VERSION:
            raise HTTPException(426, "unsupported_worker_protocol_version")
        now_iso = _now_iso()
        body_job_type = body.job_type.strip().lower()
        if body_job_type not in _ALLOWED_JOB_TYPES:
            raise HTTPException(422, "invalid_job_type")

        metrics = body.metrics
        result = {}
        job_dict: dict[str, Any] | None = None
        with self.database.connect(write=True) as db:
            db.execute(
                "UPDATE transcription_workers SET last_seen_at = ? WHERE id = ?",
                (now_iso, worker["id"]),
            )
            job = db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            if job is None:
                raise HTTPException(404, "job_not_found")
            if (
                job["status"] == "completed"
                and job["worker_id"] == worker["id"]
                and idempotency_key
                and job["complete_idempotency_key"] == idempotency_key
            ):
                return {"ok": True, "idempotent": True}
            if (
                job["status"] == "cancelled"
                or job["worker_id"] != worker["id"]
                or job["status"] != "running"
                or job["lease_expires_at"] < now_iso
            ):
                raise HTTPException(409, "job_cancelled_or_lease_lost")

            job_type = str(job["job_type"]).strip().lower()
            if body_job_type != job_type:
                raise HTTPException(422, "job_type_mismatch")

            output = body.lyrics_result if job_type == "lyrics_align" else None
            if job["book_id"]:
                _, chapter = book_transcripts.authorized_audio(db, job, worker["id"])
                segments = validate_protocol_segments(body.segments)
                if (
                    not segments
                    or len(segments) != len(body.segments)
                    or any(s["end"] > chapter["duration_ms"] / 1000 + 0.25 for s in segments)
                ):
                    raise HTTPException(422, "invalid_chapter_transcript")
                result = {
                    "book_id": job["book_id"],
                    "chapter_index": job["chapter_index"],
                    "segment_count": len(segments),
                }
                mode = json.loads(job["extra_options_json"])["content_mode"]
                names = (
                    {segment_cluster_id(s): "说书人" for s in segments} if mode == "pingshu" else {}
                )
                output = {"raw": render_player_segments(segments, names)}
            elif job_type == "lyrics_align":
                from wildstring.lyrics_alignment import validate_result

                compute.authorized_audio(db, job, worker["id"])
                if body.lyrics_result is None:
                    raise HTTPException(422, "invalid_lyrics_result")
                validate_result(json.loads(job["extra_options_json"]), body.lyrics_result)
                result = {"track_id": job["track_id"]}
            else:
                from wildstring.podcast_people import recognize_new_transcript, reset_episode

                episode_id = job["episode_id"]
                cluster_embeddings = body.cluster_embeddings
                cue_seeds = body.cue_seeds
                embedding_dim = metrics.get("embedding_dim")
                for entry in [*cluster_embeddings.values(), *cue_seeds]:
                    if not isinstance(entry, dict) or not _to_unit_vector(entry.get("embedding")):
                        raise HTTPException(422, "invalid_embedding")
                    embedding_dim = embedding_dim or len(entry["embedding"])
                    if (
                        not body.embedding_model
                        or entry.get("embedding_model", body.embedding_model)
                        != body.embedding_model
                        or len(entry["embedding"]) != embedding_dim
                    ):
                        raise HTTPException(422, "embedding_model_mismatch")
                result = {"episode_id": episode_id}
                if job_type == "voiceprint_only":
                    if not cluster_embeddings:
                        raise HTTPException(422, "empty_voiceprints")
                    db.execute(
                        """UPDATE podcast_episode_transcripts SET embedding_model=?,embedding_dim=?,
                       cluster_embeddings_json=?,cue_seeds_json=? WHERE episode_id=?""",
                        (
                            body.embedding_model,
                            embedding_dim,
                            json.dumps(cluster_embeddings),
                            json.dumps(cue_seeds),
                            episode_id,
                        ),
                    )
                else:
                    segments = validate_protocol_segments(body.segments)
                    if not segments:
                        raise HTTPException(422, "empty_transcript")
                    reset_episode(db, episode_id)
                    mode = json.loads(job["extra_options_json"]).get("content_mode")
                    speaker_map = (
                        {segment_cluster_id(s): "说书人" for s in segments}
                        if mode == "pingshu"
                        else resolve_local_speaker_map(segments, cluster_embeddings, cue_seeds)
                    )
                    rendered = render_player_segments(segments, speaker_map)
                    speaker_count = len({s["speaker"] for s in rendered if s.get("speaker")})
                    db.execute(
                        """
                        INSERT INTO podcast_episode_transcripts (
                            episode_id, job_id, status, transcription_model, embedding_model,
                            embedding_dim, audio_source, audio_sha256, audio_duration_sec,
                            segment_count, speaker_count, raw_segments_json, polished_segments_json,
                            cluster_embeddings_json, cue_seeds_json, speaker_map_json,
                            metrics_json, updated_at
                        ) VALUES (?, ?, 'ready', ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)
                        ON CONFLICT(episode_id) DO UPDATE SET
                            job_id = excluded.job_id,
                            transcript_version = podcast_episode_transcripts.transcript_version + 1,
                            review_scope = 'none',
                            status = 'ready',
                            transcription_model = COALESCE(excluded.transcription_model, podcast_episode_transcripts.transcription_model),
                            embedding_model = excluded.embedding_model,
                            embedding_dim = excluded.embedding_dim,
                            audio_source = COALESCE(excluded.audio_source, podcast_episode_transcripts.audio_source),
                            audio_sha256 = COALESCE(excluded.audio_sha256, podcast_episode_transcripts.audio_sha256),
                            audio_duration_sec = COALESCE(excluded.audio_duration_sec, podcast_episode_transcripts.audio_duration_sec),
                            segment_count = excluded.segment_count,
                            speaker_count = excluded.speaker_count,
                            raw_segments_json = excluded.raw_segments_json,
                            polished_segments_json = NULL,
                            cluster_embeddings_json = excluded.cluster_embeddings_json,
                            cue_seeds_json = excluded.cue_seeds_json,
                            speaker_map_json = excluded.speaker_map_json,
                            metrics_json = excluded.metrics_json,
                            updated_at = excluded.updated_at
                        """,
                        (
                            episode_id,
                            job_id,
                            body.transcription_model,
                            body.embedding_model,
                            int(embedding_dim) if embedding_dim is not None else None,
                            str(metrics["audio_source"]) if metrics.get("audio_source") else None,
                            str(metrics["audio_sha256"]) if metrics.get("audio_sha256") else None,
                            float(metrics["audio_duration_sec"])
                            if metrics.get("audio_duration_sec") is not None
                            else None,
                            len(rendered),
                            speaker_count,
                            json.dumps(segments, ensure_ascii=False),
                            json.dumps(cluster_embeddings, ensure_ascii=False),
                            json.dumps(cue_seeds, ensure_ascii=False),
                            json.dumps(speaker_map, ensure_ascii=False),
                            json.dumps(metrics, ensure_ascii=False),
                            now_iso,
                        ),
                    )
                    if cluster_embeddings:
                        speaker_count = recognize_new_transcript(db, episode_id) or speaker_count
                    result.update(segment_count=len(rendered), speaker_count=speaker_count)
            total_chunks = int(metrics.get("total_chunks") or job["total_chunks"] or 1)
            db.execute(
                """
                UPDATE compute_jobs
                SET status = 'completed', stage = 'completed',result_json=?,metrics_json=?,lease_expires_at=NULL,
                    progress_chunk = ?, total_chunks = ?,
                    elapsed_sec = ?, complete_idempotency_key = ?,
                    error_code = NULL, error_detail = NULL,
                    updated_at = ?, completed_at = ?
                WHERE id = ?
                """,
                (
                    json.dumps(output, ensure_ascii=False) if output is not None else None,
                    json.dumps(metrics, ensure_ascii=False),
                    total_chunks,
                    total_chunks,
                    float(metrics.get("elapsed_sec") or job["elapsed_sec"] or 0.0),
                    idempotency_key,
                    now_iso,
                    now_iso,
                    job_id,
                ),
            )
            job_dict = dict(
                db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            )

        self._emit_job_event(job_dict["episode_id"], job_dict)
        return {"ok": True, **result}

    def fail_job(
        self,
        job_id: str,
        worker: dict[str, Any],
        body: FailJobRequest,
        idempotency_key: str | None,
    ) -> dict[str, Any]:
        now_iso = _now_iso()
        job_dict: dict[str, Any] | None = None
        with self.database.connect(write=True) as db:
            db.execute(
                "UPDATE transcription_workers SET last_seen_at = ? WHERE id = ?",
                (now_iso, worker["id"]),
            )
            job = db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            if job is None:
                raise HTTPException(404, "job_not_found")
            if (
                job["status"] in ("failed", "queued")
                and job["worker_id"] == worker["id"]
                and idempotency_key
                and job["fail_idempotency_key"] == idempotency_key
            ):
                return {"ok": True, "idempotent": True}
            if job["status"] == "cancelled":
                return {"ok": True, "cancelled": True}
            if (
                job["worker_id"] != worker["id"]
                or job["status"] != "running"
                or job["lease_expires_at"] < now_iso
            ):
                raise HTTPException(409, "job_lease_lost")

            retry = (
                body.retryable
                and job["attempt_count"] < MAX_JOB_ATTEMPTS
                and body.error_code
                in {
                    "download_failed",
                    "audio_download_failed",
                    "network_error",
                    "download_timeout",
                    "upload_failed",
                }
            )
            retry_at = (
                _now_iso(_now_utc() + timedelta(seconds=30 * job["attempt_count"]))
                if retry
                else None
            )
            status = "queued" if retry else "failed"
            db.execute(
                """
                UPDATE compute_jobs
                SET status=?,stage=?,retry_at=?,lease_expires_at=NULL,
                    error_code = ?, error_detail = ?, retryable = ?,
                    fail_idempotency_key = ?, updated_at = ?, completed_at = ?
                WHERE id = ?
                """,
                (
                    status,
                    status,
                    retry_at,
                    (body.error_code or "worker_internal_error").strip()[:64],
                    (body.error or "").strip()[:2000],
                    1 if body.retryable else 0,
                    idempotency_key,
                    now_iso,
                    None if retry else now_iso,
                    job_id,
                ),
            )
            job_dict = dict(
                db.execute("SELECT * FROM compute_jobs WHERE id = ?", (job_id,)).fetchone()
            )

        self._emit_job_event(job_dict["episode_id"], job_dict)
        return {"ok": True}

    # --- FastAPI Router ---

    def router(self, auth: Auth) -> APIRouter:
        router = APIRouter(prefix="/api/v1/podcasts", tags=["podcast-transcription"])
        service = self

        @router.get(
            "/transcription-workers",
            dependencies=[Depends(auth.require_owner)],
        )
        def list_workers_route(response: Response):
            response.headers["Cache-Control"] = "no-store"
            workers = service.list_workers()
            with service.database.connect() as db:
                libraries = [
                    dict(r)
                    for r in db.execute(
                        "SELECT id,name FROM libraries WHERE enabled=1 ORDER BY name"
                    )
                ]
                grants = db.execute("SELECT worker_id,library_id FROM worker_libraries").fetchall()
                books = [
                    dict(r)
                    for r in db.execute(
                        "SELECT id,name FROM book_libraries WHERE storage_backend!='gdrive' ORDER BY name"
                    )
                ]
                book_grants = db.execute(
                    "SELECT worker_id,library_id FROM worker_book_libraries"
                ).fetchall()
                for w in workers:
                    w["book_library_ids"] = [
                        r["library_id"] for r in book_grants if r["worker_id"] == w["id"]
                    ]
                    w["library_ids"] = [
                        r["library_id"] for r in grants if r["worker_id"] == w["id"]
                    ]
                queue = worker_load.overview(db, workers, _now_utc())
            return {
                "workers": workers,
                "libraries": libraries,
                "book_libraries": books,
                "queue": queue,
            }

        @router.put(
            "/transcription-workers/{worker_id}/book-libraries",
            dependencies=[Depends(auth.require_client), Depends(auth.require_owner)],
        )
        def set_book_libraries(worker_id: str, body: LibraryGrants):
            with service.database.connect(write=True) as db:
                if not db.execute(
                    "SELECT 1 FROM transcription_workers WHERE id=? AND revoked_at IS NULL",
                    (worker_id,),
                ).fetchone():
                    raise HTTPException(404, "worker_not_found")
                if not body.library_ids.issubset(
                    r[0]
                    for r in db.execute(
                        "SELECT id FROM book_libraries WHERE storage_backend!='gdrive'"
                    )
                ):
                    raise HTTPException(404, "book_library_not_found")
                db.execute("DELETE FROM worker_book_libraries WHERE worker_id=?", (worker_id,))
                db.executemany(
                    "INSERT INTO worker_book_libraries(worker_id,library_id) VALUES(?,?)",
                    [(worker_id, key) for key in body.library_ids],
                )
            return {"library_ids": sorted(body.library_ids)}

        @router.put(
            "/transcription-workers/{worker_id}/libraries",
            dependencies=[Depends(auth.require_client), Depends(auth.require_owner)],
        )
        def set_libraries(worker_id: str, body: LibraryGrants):
            with service.database.connect(write=True) as db:
                if not db.execute(
                    "SELECT 1 FROM transcription_workers WHERE id=? AND revoked_at IS NULL",
                    (worker_id,),
                ).fetchone():
                    raise HTTPException(404, "worker_not_found")
                if not body.library_ids.issubset(
                    r[0] for r in db.execute("SELECT id FROM libraries WHERE enabled=1")
                ):
                    raise HTTPException(404, "library_not_found")
                db.execute("DELETE FROM worker_libraries WHERE worker_id=?", (worker_id,))
                db.executemany(
                    "INSERT INTO worker_libraries(worker_id,library_id) VALUES(?,?)",
                    [(worker_id, key) for key in body.library_ids],
                )
            return {"library_ids": sorted(body.library_ids)}

        @router.post(
            "/transcription-workers",
            dependencies=[Depends(auth.require_client), Depends(auth.require_owner)],
        )
        def create_worker_route(
            body: WorkerCreateRequest,
            response: Response,
            user: Annotated[dict, Depends(auth.require_session)],
        ):
            response.headers["Cache-Control"] = "no-store"
            return service.create_worker(user["id"], body.name)

        @router.delete(
            "/transcription-workers/{worker_id}",
            dependencies=[Depends(auth.require_client), Depends(auth.require_owner)],
        )
        def revoke_worker_route(worker_id: str, response: Response):
            response.headers["Cache-Control"] = "no-store"
            return service.revoke_worker(worker_id)

        @router.post(
            "/{podcast_id}/transcription-batch/preview", dependencies=[Depends(auth.require_client)]
        )
        def preview_batch_route(
            podcast_id: str,
            body: EpisodeBatch,
            user: Annotated[dict, Depends(auth.require_session)],
        ):
            return service.preview_batch(podcast_id, user["id"], body)

        @router.post(
            "/{podcast_id}/transcription-batch", dependencies=[Depends(auth.require_client)]
        )
        def enqueue_batch_route(
            podcast_id: str,
            body: TranscriptionBatch,
            user: Annotated[dict, Depends(auth.require_session)],
        ):
            return service.enqueue_batch(podcast_id, user["id"], body)

        @router.get("/episodes/{episode_id}/transcript")
        def get_episode_transcript_route(
            episode_id: str,
            user: Annotated[dict, Depends(auth.require_session)],
        ):
            return service.get_episode_transcript(episode_id, user)

        @router.post(
            "/episodes/{episode_id}/transcribe",
            dependencies=[Depends(auth.require_client)],
        )
        def enqueue_transcription_route(
            episode_id: str,
            user: Annotated[dict, Depends(auth.require_session)],
            body: EnqueueTranscriptionRequest | None = None,
        ):
            return service.enqueue_transcription(
                episode_id,
                user,
                body or EnqueueTranscriptionRequest(),
            )

        @router.delete(
            "/episodes/{episode_id}/transcribe",
            dependencies=[Depends(auth.require_client)],
        )
        def cancel_transcription_route(
            episode_id: str,
            user: Annotated[dict, Depends(auth.require_session)],
        ):
            return service.cancel_transcription(episode_id, user)

        @router.post("/transcription-jobs/claim")
        def claim_job_route(
            request: Request,
            body: ClaimJobRequest,
        ):
            worker = service.authenticate_worker(request)
            claimed = service.claim_job(worker, body)
            if claimed is None:
                return Response(status_code=204)
            return claimed

        @router.get("/transcription-jobs/{job_id}/audio")
        def stream_job_audio_route(
            job_id: str,
            request: Request,
            compact: int = Query(default=1, ge=0, le=1),
        ):
            worker = service.authenticate_worker(request)
            return service.stream_job_audio(job_id, worker, request=request, compact=bool(compact))

        @router.post("/transcription-jobs/{job_id}/progress")
        def progress_job_route(
            job_id: str,
            request: Request,
            body: ProgressRequest,
        ):
            worker = service.authenticate_worker(request)
            return service.report_progress(job_id, worker, body)

        @router.post("/transcription-jobs/{job_id}/complete")
        def complete_job_route(
            job_id: str,
            request: Request,
            body: CompleteJobRequest,
            idempotency_key: Annotated[str | None, Header(alias="Idempotency-Key")] = None,
        ):
            worker = service.authenticate_worker(request)
            return service.complete_job(job_id, worker, body, idempotency_key)

        @router.post("/transcription-jobs/{job_id}/fail")
        def fail_job_route(
            job_id: str,
            request: Request,
            body: FailJobRequest,
            idempotency_key: Annotated[str | None, Header(alias="Idempotency-Key")] = None,
        ):
            worker = service.authenticate_worker(request)
            return service.fail_job(job_id, worker, body, idempotency_key)

        return router

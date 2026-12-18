"""Owner-only projection of current compute leases and the latest node sample."""

import json
from datetime import timedelta
from typing import Annotated, Literal

from pydantic import BaseModel, Field

from wildstring.compute import WORKER_ONLINE_WINDOW_SEC

SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS worker_samples (
    worker_id TEXT PRIMARY KEY REFERENCES transcription_workers(id) ON DELETE CASCADE,
    received_at TEXT NOT NULL,
    hardware_since TEXT NOT NULL,
    hardware_key TEXT,
    sample TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS worker_completed_jobs
    ON compute_jobs(worker_id,status,completed_at DESC);
PRAGMA user_version=83;
COMMIT;
"""

Metric = Annotated[float, Field(ge=0, allow_inf_nan=False, strict=True)]


class GPU(BaseModel):
    name: str | None = Field(default=None, max_length=128)
    utilization_pct: Metric | None = Field(default=None, le=100)
    temperature_c: Metric | None = None
    used_mib: Metric | None = None
    total_mib: Metric | None = None
    allocated_mib: Metric | None = None
    reserved_mib: Metric | None = None
    peak_mib: Metric | None = None


class Tuning(BaseModel):
    mode: Literal["auto", "bounded", "fixed"] | None = None
    preference: Literal["auto", "batch", "interactive"] | None = None
    strategy: Literal["baseline", "batch", "interactive", "custom"] | None = None
    source: Literal["default", "file", "env", "cli", "measured"] | None = None
    prefetch: bool | None = None
    vocal_cache_enabled: bool | None = None
    idle_unload_sec: Metric | None = None
    chunk_target_sec: Metric | None = None
    vram_limit_mib: Metric | None = None
    wait_limit_sec: Metric | None = None


class Sample(BaseModel):
    # Only allow these fields to reach storage, never a whole status-page snapshot.
    gpu: GPU | None = None
    models_loaded: bool | None = None
    active_job_id: str | None = Field(default=None, max_length=128)
    version: str | None = Field(default=None, max_length=64)
    tuning: Tuning | None = None


class Capabilities(BaseModel):
    job_types: list[str] = Field(default_factory=list)
    engines: list[str] = Field(default_factory=list)
    device: str | None = None
    dtype: str | None = None
    chunk_target_sec: Metric | None = None
    voiceprint_backends: list[str] = Field(default_factory=list)
    lyrics_aligner: str | None = None
    lyrics_separator: str | None = None
    after_chunk: bool | None = None
    prefer_compact_nas_audio: bool | None = None
    prefetch_only: bool | None = None
    before_prefetch: bool | None = None
    priority_only: bool | None = None


def record(db, worker_id, sample, now):
    if sample is None:
        return
    # A cold GPU sensor returns no sample for the first poll. Do not discard the
    # previous baseline or mistake the first complete reading for a new card.
    gpu = sample.gpu
    # NVML and CUDA can report different usable MiB on one card. Compare
    # nominal GiB, keeping the actual measurement for display and tuning.
    key = json.dumps([gpu.name, gpu.total_mib]) if gpu and gpu.name and gpu.total_mib else None
    db.execute(
        """INSERT INTO worker_samples(worker_id,received_at,hardware_since,hardware_key,sample)
        VALUES (?,?,?,?,?)
        ON CONFLICT(worker_id) DO UPDATE SET
            received_at=excluded.received_at,
            hardware_since=CASE WHEN
                json_extract(hardware_key,'$[0]') <> json_extract(excluded.hardware_key,'$[0]')
                OR round(json_extract(hardware_key,'$[1]') / 1024.0)
                   <> round(json_extract(excluded.hardware_key,'$[1]') / 1024.0)
                THEN excluded.received_at ELSE hardware_since END,
            hardware_key=COALESCE(excluded.hardware_key,hardware_key),
            sample=excluded.sample""",
        (worker_id, now, now, key, sample.model_dump_json(exclude_none=True)),
    )


def _recent(db, worker_id, since):
    """Measure completed ASR audio against the union of lease intervals, prefetch included."""
    completed = db.execute(
        """SELECT completed_at,
           (julianday(started_at)-2440587.5)*86400 AS start,
           (julianday(completed_at)-2440587.5)*86400 AS end,
           json_extract(metrics_json,'$.audio_duration_sec') AS seconds,
           json_extract(metrics_json,'$.stage_seconds') AS stages
           FROM compute_jobs WHERE worker_id=? AND status='completed'
           AND started_at>=? AND job_type='transcribe' AND completed_at>started_at
           ORDER BY completed_at DESC LIMIT 10""",
        (worker_id, since),
    ).fetchall()
    audio = wall = 0
    last_end = 0
    count = 0
    for row in sorted(completed, key=lambda r: r["start"]):
        if type(row["seconds"]) not in (int, float) or row["seconds"] <= 0:
            continue
        audio += row["seconds"]
        wall += max(0, row["end"] - max(row["start"], last_end))
        last_end = max(last_end, row["end"])
        count += 1
    result = {"count": count, "speed": round(audio / wall, 2) if wall >= 1 else None}
    if completed:
        last = completed[0]
        stages = json.loads(last["stages"] or "{}")
        result.update(
            elapsed_sec=round(last["end"] - last["start"], 1),
            completed_at=last["completed_at"],
            stages={
                k: round(stages[k], 2)
                for k in (
                    "download",
                    "preprocess",
                    "model_load",
                    "inference",
                    "chunk_retries",
                    "voiceprint",
                    "upload",
                )
                if isinstance(stages, dict) and type(stages.get(k)) in (int, float)
            },
        )
    failure = db.execute(
        """SELECT error_code,completed_at FROM compute_jobs
        WHERE worker_id=? AND status='failed' AND completed_at>=?
        ORDER BY completed_at DESC LIMIT 1""",
        (worker_id, since),
    ).fetchone()
    if failure and (not completed or failure["completed_at"] > completed[0]["completed_at"]):
        result["failure"] = dict(failure)
    return result


def overview(db, workers, now):
    stamp = now.isoformat()
    cutoff = (now - timedelta(seconds=WORKER_ONLINE_WINDOW_SEC)).isoformat()
    samples = {row["worker_id"]: row for row in db.execute("SELECT * FROM worker_samples")}
    queue = dict.fromkeys(
        (
            "transcribe",
            "audiobook",
            "voiceprint_only",
            "lyrics_align",
            "paused",
            "retry",
            "expired",
            "prefetched",
        ),
        0,
    )
    for row in db.execute(
        """SELECT CASE WHEN b.paused THEN 'paused' WHEN j.retry_at>? THEN 'retry'
        WHEN j.book_id IS NOT NULL THEN 'audiobook' ELSE j.job_type END AS bucket,COUNT(*) AS n FROM compute_jobs j
        LEFT JOIN compute_batches b ON b.id=j.batch_id WHERE j.status='queued' GROUP BY bucket""",
        (stamp,),
    ):
        queue[row["bucket"]] = row["n"]
    running = {}
    leases = db.execute("""SELECT j.id,j.worker_id,j.job_type,j.stage,j.progress_chunk,j.total_chunks,
         j.elapsed_sec,j.prefetched,j.lease_expires_at,j.switch_chunk,
         json_extract(j.extra_options_json,'$.content_mode') AS content_mode,
         j.book_id IS NOT NULL AS audiobook,COALESCE(e.title,t.title,c.title) AS title
         FROM compute_jobs j LEFT JOIN podcast_episodes e ON e.id=j.episode_id
         LEFT JOIN tracks t ON t.id=j.track_id
         LEFT JOIN book_audiobook_chapters c ON c.book_id=j.book_id AND c.chapter_index=j.chapter_index
         WHERE j.status='running'
         ORDER BY j.prefetched,j.job_type='lyrics_align' DESC,j.started_at""")
    for row in leases:
        if not row["lease_expires_at"] or row["lease_expires_at"] < stamp:
            queue["expired"] += 1
            continue
        job = dict(row)
        if job["prefetched"]:
            queue["prefetched"] += 1
        running.setdefault(job.pop("worker_id"), []).append(job)
    for worker in workers:
        key = worker["id"]
        entry = samples.get(key)
        sampled = entry["received_at"] if entry else None
        sample = (
            json.loads(entry["sample"])
            if worker["online"] and sampled and sampled >= cutoff
            else {}
        )
        active_id = sample.pop("active_job_id", None)
        jobs = running.get(key, [])
        # A live lyric lease interrupts the episode even before the next heartbeat.
        if jobs and jobs[0]["job_type"] != "lyrics_align":
            jobs.sort(key=lambda j: (j["prefetched"], j["id"] != active_id))
        for i, job in enumerate(jobs):
            job["role"] = (
                "prefetched" if job.pop("prefetched") else ("suspended" if i else "active")
            )
            del job["lease_expires_at"], job["id"]
        worker.update(
            sampled_at=sampled,
            telemetry=sample or None,
            jobs=jobs,
            recent=_recent(db, key, entry["hardware_since"] if entry else worker["created_at"]),
        )
    return queue

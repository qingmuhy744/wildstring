"""SQLite schema for podcast transcription workers, jobs, and episode transcripts."""

from __future__ import annotations

import sqlite3

SCHEMA_SQL = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS transcription_workers (
    id TEXT PRIMARY KEY,
    owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    capabilities_json TEXT NOT NULL DEFAULT '{}',
    protocol_version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);
CREATE INDEX IF NOT EXISTS transcription_workers_owner
    ON transcription_workers(owner_user_id, revoked_at, created_at DESC);

CREATE TABLE IF NOT EXISTS podcast_transcription_jobs (
    id TEXT PRIMARY KEY,
    episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    requested_by_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
    job_type TEXT NOT NULL DEFAULT 'transcribe',
    status TEXT NOT NULL DEFAULT 'queued',
    worker_id TEXT REFERENCES transcription_workers(id) ON DELETE SET NULL,
    worker_name TEXT,
    stage TEXT NOT NULL DEFAULT 'queued',
    progress_chunk INTEGER NOT NULL DEFAULT 0,
    total_chunks INTEGER NOT NULL DEFAULT 0,
    elapsed_sec REAL NOT NULL DEFAULT 0,
    lease_expires_at TEXT,
    audio_fetch_mode TEXT NOT NULL DEFAULT 'source_first',
    extract_voiceprints INTEGER NOT NULL DEFAULT 1,
    hotwords_json TEXT NOT NULL DEFAULT '[]',
    prompt TEXT,
    language TEXT,
    extra_options_json TEXT NOT NULL DEFAULT '{}',
    error_code TEXT,
    error_detail TEXT,
    retryable INTEGER NOT NULL DEFAULT 1,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    complete_idempotency_key TEXT,
    fail_idempotency_key TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    started_at TEXT,
    completed_at TEXT
);
CREATE INDEX IF NOT EXISTS podcast_transcription_jobs_queue
    ON podcast_transcription_jobs(status, created_at);
CREATE INDEX IF NOT EXISTS podcast_transcription_jobs_episode
    ON podcast_transcription_jobs(episode_id, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS podcast_transcription_jobs_active_episode
    ON podcast_transcription_jobs(episode_id)
    WHERE status IN ('queued', 'running');

CREATE TABLE IF NOT EXISTS podcast_episode_transcripts (
    episode_id TEXT PRIMARY KEY REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    job_id TEXT REFERENCES podcast_transcription_jobs(id) ON DELETE SET NULL,
    status TEXT NOT NULL DEFAULT 'none',
    transcription_model TEXT,
    embedding_model TEXT,
    embedding_dim INTEGER,
    audio_source TEXT,
    audio_sha256 TEXT,
    audio_duration_sec REAL,
    segment_count INTEGER NOT NULL DEFAULT 0,
    speaker_count INTEGER NOT NULL DEFAULT 0,
    raw_segments_json TEXT NOT NULL DEFAULT '[]',
    polished_segments_json TEXT,
    cluster_embeddings_json TEXT NOT NULL DEFAULT '{}',
    cue_seeds_json TEXT NOT NULL DEFAULT '[]',
    speaker_map_json TEXT NOT NULL DEFAULT '{}',
    metrics_json TEXT NOT NULL DEFAULT '{}',
    updated_at TEXT NOT NULL
);
PRAGMA user_version = 80;
COMMIT;
"""


def migrate(connection: sqlite3.Connection) -> None:
    connection.executescript(SCHEMA_SQL)

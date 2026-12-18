"""Schema 82: preserve existing job IDs and transcript references in the shared queue."""

from wildstring import lyrics_alignment_schema, podcast_people_schema

SCHEMA = """
CREATE TABLE IF NOT EXISTS compute_batches (
    id TEXT PRIMARY KEY,
    podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
    created_by TEXT REFERENCES users(id) ON DELETE SET NULL,
    paused INTEGER NOT NULL DEFAULT 0,
    skipped INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS worker_libraries (
    worker_id TEXT NOT NULL REFERENCES transcription_workers(id) ON DELETE CASCADE,
    library_id TEXT NOT NULL REFERENCES libraries(id) ON DELETE CASCADE,
    PRIMARY KEY(worker_id,library_id)
);
"""

JOB_COLUMNS = """
CREATE TABLE new_jobs (
    id TEXT PRIMARY KEY,
    episode_id TEXT REFERENCES podcast_episodes(id) ON DELETE CASCADE,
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
    completed_at TEXT,
    track_id TEXT REFERENCES tracks(id) ON DELETE CASCADE,
    batch_id TEXT REFERENCES compute_batches(id) ON DELETE CASCADE,
    mode TEXT NOT NULL DEFAULT 'after_episode',
    target_worker TEXT REFERENCES transcription_workers(id) ON DELETE SET NULL,
    switch_chunk INTEGER,
    prefetched INTEGER NOT NULL DEFAULT 0,
    chunk_finished_at TEXT,
    version INTEGER NOT NULL DEFAULT 1,
    result_json TEXT,
    metrics_json TEXT,
    retry_at TEXT,
"""

INSTALL_JOBS = """
DROP TABLE compute_jobs;
ALTER TABLE new_jobs RENAME TO compute_jobs;
CREATE INDEX compute_jobs_queue ON compute_jobs(status,created_at);
CREATE INDEX compute_jobs_episode ON compute_jobs(episode_id,created_at DESC);
CREATE INDEX compute_jobs_batch ON compute_jobs(batch_id,status);
CREATE UNIQUE INDEX compute_active_episode ON compute_jobs(episode_id) WHERE status IN ('queued','running');
CREATE UNIQUE INDEX compute_active_track ON compute_jobs(track_id) WHERE status IN ('queued','running');
"""

UPGRADE = "".join(
    (
        "ALTER TABLE podcast_transcription_jobs RENAME TO compute_jobs;",
        JOB_COLUMNS,
        """
    CHECK ((episode_id IS NOT NULL AND track_id IS NULL AND job_type IN ('transcribe','voiceprint_only'))
           OR (track_id IS NOT NULL AND episode_id IS NULL AND job_type='lyrics_align'))
);
INSERT INTO new_jobs (id, episode_id, requested_by_user_id, job_type, status, worker_id, worker_name, stage, progress_chunk, total_chunks, elapsed_sec, lease_expires_at, audio_fetch_mode, extract_voiceprints, hotwords_json, prompt, language, extra_options_json, error_code, error_detail, retryable, attempt_count, complete_idempotency_key, fail_idempotency_key, created_at, updated_at, started_at, completed_at)
SELECT * FROM compute_jobs;
""",
        INSTALL_JOBS,
        """
UPDATE compute_jobs SET status='queued',stage='queued',worker_id=NULL,worker_name=NULL,
    started_at=NULL,lease_expires_at=NULL,progress_chunk=0,total_chunks=0 WHERE status='running';
""",
    )
)


def migrate(connection):
    # SQLite must rebuild the table to make episode_id nullable. RENAME updates
    # podcast_episode_transcripts.job_id before the replacement takes its name.
    upgrade = not connection.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='compute_jobs'"
    ).fetchone()
    connection.execute("PRAGMA foreign_keys=OFF")
    try:
        connection.executescript(
            "BEGIN IMMEDIATE;"
            + SCHEMA
            + (UPGRADE if upgrade else "")
            + lyrics_alignment_schema.SCHEMA
            + podcast_people_schema.SCHEMA
        )
        if connection.execute("PRAGMA foreign_key_check(podcast_episode_transcripts)").fetchone():
            raise ValueError("Transcript references an unknown job")
        connection.execute("PRAGMA user_version=82")
        connection.commit()
    finally:
        if connection.in_transaction:
            connection.rollback()
        connection.execute("PRAGMA foreign_keys=ON")


def add_book_jobs(connection):
    # Restored databases can have an older user_version with the widened table already present.
    if any(col[1] == "book_id" for col in connection.execute("PRAGMA table_info(compute_jobs)")):
        connection.execute("PRAGMA user_version=85")
        return
    # Keep job IDs and both incoming foreign keys when widening the target constraint.
    connection.execute("PRAGMA foreign_keys=OFF")
    try:
        connection.executescript(
            "".join(
                (
                    "BEGIN IMMEDIATE;",
                    JOB_COLUMNS,
                    """
            book_id TEXT,
            chapter_index INTEGER,
            FOREIGN KEY(book_id,chapter_index) REFERENCES book_audiobook_chapters(book_id,chapter_index) ON DELETE CASCADE,
            CHECK ((episode_id IS NOT NULL AND book_id IS NULL AND chapter_index IS NULL AND track_id IS NULL AND job_type IN ('transcribe','voiceprint_only'))
                OR (track_id IS NOT NULL AND episode_id IS NULL AND book_id IS NULL AND chapter_index IS NULL AND job_type='lyrics_align')
                OR (book_id IS NOT NULL AND chapter_index IS NOT NULL AND track_id IS NULL AND episode_id IS NULL AND job_type='transcribe'))
            );
            INSERT INTO new_jobs SELECT *,NULL,NULL FROM compute_jobs;
            """,
                    INSTALL_JOBS,
                    """
            CREATE INDEX compute_jobs_book ON compute_jobs(book_id,chapter_index,created_at DESC) WHERE book_id IS NOT NULL;
            CREATE UNIQUE INDEX compute_active_book ON compute_jobs(book_id,chapter_index) WHERE book_id IS NOT NULL AND status IN ('queued','running');
            CREATE TABLE worker_book_libraries (
                worker_id TEXT NOT NULL REFERENCES transcription_workers(id) ON DELETE CASCADE,
                library_id TEXT NOT NULL REFERENCES book_libraries(id) ON DELETE CASCADE,
                PRIMARY KEY(worker_id,library_id)
            );
            PRAGMA user_version=85;
            """,
                )
            )
        )
        for table in (
            "compute_jobs",
            "podcast_episode_transcripts",
            "lyric_alignment_applications",
        ):
            if connection.execute(f"PRAGMA foreign_key_check({table})").fetchone():
                raise ValueError("Invalid job reference")
        connection.commit()
    finally:
        if connection.in_transaction:
            connection.rollback()
        connection.execute("PRAGMA foreign_keys=ON")

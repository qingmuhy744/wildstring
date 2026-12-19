"""A completed alignment may be confirmed exactly once."""

SCHEMA = """
CREATE TABLE IF NOT EXISTS lyric_alignment_applications (
    request_digest TEXT PRIMARY KEY,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    job_id TEXT UNIQUE REFERENCES compute_jobs(id) ON DELETE CASCADE,
    applied_version INTEGER NOT NULL
);
"""

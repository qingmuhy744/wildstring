SCHEMA = """
CREATE TABLE IF NOT EXISTS podcast_people (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_people_batches (
    id TEXT PRIMARY KEY,
    person_id TEXT NOT NULL REFERENCES podcast_people(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL,
    hit_count INTEGER NOT NULL,
    reverted_at TEXT
);
CREATE TABLE IF NOT EXISTS podcast_episode_people (
    episode_id TEXT NOT NULL REFERENCES podcast_episode_transcripts(episode_id) ON DELETE CASCADE,
    speaker_id TEXT NOT NULL,
    name TEXT NOT NULL,
    person_id TEXT REFERENCES podcast_people(id),
    sample_model TEXT,
    sample_json TEXT,
    batch_id TEXT REFERENCES podcast_people_batches(id),
    previous_name TEXT,
    PRIMARY KEY (episode_id, speaker_id)
);
CREATE INDEX IF NOT EXISTS podcast_appearances ON podcast_episode_people(person_id, episode_id);
CREATE INDEX IF NOT EXISTS podcast_batch_hits ON podcast_episode_people(batch_id)
    WHERE batch_id IS NOT NULL;
CREATE TABLE IF NOT EXISTS podcast_speaker_rejections (
    episode_id TEXT NOT NULL REFERENCES podcast_episode_transcripts(episode_id) ON DELETE CASCADE,
    speaker_id TEXT NOT NULL,
    person_id TEXT NOT NULL REFERENCES podcast_people(id) ON DELETE CASCADE,
    PRIMARY KEY (episode_id, speaker_id, person_id)
);
"""

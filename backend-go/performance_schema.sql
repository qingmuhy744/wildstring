
-- Reuse sizes recorded by the multi-library build, without rewriting episode rows.
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_attribute WHERE attrelid='podcast_episodes'::regclass AND attname='media_bytes') THEN
        ALTER TABLE podcast_episodes RENAME COLUMN media_bytes TO file_size;
    END IF;
END $$;
ALTER TABLE podcast_episodes ADD COLUMN IF NOT EXISTS file_size bigint;

CREATE INDEX IF NOT EXISTS listening_recent ON listening_sessions(started_at DESC);
CREATE INDEX IF NOT EXISTS listening_user_recent ON listening_sessions(user_id,started_at DESC);
CREATE INDEX IF NOT EXISTS listening_track ON listening_sessions(track_id);

CREATE INDEX IF NOT EXISTS podcast_follows_show ON podcast_follows(show_id);
CREATE INDEX IF NOT EXISTS podcast_favorites_episode ON podcast_favorites(episode_id);
CREATE INDEX IF NOT EXISTS podcast_saved_episode ON podcast_saved_episodes(episode_id);
CREATE INDEX IF NOT EXISTS podcast_auto_episode ON podcast_automatic_saves(episode_id);
CREATE INDEX IF NOT EXISTS podcast_cache_episode ON podcast_playback_cache(episode_id);
CREATE INDEX IF NOT EXISTS podcast_resume_recent ON podcast_progress(user_id,updated_at DESC)
    WHERE position_seconds > 0 AND NOT completed;

CREATE INDEX IF NOT EXISTS books_library_recent ON books(library_id,added_at DESC) WHERE trashed_at IS NULL;
CREATE INDEX IF NOT EXISTS book_reading_user ON book_reading_progress(user_id);
CREATE INDEX IF NOT EXISTS book_listening_user ON book_listening_progress(user_id);
CREATE INDEX IF NOT EXISTS track_state_track ON user_track_state(track_id) WHERE track_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS playlist_tracks_track ON playlist_tracks(track_id) WHERE track_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS sessions_user ON sessions(user_id);
CREATE INDEX IF NOT EXISTS sessions_expiry ON sessions(expires_at);
CREATE INDEX IF NOT EXISTS recommendation_feedback_scope ON music_recommendation_feedback(user_id,scope);

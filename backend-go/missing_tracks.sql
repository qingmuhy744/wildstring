-- Fresh installations already have the individual entry keys in schema.sql.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid='user_track_state'::regclass AND attname='entry_id') THEN
        ALTER TABLE user_track_state
            DROP CONSTRAINT user_track_state_pkey,
            ALTER COLUMN track_id DROP NOT NULL,
            ADD COLUMN entry_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            ADD COLUMN snapshot jsonb,
            ADD UNIQUE (user_id, track_id),
            ADD CHECK ((track_id IS NULL) = (snapshot IS NOT NULL));
        ALTER TABLE playlist_tracks
            DROP CONSTRAINT playlist_tracks_pkey,
            ALTER COLUMN track_id DROP NOT NULL,
            ADD COLUMN entry_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            ADD COLUMN missing_id bigint REFERENCES user_track_state(entry_id),
            ADD UNIQUE (playlist_id, track_id),
            ADD CHECK (num_nonnulls(track_id, missing_id) = 1);
    END IF;
END $$;
CREATE INDEX missing_tracks_sha256_idx ON user_track_state ((snapshot->>'source_sha256')) WHERE track_id IS NULL;
CREATE INDEX playlist_missing_idx ON playlist_tracks (missing_id) WHERE missing_id IS NOT NULL;

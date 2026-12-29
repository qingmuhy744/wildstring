package main

import (
	"context"
	_ "embed"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

const migrationAdvisoryLockID int64 = 0x57535F4D49475231 // "WS_MIGR1"

type schemaMigration struct {
	version int
	name    string
	sql     string
	apply   func(context.Context, pgx.Tx) error
}

// Only the one-time upgrade and the offline SQLite import seed owner memberships.
const grantExistingOwners = `
INSERT INTO user_library_access(user_id,library_id,role)
 SELECT u.id,l.id,'manager' FROM users u CROSS JOIN libraries l WHERE u.profile='owner'
 ON CONFLICT(user_id,library_id) DO UPDATE SET role='manager';
INSERT INTO book_library_grants(library_id,user_id,role)
 SELECT l.id,u.id,'manager' FROM book_libraries l CROSS JOIN users u WHERE u.profile='owner'
 ON CONFLICT(library_id,user_id) DO UPDATE SET role='manager';
INSERT INTO podcast_libraries(id,name) VALUES('family','家庭播客库') ON CONFLICT DO NOTHING;
INSERT INTO podcast_library_members(library_id,user_id,role)
 SELECT 'family',id,'manager' FROM users WHERE profile='owner'
 ON CONFLICT(library_id,user_id) DO UPDATE SET role='manager';
`

//go:embed performance_schema.sql
var performanceSchema string

var schemaMigrations = []schemaMigration{
	{
		version: 1,
		name:    "migration_commits_guard",
		sql: `
CREATE TABLE IF NOT EXISTS migration_commits (
    job_id text PRIMARY KEY,
    kind text NOT NULL,
    committed_at timestamptz NOT NULL DEFAULT now()
);
`,
	},
	{
		version: 2,
		name:    "edit_history_and_lyrics_alignment",
		sql: `
CREATE TABLE IF NOT EXISTS track_edit_history (
    id text PRIMARY KEY,
    track_id text NOT NULL,
    library_id text NOT NULL,
    actor_id text NOT NULL,
    action text NOT NULL,
    before_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    after_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    note text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS track_edit_history_track_idx ON track_edit_history(track_id, created_at DESC);

CREATE TABLE IF NOT EXISTS album_edit_history (
    id text PRIMARY KEY,
    album_id text NOT NULL,
    library_id text NOT NULL,
    actor_id text NOT NULL,
    action text NOT NULL,
    before_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    after_state jsonb NOT NULL DEFAULT '{}'::jsonb,
    cover_data bytea,
    cover_media_type text,
    note text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS album_edit_history_album_idx ON album_edit_history(album_id, created_at DESC);

CREATE TABLE IF NOT EXISTS lyrics_alignment_jobs (
    id text PRIMARY KEY,
    track_id text NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    actor_id text NOT NULL,
    status text NOT NULL DEFAULT 'queued',
    model text NOT NULL DEFAULT 'native-heuristic',
    source_text text NOT NULL DEFAULT '',
    result jsonb NOT NULL DEFAULT '{}'::jsonb,
    error text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS lyrics_alignment_jobs_track_idx ON lyrics_alignment_jobs(track_id, created_at DESC);
`,
	},
	{
		version: 3,
		name:    "browse_index_performance",
		sql: `
CREATE INDEX IF NOT EXISTS tracks_library_trashed_sort_idx ON tracks(library_id, trashed, sort_key);
CREATE INDEX IF NOT EXISTS tracks_album_id_idx ON tracks((metadata->>'album_id')) WHERE NOT trashed;
CREATE INDEX IF NOT EXISTS music_jobs_library_status_idx ON music_jobs(library_id, status);
`,
	},
	{
		version: 4, name: "shared_read_only_music_sources",
		sql: `ALTER TABLE music_sources DROP CONSTRAINT IF EXISTS music_sources_root_key;
CREATE UNIQUE INDEX IF NOT EXISTS music_sources_library_root ON music_sources(library_id, root);`,
	},
	{
		version: 5, name: "podcast_follow_and_import_preferences",
		sql: normalizeImportedPodcasts + backfillSerialPreferences,
	},
	{
		version: 6, name: "restore_imported_inspection_snapshots",
		sql: normalizeImportedInspections,
	},
	{
		version: 7, name: "restore_imported_cover_drafts",
		apply: restoreImportedCoverDrafts,
	},
	{
		version: 8, name: "restore_imported_batch_covers",
		apply: restoreImportedBatchCovers,
	},
	{
		version: 9, name: "library_membership",
		sql: `ALTER TABLE users DROP CONSTRAINT users_profile_check;
UPDATE users SET profile='user' WHERE profile<>'owner';
ALTER TABLE users ADD CONSTRAINT users_profile_check CHECK(profile IN ('owner','user'));
UPDATE user_library_access g SET role='viewer' FROM users u WHERE u.id=g.user_id AND u.profile='user' AND g.role<>'viewer';
UPDATE book_library_grants g SET role='viewer' FROM users u WHERE u.id=g.user_id AND u.profile='user' AND g.role<>'viewer';
INSERT INTO book_library_grants(library_id,user_id,role)
 SELECT l.id,u.id,'viewer' FROM book_libraries l CROSS JOIN users u
 WHERE u.profile='user' AND to_jsonb(l)->>'default_access' IN ('all','public') ON CONFLICT DO NOTHING;
` + grantExistingOwners + `
ALTER TABLE libraries DROP COLUMN IF EXISTS default_access;
ALTER TABLE book_libraries DROP COLUMN IF EXISTS default_access;` + missingTrackMigration,
	},
	{
		version: 10, name: "podcast_libraries",
		sql: `DO $$
BEGIN
 IF to_regclass('podcast_directories') IS NOT NULL THEN
  INSERT INTO podcast_libraries(id,name,require_confirmation)
   SELECT id,CASE WHEN id='family' AND name='共享播客' THEN '家庭播客库' ELSE name END,require_confirmation
   FROM podcast_directories ON CONFLICT(id) DO UPDATE SET require_confirmation=excluded.require_confirmation;
  INSERT INTO podcast_library_members(library_id,user_id,role,displayed)
   SELECT library_id,user_id,role,displayed FROM podcast_directory_members ON CONFLICT DO NOTHING;
  INSERT INTO podcast_library_shows(library_id,show_id,added_at)
   SELECT library_id,show_id,published_at FROM podcast_publications ON CONFLICT DO NOTHING;
 END IF;
 INSERT INTO podcast_libraries(id,name) VALUES('family','家庭播客库') ON CONFLICT DO NOTHING;
 INSERT INTO podcast_library_members(library_id,user_id,role)
 SELECT 'family',id,'manager' FROM users WHERE profile='owner' ON CONFLICT DO NOTHING;
 IF to_regclass('podcast_catalog_access') IS NOT NULL THEN
  INSERT INTO podcast_library_members(library_id,user_id)
   SELECT DISTINCT 'family',user_id FROM podcast_catalog_access ON CONFLICT DO NOTHING;
 END IF;
END $$;
INSERT INTO podcast_library_members(library_id,user_id)
 SELECT DISTINCT 'family',user_id FROM podcast_follows ON CONFLICT DO NOTHING;
INSERT INTO podcast_library_shows(library_id,show_id)
 SELECT 'family',id FROM podcast_shows ON CONFLICT DO NOTHING;
UPDATE media_submissions SET status='published', updated_at=now()
 WHERE kind='podcast' AND status='pending' AND EXISTS(
 SELECT FROM podcast_library_shows p WHERE p.library_id=media_submissions.library_id AND p.show_id=data->>'show_id');
DROP TABLE IF EXISTS podcast_catalog_access,podcast_catalog_settings,podcast_publications,podcast_directory_members,podcast_directories;`,
	},
	{version: 11, name: "library_query_indexes_and_podcast_sizes", sql: performanceSchema},
	{version: 12, name: "server_managed_ai_access", sql: migrateAgentAccess},
}

func runMigrations(ctx context.Context, db *pgxpool.Pool) error {
	conn, err := db.Acquire(ctx)
	if err != nil {
		return fmt.Errorf("acquire migration connection: %w", err)
	}
	defer conn.Release()

	if _, err := conn.Exec(ctx, `SELECT pg_advisory_lock($1)`, migrationAdvisoryLockID); err != nil {
		return fmt.Errorf("acquire migration advisory lock: %w", err)
	}
	defer func() {
		_, _ = conn.Exec(context.Background(), `SELECT pg_advisory_unlock($1)`, migrationAdvisoryLockID)
	}()

	if _, err := conn.Exec(ctx, `
CREATE TABLE IF NOT EXISTS schema_migrations (
    version integer PRIMARY KEY,
    name text NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT now()
);
`); err != nil {
		return fmt.Errorf("create schema_migrations table: %w", err)
	}

	for _, m := range schemaMigrations {
		var applied bool
		if err := conn.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM schema_migrations WHERE version=$1)`, m.version).Scan(&applied); err != nil {
			return fmt.Errorf("check migration %d: %w", m.version, err)
		}
		if applied {
			continue
		}
		tx, err := conn.Begin(ctx)
		if err != nil {
			return fmt.Errorf("begin migration %d: %w", m.version, err)
		}
		if m.apply != nil {
			err = m.apply(ctx, tx)
		} else {
			_, err = tx.Exec(ctx, m.sql)
		}
		if err != nil {
			_ = tx.Rollback(ctx)
			return fmt.Errorf("apply migration %d (%s): %w", m.version, m.name, err)
		}
		if _, err := tx.Exec(ctx, `INSERT INTO schema_migrations(version, name) VALUES($1, $2)`, m.version, m.name); err != nil {
			_ = tx.Rollback(ctx)
			return fmt.Errorf("record migration %d (%s): %w", m.version, m.name, err)
		}
		if err := tx.Commit(ctx); err != nil {
			return fmt.Errorf("commit migration %d (%s): %w", m.version, m.name, err)
		}
	}
	return nil
}

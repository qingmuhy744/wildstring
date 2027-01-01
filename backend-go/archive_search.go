package main

import (
	"context"
	"errors"
	"log"
	"time"

	"github.com/jackc/pgx/v5"
)

type archiveSearchBatch struct {
	kind, source string
	limit        int
}

// Read primary keys in order and commit one bounded batch at a time.
// Each audiobook transcription job can be indexed independently.
var archiveSearchBatches = []archiveSearchBatch{
	{"ebook", "SELECT id FROM books WHERE trashed_at IS NULL AND lower(path) ~ '[.](epub|txt|mobi|azw3)$'", 1},
	{"audiobook", "SELECT id FROM compute_jobs WHERE book_id IS NOT NULL AND job_type='transcribe' AND status='completed'", 8},
	{"podcast", "SELECT episode_id AS id FROM podcast_episode_transcripts WHERE status='ready'", 8},
	{"lyrics", "SELECT id FROM tracks WHERE NOT trashed AND lyrics IS NOT NULL", 32},
}

func (s *server) indexArchiveBatch(ctx context.Context, batch archiveSearchBatch) (bool, error) {
	// Lock the source before projecting it. An edit either precedes the
	// refresh or replaces its results through the normal write trigger.
	var done bool
	err := s.db.QueryRow(ctx, `WITH batch AS MATERIALIZED (
   SELECT id FROM (`+batch.source+`) src
   WHERE id > coalesce((SELECT last_id FROM archive_search_progress WHERE source_kind=$1),'')
     AND NOT EXISTS (SELECT FROM archive_search_state WHERE source_kind=$1 AND source_id=src.id)
   ORDER BY id LIMIT $2 FOR UPDATE OF src
 ), indexed AS MATERIALIZED (
   SELECT id,refresh_archive_search($1,id) FROM batch
 )
 UPDATE archive_search_progress SET last_id=coalesce((SELECT max(id) FROM indexed),last_id),
   complete=(SELECT count(*) FROM indexed)<$2
 WHERE source_kind=$1 AND NOT complete RETURNING complete`, batch.kind, batch.limit).Scan(&done)
	if errors.Is(err, pgx.ErrNoRows) {
		return true, nil
	}
	return done, err
}

func (s *server) backfillArchiveSearch(ctx context.Context) {
	for _, batch := range archiveSearchBatches {
		for ctx.Err() == nil {
			done, err := s.indexArchiveBatch(ctx, batch)
			if err != nil {
				if ctx.Err() == nil {
					log.Printf("archive search backfill %s: %v", batch.kind, err)
				}
				break
			}
			if done {
				break
			}
			// Return the pool connection before yielding to foreground requests.
			select {
			case <-ctx.Done():
				return
			case <-time.After(25 * time.Millisecond):
			}
		}
	}
}

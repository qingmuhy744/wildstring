package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type watchSelectCounter struct {
	sourceFileSelects atomic.Int64
}

func (c *watchSelectCounter) TraceQueryStart(ctx context.Context, _ *pgx.Conn, data pgx.TraceQueryStartData) context.Context {
	if strings.Contains(data.SQL, "FROM music_source_files") && strings.HasPrefix(strings.TrimSpace(data.SQL), "SELECT") {
		c.sourceFileSelects.Add(1)
	}
	return ctx
}

func (*watchSelectCounter) TraceQueryEnd(context.Context, *pgx.Conn, pgx.TraceQueryEndData) {}

func TestMusicWatchBatchCompareAndScopeDispatch(t *testing.T) {
	ctx, fixture := isolatedContractServer(t)
	counter := &watchSelectCounter{}
	config := fixture.db.Config()
	config.ConnConfig.Tracer = counter
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s := &server{db: db, media: fixture.media}

	source := t.TempDir()
	writeAudio := func(rel, title, album string) {
		t.Helper()
		full := filepath.Join(source, rel)
		if err := os.MkdirAll(filepath.Dir(full), 0o755); err != nil {
			t.Fatal(err)
		}
		splitFFmpeg(t, "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-c:a", "libmp3lame",
			"-metadata", "title="+title, "-metadata", "album="+album, "-metadata", "artist=Watcher", full)
	}
	// Seed 400 already-imported tracks so an N-query implementation would issue 400 SELECTs.
	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
		INSERT INTO libraries(id,name) VALUES('lib','Music');
		INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
		INSERT INTO music_sources(id,library_id,root,watch_enabled) VALUES('src','lib',$1,true);
		INSERT INTO music_intake_settings(library_id,enabled,interval_seconds,stable_seconds) VALUES('lib',true,15,5)`,
		pgx.QueryExecModeSimpleProtocol, source); err != nil {
		t.Fatal(err)
	}
	sample := filepath.Join(source, "Imported", "000.mp3")
	writeAudio("Imported/000.mp3", "Old 0", "Imported")
	info, err := os.Stat(sample)
	if err != nil {
		t.Fatal(err)
	}
	batch := &pgx.Batch{}
	for i := range 400 {
		rel := fmt.Sprintf("Imported/%03d.mp3", i)
		if i > 0 {
			if err := os.Link(sample, filepath.Join(source, rel)); err != nil {
				t.Fatal(err)
			}
		}
		batch.Queue(`INSERT INTO music_source_files(source_id,path,size_bytes,mtime_ns,status,observation,portable_observation,cue_observation)
			VALUES('src',$1,$2,$3,'imported','','','')`, rel, info.Size(), info.ModTime().UnixNano())
	}
	if err := db.SendBatch(ctx, batch).Close(); err != nil {
		t.Fatal(err)
	}

	// Add AlbumBatchReady (4 stable files), AlbumMixed (1 stable + 1 unstable), and zzz_new.mp3.
	for i := range 4 {
		writeAudio(fmt.Sprintf("AlbumBatchReady/%02d.mp3", i+1), fmt.Sprintf("Ready %d", i+1), "Ready Album")
	}
	writeAudio("AlbumMixed/ready.mp3", "Mixed Ready", "Mixed Album")
	writeAudio("AlbumMixed/unstable.mp3", "Mixed Unstable", "Mixed Album")
	writeAudio("zzz_new.mp3", "Late File", "Late Album")

	// Round 1: observe all new files in one pass.
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if got := counter.sourceFileSelects.Load(); got != 1 {
		t.Fatalf("expected exactly 1 SELECT on music_source_files, got %d", got)
	}

	// Age AlbumBatchReady and AlbumMixed/ready.mp3 past stable_seconds, keep unstable.mp3 and zzz_new.mp3 fresh.
	if _, err := db.Exec(ctx, `UPDATE music_source_files SET observed_at=now()-interval '10 seconds'
		WHERE path LIKE 'AlbumBatchReady/%' OR path='AlbumMixed/ready.mp3';
		UPDATE music_sources SET watch_checked=NULL`); err != nil {
		t.Fatal(err)
	}
	counter.sourceFileSelects.Store(0)
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if got := counter.sourceFileSelects.Load(); got != 1 {
		t.Fatalf("expected 1 SELECT in round 2, got %d", got)
	}
	var jobScope string
	if err := db.QueryRow(ctx, `SELECT source_path FROM music_jobs WHERE status='queued'`).Scan(&jobScope); err != nil {
		t.Fatal(err)
	}
	if jobScope != "AlbumBatchReady" {
		t.Fatalf("expected batch dispatch for AlbumBatchReady, got %q", jobScope)
	}
	var zzzCount int
	if err := db.QueryRow(ctx, `SELECT count(*) FROM music_source_files WHERE path='zzz_new.mp3'`).Scan(&zzzCount); err != nil || zzzCount != 1 {
		t.Fatalf("expected zzz_new.mp3 to be observed without early break, count=%d err=%v", zzzCount, err)
	}

	// Execute the single AlbumBatchReady job and confirm all 4 files were imported together.
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var importedReady int
	if err := db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE library_id='lib' AND metadata->>'album'='Ready Album'`).Scan(&importedReady); err != nil || importedReady != 4 {
		t.Fatalf("expected 4 tracks imported from AlbumBatchReady batch job, got %d err=%v", importedReady, err)
	}

	// Round 3: AlbumMixed has 1 ready and 1 unstable file, so only AlbumMixed/ready.mp3 may be dispatched.
	if _, err := db.Exec(ctx, `UPDATE music_sources SET watch_checked=NULL`); err != nil {
		t.Fatal(err)
	}
	if err := s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, `SELECT source_path FROM music_jobs WHERE status='queued'`).Scan(&jobScope); err != nil {
		t.Fatal(err)
	}
	if jobScope != "AlbumMixed/ready.mp3" {
		t.Fatalf("expected single-file dispatch for AlbumMixed/ready.mp3, got %q", jobScope)
	}
	if err := s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var unstableImported int
	if err := db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE library_id='lib' AND metadata->>'title'='Mixed Unstable'`).Scan(&unstableImported); err != nil || unstableImported != 0 {
		t.Fatalf("unstable file must not be imported early, count=%d err=%v", unstableImported, err)
	}
}

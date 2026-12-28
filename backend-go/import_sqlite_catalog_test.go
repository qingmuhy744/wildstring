package main

import (
	"bytes"
	"context"
	"database/sql"
	"github.com/jackc/pgx/v5/pgxpool"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestImportAlbumAssetsAndTrash(t *testing.T) {
	fx := buildSQLiteFixture(t)
	ctx := context.Background()
	check := func(e error) {
		t.Helper()
		if e != nil {
			t.Fatal(e)
		}
	}
	d, e := sql.Open("sqlite", fx.SQLitePath)
	check(e)
	_, e = d.Exec(`INSERT INTO library_trash(id,library_id,album_id,entries,created_at,created_by)
 SELECT 'trash1',library_id,album_id,json_array(json_object('track_id',id,'path',path)),'2026-12-25T10:00:00Z','admin' FROM tracks WHERE path='03-rain.m4a';
 UPDATE tracks SET extra=json_set(COALESCE(extra,'{}'),'$.composers',json_array('Fixture Writer')) WHERE path='01-beijing.mp3';
 UPDATE tracks SET status='missing' WHERE path='03-rain.m4a';
 UPDATE track_metadata SET overrides='{"title":"Saved"}' WHERE track_id=?;
 INSERT INTO metadata_origins VALUES(?,'title','musicbrainz:fixture')`, fx.TrackIDs[0], fx.TrackIDs[0])
	check(e)
	check(d.Close())
	check(os.MkdirAll(filepath.Join(fx.DataDir, "trash", "trash1"), 0700))
	check(os.Rename(filepath.Join(fx.DataDir, "library", "03-rain.m4a"), filepath.Join(fx.DataDir, "trash", "trash1", "03-rain.m4a")))
	for name, text := range map[string]string{"01-beijing.LRC": "[00:01.00]fixture LRC", "02-harbor.txt": "fixture TXT", "03-rain.lrc": "[00:02.10]archived"} {
		check(os.WriteFile(filepath.Join(fx.DataDir, "library", name), []byte(text), 0600))
	}
	pool := openMigrationTestPG(t, "test_import_album_trash")
	md := filepath.Join(t.TempDir(), "go-media")
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(md, ".agent-secrets"))
	t.Setenv("WILDSTRING_GO_MEDIA_DIR", md)
	_, e = importSQLite(ctx, pool, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: md})
	check(e)
	root, e := os.OpenRoot(md)
	check(e)
	defer root.Close()
	s := server{db: pool, media: root}
	grantImportedMusic(t, pool)
	var composer string
	check(pool.QueryRow(ctx, "SELECT a.name FROM track_artists ta JOIN artists a ON a.id=ta.artist_id WHERE ta.track_id=$1 AND ta.role='composer'", fx.TrackIDs[0]).Scan(&composer))
	if composer != "Fixture Writer" {
		t.Fatalf("composer index: %q", composer)
	}
	var trashed bool
	check(pool.QueryRow(ctx, "SELECT trashed FROM tracks WHERE id=$1", fx.TrackIDs[2]).Scan(&trashed))
	if !trashed {
		t.Fatal("archived track exposed")
	}
	r := httptest.NewRequest("POST", "/restore", nil)
	r.SetPathValue("trash", "trash1")
	check(s.restoreMusicTrash(httptest.NewRecorder(), r, user{ID: "admin", Profile: "owner", Enabled: true}))
	for i, expected := range []string{"fixture LRC", "fixture TXT", "archived"} {
		var actual, path string
		check(pool.QueryRow(ctx, `SELECT lyrics#>>'{lines,0,text}',relative_path FROM tracks WHERE id=$1 AND NOT trashed AND metadata->>'status'='available'`, fx.TrackIDs[i]).Scan(&actual, &path))
		if actual != expected {
			t.Fatalf("%s, want %s", actual, expected)
		}
		if _, e := root.Stat(path); e != nil {
			t.Fatal(e)
		}
		lyrics, e := readSidecar(root, path)
		check(e)
		if lyrics == nil {
			t.Fatalf("rescan loses sidecar for %s", path)
		}
	}
	id := fx.TrackIDs[0]
	tx, e := pool.Begin(ctx)
	check(e)
	defer tx.Rollback(ctx)
	ver, _, over, e := loadMetadataEdit(ctx, tx, id)
	check(e)
	origins, e := loadMetadataOrigins(ctx, tx, id, over)
	check(e)
	if origins["title"] != "musicbrainz:fixture" {
		t.Fatal(origins)
	}
	var before string
	check(tx.QueryRow(ctx, "SELECT metadata->>'album_id' FROM tracks WHERE id=$1", id).Scan(&before))
	over["title"] = "Title edit"
	doc, e := saveMetadataEdit(ctx, tx, id, ver, over, trackRecord{})
	check(e)
	if doc["album_id"] != before {
		t.Fatal("title-only edit split imported album")
	}
	over["album"] = "Different"
	doc, e = saveMetadataEdit(ctx, tx, id, ver+1, over, trackRecord{})
	check(e)
	if doc["album_id"] == before {
		t.Fatal("changing the album must regroup the recording")
	}
}

func TestImportMissingOriginal(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	fx := buildSQLiteFixture(t)
	if err := os.Remove(filepath.Join(fx.DataDir, "library", "01-beijing.mp3")); err != nil {
		t.Fatal(err)
	}
	var report bytes.Buffer
	opts := sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name(), dryRun: true, out: &report}
	if _, err := importSQLite(ctx, nil, opts); err != nil || !strings.Contains(report.String(), fx.TrackIDs[0]) || !strings.Contains(report.String(), "missing=1") {
		t.Fatalf("preflight did not identify the missing track: %v", err)
	}
	opts.dryRun = false
	if _, err := importSQLite(ctx, s.db, opts); err == nil || !strings.Contains(err.Error(), "missing 1 required media") {
		t.Fatalf("missing track must prevent commit: %v", err)
	}
	var empty bool
	if err := s.db.QueryRow(ctx, "SELECT NOT EXISTS(SELECT FROM users) AND NOT EXISTS(SELECT FROM tracks)").Scan(&empty); err != nil || !empty {
		t.Fatalf("partial import: %v", err)
	}
}

// Restoration preserves the original read grants. Tests for later edits grant
// the fixture account a role explicitly, just as an owner does after upgrade.
func grantImportedMusic(t *testing.T, pool *pgxpool.Pool) {
	t.Helper()
	if _, err := pool.Exec(t.Context(), `UPDATE user_library_access SET role='manager' WHERE user_id='admin'`); err != nil {
		t.Fatal(err)
	}
}

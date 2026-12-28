package main

import (
	"crypto/sha256"
	"database/sql"
	"fmt"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestImportSQLiteMusicIntake(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if err := runMigrations(ctx, s.db); err != nil {
		t.Fatal(err)
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	fx := buildSQLiteFixture(t)
	src, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	var library string
	if err = src.QueryRow("SELECT id FROM libraries").Scan(&library); err != nil {
		t.Fatal(err)
	}
	root := filepath.Join(fx.DataDir, "source")
	path := filepath.Join(root, "new", "song.mp3")
	if err = os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=1", "-c:a", "libmp3lame", path)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("audio fixture: %v %s", err, out)
	}
	audio, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	stage := filepath.Join(fx.DataDir, "intake", "legacy", "2")
	if err = os.MkdirAll(stage, 0700); err != nil {
		t.Fatal(err)
	}
	snapshot := filepath.Join(stage, "source.mp3")
	if err = os.WriteFile(snapshot, make([]byte, len(audio)), 0600); err != nil {
		t.Fatal(err)
	}
	approved := filepath.Join(fx.DataDir, "intake", "accepted", "1")
	if err = os.MkdirAll(approved, 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.Link(path, filepath.Join(root, "approved.mp3")); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(approved, "source.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(stage, "source.lrc"), []byte("[00:00.00]test line"), 0600); err != nil {
		t.Fatal(err)
	}
	_, err = src.Exec(`
		INSERT INTO library_sources SELECT id,'inbox',?,1 FROM libraries;
		INSERT INTO intake_settings SELECT id,1,90,300,6,'{"partial_suffixes":[".busy"],"wait_for_album":true}' FROM libraries;
		INSERT INTO intake_items(id,library_id,source_root,source_path,signature,state,metadata,issues,staged,staged_sha256,overrides,version,changed_at,updated_at)
		SELECT 'legacy',library_id,root,'new/song.mp3',json_object('audio',json_array(1,2,?2,?3),'cues',json_array()),'review',
			'{"title":"untagged","artists":[]}', '["missing_album"]','legacy/2/source.mp3',?4,
			'{"title":"Original choice","artists":["Fixture"]}',3,1234,1235 FROM library_sources;
		INSERT INTO intake_items(id,library_id,source_root,source_path,signature,state,staged,staged_sha256,overrides,version,changed_at,updated_at)
			SELECT 'accepted',library_id,source_root,'approved.mp3',signature,'approved','accepted/1/source.mp3',staged_sha256,
				'{"title":"Approved earlier","artists":["Fixture"],"album":"Old album"}',2,1234,1234 FROM intake_items;
		INSERT INTO intake_items(id,library_id,source_root,source_path,signature,state,changed_at,updated_at)
			SELECT 'detached',library_id,'/unbound','unbound.mp3','{"audio":[0,0,8,99]}','waiting',1234,1235 FROM library_sources;
		INSERT INTO intake_items(id,library_id,source_root,source_path,signature,state,issues,version,changed_at,updated_at)
			SELECT 'failed',library_id,root,'bad.mp3','{"audio":[0,0,8,99]}','failed','["source_missing"]',4,1234,1235 FROM library_sources;`,
		root, info.Size(), info.ModTime().UnixNano(), fmt.Sprintf("%x", sha256.Sum256(audio)))
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(s.media.Name(), ".agent-secrets"))
	opts := sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: s.media.Name(), dryRun: true}
	if _, err = importSQLite(ctx, nil, opts); err == nil || !strings.Contains(err.Error(), "changed intake snapshot") {
		t.Fatalf("corrupt snapshot accepted: %v", err)
	}
	if err = os.WriteFile(snapshot, audio, 0600); err != nil {
		t.Fatal(err)
	}
	reports, err := importSQLite(ctx, nil, opts)
	if err != nil {
		t.Fatal(err)
	}
	if !slices.ContainsFunc(reports, func(report sqliteDomainReport) bool {
		return report.Table == "intake_items" && report.Source == 4 && report.Skipped == 1
	}) {
		t.Fatal("unbound source missing from the preflight report")
	}
	if _, err = s.media.Stat("intake"); !os.IsNotExist(err) {
		t.Fatal("dry run changed intake media", err)
	}
	opts.dryRun = false
	if _, err = importSQLite(ctx, s.db, opts); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("X-Wildstring-Library", library)
	settings, err := readMusicIntakeSettings(r, s.db, library)
	if err != nil || !settings.Enabled || settings.Version != 6 || settings.Interval != 90 || settings.Stable != 300 || !settings.DownloadPolicy.WaitForAlbum || !slices.Equal(settings.DownloadPolicy.PartialSuffixes, []string{".busy"}) {
		t.Errorf("intake settings lost: %+v %v", settings, err)
	}
	grantImportedMusic(t, s.db)
	owner := user{ID: fx.AdminUser, Profile: "owner", Enabled: true}
	items, err := s.listIntakeRows(r, owner)
	if err != nil || len(items) != 3 || items[0].Error == nil || *items[0].Error != "source_missing" || items[0].Version != 4 {
		t.Fatal("missing pending items", items, err)
	}
	review := items[1].Review
	if review == nil || review.ID != "legacy" || review.Version != 3 || review.State != "review" || review.Metadata["title"] != "untagged" || review.Overrides["title"] != "Original choice" || !slices.Equal(review.Issues, []string{"missing_album"}) {
		t.Fatal("review changed", review)
	}
	approve := httptest.NewRequest("POST", "/", strings.NewReader(`{"version":3,"overrides":{"album":"New album"}}`))
	approve.Header = r.Header
	approve.SetPathValue("item", review.ID)
	if err = s.approveMusicIntake(httptest.NewRecorder(), approve, owner); err != nil {
		t.Fatal(err)
	}
	if err = s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	var imported bool
	err = s.db.QueryRow(ctx, `SELECT metadata->>'title'='Original choice' AND metadata->>'album'='New album' AND lyrics::text LIKE '%test line%'
		FROM tracks t JOIN music_source_files f ON t.id=f.track_id WHERE f.path='new/song.mp3'`).Scan(&imported)
	if err != nil || !imported {
		t.Fatal("approved review was not published with its sidecar and overrides", err)
	}
	if err = s.scanMusicWatches(ctx); err != nil {
		t.Fatal(err)
	}
	if err = s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	err = s.db.QueryRow(ctx, `SELECT metadata->>'title'='Approved earlier'
		FROM tracks t JOIN music_source_files f ON t.id=f.track_id WHERE f.path='approved.mp3'`).Scan(&imported)
	if err != nil || !imported {
		t.Fatal("pre-approved item not resumed by the watcher", err)
	}
	// Exercise the restored policy and stable period without waiting five minutes.
	if err = os.WriteFile(filepath.Join(root, "next.mp3"), audio, 0600); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(root, "download.busy")
	if err = os.WriteFile(marker, nil, 0600); err != nil {
		t.Fatal(err)
	}
	for i, age := range []int{0, 301, 301, 250, 301} {
		if i == 2 {
			if err = os.Remove(marker); err != nil {
				t.Fatal(err)
			}
		}
		if _, err = s.db.Exec(ctx, "UPDATE music_sources SET watch_checked=NULL"); err != nil {
			t.Fatal(err)
		}
		if _, err = s.db.Exec(ctx, "UPDATE music_source_files SET observed_at=now()-make_interval(secs=>$1) WHERE path='next.mp3'", age); err != nil {
			t.Fatal(err)
		}
		if err = s.scanMusicWatches(ctx); err != nil {
			t.Fatal(err)
		}
		var queued bool
		err = s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM music_jobs WHERE status='queued' AND source_path='next.mp3')").Scan(&queued)
		if err != nil || queued != (i == 4) {
			t.Fatalf("watch pass %d queued=%v: %v", i, queued, err)
		}
	}
}

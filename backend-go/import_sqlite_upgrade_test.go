package main

import (
	"context"
	"database/sql"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// Use the released SQLite schema, including the defaults of tables that the
// normal music fixture never populates. Exercise the failures seen on upgrade:
// epoch timestamps, empty chapter bodies and lost authorization/worker results.
func TestImportSQLiteReaderAndJobs(t *testing.T) {
	fx := buildSQLiteFixture(t)
	if fx.SchemaVer != 88 {
		t.Skip("requires schema 88")
	}
	ctx := context.Background()
	source, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()
	_, err = source.Exec(`
		PRAGMA user_version=89;
        CREATE TABLE book_pdf_stickies(book_id TEXT,user_id TEXT,sha256 TEXT,page INTEGER,id TEXT,x REAL,y REAL,text TEXT,strokes_json TEXT,version INTEGER);
        INSERT INTO book_pdf_stickies SELECT book_id,'admin',sha256,0,'aa713780-a85c-48dd-8ddc-1ce13e666c33',0.50,0.25,'便签','[]',2 FROM book_ebooks;
        INSERT INTO podcast_resource_state(episode_id,protected,zero_since,version) VALUES ('ep-1',0,1793896337.3668807,3);
		INSERT INTO podcast_resource_refs(user_id,episode_id,manual,automatic,created_at) VALUES('admin','ep-1',0,1,0);
		INSERT INTO compute_jobs(id,episode_id,status,result_json,created_at,updated_at)
			VALUES ('job','ep-1','completed','{"duration":2}',datetime('now','-1 day'),datetime('now','-1 day'));
		INSERT INTO podcast_episode_transcripts(episode_id,job_id,status,raw_segments_json,polished_segments_json,speaker_map_json,updated_at)
			VALUES ('ep-1','job','ready','[{"text":"one","start":0,"end":2,"speaker":"S1","chunk":0}]',
                '[{"text":"two","start":0,"end":2,"speaker":"S1","chunk":0}]','{"0:S1":"主持人"}',datetime('now'));
		INSERT INTO compute_jobs(id,episode_id,status,attempt_count,worker_name,lease_expires_at,created_at,updated_at)
			VALUES ('retry','ep-1','running',1,'retired',datetime('now','-1 hour'),datetime('now'),datetime('now'));
		INSERT INTO oauth_clients(client_id,name,redirect_uris,token_endpoint_auth_method,registration_source,created_at)
			VALUES ('c','test','["https://example.org/return"]','none','dynamic',datetime('now'));
		INSERT INTO oauth_grants(id,client_id,user_id,scopes,created_at)
			VALUES ('g','c','admin','["library:read","books:review"]',datetime('now'));
		INSERT INTO agent_credentials(id,user_id,name,scopes,token_hash,oauth_grant_id,created_at,expires_at,revoked_at)
			VALUES ('a','admin','test','["library:read"]','fixture','g',datetime('now'),datetime('now','+1 hour'),datetime('now'));
		UPDATE agent_conversations SET scope='book',book_id='bk-1' WHERE id='conv-1';
		INSERT INTO agent_message_sources(message_id,sources) VALUES('msg-2','[{"spine_index":1}]');
		UPDATE book_ebooks SET format='txt',cache_key='fixture-v9' WHERE book_id='bk-1';
		INSERT INTO book_ebook_chapters(book_id,spine_index,title,level,block_count,char_count,start_global_char)
			VALUES ('bk-1',0,'章',1,1,2,0);
		INSERT INTO book_audiobook_files(book_id,file_index,managed_path,relative_name,duration_ms,file_size,sha256,start_book_ms)
			SELECT book_id,0,managed_path,'a.mp3',6000,file_size,sha256,0 FROM book_ebooks;
		INSERT INTO book_audiobook_chapters(book_id,chapter_index,file_index,title,start_file_ms,end_file_ms,start_book_ms,duration_ms,hidden)
			VALUES('bk-1',0,0,'A',0,1000,0,1000,1),('bk-1',1,0,'B',1000,6000,1000,5000,0);
	`)
	if err != nil {
		t.Fatal(err)
	}
	pool := openMigrationTestPG(t, "test_import_sqlite_reader")
	media := filepath.Join(t.TempDir(), "media")
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(media, ".agent-secrets"))
	opts := sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: media}
	if _, err = importSQLite(ctx, pool, opts); err == nil || !strings.Contains(err.Error(), "cached chapter") {
		t.Fatalf("missing chapter, got %v", err)
	}
	var n int
	if err = pool.QueryRow(ctx, "SELECT count(*) FROM tracks").Scan(&n); err != nil || n != 0 {
		t.Fatalf("partial import survived rollback: %d %v", n, err)
	}
	cache := filepath.Join(fx.DataDir, "book_cache", "fixture-v9")
	if err = os.MkdirAll(cache, 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(cache, "0.json"), []byte(`{"title":"章","blocks":[{"text":"正文","char_len":2}]}`), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = importSQLite(ctx, pool, opts); err != nil {
		t.Fatal(err)
	}
	for _, query := range []string{
		`SELECT text='便签' AND strokes_json='[]'::jsonb AND version=2 FROM book_pdf_stickies WHERE page=0 AND user_id='admin'`,
		`SELECT extract(epoch from zero_since)::bigint=1793896337 AND NOT protected FROM podcast_resource_state`,
		`SELECT EXISTS(SELECT FROM podcast_automatic_saves) AND NOT EXISTS(SELECT FROM podcast_saved_episodes)`,
		`SELECT raw_segments_json->0->>'text'='one' AND result_json->>'duration'='2' FROM podcast_episode_transcripts t JOIN compute_jobs j ON j.id=t.job_id`,
		`SELECT g.scope='library:read books:review' AND a.scopes=ARRAY['library:read'] AND a.revoked_at IS NOT NULL FROM go_agent_credentials a JOIN go_oauth_grants g ON g.id=a.oauth_grant_id WHERE a.id='a'`,
		`SELECT c.scope='book' AND b.reader_revision='v9' AND b.chapters->0->'blocks'->0->>'text'='正文' AND m.sources->0->>'spine_index'='1' FROM go_agent_conversations c JOIN books b ON b.id=c.book_id JOIN go_agent_messages m ON m.conversation_id=c.id WHERE m.id='msg-2'`,
		`SELECT NOT enabled FROM source_plugins`,
	} {
		var ok bool
		if err = pool.QueryRow(ctx, query).Scan(&ok); err != nil || !ok {
			t.Errorf("%s: got %v, %v", query, ok, err)
		}
	}
	root, err := os.OpenRoot(media)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := server{db: pool, media: root}
	// An expired retry must not hide or replace the already reviewed transcript.
	app := httptest.NewServer(s.handler(t.TempDir()))
	defer app.Close()
	client := newRSSFixtureClient(t, app.URL)
	client.request("POST", "/auth/login", object{"username": fx.AdminUser, "password": fx.AdminPass}, 200)
	state := client.request("GET", "/podcasts/episodes/ep-1/transcript", nil, 200)
	job := remoteObject(state["job"])
	if state["status"] != "queued" || job["id"] != "retry" || job["worker_name"] != nil {
		t.Fatalf("expired transcript job: %v", state)
	}
	client.request("DELETE", "/podcasts/episodes/ep-1/transcribe", nil, 403)
	if _, err := pool.Exec(ctx, `INSERT INTO podcast_directory_members(library_id,user_id,role) VALUES('family','admin','manager');
    INSERT INTO podcast_publications(library_id,show_id,title) SELECT 'family',id,title FROM podcast_shows WHERE id=(SELECT show_id FROM podcast_episodes WHERE id='ep-1')`); err != nil {
		t.Fatal(err)
	}
	state = client.request("DELETE", "/podcasts/episodes/ep-1/transcribe", nil, 200)
	segments, _ := remoteObject(state["transcript"])["segments"].([]any)
	if state["status"] != "ready" || len(segments) != 1 {
		t.Fatalf("transcript lost on cancel: %v", state)
	}
	segment := remoteObject(segments[0])
	if segment["text"] != "two" || segment["speaker"] != "主持人" || segment["end"] != float64(2) {
		t.Fatalf("playback lost reviewed text, speaker or timing: %v", segment)
	}
	storage, closeStorage, err := s.bookStorageRoot(ctx, "bl-1")
	if err != nil {
		t.Fatal(err)
	}
	defer closeStorage()
	files, err := readBookAudioFiles(ctx, pool, "bk-1")
	if err != nil || len(files) != 1 {
		t.Fatalf("files: %v %v", files, err)
	}
	if _, err = storage.Stat(files[0].Path); err != nil {
		t.Fatal(err)
	}
	chapters := bookAudioChapters(files)
	if len(chapters) != 2 || !chapters[0].Hidden || chapters[1].StartFile != 1000 || files[0].SHA != fx.BookSHA {
		t.Fatalf("audio chapters: %+v", chapters)
	}
}

func TestSQLiteMediaRetry(t *testing.T) {
	dir := t.TempDir()
	src := filepath.Join(dir, "source")
	dst := filepath.Join(dir, "track")
	for path, data := range map[string]string{src: "new", dst: "old"} {
		if err := os.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	imp := sqliteImporter{opts: sqliteImportOptions{mediaDir: dir}}
	if _, err := imp.transferMedia(src, "track"); err != nil {
		t.Fatal(err)
	}
	if data, err := os.ReadFile(dst); err != nil || string(data) != "new" {
		t.Fatal("unrelated same-size file reused")
	}
	imp.opts.reuseMedia = true
	if _, err := imp.transferMedia(src, "track"); err != nil || imp.mediaStats.reused != 1 {
		t.Fatal("staged copy not reused")
	}
}

func TestSQLiteUnsupportedVersion(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "future.sqlite3")
	db, err := sql.Open("sqlite", path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec("PRAGMA user_version=90"); err != nil {
		t.Fatal(err)
	}
	db.Close()
	_, err = importSQLite(context.Background(), nil, sqliteImportOptions{sqlitePath: path, dataDir: dir, dryRun: true})
	if err == nil || !strings.Contains(err.Error(), "unsupported SQLite schema version 90") {
		t.Fatalf("schema check: %v", err)
	}
}

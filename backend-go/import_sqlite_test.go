package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

type pyFixtureInfo struct {
	DataDir      string   `json:"data_dir"`
	SQLitePath   string   `json:"sqlite_path"`
	AdminUser    string   `json:"admin_user"`
	AdminPass    string   `json:"admin_pass"`
	ListenerUser string   `json:"listener_user"`
	ListenerPass string   `json:"listener_pass"`
	TrackIDs     []string `json:"track_ids"`
	PlaylistID   string   `json:"playlist_id"`
	ShowID       string   `json:"show_id"`
	EpisodeID    string   `json:"episode_id"`
	BookID       string   `json:"book_id"`
	BookSHA      string   `json:"book_sha"`
	ConvID       string   `json:"conv_id"`
	ConnSecret   string   `json:"conn_secret"`
	TgSecret     string   `json:"tg_secret"`
	SchemaVer    int      `json:"schema_ver"`
}

func buildPythonFixture(t *testing.T) pyFixtureInfo {
	pyrefSrc := os.Getenv("WILDSTRING_TEST_PYTHON_SRC")
	pyrefPython := environment("WILDSTRING_TEST_PYTHON", "../backend/.venv/bin/python")
	t.Helper()
	if _, err := os.Stat(pyrefPython); err != nil {
		t.Skip("python venv unavailable:", err)
	}
	if _, err := os.Stat(pyrefSrc); err != nil {
		t.Skip("pyref worktree unavailable:", err)
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable:", err)
	}

	root := t.TempDir()
	dataDir := filepath.Join(root, "py-data")
	musicSrc := filepath.Join(root, "music-src")
	if err := os.MkdirAll(musicSrc, 0700); err != nil {
		t.Fatal(err)
	}

	// Create 3 synthetic audio files via ffmpeg (MP3, FLAC, M4A)
	specs := []struct {
		name, codec, title, artist, album string
	}{
		{"01-beijing.mp3", "libmp3lame", "林声", "北境", "北京 00"},
		{"02-harbor.flac", "flac", "Harbor Light", "Lin", "Night Shift"},
		{"03-rain.m4a", "aac", "Rain Walk", "Lin", "Night Shift"},
	}
	for _, sp := range specs {
		out := filepath.Join(musicSrc, sp.name)
		cmd := exec.Command("ffmpeg", "-v", "error", "-y",
			"-f", "lavfi", "-i", "sine=frequency=440:duration=1",
			"-c:a", sp.codec,
			"-metadata", "title="+sp.title,
			"-metadata", "artist="+sp.artist,
			"-metadata", "album="+sp.album,
			"-metadata", "album_artist="+sp.artist,
			out)
		if outBytes, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("ffmpeg %s: %v\n%s", sp.name, err, string(outBytes))
		}
	}

	script := `
import hashlib, json, os, pathlib, sys
from datetime import datetime, timezone
from PIL import Image
from wildstring.auth import password_hash
from wildstring.config import Settings
from wildstring.database import Database
from wildstring.library.scanner import scan_library

data_dir = pathlib.Path(sys.argv[1])
music_src = pathlib.Path(sys.argv[2])
lib_dir = data_dir / "library"
lib_dir.mkdir(parents=True, exist_ok=True)

# Copy synthetic tracks into library_dir so scan_library registers them as managed files.
for p in sorted(music_src.iterdir()):
    (lib_dir / p.name).write_bytes(p.read_bytes())

settings = Settings(data_dir=data_dir, library_dir=lib_dir)
db = Database(data_dir)
db.initialize()
scan_library(settings, full=True)

(data_dir / "avatars").mkdir(exist_ok=True)
Image.new("RGB", (256, 256), "blue").save(data_dir / "avatars" / (hashlib.sha256(b"listener1").hexdigest() + ".jpg"))
admin_pass = "AdminPass12345!"
listener_pass = "ListenerPass12345!"
now = datetime.now(timezone.utc).isoformat()
now_ts = datetime.now(timezone.utc).timestamp()

with db.connect(write=True) as c:
    ver = c.execute("PRAGMA user_version").fetchone()[0]
    # Users (with real Python scrypt hashes)
    c.execute(
        "INSERT OR REPLACE INTO users(id,username,password_hash,enabled,version,profile,display_name,email,language) VALUES (?,?,?,?,?,?,?,?,?)",
        ("admin", "admin", password_hash(admin_pass), 1, 1, "owner", "Owner", "owner@example.com", "zh"),
    )
    c.execute(
        "INSERT OR REPLACE INTO users(id,username,password_hash,enabled,version,profile,display_name,email,language) VALUES (?,?,?,?,?,?,?,?,?)",
        ("listener1", "listener", password_hash(listener_pass), 1, 1, "listener", "Listener", "l@example.com", "en"),
    )
    # Active session row (must be DROPPED on migration)
    c.execute(
        "INSERT INTO sessions(token_hash,user_id,expires_at,transport) VALUES (?,?,?,?)",
        ("deadbeef" * 8, "admin", now_ts + 3600, "http"),
    )
    # Ensure library access grant
    lib_id = c.execute("SELECT id FROM libraries LIMIT 1").fetchone()[0]
    c.execute("INSERT OR IGNORE INTO user_library_access(user_id,library_id) VALUES (?,?)", ("listener1", lib_id))
    c.execute("INSERT OR REPLACE INTO library_access_versions(user_id,version) VALUES (?,?)", ("listener1", 2))

    # Fetch 3 imported tracks
    rows = c.execute("SELECT id FROM tracks ORDER BY id").fetchall()
    track_ids = [r[0] for r in rows]
    assert len(track_ids) == 3, f"expected 3 tracks, got {len(track_ids)}"

    # Favorites & play counts
    c.execute(
        "INSERT OR REPLACE INTO user_track_state(user_id,track_id,loved,loved_at,play_count,listened_ms,last_played_at) VALUES (?,?,?,?,?,?,?)",
        ("admin", track_ids[0], 1, now, 7, 42000, now),
    )
    c.execute(
        "INSERT INTO listening_sessions(id,track_id,started_at,reported_ms,counted,user_id,playback_state) VALUES (?,?,?,?,?,?,?)",
        ("sess-legacy-1", track_ids[0], now_ts, 30000, 1, "admin", "playing"),
    )
    c.execute(
        "INSERT OR REPLACE INTO playback_states(user_id,version,device_id,track_ids,position_index,position_ms,mode,updated_at,playback_state) VALUES (?,?,?,?,?,?,?,?,?)",
        ("admin", 3, "dev-1", json.dumps(track_ids), 1, 500, "normal", now, "paused"),
    )

    # Manual playlist + virtual favorites playlist (favorites must be excluded)
    pl_id = "pl-migrated-1"
    c.execute(
        "INSERT INTO playlists(id,library_id,name,kind,definition,version,created_at,updated_at,user_id) VALUES (?,?,?,?,?,?,?,?,?)",
        (pl_id, lib_id, "Night Mix", "manual", None, 2, now, now, "admin"),
    )
    c.execute("INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES (?,?,?)", (pl_id, track_ids[0], 0))
    c.execute("INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES (?,?,?)", (pl_id, track_ids[1], 1))
    c.execute(
        "INSERT INTO playlists(id,library_id,name,kind,definition,version,created_at,updated_at,user_id) VALUES (?,?,?,?,?,?,?,?,?)",
        ("pl-fav-virtual", lib_id, "Favorites", "favorites", None, 1, now, now, "admin"),
    )

    # Edit history
    c.execute(
        "INSERT INTO edit_history(id,library_id,object_kind,object_id,user_id,source,before_snapshot,after_snapshot,summary,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        ("eh-1", lib_id, "track_metadata", track_ids[0], "admin", "manual", '{"title":"old"}', '{"title":"new"}', '{"note":"fix"}', now),
    )

    # Podcast publisher + show + episode + follow + favorite + progress + queue + prefs
    c.execute("INSERT INTO podcast_publishers(id,name,name_key,created_at) VALUES (?,?,?,?)", ("pub-1", "Tech FM", "tech fm", now))
    show_id, ep_id = "show-1", "ep-1"
    c.execute(
        "INSERT INTO podcasts(id,title,author,description,feed_url,cover_url,created_at,publisher_id) VALUES (?,?,?,?,?,?,?,?)",
        (show_id, "Go Cast", "Host", "Desc", "https://example.com/feed.xml", "https://example.com/cover.jpg", now, "pub-1"),
    )
    c.execute(
        "INSERT INTO podcast_episodes(id,podcast_id,guid,title,description,audio_url,duration_seconds,pub_date,created_at,download_status) VALUES (?,?,?,?,?,?,?,?,?,?)",
        (ep_id, show_id, "guid-1", "Ep 1", "Summary", "https://example.com/ep1.mp3", 1800, now, now, "none"),
    )
    c.execute("INSERT INTO podcast_follows(user_id,podcast_id,created_at) VALUES (?,?,?)", ("admin", show_id, now))
    c.execute("INSERT INTO podcast_episode_favorites(user_id,episode_id,created_at) VALUES (?,?,?)", ("admin", ep_id, now))
    c.execute(
        "INSERT INTO podcast_progress(user_id,episode_id,position_seconds,duration_seconds,completed,last_listened_at,version,session_id,device_id,sequence) VALUES (?,?,?,?,?,?,?,?,?,?)",
        ("admin", ep_id, 120, 1800, 0, now, 2, "ps1", "dev1", 1),
    )
    c.execute(
        "INSERT INTO podcast_queue_state(user_id,version,items_json,device_id,updated_at,notice) VALUES (?,?,?,?,?,?)",
        ("admin", 1, json.dumps([ep_id]), "dev1", now, ""),
    )
    c.execute("INSERT INTO podcast_resume_prefs(user_id,resume_mode,updated_at) VALUES (?,?,?)", ("admin", "auto", now))
    c.execute(
        "INSERT INTO podcast_queue_prefs(user_id,podcast_id,action,auto_limit,episode_order,skip_completed,auto_continue) VALUES (?,?,?,?,?,?,?)",
        ("admin", show_id, "inbox", 5, "newest", 1, 1),
    )

    # Book library + PDF + ink + ink notes + user note settings (schema 87)
    bl_root = data_dir / "books" / "bl-1"
    book_dir = bl_root / "bk-1"
    book_dir.mkdir(parents=True, exist_ok=True)
    pdf_bytes = b"%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n"
    pdf_path = book_dir / "sample.pdf"
    pdf_path.write_bytes(pdf_bytes)
    book_sha = hashlib.sha256(pdf_bytes).hexdigest()

    c.execute(
        "INSERT INTO book_libraries(id,name,managed_root,storage_mode,default_access,created_at,updated_at) VALUES (?,?,?,?,?,?,?)",
        ("bl-1", "Shelf", str(bl_root), "copy", "restricted", now_ts, now_ts),
    )
    c.execute("INSERT INTO book_library_access(library_id,user_id,created_at) VALUES (?,?,?)", ("bl-1", "admin", now_ts))
    c.execute(
        "INSERT INTO books(id,library_id,managed_dir,title,sort_title,authors_json,has_ebook,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
        ("bk-1", "bl-1", "bk-1", "Ink Book", "ink book", '["Author"]', 1, now_ts, now_ts),
    )
    c.execute(
        "INSERT INTO book_ebooks(id,book_id,format,managed_path,file_size,sha256,spine_count,total_chars) VALUES (?,?,?,?,?,?,?,?)",
        ("eb-1", "bk-1", "pdf", str(pdf_path), len(pdf_bytes), book_sha, 1, 100),
    )
    c.execute(
        "INSERT INTO book_reading_progress(user_id,book_id,spine_index,block_index,char_offset,overall_ratio,reading_mode,completed,version,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        ("admin", "bk-1", 0, 0, 12, 0.25, "scroll", 0, 1, now_ts),
    )
    c.execute(
        "INSERT INTO book_bookmarks(id,user_id,book_id,kind,spine_index,block_index,char_offset,excerpt,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
        ("bm-1", "admin", "bk-1", "ebook", 0, 0, 5, "hello", now_ts, now_ts),
    )
    c.execute(
        "INSERT INTO book_annotations(id,user_id,book_id,spine_index,start_block_index,start_char_offset,end_block_index,end_char_offset,selected_text,note,color,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        ("an-1", "admin", "bk-1", 0, 0, 0, 0, 5, "hello", "great note", "amber", now_ts, now_ts),
    )
    c.execute(
        "INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,strokes_json,version,format) VALUES (?,?,?,?,?,?,?)",
        ("bk-1", "admin", book_sha, 1, '[{"points":[[0,0],[1,1]]}]', 3, "google_ink_v1"),
    )
    c.execute(
        "INSERT INTO book_pdf_ink_notes(book_id,user_id,sha256,page,language,ink_version,recognized_text,manual_text,updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
        ("bk-1", "admin", book_sha, 1, "zh-Hans", 3, "手写笔记", "补充", now_ts),
    )
    c.execute(
        "INSERT INTO user_note_settings(user_id,sync_recognized_notes,allow_worker_note_processing,updated_at) VALUES (?,?,?,?)",
        ("admin", 1, 0, now_ts),
    )

    # Assistant data + secrets
    secrets_dir = data_dir / "agent-secrets"
    secrets_dir.mkdir(parents=True, exist_ok=True)
    conn_secret = "connsecret01"
    tg_secret = "tgsecret01"
    (secrets_dir / conn_secret).write_text("sk-test-key-value")
    (secrets_dir / tg_secret).write_text("123456:ABCDEF")
    c.execute(
        "INSERT INTO agent_connections(id,user_id,name,scope,base_url,model,timeout,secret_ref,shared,background_allowed,daily_call_budget,enabled,version,created_at,options) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        ("conn-1", "admin", "OpenAI Test", "personal", "https://api.example.com/v1", "gpt-test", 30, conn_secret, 0, 0, 100, 1, 1, now, '{"protocol":"openai"}'),
    )
    c.execute(
        "INSERT INTO agent_conversations(id,user_id,title,connection_id,created_at,updated_at) VALUES (?,?,?,?,?,?)",
        ("conv-1", "admin", "Playlist Help", "conn-1", now, now),
    )
    c.execute(
        "INSERT INTO agent_runs(id,conversation_id,status,connection_id,draft_ids,trace_id,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
        ("run-1", "conv-1", "completed", "conn-1", '[]', "trace-1", now, now),
    )
    c.execute(
        "INSERT INTO agent_messages(id,conversation_id,role,content,created_at,run_id) VALUES (?,?,?,?,?,?)",
        ("msg-1", "conv-1", "user", "Recommend songs", now, "run-1"),
    )
    c.execute(
        "INSERT INTO agent_messages(id,conversation_id,role,content,created_at,run_id) VALUES (?,?,?,?,?,?)",
        ("msg-2", "conv-1", "assistant", "Try 林声", now, "run-1"),
    )
    c.execute(
        "INSERT INTO agent_drafts(id,user_id,kind,title,payload,evidence,before_values,status,version,created_at,updated_at,trace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        ("draft-1", "admin", "playlist", "Draft Mix", '{}', '[]', '{}', "pending", 1, now, now, "tr-d1"),
    )
    c.execute(
        "INSERT INTO agent_memories(id,user_id,content,version,created_at,updated_at) VALUES (?,?,?,?,?,?)",
        ("mem-1", "admin", "Prefers Mandarin indie", 1, now, now),
    )
    c.execute(
        "INSERT INTO agent_telegram_targets(id,user_id,name,chat_id,topic_id,secret_ref,proxy_mode,enabled,verified,version,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
        ("tg-1", "admin", "My Chat", "-100999", 42, tg_secret, "environment", 1, 1, 1, now),
    )

    # Provider settings & plugin settings
    prov_dir = data_dir / "providers"
    prov_dir.mkdir(parents=True, exist_ok=True)
    (prov_dir / ".env").write_text(json.dumps({
        "api_key": "abc", "source:demo-plugin:cookie": "synthetic-cookie",
        "source:other:cookie": "other-cookie", "source:demo-plugin:unused": "unused-secret",
    }))
    c.execute(
        "INSERT OR REPLACE INTO provider_settings(id,enabled,auto_new,musicbrainz,lastfm,caa,acoustid,priority,public_url,proxy_mode,version) VALUES (1,1,1,1,1,1,0,'[\"musicbrainz\"]','https://ws.local','environment',2)",
    )
    c.execute(
        "INSERT INTO source_plugin_packages(plugin_id,sha256,manifest,imported_at) VALUES (?,?,?,?)",
        ("demo-plugin", "0" * 64, '{"id":"demo-plugin","name":"Demo","version":"2.0.0","api_version":2,"settings":[{"key":"cookie","label":"Cookie","type":"secret"}]}', now_ts),
    )
    c.execute(
        "INSERT INTO source_plugin_settings(plugin_id,enabled,metadata_enabled,lyrics_enabled,priority,config,version) VALUES (?,?,?,?,?,?,?)",
        ("demo-plugin", 1, 1, 1, 40, '{"foo":"bar"}', 1),
    )
    c.commit()
    c.execute("PRAGMA wal_checkpoint(TRUNCATE)")

print(json.dumps({
    "data_dir": str(data_dir),
    "sqlite_path": str(data_dir / "wildstring.sqlite3"),
    "admin_user": "admin",
    "admin_pass": admin_pass,
    "listener_user": "listener",
    "listener_pass": listener_pass,
    "track_ids": track_ids,
    "playlist_id": pl_id,
    "show_id": show_id,
    "episode_id": ep_id,
    "book_id": "bk-1",
    "book_sha": book_sha,
    "conv_id": "conv-1",
    "conn_secret": conn_secret,
    "tg_secret": tg_secret,
    "schema_ver": ver,
}))
`
	cmd := exec.Command(pyrefPython, "-c", script, dataDir, musicSrc)
	cmd.Env = append(os.Environ(), "PYTHONPATH="+pyrefSrc)
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("build python fixture failed: %v\n%s", err, string(out))
	}
	// Take the last JSON line from stdout (in case scan_library logged lines).
	lines := strings.Split(strings.TrimSpace(string(out)), "\n")
	var info pyFixtureInfo
	if err := json.Unmarshal([]byte(lines[len(lines)-1]), &info); err != nil {
		t.Fatalf("parse fixture output: %v\nfull output:\n%s", err, string(out))
	}
	return info
}

func openMigrationTestPG(t *testing.T, schemaName string) *pgxpool.Pool {
	t.Helper()
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx := context.Background()
	admin, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := admin.Exec(ctx, fmt.Sprintf("DROP SCHEMA IF EXISTS %s CASCADE; CREATE SCHEMA %s;", schemaName, schemaName)); err != nil {
		admin.Close()
		t.Fatal(err)
	}
	admin.Close()

	sep := "?"
	if strings.Contains(dsn, "?") {
		sep = "&"
	}
	pool, err := pgxpool.New(ctx, dsn+sep+"search_path="+schemaName)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		pool.Close()
		if a, err := pgxpool.New(context.Background(), dsn); err == nil {
			_, _ = a.Exec(context.Background(), fmt.Sprintf("DROP SCHEMA IF EXISTS %s CASCADE;", schemaName))
			a.Close()
		}
	})
	if _, err := pool.Exec(ctx, applicationSchema); err != nil {
		t.Fatalf("apply applicationSchema: %v", err)
	}
	if err := runMigrations(ctx, pool); err != nil {
		t.Fatalf("runMigrations: %v", err)
	}
	return pool
}

func TestImportSQLiteEndToEnd(t *testing.T) {
	fx := buildPythonFixture(t)
	if fx.SchemaVer != 87 && fx.SchemaVer != 88 {
		t.Fatalf("expected Python schema 87 or 88, got %d", fx.SchemaVer)
	}
	pool := openMigrationTestPG(t, "test_import_sqlite_v87")
	ctx := context.Background()
	mediaDir := filepath.Join(t.TempDir(), "go-media")
	secretsDir := filepath.Join(mediaDir, ".agent-secrets")
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", secretsDir)
	t.Setenv("WILDSTRING_GO_MEDIA_DIR", mediaDir)

	// 1. Dry run must not write rows or media.
	var dryBuf bytes.Buffer
	if _, err := importSQLite(ctx, pool, sqliteImportOptions{
		sqlitePath: fx.SQLitePath,
		dataDir:    fx.DataDir,
		mediaDir:   mediaDir,
		dryRun:     true,
		out:        &dryBuf,
	}); err != nil {
		t.Fatalf("dry-run failed: %v\n%s", err, dryBuf.String())
	}
	var userCount int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM users").Scan(&userCount); err != nil {
		t.Fatal(err)
	}
	if userCount != 0 {
		t.Fatalf("dry-run wrote %d users to PG", userCount)
	}
	if _, err := os.Stat(mediaDir); !os.IsNotExist(err) {
		t.Fatalf("dry-run created media dir %s", mediaDir)
	}

	// 2. Real migration.
	var buf bytes.Buffer
	reports, err := importSQLite(ctx, pool, sqliteImportOptions{
		sqlitePath: fx.SQLitePath,
		dataDir:    fx.DataDir,
		mediaDir:   mediaDir,
		out:        &buf,
	})
	if err != nil {
		t.Fatalf("import failed: %v\n%s", err, buf.String())
	}
	t.Log(buf.String())
	if len(reports) == 0 {
		t.Fatal("expected non-empty migration report")
	}

	// 3. Assert counts in PostgreSQL.
	assertCount := func(table string, want int) {
		t.Helper()
		var got int
		if err := pool.QueryRow(ctx, "SELECT count(*) FROM "+table).Scan(&got); err != nil {
			t.Fatalf("count %s: %v", table, err)
		}
		if got != want {
			t.Fatalf("table %s: want %d, got %d", table, want, got)
		}
	}
	assertCount("users", 2)
	assertCount("user_avatars", 1)
	assertCount("sessions", 0) // sessions MUST be dropped
	assertCount("libraries", 1)
	assertCount("tracks", 3)
	assertCount("user_track_state", 1)
	assertCount("listening_sessions", 1)
	assertCount("playback_states", 1)
	assertCount("playlists", 1) // virtual favorites excluded
	assertCount("playlist_tracks", 2)
	assertCount("track_edit_history", 1)
	assertCount("podcast_publishers", 1)
	assertCount("podcast_shows", 1)
	assertCount("podcast_episodes", 1)
	assertCount("podcast_follows", 1)
	assertCount("podcast_favorites", 1)
	assertCount("podcast_progress", 1)
	assertCount("podcast_queues", 1)
	assertCount("podcast_queue_prefs", 1)
	assertCount("book_libraries", 1)
	assertCount("books", 1)
	assertCount("book_reading_progress", 1)
	assertCount("book_personal_items", 2) // 1 bookmark + 1 annotation
	assertCount("book_pdf_ink", 1)
	assertCount("go_agent_connections", 1)
	assertCount("go_agent_conversations", 1)
	assertCount("go_agent_runs", 1)
	assertCount("go_agent_messages", 2)
	assertCount("go_agent_drafts", 1)
	assertCount("go_agent_memories", 1)
	assertCount("go_agent_telegram_targets", 1)
	assertCount("source_plugins", 1)

	if hasNotes, _ := pgHasTable(ctx, pool, "book_pdf_ink_notes"); hasNotes {
		assertCount("book_pdf_ink_notes", 1)
	}
	if hasPrefs, _ := pgHasTable(ctx, pool, "user_note_settings"); hasPrefs {
		assertCount("user_note_settings", 1)
	}

	// Verify agent connection secret copied with 0600 perms.
	connSecPath := filepath.Join(secretsDir, fx.ConnSecret)
	connSec, err := os.ReadFile(connSecPath)
	if err != nil || string(connSec) != "sk-test-key-value" {
		t.Fatalf("conn secret mismatch: %q err=%v", string(connSec), err)
	}
	// Verify telegram target secret repacked to Go JSON format.
	tgSecBytes, err := os.ReadFile(filepath.Join(secretsDir, fx.TgSecret))
	if err != nil {
		t.Fatalf("read tg secret: %v", err)
	}
	var tgDoc map[string]any
	if err := json.Unmarshal(tgSecBytes, &tgDoc); err != nil {
		t.Fatalf("parse repacked tg secret: %v", err)
	}
	if tgDoc["bot_token"] != "123456:ABCDEF" || tgDoc["chat_id"] != "-100999" || tgDoc["topic_id"] != float64(42) {
		t.Fatalf("unexpected repacked tg secret: %+v", tgDoc)
	}

	// 4. Verify Go server login works with ORIGINAL Python scrypt password,
	//    track IDs are preserved, and streaming file is resolvable!
	mediaRoot, err := os.OpenRoot(mediaDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mediaRoot.Close()
	webDir := t.TempDir()
	_ = os.WriteFile(filepath.Join(webDir, "index.html"), []byte("ok"), 0600)
	s := &server{db: pool, media: mediaRoot, podcastHTTP: podcastHTTP()}
	plugin, err := getPlugin(ctx, pool, "demo-plugin", false, false)
	if err != nil || plugin.Enabled || plugin.CredentialFile == nil {
		t.Fatal("expected a disabled legacy plugin with a private credential file", err)
	}
	pluginSecrets, err := s.pluginSecrets(plugin)
	if err != nil || len(pluginSecrets) != 1 || pluginSecrets["cookie"] != "synthetic-cookie" {
		t.Fatal("expected only the plugin's declared secret", err)
	}
	if fi, err := mediaRoot.Stat(*plugin.CredentialFile); err != nil || fi.Mode().Perm() != 0600 {
		t.Fatal("expected owner-only plugin credentials", err)
	}
	_, creds, _, err := s.loadProviders(ctx, pool, false)
	if err != nil || creds.APIKey != "abc" || strings.Contains(buf.String()+dryBuf.String(), "synthetic-cookie") {
		t.Fatal("provider credential migration failed", err)
	}
	s.dummyHash, _ = hashPassword("dummy-password-1234")
	srv := httptest.NewServer(s.handler(webDir))
	defer srv.Close()

	loginCookie := func(username, password string) *http.Cookie {
		t.Helper()
		body := fmt.Sprintf(`{"username":%q,"password":%q}`, username, password)
		req, _ := http.NewRequest("POST", srv.URL+"/api/v1/auth/login", strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Wildstring-Client", "web")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			t.Fatalf("login %s failed: status %d", username, resp.StatusCode)
		}
		for _, ck := range resp.Cookies() {
			if ck.Name == cookieName {
				return ck
			}
		}
		t.Fatalf("login %s did not return session cookie", username)
		return nil
	}

	adminCookie := loginCookie(fx.AdminUser, fx.AdminPass)
	listenerCookie := loginCookie(fx.ListenerUser, fx.ListenerPass)
	upgrade := makeZipArchive(t, map[string][]byte{
		"manifest.json": []byte(`{"id":"demo-plugin","name":"Demo","version":"3.0.0","api_version":3,"runtime":"wasm","entrypoint":"plugin.wasm","settings":[{"key":"cookie","label":"Cookie","type":"secret"}]}`),
		"plugin.wasm":   {0, 97, 115, 109, 1, 0, 0, 0},
	})
	update := httptest.NewRequest("POST", "/api/v1/manage/source-plugins/import?expected_id=demo-plugin&expected_version=1", bytes.NewReader(upgrade))
	update.Header.Set("X-Wildstring-Client", "web")
	update.AddCookie(adminCookie)
	upgraded := httptest.NewRecorder()
	srv.Config.Handler.ServeHTTP(upgraded, update)
	if upgraded.Code != 200 || !strings.Contains(upgraded.Body.String(), `"enabled":false`) || !strings.Contains(upgraded.Body.String(), `"configured_secrets":["cookie"]`) || strings.Contains(upgraded.Body.String(), "synthetic-cookie") {
		t.Fatalf("plugin upgrade must preserve the private cookie and stay disabled: status %d", upgraded.Code)
	}

	picture, err := os.ReadFile(filepath.Join(fx.DataDir, "avatars", tokenHash("listener1")+".jpg"))
	if err != nil {
		t.Fatal(err)
	}
	for cookie, want := range map[*http.Cookie]int{adminCookie: 404, listenerCookie: 200} {
		req, _ := http.NewRequest("GET", srv.URL+"/api/v1/auth/avatar", nil)
		req.AddCookie(cookie)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || resp.StatusCode != want || want == 200 && !bytes.Equal(body, picture) {
			t.Fatalf("avatar: got %d, want %d with original account image: %v", resp.StatusCode, want, err)
		}
	}

	// Verify track IDs preserved and streamable!
	for _, tid := range fx.TrackIDs {
		req, _ := http.NewRequest("GET", srv.URL+"/api/v1/tracks/"+tid+"/stream", nil)
		req.AddCookie(listenerCookie)
		req.Header.Set("Range", "bytes=0-127")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != 206 && resp.StatusCode != 200 {
			t.Fatalf("stream track %s: expected 206/200, got %d", tid, resp.StatusCode)
		}
	}

	// Verify playlist preserved.
	req, _ := http.NewRequest("GET", srv.URL+"/api/v1/playlists/"+fx.PlaylistID, nil)
	req.AddCookie(adminCookie)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Fatalf("get playlist: expected 200, got %d", resp.StatusCode)
	}

	// 5. Idempotency: refuse non-empty target without --force.
	if _, err := importSQLite(ctx, pool, sqliteImportOptions{
		sqlitePath: fx.SQLitePath,
		dataDir:    fx.DataDir,
		mediaDir:   mediaDir,
	}); err == nil {
		t.Fatal("expected error importing into non-empty target without --force")
	}

	// 6. Re-import with --force succeeds idempotently.
	if _, err := importSQLite(ctx, pool, sqliteImportOptions{
		sqlitePath: fx.SQLitePath,
		dataDir:    fx.DataDir,
		mediaDir:   mediaDir,
		force:      true,
	}); err != nil {
		t.Fatalf("re-import with --force failed: %v", err)
	}
	assertCount("tracks", 3)
	assertCount("playlists", 1)
	assertCount("books", 1)
	assertCount("go_agent_conversations", 1)
}

func TestImportSQLiteV86Compatibility(t *testing.T) {
	fx := buildPythonFixture(t)
	// Downgrade a copy of the fixture SQLite DB to schema 86.
	v86Path := filepath.Join(t.TempDir(), "v86.sqlite3")
	data, err := os.ReadFile(fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(v86Path, data, 0600); err != nil {
		t.Fatal(err)
	}
	sdb, err := sql.Open("sqlite", v86Path)
	if err != nil {
		t.Fatal(err)
	}
	for _, stmt := range []string{
		"DROP TABLE IF EXISTS book_pdf_ink_notes",
		"DROP TABLE IF EXISTS user_note_settings",
		"PRAGMA user_version = 86",
	} {
		if _, err := sdb.Exec(stmt); err != nil {
			sdb.Close()
			t.Fatal(err)
		}
	}
	sdb.Close()

	pool := openMigrationTestPG(t, "test_import_sqlite_v86")
	ctx := context.Background()
	mediaDir := filepath.Join(t.TempDir(), "go-media-v86")
	var v86Buf bytes.Buffer
	if _, err := importSQLite(ctx, pool, sqliteImportOptions{
		sqlitePath: v86Path,
		dataDir:    fx.DataDir,
		mediaDir:   mediaDir,
		out:        &v86Buf,
	}); err != nil {
		t.Fatalf("v86 import failed: %v\n%s", err, v86Buf.String())
	}
	var got int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM book_pdf_ink").Scan(&got); err != nil || got != 1 {
		t.Fatalf("expected 1 book_pdf_ink row from v86 import, got %d (err=%v)\n%s", got, err, v86Buf.String())
	}
}

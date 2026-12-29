package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

// Keep the released schema and sample rows independent from the retired server.
type migrationFixture struct {
	DataDir, SQLitePath, AdminUser, AdminPass, ListenerUser, ListenerPass string
	TrackIDs                                                              []string
	BookSHA, PlaylistID, ConnSecret, TgSecret                             string
	SchemaVer                                                             int
}

func buildSQLiteFixture(t *testing.T) migrationFixture {
	t.Helper()
	root := t.TempDir()
	fx := migrationFixture{DataDir: root, SQLitePath: filepath.Join(root, "wildstring.sqlite3"),
		AdminUser: "admin", AdminPass: "AdminPass12345!", ListenerUser: "listener", ListenerPass: "ListenerPass12345!",
		BookSHA: tokenHash("%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n"), PlaylistID: "pl-migrated-1", ConnSecret: "connsecret01", TgSecret: "tgsecret01"}
	sqlText, err := os.ReadFile("testdata/sqlite88.sql")
	if err != nil {
		t.Fatal(err)
	}
	db, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	escaped := strings.ReplaceAll(root, "'", "''")
	if _, err = db.Exec(strings.NewReplacer("@DATA@", escaped, "@SOURCE@", escaped+"/source").Replace(string(sqlText))); err != nil {
		t.Fatal(err)
	}
	if err = db.QueryRow("pragma user_version").Scan(&fx.SchemaVer); err != nil {
		t.Fatal(err)
	}
	write := func(path string, data []byte) {
		path = filepath.Join(root, path)
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	// Range tests only need a non-empty managed file.
	rows, err := db.Query("SELECT id,path FROM tracks ORDER BY id")
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	for rows.Next() {
		var id, path string
		if err := rows.Scan(&id, &path); err != nil {
			t.Fatal(err)
		}
		fx.TrackIDs = append(fx.TrackIDs, id)
		write(filepath.Join("library", path), bytes.Repeat([]byte("sample"), 1024))
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	var avatar bytes.Buffer
	if err := jpeg.Encode(&avatar, image.NewGray(image.Rect(0, 0, 256, 256)), nil); err != nil {
		t.Fatal(err)
	}
	write(filepath.Join("avatars", tokenHash("listener1")+".jpg"), avatar.Bytes())
	write("library/COVER.JPG", avatar.Bytes())
	write("podcasts/podcast-show-1/cover.jpg", avatar.Bytes())
	write("books/bl-1/bk-1/sample.pdf", []byte("%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n"))
	write("agent-secrets/privatekey01", []byte("synthetic-private-model"))
	write("agent-secrets/privatekey02", []byte("synthetic-private-search"))
	write("agent-secrets/"+fx.ConnSecret, []byte("sk-test-key-value"))
	write("agent-secrets/"+fx.TgSecret, []byte("123456:ABCDEF"))
	write("providers/.env", []byte(`{"api_key":"abc","source:demo-plugin:cookie":"synthetic-cookie","source:other:cookie":"other-cookie","source:demo-plugin:unused":"unused-secret"}`))
	return fx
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
	fx := buildSQLiteFixture(t)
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
	assertCount("go_agent_search_settings", 0)
	for _, ref := range []string{"privatekey01", "privatekey02"} {
		if _, err := os.Stat(filepath.Join(secretsDir, ref)); !os.IsNotExist(err) {
			t.Fatalf("personal key imported: %s", ref)
		}
	}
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
		"manifest.json": []byte(`{"id":"demo-plugin","name":"Demo","version":"0.1.0","api_version":3,"runtime":"wasm","entrypoint":"plugin.wasm","settings":[{"key":"cookie","label":"Cookie","type":"secret"}]}`),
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

	// No live upstream or per-track cache is required after migrating artwork.
	for _, path := range []string{"/podcasts/show-1/cover", "/tracks/" + fx.TrackIDs[0] + "/cover?size=320"} {
		req, _ := http.NewRequest("GET", srv.URL+"/api/v1"+path, nil)
		req.AddCookie(adminCookie)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_, err = jpeg.DecodeConfig(res.Body)
		res.Body.Close()
		if err != nil || res.StatusCode != 200 {
			t.Fatalf("%s: %d, %v", path, res.StatusCode, err)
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
	fx := buildSQLiteFixture(t)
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

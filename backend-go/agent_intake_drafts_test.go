package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"github.com/jackc/pgx/v5/pgxpool"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestIntakeDraftApplyValidatesSnapshots(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("isolated PostgreSQL required")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, serverSettingsSchema, booksSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentCoverDraftSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	id, _ := agentID()
	owner, library, source, item := id+"owner", id+"library", id+"source", id+"item"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, owner)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1`, library)
	sourceDir, mediaDir := t.TempDir(), t.TempDir()
	data := []byte("synthetic audio bytes")
	if err = os.WriteFile(filepath.Join(sourceDir, "song.flac"), data, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.MkdirAll(filepath.Join(mediaDir, "stage"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(mediaDir, "stage", "song.flac"), data, 0600); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(mediaDir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	info, err := os.Stat(filepath.Join(sourceDir, "song.flac"))
	if err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256(data)
	for _, statement := range []struct {
		sql  string
		args []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner')`, []any{owner}},
		{`INSERT INTO sessions VALUES($1,$2,now()+interval '1 day')`, []any{tokenHash(id + "session"), owner}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Synthetic')`, []any{library}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, []any{owner, library}},
		{`INSERT INTO music_sources(id,library_id,root) VALUES($1,$2,$3)`, []any{source, library, sourceDir}},
		{`INSERT INTO music_intake_reviews(id,library_id,source_id,source_path,source_size,source_mtime,source_sha256,stage_root,state,metadata,issues) VALUES($1,$2,$3,'song.flac',$4,$5,$6,'stage','review','{"title":"Original","album":"Album","artists":["Artist"]}','[]')`, []any{item, library, source, info.Size(), info.ModTime().UnixNano(), hex.EncodeToString(digest[:])}},
	} {
		if _, err = db.Exec(ctx, statement.sql, statement.args...); err != nil {
			t.Fatal(err)
		}
	}
	s := &server{db: db, media: root}
	mux := http.NewServeMux()
	s.registerAgentDrafts(mux)
	call := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: id + "session"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	body := fmt.Sprintf(`{"kind":"intake","title":"Review","payload":{"item_id":%q,"version":1,"overrides":{"title":"Reviewed"}}}`, item)
	w := call("POST", "/api/v1/agent/drafts", body)
	if w.Code != 200 || strings.Contains(w.Body.String(), "song.flac") {
		t.Fatalf("create: %d %s", w.Code, w.Body.String())
	}
	var draft struct {
		ID string `json:"id"`
	}
	if json.Unmarshal(w.Body.Bytes(), &draft) != nil {
		t.Fatal(w.Body.String())
	}
	if err = os.WriteFile(filepath.Join(mediaDir, "stage", "song.flac"), []byte("tampered synthetic"), 0600); err != nil {
		t.Fatal(err)
	}
	apply := `{"version":1,"idempotency_key":"intake-test"}`
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/accept", apply)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "intake_snapshot_changed") {
		t.Fatalf("changed stage: %d %s", w.Code, w.Body.String())
	}
	var state string
	if err = db.QueryRow(ctx, `SELECT state FROM music_intake_reviews WHERE id=$1`, item).Scan(&state); err != nil || state != "review" {
		t.Fatalf("partial intake: %s %v", state, err)
	}
	if err = os.WriteFile(filepath.Join(mediaDir, "stage", "song.flac"), data, 0600); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/accept", apply)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("apply: %d %s", w.Code, w.Body.String())
	}
	var jobs int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM music_jobs WHERE library_id=$1 AND source_id=$2 AND status='queued'`, library, source).Scan(&jobs); err != nil || jobs != 1 {
		t.Fatalf("job: %d %v", jobs, err)
	}
	actual, err := os.ReadFile(filepath.Join(sourceDir, "song.flac"))
	if err != nil || string(actual) != string(data) {
		t.Fatal("source modified")
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/revert", `{"version":1}`)
	if w.Code != 409 || !strings.Contains(w.Body.String(), "draft_not_revertible") {
		t.Fatalf("intake revert: %d %s", w.Code, w.Body.String())
	}
}

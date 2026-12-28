package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestMetadataDraftAtomicApplyAndRevert(t *testing.T) {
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
	for _, ddl := range []string{schema, serverSettingsSchema, booksSchema, musicSchema, providerReleaseSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, agentDraftSchema, agentNotificationSchema, agentDeliverySchema, agentCoverDraftSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	id, _ := agentID()
	owner, library, one, two := id+"owner", id+"library", id+"one", id+"two"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, owner)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1`, library)
	dir := t.TempDir()
	for _, name := range []string{"one.flac", "two.flac"} {
		if err = os.WriteFile(filepath.Join(dir, name), []byte("synthetic"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	for _, statement := range []struct {
		query string
		args  []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner')`, []any{owner}},
		{`INSERT INTO sessions VALUES($1,$2,now()+interval '1 day')`, []any{tokenHash(id + "session"), owner}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Synthetic')`, []any{library}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager')`, []any{owner, library}},
		{`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES($1,$3,'one.flac',9,1,'1','one','{"status":"available","title":"One","album":"Original","format":"flac","duration_ms":1000}'),($2,$3,'two.flac',9,1,'2','two','{"status":"available","title":"Two","album":"Original","format":"flac","duration_ms":1000}')`, []any{one, two, library}},
	} {
		if _, err = db.Exec(ctx, statement.query, statement.args...); err != nil {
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
	body := fmt.Sprintf(`{"kind":"metadata_batch","title":"Synthetic","payload":{"items":[{"track_id":%q,"metadata_version":1,"overrides":{"album":"Changed"}},{"track_id":%q,"metadata_version":1,"overrides":{"album":"Changed"}}]}}`, one, two)
	w := call("POST", "/api/v1/agent/drafts", body)
	if w.Code != 200 {
		t.Fatalf("create: %d %s", w.Code, w.Body.String())
	}
	var draft struct {
		ID      string `json:"id"`
		Preview string `json:"preview_digest"`
	}
	if json.Unmarshal(w.Body.Bytes(), &draft) != nil || draft.Preview == "" {
		t.Fatalf("preview: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/accept", `{"version":1,"idempotency_key":"meta-12345"}`)
	if w.Code != 409 {
		t.Fatalf("missing preview: %d %s", w.Code, w.Body.String())
	}
	if _, err = db.Exec(ctx, `INSERT INTO music_metadata(track_id,version,observed,overrides) SELECT id,2,metadata,'{}'::jsonb FROM tracks WHERE id=$1`, two); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"meta-12345","preview_digest":%q}`, draft.Preview))
	if w.Code != 409 {
		t.Fatalf("stale batch: %d %s", w.Code, w.Body.String())
	}
	var unchanged string
	if err = db.QueryRow(ctx, `SELECT metadata->>'album' FROM tracks WHERE id=$1`, one).Scan(&unchanged); err != nil || unchanged != "Original" {
		t.Fatalf("partial application: %s %v", unchanged, err)
	}
	if _, err = db.Exec(ctx, `DELETE FROM music_metadata WHERE track_id=$1`, two); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/accept", fmt.Sprintf(`{"version":1,"idempotency_key":"meta-12345","preview_digest":%q}`, draft.Preview))
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("apply: %d %s", w.Code, w.Body.String())
	}
	var count int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE id=ANY($1::text[]) AND metadata->>'album'='Changed'`, []string{one, two}).Scan(&count); err != nil || count != 2 {
		t.Fatalf("apply count: %d %v", count, err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draft.ID+"/revert", `{"version":1}`)
	if w.Code != 200 {
		t.Fatalf("revert: %d %s", w.Code, w.Body.String())
	}
	if err = db.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE id=ANY($1::text[]) AND metadata->>'album'='Original'`, []string{one, two}).Scan(&count); err != nil || count != 2 {
		t.Fatalf("restore count: %d %v", count, err)
	}
	modelInput := json.RawMessage(fmt.Sprintf(`{"kind":"metadata","title":"Model","payload":{"track_id":%q,"metadata_version":3,"overrides":{"album":"From model"}}}`, one))
	request := httptest.NewRequest("POST", "/api/v1/agent/conversations/1/messages", nil)
	if _, _, err = s.agentCreateModelDraft(request, user{ID: owner, Profile: "owner", editsMusic: true, managesMusic: true}, modelInput, map[string]bool{}); err == nil {
		t.Fatal("model accepted unobserved track")
	}
	observed := map[string]bool{}
	observeAgentIDs(map[string]any{"items": []any{map[string]any{"id": one}}}, observed)
	created, modelID, err := s.agentCreateModelDraft(request, user{ID: owner, Profile: "owner", editsMusic: true, managesMusic: true}, modelInput, observed)
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal(created)
	if !strings.Contains(string(raw), `"kind":"metadata"`) || !strings.Contains(string(raw), `"status":"pending"`) {
		t.Fatalf("model draft: %s", raw)
	}
	w = call("POST", "/api/v1/agent/drafts/"+modelID+"/approve", `{"version":1}`)
	if w.Code != 200 {
		t.Fatalf("model approve: %d %s", w.Code, w.Body.String())
	}
	patch := fmt.Sprintf(`{"version":1,"title":"Updated draft","payload":{"track_id":%q,"metadata_version":3,"overrides":{"album":"Patched"}}}`, one)
	w = call("PATCH", "/api/v1/agent/drafts/"+modelID, patch)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"pending"`) || !strings.Contains(w.Body.String(), `"version":2`) || !strings.Contains(w.Body.String(), "Patched") {
		t.Fatalf("metadata patch: %d %s", w.Code, w.Body.String())
	}
	w = call("PATCH", "/api/v1/agent/drafts/"+modelID, patch)
	if w.Code != 409 {
		t.Fatalf("stale patch: %d %s", w.Code, w.Body.String())
	}

}

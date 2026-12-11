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

func TestAgentLocalAndMCP(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("set WILDSTRING_TEST_POSTGRES_DSN to an isolated PostgreSQL database")
	}
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", t.TempDir())
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, ddl := range []string{schema, musicSchema, agentSchema, agentMCPSchema, agentModelSchema, agentDraftSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	prefix, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	owner, listener := prefix+"owner", prefix+"listener"
	visible, hidden := prefix+"visible", prefix+"hidden"
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1 OR id=$2`, owner, listener)
	defer db.Exec(ctx, `DELETE FROM libraries WHERE id=$1 OR id=$2`, visible, hidden)
	for _, statement := range []struct {
		query string
		args  []any
	}{
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner'),($2,$2,'x','listener')`, []any{owner, listener}},
		{`INSERT INTO sessions VALUES($1,$2,now()+interval '1 day'),($3,$4,now()+interval '1 day')`, []any{tokenHash(prefix + "owner-session"), owner, tokenHash(prefix + "listener-session"), listener}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Visible'),($2,'Hidden')`, []any{visible, hidden}},
		{`INSERT INTO user_library_access VALUES($1,$2)`, []any{listener, visible}},
		{`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES($1,$2,'visible.flac',1,1,'a','synthetic melody',jsonb_build_object('title','Visible Melody','artists',jsonb_build_array('Artist'),'status','available')),
 ($3,$4,'hidden.flac',1,1,'b','synthetic melody',jsonb_build_object('title','Hidden Melody','artists',jsonb_build_array('Artist'),'status','available'))`, []any{prefix + "visible-track", visible, prefix + "hidden-track", hidden}},
	} {
		if _, err = db.Exec(ctx, statement.query, statement.args...); err != nil {
			t.Fatal(err)
		}
	}

	s := &server{db: db}
	mux := http.NewServeMux()
	s.registerAgent(mux)
	s.registerAgentMCP(mux)
	s.registerAgentModels(mux)
	s.registerAgentDrafts(mux)
	call := func(method, path, body, session, token, accept string) *httptest.ResponseRecorder {
		t.Helper()
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		if session != "" {
			r.AddCookie(&http.Cookie{Name: cookieName, Value: session})
		}
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		if accept != "" {
			r.Header.Set("Accept", accept)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	session := prefix + "listener-session"
	w := call("POST", "/api/v1/agent/conversations", `{"title":"test","connection_id":"local"}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("create conversation: %d %s", w.Code, w.Body.String())
	}
	var conversation struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &conversation); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/conversations/"+conversation.ID+"/messages", `{"content":"melody","connection_id":"local","locale":"en"}`, session, "", "text/event-stream")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "event: run.finished") || !strings.Contains(w.Body.String(), "Visible Melody") || strings.Contains(w.Body.String(), "Hidden Melody") {
		t.Fatalf("local search: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/conversations/"+conversation.ID, "", prefix+"owner-session", "", "")
	if w.Code != 404 {
		t.Fatalf("cross-account conversation: %d", w.Code)
	}
	w = call("POST", "/api/v1/agent/credentials", `{"name":"test","scopes":["library:read"],"expires_in_days":1}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("credential: %d %s", w.Code, w.Body.String())
	}
	var credential struct{ ID, Token string }
	if err = json.Unmarshal(w.Body.Bytes(), &credential); err != nil {
		t.Fatal(err)
	}
	for _, request := range []string{
		`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}`,
		`{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}`,
	} {
		w = call("POST", "/mcp", request, "", credential.Token, "")
		if w.Code != 200 || strings.Contains(w.Body.String(), `"error"`) {
			t.Fatalf("MCP discovery: %d %s", w.Code, w.Body.String())
		}
	}
	w = call("GET", "/api/v1/agent/credentials", "", session, "", "")
	if strings.Contains(w.Body.String(), credential.Token) {
		t.Fatal("credential list disclosed token")
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"search_tracks","arguments":{"limit":0}}}`, "", credential.Token, "")
	if !strings.Contains(w.Body.String(), "agent_invalid_input") {
		t.Fatalf("MCP invalid input: %s", w.Body.String())
	}
	rpc := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"search_tracks","arguments":{"q":"melody"}}}`
	w = call("POST", "/mcp", rpc, "", credential.Token, "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Visible Melody") || strings.Contains(w.Body.String(), "Hidden Melody") || strings.Contains(w.Body.String(), "visible.flac") {
		t.Fatalf("MCP search: %d %s", w.Code, w.Body.String())
	}
	hiddenCall := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_track","arguments":{"track_id":%q}}}`, prefix+"hidden-track")
	w = call("POST", "/mcp", hiddenCall, "", credential.Token, "")
	if !strings.Contains(w.Body.String(), "track_not_found") {
		t.Fatalf("hidden track: %d %s", w.Code, w.Body.String())
	}
	provider := mockAgentProvider(t)
	defer provider.Close()
	policy := `{"allowed_hosts":["127.0.0.1"],"allow_private":true}`
	w = call("PUT", "/api/v1/agent/endpoint-policy", policy, prefix+"owner-session", "", "")
	if w.Code != 200 {
		t.Fatalf("policy: %d %s", w.Code, w.Body.String())
	}
	config := fmt.Sprintf(`{"name":"Synthetic","scope":"personal","base_url":%q,"model":"mock","api_key":"synthetic-test-key","timeout":5,"daily_call_budget":3,"enabled":true,"protocol":"chat_completions","provider":"generic","reasoning_effort":"low","max_output_tokens":256,"native_search":false,"stream_output":true}`, provider.URL+"/v1")
	w = call("POST", "/api/v1/agent/connections", config, session, "", "")
	if w.Code != 200 || strings.Contains(w.Body.String(), "synthetic-test-key") {
		t.Fatalf("model config: %d %s", w.Code, w.Body.String())
	}
	var conn struct {
		ID      string `json:"id"`
		Version int    `json:"version"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &conn); err != nil {
		t.Fatal(err)
	}
	var secretRef string
	if err = db.QueryRow(ctx, `SELECT secret_ref FROM go_agent_connections WHERE id=$1`, conn.ID).Scan(&secretRef); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(filepath.Join(agentSecretsDir(), secretRef))
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("secret file permissions: %v %v", info, err)
	}
	w = call("GET", "/api/v1/agent/connections", "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), conn.ID) || strings.Contains(w.Body.String(), "synthetic-test-key") {
		t.Fatalf("model list: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/connections/"+conn.ID+"/test", `{}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("model test: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations", fmt.Sprintf(`{"title":"model test","connection_id":%q}`, conn.ID), session, "", "")
	if w.Code != 200 {
		t.Fatalf("model conversation: %d %s", w.Code, w.Body.String())
	}
	var modelConversation struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &modelConversation); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/conversations/"+modelConversation.ID+"/messages", `{"content":"find melody","max_calls":2}`, session, "", "text/event-stream")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Found Visible Melody") || !strings.Contains(w.Body.String(), `"status":"succeeded"`) {
		t.Fatalf("model run: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+modelConversation.ID+"/messages", `{"content":"again","max_calls":1}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "ai_daily_budget_exhausted") {
		t.Fatalf("model budget: %d %s", w.Code, w.Body.String())
	}
	stale := strings.TrimSuffix(config, "}") + `,"version":99}`
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, stale, session, "", "")
	if w.Code != 409 {
		t.Fatalf("model stale version: %d %s", w.Code, w.Body.String())
	}
	var used int
	if err = db.QueryRow(ctx, `SELECT calls FROM go_agent_connection_usage WHERE connection_id=$1`, conn.ID).Scan(&used); err != nil || used != 3 {
		t.Fatalf("daily usage: %d %v", used, err)
	}
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, `{"version":1,"name":"Renamed","daily_call_budget":8}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"daily_call_budget":8`) || !strings.Contains(w.Body.String(), `"has_api_key":true`) {
		t.Fatalf("partial model update: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+modelConversation.ID+"/messages", `{"content":"leak","max_calls":1}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "ai_sensitive_response") || strings.Contains(w.Body.String(), "synthetic-test-key") {
		t.Fatalf("model secret filtering: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+modelConversation.ID+"/messages", `{"content":"Make a playlist","max_calls":3}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("playlist run: %d %s", w.Code, w.Body.String())
	}
	var completed struct {
		Runs []struct {
			DraftIDs []string `json:"draft_ids"`
		} `json:"runs"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &completed); err != nil {
		t.Fatal(err)
	}
	var draftID string
	for _, run := range completed.Runs {
		if len(run.DraftIDs) > 0 {
			draftID = run.DraftIDs[0]
			break
		}
	}
	if draftID == "" {
		t.Fatalf("playlist draft missing: %s", w.Body.String())
	}
	w = call("GET", "/api/v1/agent/drafts/"+draftID, "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), prefix+"visible-track") || !strings.Contains(w.Body.String(), `"status":"pending"`) {
		t.Fatalf("playlist preview: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/drafts/"+draftID, "", prefix+"owner-session", "", "")
	if w.Code != 404 {
		t.Fatalf("cross-account draft: %d", w.Code)
	}
	var before int
	if err = db.QueryRow(ctx, `SELECT count(*) FROM playlists WHERE user_id=$1`, listener).Scan(&before); err != nil || before != 0 {
		t.Fatalf("unapproved playlist: %d %v", before, err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+draftID+"/accept", `{"version":1,"idempotency_key":"synthetic-key-1"}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"applied"`) {
		t.Fatalf("accept playlist: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+draftID+"/accept", `{"version":1,"idempotency_key":"synthetic-key-1"}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("repeat acceptance: %d %s", w.Code, w.Body.String())
	}
	var playlistCount, trackCount int
	if err = db.QueryRow(ctx, `SELECT count(*),coalesce((SELECT count(*) FROM playlist_tracks t JOIN playlists p ON p.id=t.playlist_id WHERE p.user_id=$1),0) FROM playlists WHERE user_id=$1`, listener).Scan(&playlistCount, &trackCount); err != nil || playlistCount != 1 || trackCount != 1 {
		t.Fatalf("applied playlist: %d/%d %v", playlistCount, trackCount, err)
	}
	forged := agentDraftInput{Kind: "playlist", Title: "Forged", Payload: agentPlaylistPayload{Name: "Forged", TrackIDs: []string{prefix + "visible-track"}}}
	if _, _, err = s.agentCreateDraft(ctx, user{ID: listener, Profile: "listener"}, forged, map[string]bool{}); err == nil {
		t.Fatal("model used a track not observed in its run")
	}
	invalid := fmt.Sprintf(`{"kind":"playlist","title":"Hidden","payload":{"name":"Hidden","track_ids":[%q]}}`, prefix+"hidden-track")
	w = call("POST", "/api/v1/agent/drafts", invalid, session, "", "")
	if w.Code != 404 {
		t.Fatalf("hidden draft track: %d %s", w.Code, w.Body.String())
	}
	candidate := fmt.Sprintf(`{"kind":"playlist","title":"Later","payload":{"name":"Later","track_ids":[%q]}}`, prefix+"visible-track")
	w = call("POST", "/api/v1/agent/drafts", candidate, session, "", "")
	if w.Code != 200 {
		t.Fatalf("second draft: %d %s", w.Code, w.Body.String())
	}
	var later struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &later); err != nil {
		t.Fatal(err)
	}
	w = call("GET", "/api/v1/agent/drafts?limit=20&status=pending", "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), later.ID) || strings.Contains(w.Body.String(), draftID) {
		t.Fatalf("pending draft list: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+later.ID+"/accept", `{"version":1,"idempotency_key":"synthetic-key-1"}`, session, "", "")
	if w.Code != 409 || !strings.Contains(w.Body.String(), "agent_idempotency_conflict") {
		t.Fatalf("reused application key: %d %s", w.Code, w.Body.String())
	}
	w = call("PATCH", "/api/v1/agent/drafts/"+later.ID, `{"version":1,"title":"Edited"}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"version":2`) {
		t.Fatalf("draft edit: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+later.ID+"/accept", `{"version":1,"idempotency_key":"synthetic-key-2"}`, session, "", "")
	if w.Code != 409 {
		t.Fatalf("stale draft acceptance: %d %s", w.Code, w.Body.String())
	}
	if _, err = db.Exec(ctx, `DELETE FROM user_library_access WHERE user_id=$1 AND library_id=$2`, listener, visible); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+later.ID+"/accept", `{"version":2,"idempotency_key":"synthetic-key-2"}`, session, "", "")
	if w.Code != 404 {
		t.Fatalf("removed access acceptance: %d %s", w.Code, w.Body.String())
	}
	if _, err = db.Exec(ctx, `INSERT INTO user_library_access VALUES($1,$2)`, listener, visible); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/drafts/"+later.ID+"/reject", `{"version":2}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"rejected"`) {
		t.Fatalf("reject draft: %d %s", w.Code, w.Body.String())
	}
	updated := strings.Replace(config, `,"api_key":"synthetic-test-key"`, "", 1)
	updated = strings.TrimSuffix(updated, "}") + `,"version":2,"clear_api_key":true}`
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, updated, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"has_api_key":false`) || !strings.Contains(w.Body.String(), `"version":3`) {
		t.Fatalf("model update: %d %s", w.Code, w.Body.String())
	}
	if _, err = os.Stat(filepath.Join(agentSecretsDir(), secretRef)); !os.IsNotExist(err) {
		t.Fatalf("secret file not removed: %v", err)
	}
	w = call("DELETE", "/api/v1/agent/connections/"+conn.ID, "", session, "", "")
	if w.Code != 200 {
		t.Fatalf("model delete: %d %s", w.Code, w.Body.String())
	}
	w = call("DELETE", "/api/v1/agent/credentials/"+credential.ID, "", session, "", "")
	if w.Code != 204 {
		t.Fatalf("revoke: %d", w.Code)
	}
	w = call("POST", "/mcp", rpc, "", credential.Token, "")
	if w.Code != 401 {
		t.Fatalf("revoked credential: %d", w.Code)
	}
}

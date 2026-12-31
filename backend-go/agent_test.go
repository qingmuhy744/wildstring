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
	for _, ddl := range []string{schema, serverSettingsSchema, rssSchema, musicSchema, providerReleaseSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentResearchSchema, agentMemorySchema, agentDeliverySchema, agentCoverDraftSchema, agentRunSchema, readerSchema} {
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
		{`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner'),($2,$2,'x','user')`, []any{owner, listener}},
		{`INSERT INTO sessions VALUES($1,$2,now()+interval '1 day'),($3,$4,now()+interval '1 day')`, []any{tokenHash(prefix + "owner-session"), owner, tokenHash(prefix + "listener-session"), listener}},
		{`INSERT INTO libraries(id,name) VALUES($1,'Visible'),($2,'Hidden')`, []any{visible, hidden}},
		{`INSERT INTO user_library_access VALUES($1,$2)`, []any{listener, visible}},
		{`INSERT INTO user_library_access(user_id,library_id,role) VALUES($1,$2,'manager'),($1,$3,'manager')`, []any{owner, visible, hidden}},
		{`INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
 VALUES($1,$2,'visible.flac',1,1,'a','synthetic melody',jsonb_build_object('title','Visible Melody','artists',jsonb_build_array('Artist'),'status','available')),
 ($3,$4,'hidden.flac',1,1,'b','synthetic melody',jsonb_build_object('title','Hidden Melody','artists',jsonb_build_array('Artist'),'status','available'))`, []any{prefix + "visible-track", visible, prefix + "hidden-track", hidden}},
	} {
		if _, err = db.Exec(ctx, statement.query, statement.args...); err != nil {
			t.Fatal(err)
		}
	}

	if _, err = db.Exec(ctx, `UPDATE tracks SET metadata=metadata||jsonb_build_object('album','Visible Album','album_id',$1::text,'album_artists',jsonb_build_array('Artist')) WHERE id=$2`, prefix+"album", prefix+"visible-track"); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `UPDATE tracks SET metadata=metadata||jsonb_build_object('album','Hidden Album','album_id',$1::text,'album_artists',jsonb_build_array('Secret Artist')) WHERE id=$2`, prefix+"hidden-album", prefix+"hidden-track"); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO artists(id,name,sort_key,search_text) VALUES($1,'Artist','artist','artist'),($2,'Secret Artist','secret','secret artist')`, prefix+"artist", prefix+"secret-artist"); err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, `DELETE FROM artists WHERE id=$1 OR id=$2`, prefix+"artist", prefix+"secret-artist")
	if _, err = db.Exec(ctx, `INSERT INTO track_artists(track_id,artist_id,role) VALUES($1,$2,'artist'),($3,$4,'artist')`, prefix+"visible-track", prefix+"artist", prefix+"hidden-track", prefix+"secret-artist"); err != nil {
		t.Fatal(err)
	}
	s := &server{db: db}
	stopBackground := s.startBackground()
	defer stopBackground()
	mux := http.NewServeMux()
	s.registerAgent(mux)
	s.registerAgentMCP(mux)
	s.registerAgentModels(mux)
	s.registerAgentDrafts(mux)
	s.registerAgentNotifications(mux)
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
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "", credential.Token, "")
	if strings.Contains(w.Body.String(), `"create_draft"`) || !strings.Contains(w.Body.String(), `"search_tracks"`) {
		t.Fatalf("scope discovery: %s", w.Body.String())
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_personal_library","arguments":{"kind":"favorites"}}}`, "", credential.Token, "")
	if !strings.Contains(w.Body.String(), "permission_required") {
		t.Fatalf("scope enforcement: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/credentials", `{"name":"personal","scopes":["personal:read","drafts:write"],"expires_in_days":1}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("scoped credential: %d %s", w.Code, w.Body.String())
	}
	var scoped struct{ Token string }
	if err = json.Unmarshal(w.Body.Bytes(), &scoped); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "", scoped.Token, "")
	if strings.Contains(w.Body.String(), `"search_tracks"`) || strings.Contains(w.Body.String(), `"apply_draft"`) || !strings.Contains(w.Body.String(), `"create_draft"`) {
		t.Fatalf("scope discovery: %s", w.Body.String())
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_personal_library","arguments":{"kind":"favorites"}}}`, "", scoped.Token, "")
	if strings.Contains(w.Body.String(), `"error"`) || strings.Contains(w.Body.String(), `"isError"`) {
		t.Fatalf("personal library: %s", w.Body.String())
	}
	w = call("POST", "/mcp", fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_draft","arguments":{"kind":"playlist","title":"Synthetic","payload":{"name":"Synthetic","track_ids":[%q]}}}}`, prefix+"visible-track"), "", scoped.Token, "")
	if strings.Contains(w.Body.String(), `"error"`) || strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"pending"`) {
		t.Fatalf("scoped create: %s", w.Body.String())
	}
	var created struct {
		Result struct {
			Structured struct {
				Draft struct {
					ID string `json:"id"`
				} `json:"result"`
			} `json:"structuredContent"`
		} `json:"result"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &created); err != nil || created.Result.Structured.Draft.ID == "" {
		t.Fatalf("draft response: %s", w.Body.String())
	}
	scopedDraftID := created.Result.Structured.Draft.ID
	w = call("POST", "/api/v1/agent/credentials", `{"name":"apply","scopes":["drafts:apply"],"expires_in_days":1}`, session, "", "")
	var applier struct{ Token string }
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &applier) != nil {
		t.Fatalf("apply credential: %s", w.Body.String())
	}
	apply := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"apply_draft","arguments":{"draft_id":%q,"version":1,"idempotency_key":"test-12345"}}}`, scopedDraftID)
	w = call("POST", "/mcp", apply, "", applier.Token, "")
	if !strings.Contains(w.Body.String(), "draft_approval_required") {
		t.Fatalf("unapproved application: %s", w.Body.String())
	}
	w = call("POST", "/api/v1/agent/drafts/"+scopedDraftID+"/approve", `{"version":1}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/mcp", apply, "", applier.Token, "")
	if strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"applied"`) {
		t.Fatalf("approved MCP application: %s", w.Body.String())
	}
	w = call("POST", "/mcp", fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"revert_draft","arguments":{"draft_id":%q,"version":1}}}`, scopedDraftID), "", applier.Token, "")
	if strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"reverted"`) {
		t.Fatalf("MCP revert: %s", w.Body.String())
	}
	w = call("GET", "/api/v1/agent/application-policy", "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"mode":"manual"`) {
		t.Fatalf("default policy: %s", w.Body.String())
	}
	w = call("PUT", "/api/v1/agent/application-policy", `{"mode":"automatic","kinds":["playlist"],"version":1}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"version":2`) {
		t.Fatalf("save policy: %s", w.Body.String())
	}
	w = call("PUT", "/api/v1/agent/application-policy", `{"mode":"manual","kinds":["playlist"],"version":1}`, session, "", "")
	if w.Code != 409 {
		t.Fatalf("stale policy: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/credentials", `{"name":"automatic","scopes":["drafts:write","drafts:apply"],"expires_in_days":1}`, session, "", "")
	var automatic struct{ Token string }
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &automatic) != nil {
		t.Fatalf("auto credential: %s", w.Body.String())
	}
	create := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_draft","arguments":{"kind":"playlist","title":"Synthetic","payload":{"name":"Synthetic automatic","track_ids":[%q]}}}}`, prefix+"visible-track")
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_application_policy","arguments":{}}}`, "", automatic.Token, "")
	if strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"mode":"automatic"`) {
		t.Fatalf("MCP policy: %s", w.Body.String())
	}
	w = call("POST", "/mcp", create, "", automatic.Token, "")
	if strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"application_mode":"automatic"`) {
		t.Fatalf("auto application: %s", w.Body.String())
	}
	if _, err = db.Exec(ctx, `DELETE FROM playlists WHERE user_id=$1 AND name='Synthetic automatic'`, listener); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/mcp", create, "", scoped.Token, "")
	if strings.Contains(w.Body.String(), `"isError"`) || !strings.Contains(w.Body.String(), `"pending"`) {
		t.Fatalf("automatic requires apply scope: %s", w.Body.String())
	}
	w = call("PUT", "/api/v1/agent/application-policy", `{"mode":"manual","kinds":["playlist"],"version":2}`, session, "", "")
	if w.Code != 200 {
		t.Fatalf("reset policy: %s", w.Body.String())
	}
	if _, err = db.Exec(ctx, `DELETE FROM go_agent_notifications WHERE user_id=$1 AND draft_id IN (SELECT id FROM go_agent_drafts WHERE user_id=$1 AND title='Synthetic')`, listener); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, `DELETE FROM go_agent_drafts WHERE user_id=$1 AND title='Synthetic'`, listener); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"apply_draft","arguments":{"draft_id":"x","version":1,"idempotency_key":"x"}}}`, "", scoped.Token, "")
	if !strings.Contains(w.Body.String(), "permission_required") {
		t.Fatalf("apply scope: %s", w.Body.String())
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
	for _, tc := range []struct{ name, arguments, want, forbidden string }{
		{"list_music_libraries", `{}`, visible, hidden},
		{"get_inspection_rules", `{}`, "missing_title", "not_a_rule"},
		{"inspect_library", fmt.Sprintf(`{"library_id":%q,"only_issues":true}`, visible), prefix + "visible-track", prefix + "hidden-track"},
		{"get_library_summary", fmt.Sprintf(`{"library_id":%q}`, visible), `"track_count":1`, hidden},
		{"search_albums", `{"q":"album"}`, "Visible Album", "Hidden Album"},
		{"search_artists", `{"q":"artist"}`, "Artist", "Secret Artist"},
		{"get_album_tracks", fmt.Sprintf(`{"album_id":%q}`, prefix+"album"), prefix + "visible-track", prefix + "hidden-track"},
		{"search_tracks", fmt.Sprintf(`{"artist_id":%q,"missing_release_date":true}`, prefix+"artist"), prefix + "visible-track", prefix + "hidden-track"},
	} {
		rpc := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":%q,"arguments":%s}}`, tc.name, tc.arguments)
		w = call("POST", "/mcp", rpc, "", credential.Token, "")
		if w.Code != 200 || !strings.Contains(w.Body.String(), tc.want) || strings.Contains(w.Body.String(), tc.forbidden) || strings.Contains(w.Body.String(), `"isError":true`) {
			t.Fatalf("catalog tool %s: %d %s", tc.name, w.Code, w.Body.String())
		}
	}
	hiddenCall := fmt.Sprintf(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_track","arguments":{"track_id":%q}}}`, prefix+"hidden-track")
	w = call("POST", "/mcp", hiddenCall, "", credential.Token, "")
	if !strings.Contains(w.Body.String(), "track_not_found") {
		t.Fatalf("hidden track: %d %s", w.Code, w.Body.String())
	}
	provider := mockAgentProvider(t)
	defer provider.Close()
	sharedConfig := fmt.Sprintf(`{"name":"Shared","shared":true,"base_url":%q,"model":"mock","api_key":"synthetic-test-key","timeout":5,"daily_call_budget":5,"enabled":true,"protocol":"chat_completions","provider":"generic","reasoning_effort":"low","max_output_tokens":256,"native_search":false,"stream_output":true}`, provider.URL+"/v1")
	w = call("POST", "/api/v1/agent/connections", sharedConfig, prefix+"owner-session", "", "")
	if w.Code != 200 {
		t.Fatalf("shared model create: %d %s", w.Code, w.Body.String())
	}
	var shared struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &shared); err != nil {
		t.Fatal(err)
	}
	ownerSession := prefix + "owner-session"
	accessPath := "/api/v1/manage/users/" + listener + "/ai-access"
	w = call("GET", "/api/v1/agent/access", "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"enabled":false`) || !strings.Contains(w.Body.String(), `"background_allowed":false`) {
		t.Fatalf("default access: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/connections", "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"total":0`) {
		t.Fatalf("disabled user sees models: %d %s", w.Code, w.Body.String())
	}
	for _, item := range []struct{ method, path string }{
		{"GET", accessPath}, {"PUT", accessPath},
		{"POST", "/api/v1/agent/connections"}, {"DELETE", "/api/v1/agent/connections/" + shared.ID}, {"POST", "/api/v1/agent/connections/" + shared.ID + "/test"},
		{"POST", "/api/v1/agent/conversations"},
	} {
		w = call(item.method, item.path, fmt.Sprintf(`{"connection_id":%q}`, shared.ID), session, "", "")
		if w.Code != 403 {
			t.Fatalf("access bypass %s %s: %d %s", item.method, item.path, w.Code, w.Body.String())
		}
	}
	w = call("PUT", accessPath, `{"enabled":true,"daily_limit":1,"background_allowed":false}`, ownerSession, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"remaining":1`) {
		t.Fatalf("grant access: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/connections", "", session, "", "")
	if !strings.Contains(w.Body.String(), shared.ID) || !strings.Contains(w.Body.String(), `"read_only":true`) || strings.Contains(w.Body.String(), "base_url") || strings.Contains(w.Body.String(), "api_key") || strings.Contains(w.Body.String(), "daily_call_budget") || strings.Contains(w.Body.String(), "daily_calls_") {
		t.Fatalf("shared visibility: %s", w.Body.String())
	}
	w = call("PATCH", "/api/v1/agent/connections/"+shared.ID, `{"version":1,"name":"change"}`, session, "", "")
	if w.Code != 403 {
		t.Fatalf("shared edit by listener: %d", w.Code)
	}
	w = call("POST", "/api/v1/agent/conversations", fmt.Sprintf(`{"title":"shared","connection_id":%q}`, shared.ID), session, "", "")
	if w.Code != 200 {
		t.Fatalf("shared conversation: %d %s", w.Code, w.Body.String())
	}
	var sharedChat struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &sharedChat); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/conversations/"+sharedChat.ID+"/messages", `{"content":"hello","max_calls":1}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"succeeded"`) {
		t.Fatalf("shared run: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+sharedChat.ID+"/messages", `{"content":"again","max_calls":1}`, session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "ai_daily_limit_exhausted") {
		t.Fatalf("daily limit bypass: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", accessPath, "", ownerSession, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"used_today":1`) || !strings.Contains(w.Body.String(), `"remaining":0`) {
		t.Fatalf("usage: %d %s", w.Code, w.Body.String())
	}
	w = call("PUT", accessPath, `{"enabled":false,"daily_limit":null,"background_allowed":false}`, ownerSession, "", "")
	if w.Code != 200 {
		t.Fatal(w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+sharedChat.ID+"/messages", `{"content":"again","max_calls":1}`, session, "", "")
	if w.Code != 403 || !strings.Contains(w.Body.String(), "ai_access_denied") {
		t.Fatalf("revoked conversation: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/conversations/"+sharedChat.ID, "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "hello") {
		t.Fatalf("history after revocation: %d %s", w.Code, w.Body.String())
	}
	w = call("PUT", accessPath, `{"enabled":true,"daily_limit":null,"background_allowed":false}`, ownerSession, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"remaining":null`) {
		t.Fatalf("unlimited access: %d %s", w.Code, w.Body.String())
	}
	w = call("PATCH", "/api/v1/agent/connections/"+shared.ID, `{"version":1,"shared":false}`, prefix+"owner-session", "", "")
	if w.Code != 200 {
		t.Fatalf("unshare: %d %s", w.Code, w.Body.String())
	}
	w = call("POST", "/api/v1/agent/conversations/"+sharedChat.ID+"/messages", `{"content":"again","max_calls":1}`, session, "", "")
	if w.Code != 404 {
		t.Fatalf("unshared connection accessible: %d", w.Code)
	}
	w = call("DELETE", "/api/v1/agent/connections/"+shared.ID, "", prefix+"owner-session", "", "")
	if w.Code != 200 {
		t.Fatalf("delete shared model: %d", w.Code)
	}
	config := fmt.Sprintf(`{"name":"Synthetic","shared":true,"base_url":%q,"model":"mock","api_key":"synthetic-test-key","timeout":5,"daily_call_budget":3,"enabled":true,"protocol":"chat_completions","provider":"generic","reasoning_effort":"low","max_output_tokens":256,"native_search":false,"stream_output":true}`, provider.URL+"/v1")
	w = call("POST", "/api/v1/agent/connections", config, ownerSession, "", "")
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
	w = call("POST", "/api/v1/agent/connections/"+conn.ID+"/test", `{}`, ownerSession, "", "")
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
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, stale, ownerSession, "", "")
	if w.Code != 409 {
		t.Fatalf("model stale version: %d %s", w.Code, w.Body.String())
	}
	var used int
	if err = db.QueryRow(ctx, `SELECT calls FROM go_agent_connection_usage WHERE connection_id=$1`, conn.ID).Scan(&used); err != nil || used != 3 {
		t.Fatalf("daily usage: %d %v", used, err)
	}
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, `{"version":1,"name":"Renamed","daily_call_budget":8}`, ownerSession, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"daily_call_budget":8`) || !strings.Contains(w.Body.String(), `"daily_calls_remaining":5`) || !strings.Contains(w.Body.String(), `"has_api_key":true`) {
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
	w = call("GET", "/api/v1/agent/notifications?limit=100", "", session, "", "")
	if w.Code != 200 {
		t.Fatalf("notifications: %d %s", w.Code, w.Body.String())
	}
	var inbox struct {
		Unread int    `json:"unread_count"`
		High   int64  `json:"high_watermark"`
		Cursor string `json:"next_cursor"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &inbox); err != nil || inbox.Unread != 1 || !strings.Contains(w.Body.String(), draftID) {
		t.Fatalf("pending notification: %s %v", w.Body.String(), err)
	}
	oldHigh, oldCursor := inbox.High, inbox.Cursor
	w = call("GET", "/api/v1/agent/notifications?limit=100", "", prefix+"owner-session", "", "")
	if strings.Contains(w.Body.String(), draftID) {
		t.Fatal("notification leaked across accounts")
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
	w = call("GET", "/api/v1/agent/notifications?limit=100&cursor="+oldCursor, "", session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), "draft.applied") || !strings.Contains(w.Body.String(), `"draft_status":"applied"`) || !strings.Contains(w.Body.String(), `"unread_count":0`) {
		t.Fatalf("settled notifications: %d %s", w.Code, w.Body.String())
	}
	var playlistCount, trackCount int
	if err = db.QueryRow(ctx, `SELECT count(*),coalesce((SELECT count(*) FROM playlist_tracks t JOIN playlists p ON p.id=t.playlist_id WHERE p.user_id=$1),0) FROM playlists WHERE user_id=$1`, listener).Scan(&playlistCount, &trackCount); err != nil || playlistCount != 1 || trackCount != 1 {
		t.Fatalf("applied playlist: %d/%d %v", playlistCount, trackCount, err)
	}
	forged := agentDraftInput{Kind: "playlist", Title: "Forged", Payload: agentPlaylistPayload{Name: "Forged", TrackIDs: []string{prefix + "visible-track"}}}
	forgedRaw, _ := json.Marshal(forged)
	if _, _, err = s.agentCreateModelDraft(httptest.NewRequest("POST", "/", nil), user{ID: listener, Profile: "user"}, forgedRaw, map[string]bool{}); err == nil {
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
	w = call("POST", "/api/v1/agent/notifications/read-all", fmt.Sprintf(`{"high_watermark":%d}`, oldHigh), session, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"updated":0`) {
		t.Fatalf("watermark read all: %d %s", w.Code, w.Body.String())
	}
	w = call("GET", "/api/v1/agent/notifications?limit=100", "", session, "", "")
	if !strings.Contains(w.Body.String(), `"unread_count":1`) {
		t.Fatalf("new notification was read by old watermark: %s", w.Body.String())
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
	for _, protocol := range []struct{ name, provider, want string }{{"responses", "openai", "Responses model reply"}, {"gemini", "gemini", "Gemini model reply"}} {
		input := fmt.Sprintf(`{"name":%q,"shared":true,"base_url":%q,"model":"mock","api_key":"synthetic-test-key","timeout":5,"daily_call_budget":4,"enabled":true,"protocol":%q,"provider":%q,"reasoning_effort":"low","max_output_tokens":256,"native_search":true,"stream_output":true}`, protocol.name, provider.URL+"/v1", protocol.name, protocol.provider)
		w = call("POST", "/api/v1/agent/connections", input, ownerSession, "", "")
		if w.Code != 200 {
			t.Fatalf("%s config: %d %s", protocol.name, w.Code, w.Body.String())
		}
		var model struct {
			ID string `json:"id"`
		}
		if err = json.Unmarshal(w.Body.Bytes(), &model); err != nil {
			t.Fatal(err)
		}
		w = call("POST", "/api/v1/agent/connections/"+model.ID+"/test", `{}`, ownerSession, "", "")
		if w.Code != 200 {
			t.Fatalf("%s test: %d %s", protocol.name, w.Code, w.Body.String())
		}
		w = call("PUT", "/api/v1/agent/access", `{"search_enabled":true}`, session, "", "")
		if w.Code != 200 {
			t.Fatalf("enable native search: %d %s", w.Code, w.Body.String())
		}
		w = call("POST", "/api/v1/agent/conversations", fmt.Sprintf(`{"title":%q,"connection_id":%q}`, protocol.name, model.ID), session, "", "")
		if w.Code != 200 {
			t.Fatalf("%s conversation: %d %s", protocol.name, w.Code, w.Body.String())
		}
		var chat struct {
			ID string `json:"id"`
		}
		if err = json.Unmarshal(w.Body.Bytes(), &chat); err != nil {
			t.Fatal(err)
		}
		w = call("POST", "/api/v1/agent/conversations/"+chat.ID+"/messages", `{"content":"find melody","max_calls":2}`, session, "", "")
		if w.Code != 200 || !strings.Contains(w.Body.String(), protocol.want) || !strings.Contains(w.Body.String(), `"status":"succeeded"`) || !strings.Contains(w.Body.String(), "example.test/story?a=1") {
			t.Fatalf("%s tool roundtrip: %d %s", protocol.name, w.Code, w.Body.String())
		}
		if protocol.name == "responses" {
			w = call("PUT", "/api/v1/agent/access", `{"search_enabled":false}`, session, "", "")
			if w.Code != 200 {
				t.Fatal(w.Body.String())
			}
			w = call("POST", "/api/v1/agent/conversations/"+chat.ID+"/messages", `{"content":"offline","max_calls":2}`, session, "", "")
			if w.Code != 200 || !strings.Contains(w.Body.String(), "Offline answer") {
				t.Fatalf("native search opt-out: %d %s", w.Code, w.Body.String())
			}
		}
		w = call("DELETE", "/api/v1/agent/connections/"+model.ID, "", ownerSession, "", "")
		if w.Code != 200 {
			t.Fatalf("%s delete: %d", protocol.name, w.Code)
		}
	}
	updated := strings.Replace(config, `,"api_key":"synthetic-test-key"`, "", 1)
	updated = strings.TrimSuffix(updated, "}") + `,"version":2,"clear_api_key":true}`
	w = call("PATCH", "/api/v1/agent/connections/"+conn.ID, updated, ownerSession, "", "")
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"has_api_key":false`) || !strings.Contains(w.Body.String(), `"version":3`) {
		t.Fatalf("model update: %d %s", w.Code, w.Body.String())
	}
	if _, err = os.Stat(filepath.Join(agentSecretsDir(), secretRef)); !os.IsNotExist(err) {
		t.Fatalf("secret file not removed: %v", err)
	}
	w = call("DELETE", "/api/v1/agent/connections/"+conn.ID, "", ownerSession, "", "")
	if w.Code != 200 {
		t.Fatalf("model delete: %d %s", w.Code, w.Body.String())
	}
	w = call("DELETE", "/api/v1/agent/credentials/"+credential.ID, "", session, "", "")
	if w.Code != 200 {
		t.Fatalf("revoke: %d", w.Code)
	}
	w = call("POST", "/mcp", rpc, "", credential.Token, "")
	if w.Code != 401 {
		t.Fatalf("revoked credential: %d", w.Code)
	}
}

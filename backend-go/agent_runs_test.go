package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestAgentRunDisconnectRetryAndRecovery(t *testing.T) {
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
	for _, ddl := range []string{schema, serverSettingsSchema, rssSchema, musicSchema, agentSchema, agentMCPSchema, agentOAuthSchema, agentModelSchema, booksSchema, agentDraftSchema, agentNotificationSchema, agentResearchSchema, agentMemorySchema, agentRunSchema, readerSchema} {
		if _, err = db.Exec(ctx, ddl); err != nil {
			t.Fatal(err)
		}
	}
	id, err := agentID()
	if err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, `DELETE FROM users WHERE id=$1`, id)
	if _, err = db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','owner')`, id); err != nil {
		t.Fatal(err)
	}
	session := id + "-session"
	if _, err = db.Exec(ctx, `INSERT INTO sessions VALUES($1,$2,now()+interval '1 day')`, tokenHash(session), id); err != nil {
		t.Fatal(err)
	}
	started := make(chan struct{}, 1)
	release := make(chan struct{})
	var fail atomic.Bool
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if fail.Swap(false) {
			http.Error(w, "synthetic error", 500)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprint(w, `data: {"choices":[{"index":0,"delta":{"content":"Synthetic "}}]}`+"\n\n")
		w.(http.Flusher).Flush()
		select {
		case started <- struct{}{}:
		default:
		}
		<-release
		fmt.Fprint(w, `data: {"choices":[{"index":0,"delta":{"content":"reply"},"finish_reason":"stop"}]}`+"\n\n"+"data: [DONE]\n\n")
		w.(http.Flusher).Flush()
	}))
	defer provider.Close()
	s := &server{db: db}
	stopBackground := s.startBackground()
	defer stopBackground()
	mux := http.NewServeMux()
	s.registerAgent(mux)
	s.registerAgentModels(mux)
	request := func(method, path, body string) *http.Request {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: session})
		return r
	}
	call := func(method, path, body string) *httptest.ResponseRecorder {
		t.Helper()
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, request(method, path, body))
		return w
	}
	w := call("POST", "/api/v1/agent/connections", fmt.Sprintf(`{"name":"Synthetic","base_url":%q,"model":"test","daily_call_budget":20}`, provider.URL+"/v1"))
	if w.Code != 200 {
		t.Fatalf("connection: %d %s", w.Code, w.Body.String())
	}
	var connection struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &connection); err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, "DELETE FROM go_agent_connections WHERE id=$1", connection.ID)
	w = call("POST", "/api/v1/agent/conversations", fmt.Sprintf(`{"title":"test","connection_id":%q}`, connection.ID))
	if w.Code != 200 {
		t.Fatalf("conversation: %d %s", w.Code, w.Body.String())
	}
	var chat struct {
		ID string `json:"id"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &chat); err != nil {
		t.Fatal(err)
	}
	requestCtx, cancel := context.WithCancel(ctx)
	r := request("POST", "/api/v1/agent/conversations/"+chat.ID+"/messages", `{"content":"hello","max_calls":1}`).WithContext(requestCtx)
	r.Header.Set("Accept", "text/event-stream")
	stream := httptest.NewRecorder()
	done := make(chan struct{})
	go func() { mux.ServeHTTP(stream, r); close(done) }()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("provider did not start")
	}
	w = call("GET", "/api/v1/agent/conversations/"+chat.ID, "")
	var current struct {
		Runs []struct{ ID, Status string } `json:"runs"`
	}
	if err = json.Unmarshal(w.Body.Bytes(), &current); err != nil || len(current.Runs) != 1 || current.Runs[0].Status != "running" {
		t.Fatalf("running snapshot: %d %s", w.Code, w.Body.String())
	}
	run := current.Runs[0].ID
	deadline := time.Now().Add(5 * time.Second)
	for {
		w = call("GET", "/api/v1/agent/conversations/"+chat.ID, "")
		if strings.Contains(w.Body.String(), "Synthetic ") {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("streaming preview missing: %s", w.Body.String())
		}
		time.Sleep(20 * time.Millisecond)
	}
	w = call("DELETE", "/api/v1/agent/conversations/"+chat.ID, "")
	if w.Code != 409 {
		t.Fatalf("running conversation deleted: %d", w.Code)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("disconnected stream stayed open")
	}
	replay := httptest.NewRecorder()
	replayReq := request("GET", "/api/v1/agent/conversations/"+chat.ID+"/runs/"+run+"/events?after_seq=1", "")
	replayed := make(chan struct{})
	go func() { mux.ServeHTTP(replay, replayReq); close(replayed) }()
	close(release)
	select {
	case <-replayed:
	case <-time.After(5 * time.Second):
		t.Fatal("replay did not finish")
	}
	if !strings.Contains(replay.Body.String(), "event: step") || !strings.Contains(replay.Body.String(), "event: run.finished") || !strings.Contains(replay.Body.String(), "Synthetic reply") {
		t.Fatalf("replay: %s", replay.Body.String())
	}
	fail.Store(true)
	w = call("POST", "/api/v1/agent/conversations/"+chat.ID+"/messages", `{"content":"retry me","max_calls":1}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"status":"failed"`) {
		t.Fatalf("failed run: %d %s", w.Code, w.Body.String())
	}
	if err = json.Unmarshal(w.Body.Bytes(), &current); err != nil {
		t.Fatal(err)
	}
	failed := ""
	for _, item := range current.Runs {
		if item.Status == "failed" {
			failed = item.ID
		}
	}
	if failed == "" {
		t.Fatal("failed run missing")
	}
	if _, err = db.Exec(ctx, `UPDATE go_agent_runs SET draft_ids='["preserved-draft"]' WHERE id=$1`, failed); err != nil {
		t.Fatal(err)
	}
	w = call("POST", "/api/v1/agent/conversations/"+chat.ID+"/runs/"+failed+"/retry", `{"max_calls":1}`)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "preserved-draft") || !strings.Contains(w.Body.String(), "Synthetic reply") {
		t.Fatalf("retry: %d %s", w.Code, w.Body.String())
	}
	var oldExists bool
	if err = db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_agent_runs WHERE id=$1)`, failed).Scan(&oldExists); err != nil || oldExists {
		t.Fatalf("old retry run persisted: %v %v", oldExists, err)
	}
	if _, err = db.Exec(ctx, `INSERT INTO go_agent_runs(id,conversation_id,status) VALUES($1,$2,'running')`, id+"-interrupted", chat.ID); err != nil {
		t.Fatal(err)
	}
	if err = s.recoverAgentRuns(ctx); err != nil {
		t.Fatal(err)
	}
	var status string
	if err = db.QueryRow(ctx, `SELECT status FROM go_agent_runs WHERE id=$1`, id+"-interrupted").Scan(&status); err != nil || status != "interrupted" {
		t.Fatalf("restart recovery: %s %v", status, err)
	}
}

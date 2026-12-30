package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAgentModelRoles(t *testing.T) {
	s, mux := readerTestServer(t)
	exec := func(statement string) {
		t.Helper()
		if _, err := s.db.Exec(t.Context(), statement); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO go_agent_connections(id,name,base_url,model,timeout,daily_call_budget,enabled,shared,options,created_at)
 SELECT id,id,'http://localhost',id,10,10,id<>'off',id<>'private','{"protocol":"chat_completions"}',now() + rank * interval '1 second'
 FROM (VALUES ('daily',1),('other',2),('private',3),('off',4)) x(id,rank)`)
	s.agentTransport = contractTransport(func(req *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"ok"}}]}`))}, nil
	})
	actor := "owner"
	call := func(method, path, body string, code int) object {
		t.Helper()
		req := httptest.NewRequest(method, "/api/v1/agent/"+path, strings.NewReader(body))
		req.Header.Set("X-Wildstring-Client", "web")
		req.AddCookie(&http.Cookie{Name: cookieName, Value: actor})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		var out object
		if w.Code != code || json.Unmarshal(w.Body.Bytes(), &out) != nil {
			t.Fatalf("%s %s unexpected result %d %s", method, path, w.Code, w.Body)
		}
		return out
	}
	const roles = "model-roles"
	if first := call("GET", roles, "", 200); first["version"] != float64(1) || first["chat"] != nil {
		t.Fatal(first)
	}
	call("PUT", roles, `{"chat":"off","version":1}`, 422)
	call("PUT", roles, `{"deep":"missing","version":1}`, 422)
	const update = `{"chat":"daily","deep":"private","vision":null,"version":1}`
	if saved := call("PUT", roles, update, 200); saved["version"] != float64(2) || saved["deep"] != "private" {
		t.Fatal(saved)
	}
	call("PUT", roles, update, 409)
	const create = "conversations"
	call("POST", create, `{"model_role":"unknown"}`, 422)
	chat := call("POST", create, `{"title":"找歌"}`, 200)
	if chat["connection_id"] != "daily" || chat["model_role"] != "auto" {
		t.Fatal(chat)
	}
	path := create + "/" + chat["id"].(string) + "/messages"
	check := func(body, want string) {
		t.Helper()
		result := call("POST", path, body, 200)
		run := result["runs"].([]any)[0].(map[string]any)
		if run["connection_id"] != want || result["connection_id"] != want || run["status"] == "failed" {
			t.Fatal(result)
		}
	}
	check(`{"content":"帮我整理专辑"}`, "private")
	check(`{"content":"找歌"}`, "daily")
	check(`{"content":"找歌","connection_id":"other","model_role":"deep"}`, "other")
	check(`{"content":"分析新专辑"}`, "other")
	check(`{"content":"找歌","model_role":"deep"}`, "private")
	if local := call("POST", path, `{"content":"找歌","connection_id":null}`, 200); local["connection_id"] != nil || local["model_role"] != nil {
		t.Fatal(local)
	}
	actor = "listener"
	call("GET", roles, "", 403)
	call("PUT", roles, update, 403)
	if denied := call("POST", create, `{}`, 200); denied["connection_id"] != nil {
		t.Fatal(denied)
	}
	exec("UPDATE users SET ai_enabled=true WHERE id='listener'")
	call("POST", create, `{"connection_id":"private"}`, 404)
	for _, role := range []string{"deep", "vision"} {
		if shared := call("POST", create, `{"model_role":"`+role+`"}`, 200); shared["connection_id"] != "other" {
			t.Fatal(shared)
		}
	}
	exec("UPDATE go_agent_connections SET background_allowed=true WHERE id='daily'")
	bg := context.WithValue(t.Context(), agentBackgroundKey{}, true)
	if id, err := defaultAgentConnection(bg, s.db, actor, "deep"); err != nil || id != nil {
		t.Fatalf("background access not granted: %v, %v", id, err)
	}
	exec("UPDATE users SET ai_background_allowed=true WHERE id='listener'")
	if id, err := defaultAgentConnection(bg, s.db, actor, "deep"); err != nil || id == nil || *id != "daily" {
		t.Fatalf("expected only the permitted background connection: %v, %v", id, err)
	}
	exec("UPDATE go_agent_connections SET enabled=false WHERE id='daily'")
	if fallback := call("POST", create, `{"model_role":"chat"}`, 200); fallback["connection_id"] != "other" {
		t.Fatal(fallback)
	}
	actor = "owner"
	if current := call("GET", roles, "", 200); current["chat"] != nil || current["deep"] != "private" {
		t.Fatal(current)
	}
	actor = "listener"
	exec("UPDATE go_agent_connections SET daily_call_budget=0 WHERE id='other'")
	account := call("POST", create, `{"model_role":"deep"}`, 200)
	failed := call("POST", create+"/"+account["id"].(string)+"/messages", `{"content":"测试"}`, 200)
	if run := failed["runs"].([]any)[0].(map[string]any); run["error_code"] != "ai_daily_budget_exhausted" || run["connection_id"] != "other" {
		t.Fatal(failed)
	}
}

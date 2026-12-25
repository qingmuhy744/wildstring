package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestAssistantResearchAndMemory(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", t.TempDir())
	const password = "fixture-research-password"
	if err := bootstrapOwner(ctx, s.db, password); err != nil {
		t.Fatal(err)
	}
	hash, err := hashPassword(password)
	if err != nil {
		t.Fatal(err)
	}
	s.dummyHash = hash
	const secret = "synthetic-research-api"
	var live atomic.Int64
	s.providerTransport = contractTransport(func(r *http.Request) (*http.Response, error) {
		live.Add(1)
		if r.URL.Host != "api.tavily.com" || r.Header.Get("Authorization") != "Bearer "+secret {
			t.Error("unexpected transport configuration")
		}
		reply := `{"results":[{"url":"https://music.example.org/work?q=recording","title":"Verified test page","content":"a research result"},
		 {"url":"http://127.0.0.1/private","title":"exclude"}]}`
		if r.URL.Path == "/extract" {
			reply = `{"results":[{"raw_content":"The cited local fixture description."}]}`
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(reply))}, nil
	})
	backend := httptest.NewServer(s.handler(t.TempDir()))
	defer backend.Close()
	client := newRSSFixtureClient(t, backend.URL)
	client.request("POST", "/auth/login", object{"username": "admin", "password": password}, 200)
	client.request("POST", "/agent/search-settings/test", nil, 409)
	settings := client.request("PUT", "/agent/search-settings", object{"version": 0, "provider": "tavily", "enabled": true, "daily_budget": 3, "api_key": secret}, 200)
	if settings["has_api_key"] != true || settings["api_key"] != nil {
		t.Fatalf("unexpected settings %v", settings)
	}
	client.request("PUT", "/agent/search-settings", object{"version": 1, "provider": "deepseek", "enabled": true, "daily_budget": 3}, 422)
	check := client.request("POST", "/agent/search-settings/test", nil, 200)
	if len(check["sources"].([]any)) != 1 {
		t.Fatalf("unexpected validated sources %v", check)
	}
	client.request("POST", "/agent/search-settings/test", nil, 200)
	if live.Load() != 1 {
		t.Fatal("identical research request bypassed cache")
	}
	memory := client.request("POST", "/agent/memories", object{"content": "An expressly saved synthetic listening preference."}, 200)
	memoryID := memory["id"].(string)
	memory = client.request("PATCH", "/agent/memories/"+memoryID, object{"content": "Saved preference: quiet ambient.", "version": 1}, 200)
	if memory["version"] != float64(2) {
		t.Fatalf("invalid memory version %v", memory)
	}
	client.request("PATCH", "/agent/memories/"+memoryID, object{"content": "Stale change", "version": 1}, 409)
	prefs := client.request("PUT", "/agent/assistant-preferences", object{"chat_max_calls": 4, "retention_days": 45, "long_term_memory": true}, 200)
	if prefs["context_summary"] != true || prefs["retention_days"] != float64(45) {
		t.Fatalf("saved assistant preferences %v", prefs)
	}
	var modelCalls atomic.Int64
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := modelCalls.Add(1)
		var payload object
		if json.NewDecoder(r.Body).Decode(&payload) != nil {
			t.Error("invalid assistant model payload")
		}
		messages := remoteItems(payload["messages"])
		toolCall := func(id, name, arguments string) object {
			return object{"role": "assistant", "content": "", "tool_calls": []object{
				{"id": id, "type": "function", "function": object{"name": name, "arguments": arguments}},
			}}
		}
		var response object
		switch n {
		case 1:
			if !strings.Contains(remoteText(remoteObject(messages[0])["content"]), "Compress") {
				t.Error("summary budget was not used")
			}
			response = object{"role": "assistant", "content": "The previous discussion was about recordings."}
		case 2:
			raw, _ := json.Marshal(payload)
			if !strings.Contains(string(raw), "Saved preference: quiet ambient.") || !strings.Contains(string(raw), "previous discussion") ||
				!strings.Contains(string(raw), "search_web") || strings.Contains(string(raw), secret) {
				t.Error("saved context or search tools missing, or research key exported")
			}
			response = toolCall("search", "search_web", `{"query":"Synthetic recording catalog"}`)
		case 3:
			var result object
			if json.Unmarshal([]byte(remoteText(remoteObject(messages[len(messages)-1])["content"])), &result) != nil {
				t.Error("search payload invalid")
			}
			items := remoteItems(result["sources"])
			if len(items) != 1 {
				t.Error("search tool did not return its permitted source")
			}
			if len(items) == 0 {
				break
			}
			id := remoteText(remoteObject(items[0])["id"])
			args, _ := json.Marshal(object{"source_id": id})
			response = toolCall("fetch", "fetch_webpage", string(args))
		case 4:
			if !strings.Contains(remoteText(remoteObject(messages[len(messages)-1])["content"]), "cited local fixture") {
				t.Error("fetch tool did not return content")
			}
			response = object{"role": "assistant", "content": "I found the relevant recording."}
		default:
			t.Error("unexpected extra assistant call")
		}
		writeJSON(w, 200, object{"choices": []object{{"message": response}}})
	}))
	defer model.Close()
	client.request("PUT", "/agent/endpoint-policy", object{"allowed_hosts": []string{"127.0.0.1"}, "allow_private": true}, 200)
	account := client.request("POST", "/agent/connections", object{"name": "Synthetic", "scope": "personal", "base_url": model.URL + "/v1",
		"model": "mock", "timeout": 5, "daily_call_budget": 10, "enabled": true, "protocol": "chat_completions", "provider": "generic"}, 200)
	conversation := client.request("POST", "/agent/conversations", object{"title": "Research test", "connection_id": account["id"]}, 200)
	id := conversation["id"].(string)
	if _, err := s.db.Exec(ctx, "INSERT INTO go_agent_runs(id,conversation_id,status) VALUES('older-research-run',$1,'succeeded')", id); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO go_agent_messages(id,conversation_id,run_id,role,content,position)
	 SELECT 'history-'||n,$1,'older-research-run',CASE WHEN n%2=1 THEN 'user' ELSE 'assistant' END,'Sample prior discussion '||n,n
	 FROM generate_series(1,20) n`, id); err != nil {
		t.Fatal(err)
	}
	conversation = client.request("POST", "/agent/conversations/"+id+"/messages", object{"content": "Find a public recording source."}, 200)
	if conversation["context_summary"] == nil {
		t.Fatalf("missing persisted summary %v", conversation["runs"])
	}
	items := conversation["messages"].([]any)
	last := remoteObject(items[len(items)-1])
	sources := remoteItems(last["sources"])
	if last["content"] != "I found the relevant recording." || len(sources) != 1 || remoteObject(sources[0])["url"] != "https://music.example.org/work?q=recording" || live.Load() != 3 {
		t.Fatalf("research answer or source capture failed: %v", last)
	}
	options, err := s.loadAgentSearch(ctx, "admin")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.agentSearchRequest(ctx, user{ID: "admin"}, options, "search", "a fourth uncharged request"); err == nil || err.Error() != "search_daily_budget_exhausted" {
		t.Fatalf("daily guard failed: %v", err)
	}
	search := remoteObject(client.request("POST", "/agent/tools/search_web", object{"query": "Synthetic recording catalog"}, 200)["result"])
	sourceID := remoteObject(remoteItems(search["sources"])[0])["id"]
	read := remoteObject(client.request("POST", "/agent/tools/read_webpage", object{"source_id": sourceID}, 200)["result"])
	if read["untrusted_content"] != true || !strings.Contains(remoteText(read["content"]), "cited local fixture") || live.Load() != 3 {
		t.Fatalf("MCP research did not reuse the account's authorized source and cached response: %v", read)
	}
	if _, err = s.db.Exec(ctx, "UPDATE go_agent_search_sources SET expires_at=now()-interval '1 second' WHERE id=$1", sourceID); err != nil {
		t.Fatal(err)
	}
	client.request("POST", "/agent/tools/read_webpage", object{"source_id": sourceID}, 404)
	client.request("DELETE", "/agent/memories/"+memoryID, nil, 200)
	conversation = client.request("GET", "/agent/conversations/"+id, nil, 200)
	if conversation["context_summary"] != nil {
		t.Fatal("memory delete did not invalidate summaries")
	}
}

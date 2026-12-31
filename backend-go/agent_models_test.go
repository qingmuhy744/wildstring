package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAgentConnectionDefaultsAndLimits(t *testing.T) {
	_, mux := readerTestServer(t)
	save := func(method, path, body string, status int) modelConnection {
		t.Helper()
		r := httptest.NewRequest(method, "/api/v1/agent/connections"+path, strings.NewReader(body))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var c modelConnection
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &c) != nil {
			t.Fatalf("%s %s returned %d %s", method, path, w.Code, w.Body)
		}
		return c
	}
	c := save("POST", "", `{"name":"Fixture","base_url":"https://example.test","model":"mock"}`, 200)
	if c.Reasoning != "auto" || c.MaxOutputTokens != 8192 {
		t.Fatalf("unexpected defaults: %+v", c.modelOptions)
	}
	path := "/" + c.ID
	save("PATCH", path, `{"version":1,"max_output_tokens":127}`, 422)
	save("PATCH", path, `{"version":1,"max_output_tokens":65537}`, 422)
	save("PATCH", path, `{"version":1,"max_output_tokens":128,"reasoning_effort":"low"}`, 200)
	c = save("PATCH", path, `{"version":2,"name":"Renamed"}`, 200)
	if c.MaxOutputTokens != 128 || c.Reasoning != "low" {
		t.Fatalf("editing reset an existing connection: %+v", c.modelOptions)
	}
	c = save("PATCH", path, `{"version":3,"max_output_tokens":65536}`, 200)
	if c.MaxOutputTokens != 65536 {
		t.Fatalf("saved token limit = %d", c.MaxOutputTokens)
	}
}

func TestGeminiThinkingBudget(t *testing.T) {
	for _, tc := range []struct {
		effort              string
		limit, budget, want int
	}{
		{"auto", 8192, -1, 8192},
		{"none", 1024, 0, 1024},
		{"low", 256, 1024, 5120},
		{"medium", 8192, 8192, 12288},
		{"high", 8192, 24576, 28672},
		{"xhigh", 65536, 24576, 65536},
	} {
		c := modelConnection{Model: "gemini-2.5-flash", modelOptions: modelOptions{
			Protocol: "gemini", Provider: "gemini", Reasoning: tc.effort, MaxOutputTokens: tc.limit,
		}}
		_, body, err := agentModelRequest(c, nil, nil, false)
		if err != nil {
			t.Fatal(err)
		}
		generation := body["generationConfig"].(object)
		config, ok := generation["thinkingConfig"].(object)
		if generation["maxOutputTokens"] != tc.want || ok != (tc.budget >= 0) || (ok && config["thinkingBudget"] != tc.budget) {
			t.Errorf("%s: unexpected generation config %v", tc.effort, generation)
		}
	}
}

// This provider is local and synthetic; no real model or credentials are used.
func mockAgentProvider(t *testing.T) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/responses" {
			if r.Header.Get("Authorization") != "Bearer synthetic-test-key" {
				http.Error(w, "wrong key", 400)
				return
			}
			var req struct {
				Input []map[string]any `json:"input"`
				Tools []any            `json:"tools"`
			}
			if json.NewDecoder(r.Body).Decode(&req) != nil {
				http.Error(w, "invalid request", 400)
				return
			}
			if len(req.Tools) > 0 {
				encoded, _ := json.Marshal(req.Tools)
				if len(req.Input) > 0 && req.Input[len(req.Input)-1]["content"] == "offline" {
					if strings.Contains(string(encoded), "web_search") {
						t.Error("native web search after opt-out")
					}
					fmt.Fprint(w, `{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Offline answer"}]}]}`)
					return
				}
				if !strings.Contains(string(encoded), "web_search") {
					http.Error(w, "missing native search", 400)
					return
				}
				fmt.Fprint(w, `{"status":"completed","output":[{"type":"function_call","call_id":"r-call","name":"search_tracks","arguments":"{\"q\":\"melody\"}"}]}`)
				return
			}
			if len(req.Input) > 0 && req.Input[len(req.Input)-1]["type"] == "function_call_output" {
				last := req.Input[len(req.Input)-1]
				text, _ := last["output"].(string)
				if last["call_id"] != "r-call" || !strings.Contains(text, "Visible Melody") || strings.Contains(text, "Hidden Melody") {
					http.Error(w, "bad tool result", 500)
					return
				}
			}
			fmt.Fprint(w, `{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Responses model reply","annotations":[{"type":"url_citation","url":"https://example.test/story?a=1","title":"Source"}]}]}]}`)
			return
		}
		if r.URL.Path == "/v1/models/mock:generateContent" || r.URL.Path == "/v1/models/mock:streamGenerateContent" {
			if r.Header.Get("x-goog-api-key") != "synthetic-test-key" || r.Header.Get("Authorization") != "" {
				http.Error(w, "wrong key", 400)
				return
			}
			var req struct {
				Contents []map[string]any `json:"contents"`
				Tools    []any            `json:"tools"`
			}
			if json.NewDecoder(r.Body).Decode(&req) != nil {
				http.Error(w, "invalid request", 400)
				return
			}
			if len(req.Tools) > 0 {
				encoded, _ := json.Marshal(req.Tools)
				if !strings.Contains(string(encoded), "googleSearch") {
					http.Error(w, "missing native search", 400)
					return
				}
				fmt.Fprint(w, `{"candidates":[{"content":{"parts":[{"functionCall":{"id":"g-call","name":"search_tracks","args":{"q":"melody"}},"thoughtSignature":"synthetic"}]}}]}`)
				return
			}
			if len(req.Contents) > 1 {
				encoded, _ := json.Marshal(req.Contents)
				text := string(encoded)
				if !strings.Contains(text, "Visible Melody") || strings.Contains(text, "Hidden Melody") || !strings.Contains(text, "thoughtSignature") || !strings.Contains(text, "g-call") {
					http.Error(w, "bad Gemini continuation", 500)
					return
				}
			}
			fmt.Fprint(w, `{"candidates":[{"content":{"parts":[{"text":"Gemini model reply"}]},"finishReason":"STOP","groundingMetadata":{"groundingChunks":[{"web":{"uri":"https://example.test/story?a=1","title":"Source"}}]}}]}`)
			return
		}
		if r.URL.Path != "/v1/chat/completions" || r.Header.Get("Authorization") != "Bearer synthetic-test-key" {
			http.Error(w, "invalid request", 400)
			return
		}
		var request struct {
			Messages []map[string]any `json:"messages"`
			Tools    []any            `json:"tools"`
		}
		if json.NewDecoder(r.Body).Decode(&request) != nil {
			http.Error(w, "invalid request", 400)
			return
		}
		if len(request.Messages) > 0 && request.Messages[len(request.Messages)-1]["content"] == "leak" {
			fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"synthetic-test-key"}}]}`)
			return
		}
		if len(request.Tools) > 0 && len(request.Messages) > 0 && request.Messages[len(request.Messages)-1]["role"] == "tool" {
			text, _ := request.Messages[len(request.Messages)-1]["content"].(string)
			var found struct {
				Items []struct {
					ID string `json:"id"`
				} `json:"items"`
			}
			if json.Unmarshal([]byte(text), &found) != nil || len(found.Items) != 1 {
				http.Error(w, "invalid search result", 500)
				return
			}
			arguments, _ := json.Marshal(object{"kind": "playlist", "title": "Synthetic playlist", "payload": object{"name": "Synthetic playlist", "track_ids": []string{found.Items[0].ID}}})
			_ = json.NewEncoder(w).Encode(object{"choices": []object{{"message": object{"role": "assistant", "content": nil, "tool_calls": []object{{"id": "call-2", "type": "function", "function": object{"name": "create_draft", "arguments": string(arguments)}}}}}}})
			return
		}
		if len(request.Tools) > 0 {
			fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-1","type":"function","function":{"name":"search_tracks","arguments":"{\"q\":\"melody\"}"}}]}}]}`)
			return
		}
		if len(request.Messages) > 1 && request.Messages[len(request.Messages)-1]["role"] == "tool" {
			content, _ := request.Messages[len(request.Messages)-1]["content"].(string)
			if !strings.Contains(content, "Visible Melody") || strings.Contains(content, "Hidden Melody") || strings.Contains(content, "visible.flac") {
				http.Error(w, "wrong tool result", 500)
				return
			}
			fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"Found Visible Melody."}}]}`)
			return
		}
		fmt.Fprint(w, `{"choices":[{"message":{"role":"assistant","content":"OK"}}]}`)
	}))
}

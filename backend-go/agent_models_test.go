package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// This provider is local and synthetic; no real model or credentials are used.
func mockAgentProvider(t *testing.T) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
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

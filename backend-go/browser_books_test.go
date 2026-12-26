package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

// Keep model calls in-process even when the browser supplies a non-fixture URL.
func setupBrowserBooks(t *testing.T, s *server) {
	t.Helper()
	s.agentTransport = browserModel{}
	if os.Getenv("WILDSTRING_TEST_API_ONLY") == "1" || os.Getenv("WILDSTRING_TEST_BOOKSHELF") == "1" {
		var count, paired int
		err := s.db.QueryRow(t.Context(), `SELECT count(*),count(*) FILTER (WHERE path<>'' AND EXISTS(SELECT 1 FROM book_audio_files f WHERE f.book_id=b.id)) FROM books b WHERE b.library_id='shelf' AND title='撒野漫游指南'`).Scan(&count, &paired)
		if err != nil || count != 1 || paired != 1 {
			t.Fatalf("expected a single dual-format guide, got %d books (%d paired): %v", count, paired, err)
		}
	}
	if os.Getenv("WILDSTRING_TEST_API_ONLY") != "1" {
		return
	}
	r := httptest.NewRequest("POST", "/api/v1/agent/connections", strings.NewReader(`{"name":"阅读测试","model":"reading-fixture","base_url":"https://fixture.invalid"}`))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("X-Wildstring-Client", "web")
	if err := s.agentSaveConnection(httptest.NewRecorder(), r, user{ID: "admin", Profile: "owner"}); err != nil {
		t.Fatal(err)
	}
}

type browserModel struct{}

func (browserModel) RoundTrip(r *http.Request) (*http.Response, error) {
	defer r.Body.Close()
	var body struct {
		Model    string
		Messages []struct{ Content any }
		Tools    []json.RawMessage
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		return nil, err
	}
	if len(body.Messages) == 0 {
		return nil, fmt.Errorf("missing messages")
	}
	prompt, _ := body.Messages[0].Content.(string)
	payload := body.Messages[len(body.Messages)-1].Content
	last, _ := payload.(string)
	if parts, ok := payload.([]any); ok && len(parts) == 2 && body.Model == "reading-fixture" {
		raw, _ := json.Marshal(parts)
		if strings.Contains(string(raw), "data:image/jpeg;base64,/9j/") {
			last = `{"selection":"PDF image received"}`
		}
	}
	var input struct {
		Question     string
		Selection    *string
		Evidence     []struct{ Text string }
		Instructions string
		Accepted     []json.RawMessage
		Books        []struct {
			ID string `json:"book_id"`
		}
	}
	_ = json.Unmarshal([]byte(last), &input)
	content := "Synthetic response"
	switch body.Model {
	case "reading-fixture":
		switch {
		case len(body.Tools) > 0:
		case input.Selection == nil:
			content = "刚刚回顾了开头的情节。 [1][2]"
		case strings.Contains(input.Question, "完全没有出现"):
			content = "还没找到相符的原文。"
		case strings.Contains(prompt, readerCard) && len(input.Evidence) > 0:
			card, _ := json.Marshal(object{"events": []object{{"text": input.Evidence[0].Text, "source": 1}}})
			content = string(card)
		case *input.Selection != "":
			content = *input.Selection
		default:
			content = "还没找到相符的原文。"
		}
	case "bookshelf-rules-fixture":
		content = "{}"
		if len(input.Books) > 0 && (input.Instructions != "" || len(input.Accepted) > 0) {
			noise := "HD"
			if len(input.Accepted) > 0 {
				noise = "典藏版"
			}
			proposal, _ := json.Marshal(object{"proposed_rules": object{"noise_words": []string{noise}}, "book_ids": []string{input.Books[0].ID}})
			content = string(proposal)
		}
	default:
		return nil, fmt.Errorf("unconfigured browser model")
	}
	w := httptest.NewRecorder()
	writeJSON(w, 200, object{"choices": []object{{"message": object{"role": "assistant", "content": content}}}})
	return w.Result(), nil
}

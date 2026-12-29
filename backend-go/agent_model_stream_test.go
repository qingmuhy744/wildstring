package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestModelStreamsAssembleToolCallsAndProtectSecrets(t *testing.T) {
	chat := `data: {"choices":[{"index":0,"delta":{"content":"Found ","tool_calls":[{"index":0,"id":"call-1","function":{"name":"search_","arguments":"{\"q\":"}}]}}]}

data: {"choices":[{"index":0,"delta":{"content":"tracks","tool_calls":[{"index":0,"function":{"name":"tracks","arguments":"\"melody\"}"}}]},"finish_reason":"tool_calls"}]}

data: [DONE]

`
	previews := []string{}
	raw, err := agentModelStream(strings.NewReader(chat), "chat_completions", "synthetic-secret", func(value string) { previews = append(previews, value) })
	if err != nil {
		t.Fatal(err)
	}
	reply, err := agentModelResponse(modelConnection{modelOptions: modelOptions{Protocol: "chat_completions"}}, raw)
	if err != nil {
		t.Fatal(err)
	}
	calls, _ := reply["tool_calls"].([]any)
	if len(calls) != 1 {
		t.Fatalf("tool call: %s", raw)
	}
	call := calls[0].(map[string]any)
	fn := call["function"].(map[string]any)
	if fn["name"] != "search_tracks" || fn["arguments"] != `{"q":"melody"}` {
		t.Fatalf("split tool call: %s", raw)
	}
	if len(previews) == 0 || previews[len(previews)-1] != "Found tracks" {
		t.Fatalf("answer preview: %v", previews)
	}
	leaked := []string{}
	secretStream := `data: {"choices":[{"delta":{"content":"prefix synthetic-"}}]}

data: {"choices":[{"delta":{"content":"secret"},"finish_reason":"stop"}]}

`
	_, err = agentModelStream(strings.NewReader(secretStream), "chat_completions", "synthetic-secret", func(value string) { leaked = append(leaked, value) })
	if err == nil || strings.Contains(strings.Join(leaked, ""), "synthetic-secret") {
		t.Fatal("stream leaked configured secret")
	}
	responses := `data: {"type":"response.output_text.delta","delta":"answer"}

data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"answer"}]}]}}

`
	raw, err = agentModelStream(strings.NewReader(responses), "responses", "", func(string) {})
	if err != nil || !json.Valid(raw) {
		t.Fatalf("responses stream: %s %v", raw, err)
	}
	gemini := `data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"search_tracks","args":{"q":"melody"}},"thoughtSignature":"keep"}]}}]}

data: {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"done"}]}}]}

`
	raw, err = agentModelStream(strings.NewReader(gemini), "gemini", "", func(string) {})
	if err != nil || !strings.Contains(string(raw), "thoughtSignature") {
		t.Fatalf("Gemini stream: %s %v", raw, err)
	}
	_, err = agentModelStream(strings.NewReader(`data: {"choices":[{"delta":{"content":"unfinished"}}]}

`), "chat_completions", "", func(string) {})
	if err == nil {
		t.Fatal("incomplete stream accepted")
	}
}

package main

import (
	"bufio"
	"encoding/json"
	"io"
	"sort"
	"strings"
	"unicode/utf8"
)

// agentModelStream consumes bounded provider SSE and reconstructs the same
// response shape as a non-streaming request. Only answer text is published.
func agentModelStream(reader io.Reader, protocol, secret string, onText func(string)) ([]byte, error) {
	scanner := bufio.NewScanner(io.LimitReader(reader, (1<<20)+1))
	scanner.Buffer(make([]byte, 4096), 65536)
	total := 0
	pending := []string{}
	text := ""
	var complete map[string]any
	var finish string
	geminiParts := []any{}
	geminiChunks := []any{}
	blocked := false
	type function struct {
		Name      string `json:"name"`
		Arguments string `json:"arguments"`
	}
	type call struct {
		ID           string         `json:"id"`
		Type         string         `json:"type"`
		Function     function       `json:"function"`
		ExtraContent map[string]any `json:"extra_content,omitempty"`
	}
	calls := map[int]*call{}
	message := object{"role": "assistant", "content": ""}
	publish := func() error {
		if secret != "" && strings.Contains(text, secret) {
			return failure(502, "ai_sensitive_response")
		}
		preview := text
		if secret != "" {
			n := len(preview) - len(secret) + 1
			if n < 0 {
				n = 0
			}
			preview = preview[:n]
			for !utf8.ValidString(preview) {
				preview = preview[:len(preview)-1]
			}
		}
		if utf8.RuneCountInString(preview) > 16000 {
			return failure(502, "ai_output_limit")
		}
		onText(preview)
		return nil
	}
	process := func(raw string) error {
		if raw == "[DONE]" {
			return nil
		}
		var event map[string]any
		if json.Unmarshal([]byte(raw), &event) != nil {
			return failure(502, "ai_response_invalid")
		}
		if event["error"] != nil || event["type"] == "error" {
			return failure(502, "ai_response_failed")
		}
		switch protocol {
		case "responses":
			switch event["type"] {
			case "response.output_text.delta":
				if delta, ok := event["delta"].(string); ok {
					text += delta
					return publish()
				}
			case "response.completed", "response.incomplete", "response.failed":
				complete, _ = event["response"].(map[string]any)
			}
		case "gemini":
			feedback, _ := event["promptFeedback"].(map[string]any)
			candidates, _ := event["candidates"].([]any)
			if len(candidates) == 0 {
				if feedback["blockReason"] != nil {
					blocked = true
				}
				return nil
			}
			candidate, _ := candidates[0].(map[string]any)
			content, _ := candidate["content"].(map[string]any)
			parts, _ := content["parts"].([]any)
			for _, value := range parts {
				part, _ := value.(map[string]any)
				geminiParts = append(geminiParts, part)
				if delta, ok := part["text"].(string); ok && part["thought"] != true {
					text += delta
					if err := publish(); err != nil {
						return err
					}
				}
			}
			grounding, _ := candidate["groundingMetadata"].(map[string]any)
			if chunks, ok := grounding["groundingChunks"].([]any); ok {
				geminiChunks = append(geminiChunks, chunks...)
			}
			if value, ok := candidate["finishReason"].(string); ok {
				finish = value
			}
		default:
			choices, _ := event["choices"].([]any)
			for _, value := range choices {
				choice, _ := value.(map[string]any)
				index, _ := choice["index"].(float64)
				if index != 0 {
					continue
				}
				delta, _ := choice["delta"].(map[string]any)
				if value, ok := delta["content"].(string); ok {
					text += value
					message["content"] = text
					if err := publish(); err != nil {
						return err
					}
				}
				if value, ok := delta["reasoning_content"].(string); ok {
					previous, _ := message["reasoning_content"].(string)
					message["reasoning_content"] = previous + value
				}
				if value, ok := delta["extra_content"].(map[string]any); ok {
					message["extra_content"] = value
				}
				parts, _ := delta["tool_calls"].([]any)
				for _, rawPart := range parts {
					part, _ := rawPart.(map[string]any)
					number, ok := part["index"].(float64)
					if !ok || number < 0 || number >= 8 || number != float64(int(number)) {
						return failure(502, "ai_tool_limit")
					}
					i := int(number)
					if calls[i] == nil {
						calls[i] = &call{Type: "function"}
					}
					item := calls[i]
					if extra, ok := part["extra_content"].(map[string]any); ok {
						item.ExtraContent = extra
					}
					if id, ok := part["id"].(string); ok && id != "" {
						item.ID = id
					}
					fn, _ := part["function"].(map[string]any)
					if name, ok := fn["name"].(string); ok {
						item.Function.Name += name
					}
					if args, ok := fn["arguments"].(string); ok {
						item.Function.Arguments += args
					}
				}
				if value, ok := choice["finish_reason"].(string); ok {
					finish = value
				}
			}
		}
		return nil
	}
	for scanner.Scan() {
		line := scanner.Text()
		total += len(line) + 1
		if total > 1<<20 {
			return nil, failure(502, "ai_response_too_large")
		}
		line = strings.TrimSuffix(line, "\r")
		if strings.HasPrefix(line, "data:") {
			pending = append(pending, strings.TrimPrefix(strings.TrimPrefix(line, "data:"), " "))
		} else if line == "" && len(pending) > 0 {
			if err := process(strings.Join(pending, "\n")); err != nil {
				return nil, err
			}
			pending = nil
		}
	}
	if scanner.Err() != nil {
		return nil, failure(502, "ai_response_invalid")
	}
	if len(pending) > 0 {
		if err := process(strings.Join(pending, "\n")); err != nil {
			return nil, err
		}
	}
	var result any
	switch protocol {
	case "responses":
		if complete == nil {
			return nil, failure(502, "ai_output_incomplete")
		}
		result = complete
	case "gemini":
		if blocked && len(geminiParts) == 0 {
			return nil, failure(502, "ai_content_filtered")
		}
		if finish == "" {
			return nil, failure(502, "ai_output_incomplete")
		}
		candidate := object{"content": object{"role": "model", "parts": geminiParts}, "finishReason": finish}
		if len(geminiChunks) > 0 {
			candidate["groundingMetadata"] = object{"groundingChunks": geminiChunks}
		}
		result = object{"candidates": []object{candidate}}
	default:
		if finish == "" {
			return nil, failure(502, "ai_output_incomplete")
		}
		if len(calls) > 0 {
			indexes := make([]int, 0, len(calls))
			for i := range calls {
				indexes = append(indexes, i)
			}
			sort.Ints(indexes)
			values := []call{}
			for _, i := range indexes {
				values = append(values, *calls[i])
			}
			message["tool_calls"] = values
		}
		result = object{"choices": []object{{"message": message, "finish_reason": finish}}}
	}
	raw, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	if secret != "" && strings.Contains(string(raw), secret) {
		return nil, failure(502, "ai_sensitive_response")
	}
	if utf8.RuneCountInString(text) > 16000 {
		return nil, failure(502, "ai_output_limit")
	}
	onText(text)
	return raw, nil
}

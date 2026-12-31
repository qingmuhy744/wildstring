package main

import (
	"encoding/json"
	"fmt"
	"net/url"
	"regexp"
	"strings"
)

var geminiModelPattern = regexp.MustCompile(`^[A-Za-z0-9._-]+$`)

func agentModelRequest(c modelConnection, messages []object, definitions []object, tools bool) (string, object, error) {
	switch c.Protocol {
	case "chat_completions":
		clean := []object{}
		for _, message := range messages {
			item := object{}
			for key, value := range message {
				if !strings.HasPrefix(key, "_") {
					item[key] = value
				}
			}
			if jpeg, ok := message["_jpeg"].(string); ok {
				item["content"] = []object{{"type": "text", "text": message["content"]}, {"type": "image_url", "image_url": object{"url": "data:image/jpeg;base64," + jpeg}}}
			}
			clean = append(clean, item)
		}
		body := object{"model": c.Model, "messages": clean, "max_tokens": c.MaxOutputTokens, "stream": false}
		if c.Provider == "openai" {
			delete(body, "max_tokens")
			body["max_completion_tokens"] = c.MaxOutputTokens
		}
		if tools {
			body["tools"] = definitions
			body["tool_choice"] = "auto"
		}
		if c.Reasoning != "auto" {
			switch c.Provider {
			case "deepseek":
				if c.Reasoning == "none" {
					body["thinking"] = object{"type": "disabled"}
				} else {
					body["thinking"] = object{"type": "enabled"}
					body["reasoning_effort"] = c.Reasoning
				}
			case "qwen":
				body["enable_thinking"] = c.Reasoning != "none"
			default:
				body["reasoning_effort"] = c.Reasoning
			}
		}
		return "/chat/completions", body, nil
	case "responses":
		input := []any{}
		for _, m := range messages {
			if prior, ok := m["_response_items"].([]any); ok {
				input = append(input, prior...)
			} else if m["role"] == "tool" {
				input = append(input, object{"type": "function_call_output", "call_id": m["tool_call_id"], "output": m["content"]})
			} else {
				content := m["content"]
				if jpeg, ok := m["_jpeg"].(string); ok {
					content = []object{{"type": "input_text", "text": content}, {"type": "input_image", "image_url": "data:image/jpeg;base64," + jpeg}}
				}
				input = append(input, object{"role": m["role"], "content": content})
			}
		}
		body := object{"model": c.Model, "input": input, "max_output_tokens": c.MaxOutputTokens, "stream": false, "store": false}
		if c.Provider == "openai" {
			body["include"] = []string{"reasoning.encrypted_content"}
		}
		if tools {
			list := []object{}
			for _, tool := range definitions {
				fn := tool["function"].(object)
				entry := object{"type": "function"}
				for k, v := range fn {
					entry[k] = v
				}
				if c.Provider == "openai" {
					entry["strict"] = false
				}
				list = append(list, entry)
			}
			if c.NativeSearch {
				list = append(list, object{"type": "web_search"})
				if c.Provider == "openai" {
					body["include"] = []string{"reasoning.encrypted_content", "web_search_call.action.sources"}
				}
			}
			body["tools"] = list
			body["tool_choice"] = "auto"
		}
		if c.Reasoning != "auto" {
			body["reasoning"] = object{"effort": c.Reasoning}
		}
		return "/responses", body, nil
	case "gemini":
		model := strings.TrimPrefix(c.Model, "models/")
		if !geminiModelPattern.MatchString(model) {
			return "", nil, failure(422, "invalid_ai_model")
		}
		contents := []object{}
		systems := []string{}
		callNames := map[string]string{}
		callIDs := map[string]bool{}
		for _, m := range messages {
			role, _ := m["role"].(string)
			text, _ := m["content"].(string)
			switch role {
			case "system":
				if text != "" {
					systems = append(systems, text)
				}
			case "assistant":
				parts, _ := m["_gemini_parts"].([]any)
				calls, _ := m["tool_calls"].([]any)
				if len(parts) == 0 {
					if text != "" {
						parts = append(parts, object{"text": text})
					}
					for _, value := range calls {
						call, _ := value.(map[string]any)
						fn, _ := call["function"].(map[string]any)
						arguments, _ := fn["arguments"].(string)
						var args any
						_ = json.Unmarshal([]byte(arguments), &args)
						parts = append(parts, object{"functionCall": object{"name": fn["name"], "args": args}})
					}
				}
				for _, value := range calls {
					call, _ := value.(map[string]any)
					fn, _ := call["function"].(map[string]any)
					id, _ := call["id"].(string)
					callNames[id], _ = fn["name"].(string)
					for _, value := range parts {
						part, _ := value.(map[string]any)
						fc, _ := part["functionCall"].(map[string]any)
						if fc != nil && fc["id"] == id {
							callIDs[id] = true
						}
					}
				}

				if len(parts) > 0 {
					contents = append(contents, object{"role": "model", "parts": parts})
				}
			case "tool":
				id, _ := m["tool_call_id"].(string)
				name := callNames[id]
				if name == "" {
					name, _ = m["name"].(string)
				}
				var response any
				if json.Unmarshal([]byte(text), &response) != nil {
					response = object{"result": text}
				}
				functionResponse := object{"name": name, "response": response}
				if callIDs[id] {
					functionResponse["id"] = id
				}
				part := object{"functionResponse": functionResponse}
				if len(contents) > 0 && contents[len(contents)-1]["role"] == "user" && contents[len(contents)-1]["tool_turn"] == true {
					parts := contents[len(contents)-1]["parts"].([]object)
					contents[len(contents)-1]["parts"] = append(parts, part)
				} else {
					contents = append(contents, object{"role": "user", "parts": []object{part}, "tool_turn": true})
				}
			default:
				parts := []object{{"text": text}}
				if jpeg, ok := m["_jpeg"].(string); ok {
					parts = append(parts, object{"inlineData": object{"mimeType": "image/jpeg", "data": jpeg}})
				}
				contents = append(contents, object{"role": "user", "parts": parts})
			}
		}
		for _, part := range contents {
			delete(part, "tool_turn")
		}
		generation := object{"maxOutputTokens": c.MaxOutputTokens}
		if c.Reasoning != "auto" {
			if strings.Contains(strings.ToLower(model), "gemini-2.5") {
				budget := map[string]int{"none": 0, "low": 1024, "medium": 8192, "high": 24576, "xhigh": 24576}
				if n, ok := budget[c.Reasoning]; ok {
					generation["thinkingConfig"] = object{"thinkingBudget": n}
					if n > 0 {
						generation["maxOutputTokens"] = max(c.MaxOutputTokens, min(65536, n+4096))
					}
				}
			} else if c.Reasoning == "none" {
				generation["thinkingConfig"] = object{"thinkingBudget": 0}
			} else {
				generation["thinkingConfig"] = object{"thinkingLevel": c.Reasoning}
			}
		}
		body := object{"contents": contents, "generationConfig": generation}
		if len(systems) > 0 {
			body["systemInstruction"] = object{"parts": []object{{"text": strings.Join(systems, "\n\n")}}}
		}
		if tools {
			decl := []object{}
			for _, tool := range definitions {
				fn := tool["function"].(object)
				decl = append(decl, object{"name": fn["name"], "description": fn["description"], "parametersJsonSchema": fn["parameters"]})
			}
			geminiTools := []object{{"functionDeclarations": decl}}
			if c.NativeSearch {
				geminiTools = append(geminiTools, object{"googleSearch": object{}})
			}
			body["tools"] = geminiTools
		}
		return "/models/" + model + ":generateContent", body, nil
	default:
		return "", nil, failure(422, "invalid_ai_protocol")
	}
}
func agentModelResponse(c modelConnection, raw []byte) (object, error) {
	switch c.Protocol {
	case "chat_completions":
		var result struct {
			Choices []struct {
				Message object `json:"message"`
				Finish  string `json:"finish_reason"`
			} `json:"choices"`
		}
		if json.Unmarshal(raw, &result) != nil || len(result.Choices) == 0 || result.Choices[0].Message == nil {
			return nil, failure(502, "ai_response_invalid")
		}
		switch result.Choices[0].Finish {
		case "length":
			return nil, failure(502, "ai_output_limit")
		case "content_filter":
			return nil, failure(502, "ai_content_filtered")
		case "aborted", "insufficient_system_resource":
			return nil, failure(502, "ai_response_failed")
		}
		return result.Choices[0].Message, nil
	case "responses":
		var response struct {
			Status     string           `json:"status"`
			Output     []map[string]any `json:"output"`
			Incomplete struct {
				Reason string `json:"reason"`
			} `json:"incomplete_details"`
		}
		if json.Unmarshal(raw, &response) != nil || response.Output == nil {
			return nil, failure(502, "ai_response_invalid")
		}
		if response.Status == "incomplete" {
			if response.Incomplete.Reason == "max_output_tokens" {
				return nil, failure(502, "ai_output_limit")
			}
			return nil, failure(502, "ai_output_incomplete")
		}
		if response.Status == "failed" || response.Status == "cancelled" || response.Status == "queued" || response.Status == "in_progress" {
			return nil, failure(502, "ai_response_failed")
		}
		texts := []string{}
		calls := []any{}
		sources := []object{}
		prior := []any{}
		for _, item := range response.Output {
			prior = append(prior, item)
			switch item["type"] {
			case "function_call":
				calls = append(calls, map[string]any{"id": item["call_id"], "type": "function", "function": map[string]any{"name": item["name"], "arguments": item["arguments"]}})
			case "web_search_call":
				action, _ := item["action"].(map[string]any)
				values, _ := action["sources"].([]any)
				for _, value := range values {
					source, _ := value.(map[string]any)
					sources = appendModelSource(sources, source)
				}
			case "message":
				parts, _ := item["content"].([]any)
				for _, value := range parts {
					part, _ := value.(map[string]any)
					if part["type"] == "output_text" {
						if text, ok := part["text"].(string); ok {
							texts = append(texts, text)
						}
						annotations, _ := part["annotations"].([]any)
						for _, value := range annotations {
							citation, _ := value.(map[string]any)
							if citation["type"] == "url_citation" {
								sources = appendModelSource(sources, citation)
							}
						}
					}
				}
			}
		}
		return object{"role": "assistant", "content": strings.Join(texts, "\n"), "tool_calls": calls, "_response_items": prior, "_sources": sources}, nil
	case "gemini":
		var response struct {
			Candidates []struct {
				Content struct {
					Parts []map[string]any `json:"parts"`
				} `json:"content"`
				Finish    string `json:"finishReason"`
				Grounding struct {
					Chunks []struct {
						Web map[string]any `json:"web"`
					} `json:"groundingChunks"`
				} `json:"groundingMetadata"`
			} `json:"candidates"`
			Feedback struct {
				Reason string `json:"blockReason"`
			} `json:"promptFeedback"`
		}
		if json.Unmarshal(raw, &response) != nil {
			return nil, failure(502, "ai_response_invalid")
		}
		if len(response.Candidates) == 0 {
			if response.Feedback.Reason != "" {
				return nil, failure(502, "ai_content_filtered")
			}
			return nil, failure(502, "ai_response_invalid")
		}
		candidate := response.Candidates[0]
		switch candidate.Finish {
		case "MAX_TOKENS":
			return nil, failure(502, "ai_output_limit")
		case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY":
			return nil, failure(502, "ai_content_filtered")
		case "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "OTHER", "LANGUAGE":
			return nil, failure(502, "ai_response_failed")
		}
		if candidate.Content.Parts == nil {
			return nil, failure(502, "ai_response_invalid")
		}
		texts := []string{}
		calls := []any{}
		parts := []any{}
		for index, part := range candidate.Content.Parts {
			parts = append(parts, part)
			if text, ok := part["text"].(string); ok && part["thought"] != true {
				texts = append(texts, text)
			}
			if fc, ok := part["functionCall"].(map[string]any); ok {
				id, _ := fc["id"].(string)
				if id == "" {
					id = fmt.Sprintf("gemini-call-%d", index)
				}
				args, _ := json.Marshal(fc["args"])
				calls = append(calls, map[string]any{"id": id, "type": "function", "function": map[string]any{"name": fc["name"], "arguments": string(args)}})
			}
		}
		sources := []object{}
		for _, chunk := range candidate.Grounding.Chunks {
			if chunk.Web != nil {
				sources = appendModelSource(sources, chunk.Web)
			}
		}
		return object{"role": "assistant", "content": strings.Join(texts, ""), "tool_calls": calls, "_gemini_parts": parts, "_sources": sources}, nil
	default:
		return nil, failure(422, "invalid_ai_protocol")
	}
}

func appendModelSource(sources []object, source map[string]any) []object {
	raw, _ := source["url"].(string)
	if raw == "" {
		raw, _ = source["uri"].(string)
	}
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Hostname() == "" || parsed.User != nil || len(raw) > 2048 {
		return sources
	}
	title, _ := source["title"].(string)
	if strings.TrimSpace(title) == "" {
		title = parsed.Hostname()
	}
	if len(title) > 500 {
		title = title[:500]
	}
	for _, existing := range sources {
		if existing["url"] == raw {
			return sources
		}
	}
	return append(sources, object{"id": tokenHash(raw)[:16], "title": title, "url": raw})
}

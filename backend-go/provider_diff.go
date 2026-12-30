package main

import (
	"encoding/json"
	"slices"
	"strings"
)

// Keep the proposed spelling separate from the comparison key. An empty key
// means there is no value to apply, even for lists of blank entries.
func providerValue(value any) (any, string) {
	switch v := value.(type) {
	case nil:
		return nil, ""
	case string:
		return strings.TrimSpace(v), normalize(v)
	case []string, []any:
		var clean []any
		var keys []string
		for _, text := range stringList(v) {
			key := normalize(text)
			if key != "" && !slices.Contains(keys, key) {
				clean = append(clean, strings.TrimSpace(text))
				keys = append(keys, key)
			}
		}
		if len(keys) == 0 {
			return nil, ""
		}
		data, _ := json.Marshal(keys)
		return clean, string(data)
	case object:
		return providerValue(map[string]any(v))
	case map[string]any:
		// External identifiers are opaque. Preserve their case and map keys.
		ids := map[string]any{}
		for name, id := range v {
			if _, key := providerValue(id); key != "" {
				ids[name] = id
			}
		}
		if len(ids) == 0 {
			return nil, ""
		}
		value = ids
	}
	data, _ := json.Marshal(value)
	if string(data) == "0" {
		return nil, ""
	}
	return value, string(data)
}

func providerDiff(current, fields map[string]any) (changed map[string]any, fill []string, keys map[string]string) {
	changed, fill, keys = map[string]any{}, []string{}, map[string]string{}
	for field, value := range agentEditableFields(fields) {
		clean, next := providerValue(value)
		if next == "" {
			continue
		}
		_, before := providerValue(current[field])
		if next == before || ((field == "release_date" || field == "original_date") && len(next) < len(before)) {
			continue
		}
		changed[field], keys[field] = clean, next
		if before == "" {
			fill = append(fill, field)
		}
	}
	slices.Sort(fill)
	return changed, fill, keys
}

func providerContentHash(provider string, keys map[string]string, cover string) string {
	// JSON orders the map keys and separates the three inputs unambiguously.
	data, _ := json.Marshal([]any{provider, keys, cover})
	return tokenHash(string(data))
}

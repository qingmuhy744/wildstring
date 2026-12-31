package main

import (
	"encoding/json"
	"net/http"
)

type extendedAgentTool func(*server, *http.Request, user, json.RawMessage) (any, error)

var extendedAgentTools = map[string]extendedAgentTool{}

func agentModelReadableTool(u user, tool object) bool {
	name, _ := tool["name"].(string)
	return tool["read_only"] == true &&
		(tool["scope"] == "personal:read" || tool["scope"] == "books:text" || tool["scope"] == "notes:read" ||
			(tool["scope"] == "library:read" && (name != "get_metadata_suggestions" || agentReviewPermission(u) == nil)) ||
			((name == "get_lyric_candidates" || name == "get_cover_candidates" || name == "list_podcast_transcripts") && agentRoleAllows(u, "library:manage")))
}

func registerExtendedAgentTool(name, scope, description string, readOnly bool, properties object, required []string, handler extendedAgentTool) {
	if properties == nil {
		properties = object{}
	}
	schema := object{"type": "object", "properties": properties, "additionalProperties": false}
	if len(required) > 0 {
		schema["required"] = required
	}
	agentTools = append(agentTools, object{"name": name, "scope": scope, "description": description, "read_only": readOnly, "input_schema": schema})
	extendedAgentTools[name] = handler
}

package main

import (
	"encoding/json"
	"net/http"
)

type extendedAgentTool func(*server, *http.Request, user, json.RawMessage) (any, error)

var extendedAgentTools = map[string]extendedAgentTool{}

func agentModelReadableTool(u user, tool object) bool {
	return tool["read_only"] == true &&
		((tool["scope"] == "library:read" && (tool["name"] != "get_metadata_suggestions" || musicEditor(u) == nil)) ||
			((tool["name"] == "get_lyric_candidates" || tool["name"] == "get_cover_candidates") && agentRoleAllows(u, "library:manage")))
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

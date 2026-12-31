package main

import (
	"net/http"
	"strings"
)

var agentSupportedScopes = []string{"library:read", "lyrics:review", "books:review", "books:text", "notes:read", "personal:read", "drafts:write", "drafts:apply", "tasks:write", "notifications:read", "personal:write", "library:manage", "diagnostics:read", "web:search", "media:upload"}

func agentRoleAllows(u user, scope string) bool {
	switch scope {
	case "library:read", "personal:read", "drafts:write", "drafts:apply", "notifications:read", "personal:write", "web:search":
		return true
	case "books:text", "notes:read":
		return true
	case "books:review":
		return u.editsBooks
	case "lyrics:review", "tasks:write":
		return u.editsMusic
	case "media:upload":
		return u.Profile == "owner" || u.editsMusic || u.editsBooks || u.editsPodcasts
	case "library:manage":
		return u.editsMusic || u.editsBooks || u.editsPodcasts
	case "diagnostics:read":
		return u.Profile == "owner"
	default:
		return false
	}
}
func parseAgentScopes(raw string) ([]string, error) {
	values := strings.Fields(raw)
	if len(values) == 0 {
		return nil, nil
	}
	allowed := map[string]bool{}
	for _, scope := range agentSupportedScopes {
		allowed[scope] = true
	}
	seen := map[string]bool{}
	result := []string{}
	for _, scope := range values {
		if !allowed[scope] {
			return nil, failure(422, "oauth_invalid_scope")
		}
		if !seen[scope] {
			result = append(result, scope)
			seen[scope] = true
		}
	}
	return result, nil
}
func containsAgentScope(scopes []string, scope string) bool {
	for _, value := range scopes {
		if value == scope {
			return true
		}
	}
	return false
}
func (s *server) agentAllowedScopes(r *http.Request, u user) ([]string, error) {
	var granted []string
	if header := r.Header.Get("Authorization"); header != "" {
		err := s.db.QueryRow(r.Context(), `SELECT scopes FROM go_agent_credentials WHERE token_hash=$1 AND revoked_at IS NULL AND expires_at>now()`, tokenHash(strings.TrimPrefix(header, "Bearer "))).Scan(&granted)
		if err != nil {
			return nil, err
		}
	} else {
		granted = agentSupportedScopes
	}
	allowed := []string{}
	for _, scope := range agentSupportedScopes {
		// Review responses include original text, including in draft previews.
		if scope == "books:review" && !containsAgentScope(granted, "books:text") ||
			scope == "lyrics:review" && !containsAgentScope(granted, "library:read") {
			continue
		}
		if containsAgentScope(granted, scope) && agentRoleAllows(u, scope) {
			allowed = append(allowed, scope)
		}
	}
	return allowed, nil
}
func (s *server) agentRequireScope(r *http.Request, u user, scope string) error {
	scopes, err := s.agentAllowedScopes(r, u)
	if err != nil {
		return err
	}
	if !containsAgentScope(scopes, scope) {
		return failure(403, "permission_required")
	}
	return nil
}
func agentToolScope(name string) string {
	for _, tool := range agentTools {
		if tool["name"] == name {
			scope, _ := tool["scope"].(string)
			return scope
		}
	}
	return ""
}

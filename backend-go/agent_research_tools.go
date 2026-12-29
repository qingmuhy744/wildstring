package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

func init() {
	const scope = "web:search"
	text := object{"type": "string"}
	registerExtendedAgentTool("get_search_settings", scope, "Read your web search availability and consent.", true, nil, nil,
		func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			if err := decodeScopedArgs(raw, &struct{}{}); err != nil {
				return nil, err
			}
			access, err := s.loadAgentAccess(r.Context(), u.ID)
			if err != nil {
				return nil, err
			}
			return object{"available": access.externalSearch, "enabled": access.SearchEnabled && access.externalSearch}, nil
		})
	registerExtendedAgentTool("search_web", scope, "Search for up to five public sources via the server.", false,
		object{"query": object{"type": "string", "minLength": 1, "maxLength": 128}}, []string{"query"}, (*server).agentExtendedWebSearch)
	registerExtendedAgentTool("read_webpage", scope, "Read an untrusted public source found by your account within the past 24 hours.", false,
		object{"source_id": text}, []string{"source_id"}, (*server).agentExtendedWebRead)
}

func (s *server) agentExtendedWebSearch(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		Query string `json:"query"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	ctx := r.Context()
	settings, err := s.authorizedAgentSearch(ctx, u.ID)
	if err != nil {
		return nil, err
	}
	state := &agentResearchState{settings: settings, sources: map[string]object{}}
	result, found, err := s.agentResearchTool(ctx, u, state, "search_web", string(raw))
	if err != nil {
		return nil, err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, "DELETE FROM go_agent_search_sources WHERE user_id=$1 AND expires_at<=now()", u.ID); err != nil {
		return nil, err
	}
	for _, source := range found {
		if _, err := tx.Exec(ctx, "INSERT INTO go_agent_search_sources VALUES($1,$2,$3,now()+interval '24 hours')", source["id"], u.ID, source); err != nil {
			return nil, err
		}
	}
	return result, tx.Commit(ctx)
}

func (s *server) agentExtendedWebRead(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		Source string `json:"source_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.Source == "" || len(args.Source) > 128 {
		return nil, failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	settings, err := s.authorizedAgentSearch(ctx, u.ID)
	if err != nil {
		return nil, err
	}
	var source object
	err = s.db.QueryRow(ctx, "SELECT value FROM go_agent_search_sources WHERE id=$1 AND user_id=$2 AND expires_at>now()", args.Source, u.ID).Scan(&source)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "web_source_not_found")
	}
	if err != nil {
		return nil, err
	}
	state := &agentResearchState{settings: settings, sources: map[string]object{args.Source: source}}
	result, _, err := s.agentResearchTool(ctx, u, state, "fetch_webpage", string(raw))
	if err != nil {
		return nil, err
	}
	result["untrusted_content"] = true
	return result, nil
}

func (s *server) authorizedAgentSearch(ctx context.Context, id string) (agentSearchConfig, error) {
	cfg, err := s.agentChatSearch(ctx, id)
	if err == nil && !cfg.Enabled {
		return cfg, failure(403, "ai_access_denied")
	}
	return cfg, err
}

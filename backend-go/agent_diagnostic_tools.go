package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"strconv"

	"github.com/jackc/pgx/v5"
)

func init() {
	const scope = "diagnostics:read"
	text := object{"type": "string"}
	limit := object{"type": "integer", "minimum": 1, "maximum": 100}
	registerExtendedAgentTool("get_system_status", scope, "Read the server version, PostgreSQL and diagnostics status.", true, nil, nil,
		func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			if err := decodeScopedArgs(raw, &struct{}{}); err != nil {
				return nil, err
			}
			return agentCallHandler(r, u, s.diagnosticStatus, "/api/v1/manage/diagnostics/status", "", nil, nil)
		})
	registerExtendedAgentTool("search_log_events", scope, "Read filtered structured diagnostic events.", true,
		object{"limit": limit, "cursor": text, "trace_id": text, "level": text, "event": text, "task_id": text}, nil,
		func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			var args struct {
				Limit  int    `json:"limit"`
				Cursor string `json:"cursor"`
				Trace  string `json:"trace_id"`
				Level  string `json:"level"`
				Event  string `json:"event"`
				Task   string `json:"task_id"`
			}
			if err := decodeScopedArgs(raw, &args); err != nil {
				return nil, err
			}
			query := url.Values{"cursor": {args.Cursor}, "trace_id": {args.Trace}, "level": {args.Level}, "event": {args.Event}, "task_id": {args.Task}}
			return s.agentDiagnosticEvents(r, u, query, args.Limit)
		})
	registerExtendedAgentTool("get_operation_trace", scope, "Read diagnostic events for one operation trace.", true,
		object{"limit": limit, "trace_id": text}, []string{"trace_id"},
		func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			var args struct {
				Limit int    `json:"limit"`
				Trace string `json:"trace_id"`
			}
			if err := decodeScopedArgs(raw, &args); err != nil {
				return nil, err
			}
			if args.Trace == "" {
				return nil, failure(422, "agent_invalid_input")
			}
			return s.agentDiagnosticEvents(r, u, url.Values{"trace_id": {args.Trace}}, args.Limit)
		})
	registerExtendedAgentTool("get_task_diagnostics", scope, "Read task status and its related diagnostic events.", true,
		object{"limit": limit, "task_id": text}, []string{"task_id"}, (*server).agentExtendedTaskDiagnostics)
	registerExtendedAgentTool("test_external_services", scope, "Check fixed external providers using the saved proxy settings.", false, nil, nil,
		func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
			if err := decodeScopedArgs(raw, &struct{}{}); err != nil {
				return nil, err
			}
			settings, _, _, err := s.loadProviders(r.Context(), s.db, false)
			if err != nil {
				return nil, err
			}
			body, _ := json.Marshal(object{"proxy_mode": settings.ProxyMode})
			return agentCallHandler(r, u, s.providerNetworkTest, "/api/v1/manage/providers/network-test", string(body), nil, nil)
		})
}

var agentDiagnosticKey = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,100}$`)

func (s *server) agentDiagnosticEvents(r *http.Request, u user, q url.Values, limit int) (any, error) {
	for _, values := range q {
		if values[0] != "" && !agentDiagnosticKey.MatchString(values[0]) {
			return nil, failure(422, "agent_invalid_input")
		}
	}
	if limit != 0 {
		q.Set("limit", strconv.Itoa(limit))
	}
	return agentCallHandler(r, u, s.diagnosticEvents, "/api/v1/manage/diagnostics/events", "", nil, q)
}

func (s *server) agentExtendedTaskDiagnostics(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		ID    string `json:"task_id"`
		Limit int    `json:"limit"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if !agentDiagnosticKey.MatchString(args.ID) {
		return nil, failure(422, "agent_invalid_input")
	}
	var task json.RawMessage
	err := s.db.QueryRow(r.Context(), `SELECT doc FROM (
 SELECT `+agentTaskJSON+` doc,1 priority FROM go_agent_tasks WHERE id=$3 AND `+visibleAgentTask+`
 UNION ALL SELECT jsonb_build_object('id',id,'kind',kind,'status',status,'created_at',created_at,'started_at',started_at,'finished_at',finished_at),2
 FROM music_jobs WHERE id=$3 AND ($4='' OR library_id=$4) AND EXISTS(SELECT FROM libraries l WHERE l.id=music_jobs.library_id AND `+allowedLibrary+` AND `+canManageMusic+`)
 UNION ALL SELECT jsonb_build_object('id',j.id,'kind','metadata_source_query','track_id',j.track_id,'status',j.status,'attempts',j.attempts,'created_at',j.created_at,'updated_at',j.updated_at),3
 FROM music_provider_jobs j JOIN tracks t ON t.id=j.track_id WHERE j.id=$3 AND ($4='' OR t.library_id=$4) AND EXISTS(SELECT FROM libraries l WHERE l.id=t.library_id AND `+allowedLibrary+` AND `+canEditMusic+`)
 ) items ORDER BY priority LIMIT 1`, u.ID, u.Profile, args.ID, selectedLibrary(r)).Scan(&task)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "agent_task_not_found")
	}
	if err != nil {
		return nil, err
	}
	events, err := s.agentDiagnosticEvents(r, u, url.Values{"task_id": {args.ID}}, args.Limit)
	if err != nil {
		return nil, err
	}
	return object{"task": task, "diagnostics": events}, nil
}

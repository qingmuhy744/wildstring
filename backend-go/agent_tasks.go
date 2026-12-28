package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"

	"github.com/jackc/pgx/v5"
)

const agentTaskSchema = `
CREATE TABLE IF NOT EXISTS go_agent_tasks (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE, library_id text NOT NULL,
 schedule_id text, status text NOT NULL DEFAULT 'queued', stage text NOT NULL DEFAULT 'queued',
 parameters jsonb NOT NULL, track_ids text[] NOT NULL, checkpoint integer NOT NULL DEFAULT 0,
 counts jsonb NOT NULL DEFAULT '{}', results jsonb NOT NULL DEFAULT '[]', analyses jsonb NOT NULL DEFAULT '[]',
 error_code text, version integer NOT NULL DEFAULT 1, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS go_agent_tasks_user ON go_agent_tasks(user_id,created_at DESC);
CREATE TABLE IF NOT EXISTS go_agent_task_results (task_id text NOT NULL REFERENCES go_agent_tasks ON DELETE CASCADE,position integer NOT NULL,result jsonb NOT NULL,PRIMARY KEY(task_id,position));
CREATE UNIQUE INDEX IF NOT EXISTS go_agent_schedule_one_active ON go_agent_tasks(schedule_id) WHERE schedule_id IS NOT NULL AND status IN ('queued','running','cancel_requested');
CREATE TABLE IF NOT EXISTS go_agent_schedules (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE, library_id text NOT NULL,
 name text NOT NULL, enabled boolean NOT NULL DEFAULT false, interval_hours integer NOT NULL, timezone text NOT NULL,
 parameters jsonb NOT NULL, next_run_at timestamptz, version integer NOT NULL DEFAULT 1,
 created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
`

type agentInspection struct {
	Scope        string   `json:"scope"`
	TrackIDs     []string `json:"track_ids"`
	MaxTracks    int      `json:"max_tracks"`
	MaxCalls     int      `json:"max_calls"`
	ConnectionID *string  `json:"connection_id"`
	UseAI        bool     `json:"use_ai"`
	Rules        []string `json:"rules"`
	manualAI     bool
}

func (s *server) registerAgentTasks(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/tasks", s.protected(s.agentTasks))
	mux.HandleFunc("POST /api/v1/agent/tasks", s.protected(s.agentSubmitTask))
	mux.HandleFunc("GET /api/v1/agent/tasks/{task}", s.protected(s.agentGetTask))
	mux.HandleFunc("POST /api/v1/agent/tasks/{task}/cancel", s.protected(s.agentCancelTask))
	mux.HandleFunc("POST /api/v1/agent/tasks/{task}/resume", s.protected(s.agentResumeTask))
	mux.HandleFunc("GET /api/v1/agent/schedules", s.protected(s.agentSchedules))
	mux.HandleFunc("POST /api/v1/agent/schedules", s.protected(s.agentSaveSchedule))
	mux.HandleFunc("PATCH /api/v1/agent/schedules/{schedule}", s.protected(s.agentSaveSchedule))
	mux.HandleFunc("DELETE /api/v1/agent/schedules/{schedule}", s.protected(s.agentDeleteSchedule))
}
func agentTaskPermission(u user) error {
	if u.Profile == "listener" {
		return failure(403, "permission_required")
	}
	return nil
}
func validateAgentInspection(p *agentInspection) error {
	if p.Scope == "" {
		p.Scope = "recent"
	}
	if p.MaxTracks == 0 {
		p.MaxTracks = 500
	}
	if p.Scope != "recent" && p.Scope != "library" || p.MaxTracks < 1 || p.MaxTracks > 5000 || p.MaxCalls < 0 || p.MaxCalls > 100 || len(p.TrackIDs) > 5000 || (len(p.TrackIDs) > 0 && len(p.TrackIDs) > p.MaxTracks) || len(p.Rules) > 30 {
		return failure(422, "agent_invalid_input")
	}
	if p.UseAI && (p.ConnectionID == nil || *p.ConnectionID == "" || p.MaxCalls < 1) {
		return failure(422, "ai_connection_required")
	}
	seen := map[string]bool{}
	for _, id := range p.TrackIDs {
		if id == "" || len(id) > 128 || seen[id] {
			return failure(422, "agent_invalid_input")
		}
		seen[id] = true
	}
	for _, rule := range p.Rules {
		if _, ok := agentInspectionRules[rule]; !ok {
			return failure(422, "agent_invalid_input")
		}
	}
	return nil
}

type agentQueryer interface {
	queryable
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

func agentTaskLibrary(ctx context.Context, db agentQueryer, u user, selected string) (string, error) {
	rows, err := db.Query(ctx, `SELECT l.id FROM libraries l WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3) ORDER BY l.id LIMIT 2`, u.ID, u.Profile, selected)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	ids := []string{}
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			return "", err
		}
		ids = append(ids, id)
	}
	if err = rows.Err(); err != nil {
		return "", err
	}
	if len(ids) == 0 {
		return "", failure(409, "music_library_required")
	}
	if len(ids) > 1 {
		return "", failure(422, "library_selection_required")
	}
	return ids[0], nil
}
func agentTaskSnapshot(ctx context.Context, db agentQueryer, u user, library string, p agentInspection) ([]string, error) {
	args := []any{u.ID, u.Profile, library}
	limit := p.MaxTracks
	if p.Scope == "library" && len(p.TrackIDs) == 0 {
		limit = 0
	}
	rows, err := db.Query(ctx, `WITH visible AS (`+visibleTracks+`) SELECT id FROM visible WHERE metadata->>'status'='available' AND ($4::boolean=false OR id=ANY($5::text[])) ORDER BY CASE WHEN $6='recent' THEN metadata->>'added_at' END DESC NULLS LAST,sort_key COLLATE "C",id LIMIT NULLIF($7,0)`, append(args, len(p.TrackIDs) > 0, p.TrackIDs, p.Scope, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	ids := []string{}
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	if len(p.TrackIDs) > 0 && len(ids) != len(p.TrackIDs) {
		return nil, failure(404, "track_not_found")
	}
	return ids, nil
}
func agentCheckTaskConnection(ctx context.Context, db queryable, u user, p agentInspection, background bool) error {
	if !p.UseAI {
		return nil
	}
	var enabled, allowed bool
	err := db.QueryRow(ctx, `SELECT c.enabled,c.background_allowed FROM go_agent_connections c JOIN users owner ON owner.id=c.user_id WHERE c.id=$1 AND owner.enabled AND (c.user_id=$2 OR (c.scope='instance' AND c.shared AND owner.profile='owner'))`, *p.ConnectionID, u.ID).Scan(&enabled, &allowed)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "ai_connection_not_found")
	}
	if err != nil {
		return err
	}
	if !enabled {
		return failure(403, "ai_connection_disabled")
	}
	if background && !allowed {
		return failure(403, "background_authorization_required")
	}
	return nil
}
func agentInsertTask(ctx context.Context, tx pgx.Tx, u user, library string, p agentInspection, schedule *string) (string, error) {
	if err := agentTaskPermission(u); err != nil {
		return "", err
	}
	if err := validateAgentInspection(&p); err != nil {
		return "", err
	}
	if err := agentCheckTaskConnection(ctx, tx, u, p, !p.manualAI); err != nil {
		return "", err
	}
	ids, err := agentTaskSnapshot(ctx, tx, u, library, p)
	if err != nil {
		return "", err
	}
	id, err := agentID()
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(p)
	if err != nil {
		return "", err
	}
	counts, _ := json.Marshal(object{"processed": 0, "total": len(ids), "issues": 0, "failed": 0, "skipped": 0, "calls": 0})
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_tasks(id,user_id,library_id,schedule_id,parameters,track_ids,counts)
		VALUES($1,$2,$3,$4,$5::jsonb || jsonb_build_object('_manual_ai_authorized',$8::boolean,
			'_connection_version',(SELECT version FROM go_agent_connections WHERE id=$9)),$6,$7)`,
		id, u.ID, library, schedule, raw, ids, counts, p.manualAI, p.ConnectionID)
	return id, err
}
func (s *server) agentSubmitTask(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	p := agentInspection{Scope: "recent", MaxTracks: 500}
	if err := readJSON(w, r, &p); err != nil {
		return err
	}
	p.manualAI = p.UseAI && r.Pattern == "POST /api/v1/agent/tasks"
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	selected := selectedLibrary(r)
	if selected == "" && r.Pattern == "POST /api/v1/agent/tasks" {
		err = tx.QueryRow(ctx, `SELECT l.id FROM libraries l WHERE `+allowedLibrary+` ORDER BY l.created_at,l.name,l.id LIMIT 1`, u.ID, u.Profile).Scan(&selected)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(403, "library_access_required")
		}
		if err != nil {
			return err
		}
	}
	library, err := agentTaskLibrary(ctx, tx, u, selected)
	if err != nil {
		return err
	}
	id, err := agentInsertTask(ctx, tx, u, library, p, nil)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	go s.agentProcessTask(context.Background(), id)
	return s.agentTaskResponse(w, r, u, id)
}

const agentTaskJSON = `jsonb_build_object('id',id,'status',status,'stage',stage,'checkpoint',checkpoint,'counts',counts,
	'parameters',parameters-ARRAY['_manual_ai_authorized','_connection_version','metadata_versions','track_ids'],
	'error_code',error_code,'created_at',created_at,'updated_at',updated_at,'trace_id',id,'version',version,'analyses',analyses)`

const visibleAgentTask = `user_id=$1 AND EXISTS (SELECT 1 FROM libraries l WHERE l.id=go_agent_tasks.library_id AND ` + allowedLibrary + `)`

func (s *server) agentTasks(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_agent_tasks WHERE `+visibleAgentTask+`),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $3 OFFSET $4) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(`+agentTaskJSON+` ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, u.Profile, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentGetTask(w http.ResponseWriter, r *http.Request, u user) error {
	return s.agentTaskResponse(w, r, u, r.PathValue("task"))
}
func (s *server) agentTaskResponse(w http.ResponseWriter, r *http.Request, u user, id string) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	var doc json.RawMessage
	err := s.db.QueryRow(r.Context(), `SELECT `+agentTaskJSON+` FROM go_agent_tasks WHERE id=$3 AND `+visibleAgentTask, u.ID, u.Profile, id).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "agent_task_not_found")
	}
	if err != nil {
		return err
	}
	var result object
	if err = json.Unmarshal(doc, &result); err != nil {
		return err
	}
	issue := r.URL.Query().Get("issue")
	only := r.URL.Query().Get("only_issues") == "true"
	offset, limit := 0, 0
	if raw := r.URL.Query().Get("result_offset"); raw != "" {
		var parseErr error
		offset, parseErr = strconv.Atoi(raw)
		if parseErr != nil || offset < 0 {
			return failure(422, "invalid_pagination")
		}
		limit = 20
		if value := r.URL.Query().Get("limit"); value != "" {
			limit, parseErr = strconv.Atoi(value)
			if parseErr != nil || limit < 1 || limit > 100 {
				return failure(422, "invalid_pagination")
			}
		}
	}
	var total int
	var records []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_agent_task_results WHERE task_id=$1 AND ($2='' OR result->'issues' ? $2) AND (NOT $3 OR jsonb_array_length(result->'issues')>0)),listed AS (SELECT * FROM matched ORDER BY position LIMIT NULLIF($4,0) OFFSET $5) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(result ORDER BY position),'[]'::jsonb) FROM listed`, id, issue, only, limit, offset).Scan(&total, &records)
	if err != nil {
		return err
	}
	result["results"] = records
	if limit > 0 {
		result["result_total"] = total
	}
	if r.URL.Query().Get("group_by_issue") == "true" {
		rows, err := s.db.Query(r.Context(), `SELECT code,count(*) FROM go_agent_task_results tr CROSS JOIN LATERAL jsonb_array_elements_text(tr.result->'issues') code WHERE tr.task_id=$1 GROUP BY code ORDER BY count(*) DESC,code`, id)
		if err != nil {
			return err
		}
		groups := []object{}
		for rows.Next() {
			var code string
			var count int
			if err = rows.Scan(&code, &count); err != nil {
				rows.Close()
				return err
			}
			groups = append(groups, object{"code": code, "count": count})
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return err
		}
		result["issue_groups"] = groups
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) agentCancelTask(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_tasks SET status=CASE WHEN status='queued' THEN 'cancelled' ELSE 'cancel_requested' END,updated_at=now(),version=version+1 WHERE id=$3 AND `+visibleAgentTask+` AND status IN ('queued','running')`, u.ID, u.Profile, r.PathValue("task"))
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "agent_task_not_cancellable")
	}
	return s.agentGetTask(w, r, u)
}
func (s *server) agentResumeTask(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("task")
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_tasks SET status='queued',stage='queued',error_code=NULL,updated_at=now(),version=version+1,
		parameters=CASE WHEN $4 THEN parameters ELSE parameters-'_manual_ai_authorized' END
		WHERE id=$3 AND `+visibleAgentTask+` AND status IN ('interrupted','paused_authorization','paused_budget','cancelled','failed')`,
		u.ID, u.Profile, id, r.Pattern == "POST /api/v1/agent/tasks/{task}/resume")
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "agent_task_not_resumable")
	}
	go s.agentProcessTask(context.Background(), id)
	return s.agentTaskResponse(w, r, u, id)
}
func (s *server) recoverAgentTasks(ctx context.Context) error {
	_, err := s.db.Exec(ctx, `UPDATE go_agent_tasks SET status='interrupted',error_code='agent_task_interrupted',updated_at=now(),version=version+1 WHERE status IN ('queued','running','cancel_requested')`)
	return err
}

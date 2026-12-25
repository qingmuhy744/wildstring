package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const agentModelSchema = `
CREATE TABLE IF NOT EXISTS go_agent_connections (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 name text NOT NULL, base_url text NOT NULL, model text NOT NULL, secret_ref text,
 timeout integer NOT NULL, daily_call_budget integer NOT NULL, enabled boolean NOT NULL,
 options jsonb NOT NULL, version integer NOT NULL DEFAULT 1, created_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE go_agent_connections ADD COLUMN IF NOT EXISTS scope text NOT NULL DEFAULT 'personal';
ALTER TABLE go_agent_connections ADD COLUMN IF NOT EXISTS shared boolean NOT NULL DEFAULT false;
ALTER TABLE go_agent_connections ADD COLUMN IF NOT EXISTS background_allowed boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS go_agent_connection_usage (
 connection_id text NOT NULL REFERENCES go_agent_connections ON DELETE CASCADE,
 day date NOT NULL, calls integer NOT NULL DEFAULT 0, PRIMARY KEY(connection_id,day));
CREATE TABLE IF NOT EXISTS go_agent_endpoint_policy (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton), allowed_hosts text[] NOT NULL DEFAULT '{}', allow_private boolean NOT NULL DEFAULT false);
INSERT INTO go_agent_endpoint_policy(singleton) VALUES(true) ON CONFLICT DO NOTHING;
ALTER TABLE go_agent_conversations ADD COLUMN IF NOT EXISTS connection_id text;
ALTER TABLE go_agent_runs ADD COLUMN IF NOT EXISTS status text NOT NULL DEFAULT 'local_fallback';
ALTER TABLE go_agent_runs ADD COLUMN IF NOT EXISTS connection_id text;
ALTER TABLE go_agent_runs ADD COLUMN IF NOT EXISTS error_code text;
ALTER TABLE go_agent_messages ADD COLUMN IF NOT EXISTS sources jsonb NOT NULL DEFAULT '[]';
`

type modelConnection struct {
	ID                string    `json:"id"`
	Name              string    `json:"name"`
	Scope             string    `json:"scope"`
	BaseURL           string    `json:"base_url"`
	Model             string    `json:"model"`
	APIKey            *string   `json:"api_key,omitempty"`
	ClearAPIKey       bool      `json:"clear_api_key"`
	Timeout           int       `json:"timeout"`
	Shared            bool      `json:"shared"`
	BackgroundAllowed bool      `json:"background_allowed"`
	DailyBudget       int       `json:"daily_call_budget"`
	Enabled           bool      `json:"enabled"`
	Version           int       `json:"version"`
	Protocol          string    `json:"protocol"`
	Provider          string    `json:"provider"`
	Reasoning         string    `json:"reasoning_effort"`
	MaxOutputTokens   int       `json:"max_output_tokens"`
	NativeSearch      bool      `json:"native_search"`
	StreamOutput      bool      `json:"stream_output"`
	SecretRef         *string   `json:"-"`
	CreatedAt         time.Time `json:"created_at"`
	HasAPIKey         bool      `json:"has_api_key"`
	Capabilities      any       `json:"capabilities"`
	Owner             string    `json:"-"`
	ReadOnly          bool      `json:"read_only"`
}

func (s *server) registerAgentModels(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/agent/connections", s.protected(s.agentSaveConnection))
	mux.HandleFunc("PATCH /api/v1/agent/connections/{connection}", s.protected(s.agentSaveConnection))
	mux.HandleFunc("DELETE /api/v1/agent/connections/{connection}", s.protected(s.agentDeleteConnection))
	mux.HandleFunc("POST /api/v1/agent/connections/{connection}/test", s.protected(s.agentTestConnection))
	mux.HandleFunc("GET /api/v1/agent/endpoint-policy", s.protected(s.agentGetPolicy))
	mux.HandleFunc("PUT /api/v1/agent/endpoint-policy", s.protected(s.agentPutPolicy))
}
func (s *server) agentGetPolicy(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "permission_denied")
	}
	var hosts []string
	var allow bool
	if err := s.db.QueryRow(r.Context(), `SELECT allowed_hosts,allow_private FROM go_agent_endpoint_policy`).Scan(&hosts, &allow); err != nil {
		return err
	}
	writeJSON(w, 200, object{"allowed_hosts": hosts, "allow_private": allow})
	return nil
}
func (s *server) agentPutPolicy(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "permission_denied")
	}
	var body struct {
		AllowedHosts []string `json:"allowed_hosts"`
		AllowPrivate bool     `json:"allow_private"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.AllowedHosts == nil {
		body.AllowedHosts = []string{}
	}
	if len(body.AllowedHosts) > 100 {
		return failure(422, "invalid_ai_endpoint")
	}
	for i, host := range body.AllowedHosts {
		host = strings.ToLower(strings.TrimSpace(host))
		if host == "" || strings.ContainsAny(host, " /?#@") {
			return failure(422, "invalid_ai_endpoint")
		}
		body.AllowedHosts[i] = host
	}
	if _, err := s.db.Exec(r.Context(), `UPDATE go_agent_endpoint_policy SET allowed_hosts=$1,allow_private=$2`, body.AllowedHosts, body.AllowPrivate); err != nil {
		return err
	}
	return s.agentGetPolicy(w, r, u)
}
func (s *server) agentEndpoint(ctx context.Context, u user, raw string) (*url.URL, bool, error) {
	endpoint, err := url.Parse(raw)
	if err != nil || (endpoint.Scheme != "http" && endpoint.Scheme != "https") || endpoint.Hostname() == "" || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" || strings.ContainsAny(raw, " \r\n\t") {
		return nil, false, failure(422, "invalid_ai_endpoint")
	}
	if u.Profile == "owner" {
		return endpoint, true, nil
	}
	var hosts []string
	var allow bool
	if err = s.db.QueryRow(ctx, `SELECT allowed_hosts,allow_private FROM go_agent_endpoint_policy`).Scan(&hosts, &allow); err != nil {
		return nil, false, err
	}
	for _, host := range hosts {
		if strings.EqualFold(host, endpoint.Hostname()) {
			return endpoint, allow, nil
		}
	}
	return nil, false, failure(403, "ai_endpoint_not_allowed")
}
func agentSecretsDir() string {
	if path := os.Getenv("WILDSTRING_GO_AGENT_SECRETS_DIR"); path != "" {
		return path
	}
	return filepath.Join(goMediaDir(os.Getenv("WILDSTRING_DATA_DIR")), ".agent-secrets")
}
func agentStoreSecret(value string) (string, error) {
	if err := os.MkdirAll(agentSecretsDir(), 0700); err != nil {
		return "", err
	}
	id, err := agentID()
	if err != nil {
		return "", err
	}
	file, err := os.OpenFile(filepath.Join(agentSecretsDir(), id), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return "", err
	}
	if _, err = file.WriteString(value); err != nil {
		file.Close()
		os.Remove(filepath.Join(agentSecretsDir(), id))
		return "", err
	}
	if err = file.Close(); err != nil {
		os.Remove(filepath.Join(agentSecretsDir(), id))
		return "", err
	}
	return id, nil
}
func agentDeleteSecret(ref *string) {
	if ref != nil {
		_ = os.Remove(filepath.Join(agentSecretsDir(), *ref))
	}
}
func (s *server) agentConnection(ctx context.Context, u user, id string) (modelConnection, error) {
	var c modelConnection
	var options []byte
	err := s.db.QueryRow(ctx, `SELECT c.id,c.user_id,c.name,c.scope,c.shared,c.background_allowed,c.base_url,c.model,c.secret_ref,c.timeout,c.daily_call_budget,c.enabled,c.options,c.version,c.created_at
 FROM go_agent_connections c JOIN users owner ON owner.id=c.user_id WHERE c.id=$1 AND owner.enabled AND (c.user_id=$2 OR (c.scope='instance' AND c.shared AND owner.profile='owner'))`, id, u.ID).Scan(&c.ID, &c.Owner, &c.Name, &c.Scope, &c.Shared, &c.BackgroundAllowed, &c.BaseURL, &c.Model, &c.SecretRef, &c.Timeout, &c.DailyBudget, &c.Enabled, &options, &c.Version, &c.CreatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, failure(404, "ai_connection_not_found")
	}
	if err != nil {
		return c, err
	}
	if err = json.Unmarshal(options, &c); err != nil {
		return c, err
	}
	c.ReadOnly = c.Owner != u.ID
	c.HasAPIKey = c.SecretRef != nil
	c.Capabilities = nil
	return c, nil
}
func (s *server) agentConnections(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var ids []string
	var total int
	err = s.db.QueryRow(r.Context(), `WITH visible AS (SELECT c.id,c.created_at FROM go_agent_connections c JOIN users owner ON owner.id=c.user_id WHERE owner.enabled AND (c.user_id=$1 OR (c.scope='instance' AND c.shared AND owner.profile='owner'))),
 listed AS (SELECT * FROM visible ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3)
 SELECT (SELECT count(*) FROM visible),coalesce(array_agg(id ORDER BY created_at DESC,id DESC),'{}') FROM listed`, u.ID, limit, offset).Scan(&total, &ids)
	if err != nil {
		return err
	}
	items := []modelConnection{}
	for _, id := range ids {
		c, err := s.agentConnection(r.Context(), u, id)
		if err != nil {
			return err
		}
		items = append(items, c)
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentSaveConnection(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("connection")
	c := modelConnection{Scope: "personal", Timeout: 90, DailyBudget: 100, Enabled: true, Protocol: "chat_completions", Provider: "generic", Reasoning: "low", MaxOutputTokens: 8192, StreamOutput: true}
	var old modelConnection
	var err error
	if id != "" {
		old, err = s.agentConnection(r.Context(), u, id)
		if err != nil {
			return err
		}
		if old.Owner != u.ID {
			return failure(403, "permission_denied")
		}
		c = old
	}
	var raw json.RawMessage
	if err = readJSON(w, r, &raw); err != nil {
		return err
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return failure(422, "invalid_request")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&c) != nil {
		return failure(422, "invalid_request")
	}
	if id != "" {
		if _, ok := fields["version"]; !ok || c.Version != old.Version {
			return failure(409, "ai_connection_version_conflict")
		}
	} else {
		id, err = agentID()
		if err != nil {
			return err
		}
	}

	c.Name = strings.TrimSpace(c.Name)
	c.Model = strings.TrimSpace(c.Model)
	c.BaseURL = strings.TrimRight(c.BaseURL, "/")
	if c.Name == "" || utf8.RuneCountInString(c.Name) > 100 || c.Model == "" || utf8.RuneCountInString(c.Model) > 200 || len(c.BaseURL) > 2048 || c.Timeout < 1 || c.Timeout > 120 || c.DailyBudget < 0 || c.DailyBudget > 10000 || c.MaxOutputTokens < 128 || c.MaxOutputTokens > 32768 {
		return failure(422, "agent_invalid_input")
	}
	if (c.Scope != "personal" && c.Scope != "instance") || (c.Shared && c.Scope != "instance") {
		return failure(422, "agent_invalid_input")
	}
	if (c.Scope == "instance" || c.Shared) && u.Profile != "owner" {
		return failure(403, "permission_denied")
	}
	if c.Protocol != "chat_completions" && c.Protocol != "responses" && c.Protocol != "gemini" {
		return failure(422, "invalid_ai_protocol")
	}
	switch c.Provider {
	case "generic", "openai", "deepseek", "qwen", "gemini":
	default:
		return failure(422, "invalid_ai_provider")
	}
	switch c.Reasoning {
	case "auto", "none", "low", "medium", "high", "max", "xhigh":
	default:
		return failure(422, "invalid_ai_reasoning")
	}
	if c.Protocol == "gemini" && (c.Provider != "gemini" || !geminiModelPattern.MatchString(strings.TrimPrefix(c.Model, "models/"))) {
		return failure(422, "invalid_protocol_provider")
	}
	if c.NativeSearch && !((c.Protocol == "responses" && (c.Provider == "openai" || c.Provider == "deepseek" || c.Provider == "qwen")) || (c.Protocol == "gemini" && c.Provider == "gemini")) {
		return failure(422, "native_search_not_supported")
	}
	if c.Provider == "deepseek" && c.Reasoning != "auto" && c.Reasoning != "none" && c.Reasoning != "low" && c.Reasoning != "high" && c.Reasoning != "max" {
		return failure(422, "reasoning_effort_not_supported")
	}
	if c.Provider == "gemini" && c.Reasoning == "max" {
		return failure(422, "reasoning_effort_not_supported")
	}
	if c.APIKey != nil {
		if len(*c.APIKey) > 4096 {
			return failure(422, "invalid_api_key")
		}
		for _, ch := range *c.APIKey {
			if ch < 32 || ch > 126 {
				return failure(422, "invalid_api_key")
			}
		}
	}
	if _, _, err := s.agentEndpoint(r.Context(), u, c.BaseURL); err != nil {
		return err
	}
	ref := old.SecretRef
	if c.ClearAPIKey {
		ref = nil
	} else if c.APIKey != nil && *c.APIKey != "" {
		newRef, err := agentStoreSecret(*c.APIKey)
		if err != nil {
			return failure(503, "agent_secret_unavailable")
		}
		ref = &newRef
	}
	options, err := json.Marshal(object{"protocol": c.Protocol, "provider": c.Provider, "reasoning_effort": c.Reasoning, "max_output_tokens": c.MaxOutputTokens, "native_search": c.NativeSearch, "stream_output": c.StreamOutput})
	if err != nil {
		return err
	}
	if r.Method == http.MethodPost {
		_, err = s.db.Exec(r.Context(), `INSERT INTO go_agent_connections(id,user_id,name,base_url,model,secret_ref,timeout,daily_call_budget,enabled,options,scope,shared,background_allowed) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)`, id, u.ID, c.Name, c.BaseURL, c.Model, ref, c.Timeout, c.DailyBudget, c.Enabled, options, c.Scope, c.Shared, c.BackgroundAllowed)
	} else {
		result, updateErr := s.db.Exec(r.Context(), `UPDATE go_agent_connections SET name=$1,base_url=$2,model=$3,secret_ref=$4,timeout=$5,daily_call_budget=$6,enabled=$7,options=$8,scope=$12,shared=$13,background_allowed=$14,version=version+1 WHERE id=$9 AND user_id=$10 AND version=$11`, c.Name, c.BaseURL, c.Model, ref, c.Timeout, c.DailyBudget, c.Enabled, options, id, u.ID, c.Version, c.Scope, c.Shared, c.BackgroundAllowed)
		err = updateErr
		if err == nil && result.RowsAffected() == 0 {
			err = failure(409, "ai_connection_version_conflict")
		}
	}
	if err != nil {
		if ref != nil && (old.SecretRef == nil || *ref != *old.SecretRef) {
			agentDeleteSecret(ref)
		}
		return err
	}
	if old.SecretRef != nil && (ref == nil || *ref != *old.SecretRef) {
		agentDeleteSecret(old.SecretRef)
	}
	saved, err := s.agentConnection(r.Context(), u, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, saved)
	return nil
}
func (s *server) agentDeleteConnection(w http.ResponseWriter, r *http.Request, u user) error {
	c, err := s.agentConnection(r.Context(), u, r.PathValue("connection"))
	if err != nil {
		return err
	}
	if c.Owner != u.ID {
		return failure(403, "permission_denied")
	}
	_, err = s.db.Exec(r.Context(), `DELETE FROM go_agent_connections WHERE id=$1 AND user_id=$2`, c.ID, u.ID)
	if err != nil {
		return err
	}
	agentDeleteSecret(c.SecretRef)
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) agentModelCall(ctx context.Context, u user, c modelConnection, messages []object, tools bool, onText func(string)) (object, error) {
	if !c.Enabled {
		return nil, failure(403, "ai_connection_disabled")
	}
	checkActor := u
	if c.Owner != u.ID && c.Scope == "instance" && c.Shared {
		checkActor.Profile = "owner"
	}
	endpoint, allowPrivate, err := s.agentEndpoint(ctx, checkActor, c.BaseURL)
	if err != nil {
		return nil, err
	}
	var calls int
	err = s.db.QueryRow(ctx, `WITH permitted AS (SELECT c.id FROM go_agent_connections c JOIN users owner ON owner.id=c.user_id WHERE c.id=$1 AND c.version=$3 AND c.enabled AND c.daily_call_budget>0 AND owner.enabled AND (c.user_id=$2 OR (c.scope='instance' AND c.shared AND owner.profile='owner')) FOR UPDATE OF c),
 usage AS (INSERT INTO go_agent_connection_usage(connection_id,day,calls) SELECT id,(now() AT TIME ZONE 'UTC')::date,1 FROM permitted
 ON CONFLICT(connection_id,day) DO UPDATE SET calls=go_agent_connection_usage.calls+1 WHERE go_agent_connection_usage.calls<$4 RETURNING calls) SELECT calls FROM usage`, c.ID, u.ID, c.Version, c.DailyBudget).Scan(&calls)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(429, "ai_daily_budget_exhausted")
	}
	if err != nil {
		return nil, err
	}
	definitions := []object{}
	if tools {
		if research, _ := ctx.Value(agentResearchKey{}).(*agentResearchState); research != nil && research.settings.Enabled {
			definitions = append(definitions, agentResearchDefinitions...)
		}
		for _, tool := range agentTools {
			if !agentModelReadableTool(u, tool) {
				continue
			}
			definitions = append(definitions, object{"type": "function", "function": object{"name": tool["name"], "description": tool["description"], "parameters": tool["input_schema"]}})
		}
		definitions = append(definitions, object{"type": "function", "function": object{
			"name": "create_draft", "description": "Create a playlist, metadata, metadata_batch, lyrics, cover or book_curation draft. Use only track and candidate IDs returned by earlier tools. The user's application policy determines whether it remains pending or is applied; report its returned status.",
			"parameters": object{"type": "object", "properties": object{
				"kind": object{"type": "string", "enum": []string{"playlist", "metadata", "metadata_batch", "lyrics", "cover", "book_curation"}}, "title": object{"type": "string"},
				"payload":  object{"type": "object"},
				"evidence": object{"type": "array", "items": object{"type": "object", "properties": object{"source": object{"type": "string"}, "summary": object{"type": "string"}, "url": object{"type": "string"}}, "required": []string{"source", "summary"}, "additionalProperties": false}},
			}, "required": []string{"kind", "title", "payload"}, "additionalProperties": false},
		}})
	}
	path, payload, err := agentModelRequest(c, messages, definitions, tools)
	if err != nil {
		return nil, err
	}
	streaming := c.StreamOutput && onText != nil
	if streaming {
		if c.Protocol == "gemini" {
			path = strings.TrimSuffix(path, ":generateContent") + ":streamGenerateContent"
		} else {
			payload["stream"] = true
		}
	}
	data, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	endpoint.Path = strings.TrimRight(endpoint.Path, "/") + path
	if streaming && c.Protocol == "gemini" {
		endpoint.RawQuery = "alt=sse"
	}
	req, err := http.NewRequestWithContext(ctx, "POST", endpoint.String(), bytes.NewReader(data))
	if err != nil {
		return nil, failure(422, "invalid_ai_endpoint")
	}
	req.Header.Set("Content-Type", "application/json")
	if streaming {
		req.Header.Set("Accept", "text/event-stream")
	}
	secret := ""
	if c.SecretRef != nil {
		key, err := os.ReadFile(filepath.Join(agentSecretsDir(), *c.SecretRef))
		if err != nil {
			return nil, failure(503, "agent_secret_unavailable")
		}
		secret = string(key)
		if c.Protocol == "gemini" {
			req.Header.Set("x-goog-api-key", secret)
		} else {
			req.Header.Set("Authorization", "Bearer "+secret)
		}
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, err
		}
		ips, err := net.DefaultResolver.LookupIPAddr(ctx, host)
		if err != nil {
			return nil, err
		}
		for _, ip := range ips {
			if !allowPrivate && (!ip.IP.IsGlobalUnicast() || ip.IP.IsPrivate() || ip.IP.IsLoopback() || ip.IP.IsLinkLocalUnicast()) {
				return nil, errors.New("private endpoint")
			}
		}
		for _, ip := range ips {
			conn, err := (&net.Dialer{}).DialContext(ctx, network, net.JoinHostPort(ip.IP.String(), port))
			if err == nil {
				return conn, nil
			}
		}
		return nil, errors.New("connection failed")
	}
	client := http.Client{Timeout: time.Duration(c.Timeout) * time.Second, Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	if s.agentTransport != nil {
		client.Transport = s.agentTransport
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, failure(502, "ai_request_failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, failure(502, "ai_request_failed")
	}
	var raw []byte
	if streaming && strings.Contains(resp.Header.Get("Content-Type"), "text/event-stream") {
		raw, err = agentModelStream(resp.Body, c.Protocol, secret, onText)
	} else {
		raw, err = io.ReadAll(io.LimitReader(resp.Body, (1<<20)+1))
		if len(raw) > 1<<20 {
			return nil, failure(502, "ai_response_too_large")
		}
	}
	if err != nil {
		return nil, err
	}
	if secret != "" && bytes.Contains(raw, []byte(secret)) {
		return nil, failure(502, "ai_sensitive_response")
	}

	return agentModelResponse(c, raw)
}
func (s *server) agentTestConnection(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct{}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	c, err := s.agentConnection(r.Context(), u, r.PathValue("connection"))
	if err != nil {
		return err
	}
	message, err := s.agentModelCall(r.Context(), u, c, []object{{"role": "user", "content": "Reply with OK."}}, false, nil)
	if err != nil {
		return err
	}
	content, _ := message["content"].(string)
	if strings.TrimSpace(content) == "" {
		return failure(502, "ai_response_invalid")
	}
	writeJSON(w, 200, object{"text": true, "tools": false, "tested_at": time.Now().UTC()})
	return nil
}

func (s *server) agentCompleteModel(r *http.Request, u user, c modelConnection, messages []object, maxCalls int, progress func(object), preview func(string)) (string, []string, []object, error) {
	drafts := []string{}
	sources := []object{}
	var research *agentResearchState
	if !c.NativeSearch {
		settings, err := s.loadAgentSearch(r.Context(), u.ID)
		if err != nil {
			return "", drafts, sources, err
		}
		if settings.Enabled {
			research = &agentResearchState{settings: settings, sources: map[string]object{}}
			r = r.WithContext(context.WithValue(r.Context(), agentResearchKey{}, research))
		}
	}
	observed := map[string]bool{}
	for round := 0; round < maxCalls; round++ {
		refreshed, actorErr := s.agentRunActor(r.Context(), u.ID)
		if actorErr != nil {
			return "", drafts, sources, actorErr
		}
		u = refreshed
		stepID, _ := agentID()
		step := object{"id": stepID, "kind": "model", "status": "running", "round": round + 1, "max_rounds": maxCalls, "started_at": time.Now().UTC()}
		progress(step)
		preview("")
		reply, err := s.agentModelCall(r.Context(), u, c, messages, round < maxCalls-1, preview)
		if err != nil {
			step["status"] = "error"
			var p apiError
			if errors.As(err, &p) {
				step["error_code"] = p.code
			}
			progress(step)
			return "", drafts, sources, err
		}
		step["status"] = "done"
		progress(step)
		if values, ok := reply["_sources"].([]object); ok {
			sources = appendAgentSources(sources, values)
		}
		calls, _ := reply["tool_calls"].([]any)
		if len(calls) == 0 || round == maxCalls-1 {
			content, _ := reply["content"].(string)
			if strings.TrimSpace(content) == "" || utf8.RuneCountInString(content) > 16000 {
				return "", drafts, sources, failure(429, "ai_run_budget_exhausted")
			}
			return content, drafts, sources, nil
		}
		if len(calls) > 8 {
			return "", drafts, sources, failure(422, "agent_invalid_input")
		}
		messages = append(messages, reply)
		for _, value := range calls {
			call, ok := value.(map[string]any)
			if !ok {
				return "", drafts, sources, failure(502, "ai_response_invalid")
			}
			id, _ := call["id"].(string)
			function, _ := call["function"].(map[string]any)
			name, _ := function["name"].(string)
			raw, _ := function["arguments"].(string)
			if id == "" {
				return "", drafts, sources, failure(502, "ai_response_invalid")
			}
			refreshed, actorErr := s.agentRunActor(r.Context(), u.ID)
			if actorErr != nil {
				return "", drafts, sources, actorErr
			}
			u = refreshed
			toolID, _ := agentID()
			toolStep := object{"id": toolID, "kind": "tool", "status": "running", "tool_name": name, "started_at": time.Now().UTC()}
			progress(toolStep)
			var result any
			var toolErr error
			if name == "create_draft" {
				var draftID string
				result, draftID, toolErr = s.agentCreateModelDraft(r, u, json.RawMessage(raw), observed)
				if toolErr == nil {
					drafts = append(drafts, draftID)
				}
			} else if name == "search_web" || name == "fetch_webpage" {
				var entries []object
				result, entries, toolErr = s.agentResearchTool(r.Context(), u, research, name, raw)
				sources = appendAgentSources(sources, entries)
			} else {
				toolErr = failure(403, "agent_tool_not_available")
				for _, definition := range agentTools {
					if definition["name"] == name && agentModelReadableTool(u, definition) {
						result, toolErr = s.agentScopedTool(r, u, name, json.RawMessage(raw))
						break
					}
				}
				if toolErr == nil {
					data, err := json.Marshal(result)
					if err != nil {
						return "", drafts, sources, err
					}
					var parsed any
					if json.Unmarshal(data, &parsed) != nil {
						return "", drafts, sources, failure(502, "ai_response_invalid")
					}
					observeAgentIDs(parsed, observed)
				}
			}
			if toolErr != nil {
				var problem apiError
				if errors.As(toolErr, &problem) {
					result = object{"error": problem.code}
				} else {
					return "", drafts, sources, toolErr
				}
			}
			if toolErr != nil {
				toolStep["status"] = "error"
				var p apiError
				if errors.As(toolErr, &p) {
					toolStep["error_code"] = p.code
				}
			} else {
				toolStep["status"] = "done"
			}
			progress(toolStep)
			data, err := json.Marshal(result)
			if err != nil {
				return "", drafts, sources, err
			}
			messages = append(messages, object{"role": "tool", "name": name, "tool_call_id": id, "content": string(data)})
		}
	}
	return "", drafts, sources, failure(429, "ai_run_budget_exhausted")
}

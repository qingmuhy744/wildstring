package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const agentMCPSchema = `
CREATE TABLE IF NOT EXISTS go_agent_credentials (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 name text NOT NULL, token_hash text NOT NULL UNIQUE, created_at timestamptz NOT NULL DEFAULT now(),
 expires_at timestamptz NOT NULL, revoked_at timestamptz);
`

func (s *server) registerAgentMCP(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/credentials", s.protected(s.agentCredentials))
	mux.HandleFunc("POST /api/v1/agent/credentials", s.protected(s.agentCreateCredential))
	mux.HandleFunc("DELETE /api/v1/agent/credentials/{credential}", s.protected(s.agentDeleteCredential))
	mux.HandleFunc("GET /api/v1/agent/capabilities", s.agentCapabilitiesHTTP)
	mux.HandleFunc("POST /api/v1/agent/tools/{tool}", s.agentToolHTTP)
	mux.HandleFunc("POST /mcp", s.agentMCP)
}
func (s *server) agentCredentials(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `SELECT (SELECT count(*) FROM go_agent_credentials WHERE user_id=$1),
 coalesce(jsonb_agg(doc ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM
 (SELECT id,created_at,jsonb_build_object('id',id,'name',name,'scopes',jsonb_build_array('library:read'),
 'created_at',created_at,'expires_at',expires_at,'revoked_at',revoked_at) doc FROM go_agent_credentials
 WHERE user_id=$1 ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) c`, u.ID, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentCreateCredential(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Name          string   `json:"name"`
		Scopes        []string `json:"scopes"`
		ExpiresInDays int      `json:"expires_in_days"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Name == "" || utf8.RuneCountInString(body.Name) > 200 || len(body.Scopes) != 1 || body.Scopes[0] != "library:read" || body.ExpiresInDays < 1 || body.ExpiresInDays > 365 {
		return failure(422, "agent_invalid_input")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	secret, err := agentID()
	if err != nil {
		return err
	}
	secret2, err := agentID()
	if err != nil {
		return err
	}
	token := "ws_" + secret + secret2
	var created, expires time.Time
	err = s.db.QueryRow(r.Context(), `INSERT INTO go_agent_credentials(id,user_id,name,token_hash,expires_at)
 VALUES($1,$2,$3,$4,now()+$5*interval '1 day') RETURNING created_at,expires_at`, id, u.ID, body.Name, tokenHash(token), body.ExpiresInDays).Scan(&created, &expires)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": id, "name": body.Name, "scopes": body.Scopes, "created_at": created, "expires_at": expires, "revoked_at": nil, "token": token})
	return nil
}
func (s *server) agentDeleteCredential(w http.ResponseWriter, r *http.Request, u user) error {
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_credentials SET revoked_at=coalesce(revoked_at,now()) WHERE id=$1 AND user_id=$2`, r.PathValue("credential"), u.ID)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "agent_credential_not_found")
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) agentIdentity(r *http.Request) (user, error) {
	header := r.Header.Get("Authorization")
	if header == "" {
		return s.session(r)
	}
	var u user
	if !strings.HasPrefix(header, "Bearer ws_") || len(header) > 128 {
		return u, failure(401, "authentication_required")
	}
	err := s.db.QueryRow(r.Context(), "SELECT "+userColumns+` FROM users u JOIN go_agent_credentials c ON c.user_id=u.id
 WHERE c.token_hash=$1 AND c.expires_at>now() AND c.revoked_at IS NULL AND u.enabled`, tokenHash(strings.TrimPrefix(header, "Bearer "))).Scan(u.fields()...)
	if errors.Is(err, pgx.ErrNoRows) {
		return u, failure(401, "authentication_required")
	}
	return u, err
}

var agentTools = []object{
	{"name": "search_tracks", "description": "Search accessible music tracks by keyword.", "scope": "library:read", "read_only": true,
		"input_schema": object{"type": "object", "properties": object{"q": object{"type": "string"}, "library_id": object{"type": "string"}, "limit": object{"type": "integer", "minimum": 1, "maximum": 100}, "offset": object{"type": "integer", "minimum": 0}}, "additionalProperties": false}},
	{"name": "get_track", "description": "Get an accessible track by ID.", "scope": "library:read", "read_only": true,
		"input_schema": object{"type": "object", "properties": object{"track_id": object{"type": "string"}, "library_id": object{"type": "string"}}, "required": []string{"track_id"}, "additionalProperties": false}},
}

func (s *server) agentCapabilities(w http.ResponseWriter, r *http.Request, u user) error {
	writeJSON(w, 200, object{"version": 1, "scopes": []string{"library:read"}, "tools": agentTools})
	return nil
}

func (s *server) agentCapabilitiesHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	u, err := s.agentIdentity(r)
	if err != nil {
		writeError(w, err)
		return
	}
	_ = s.agentCapabilities(w, r, u)
}

type agentArguments struct {
	Q         string `json:"q"`
	LibraryID string `json:"library_id"`
	TrackID   string `json:"track_id"`
	Limit     int    `json:"limit"`
	Offset    int    `json:"offset"`
}

func agentParseArguments(name string, raw json.RawMessage) (agentArguments, error) {
	var args agentArguments
	allowed := map[string]bool{"library_id": true}
	switch name {
	case "search_tracks":
		allowed["q"], allowed["limit"], allowed["offset"] = true, true, true
	case "get_track":
		allowed["track_id"] = true
	default:
		return args, failure(404, "agent_tool_not_found")
	}
	if len(raw) == 0 {
		raw = json.RawMessage(`{}`)
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return args, failure(422, "agent_invalid_input")
	}
	for key, value := range fields {
		if !allowed[key] || string(value) == "null" {
			return args, failure(422, "agent_invalid_input")
		}
	}
	if json.Unmarshal(raw, &args) != nil {
		return args, failure(422, "agent_invalid_input")
	}
	if _, ok := fields["limit"]; ok && args.Limit == 0 {
		return args, failure(422, "agent_invalid_input")
	}
	return args, nil
}

func (s *server) agentTool(r *http.Request, u user, name string, args agentArguments) (any, error) {
	if utf8.RuneCountInString(args.Q) > 256 || args.Limit < 0 || args.Limit > 100 || args.Offset < 0 {
		return nil, failure(422, "agent_invalid_input")
	}
	values := catalogArgs(r, u)
	if args.LibraryID != "" {
		values[2] = args.LibraryID
	}
	projection := `jsonb_build_object('id',id,'library_id',library_id,'title',metadata->>'title',
 'artists',metadata->'artists','album_id',metadata->>'album_id','album',metadata->>'album',
 'duration_ms',metadata->'duration_ms')`
	switch name {
	case "search_tracks":
		limit := args.Limit
		if limit == 0 {
			limit = 50
		}
		var total int
		var items []json.RawMessage
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`),matched AS
 (SELECT * FROM visible WHERE metadata->>'status'='available' AND strpos(search_text,$4)>0),
 listed AS (SELECT id,sort_key,`+projection+` AS doc FROM matched ORDER BY sort_key COLLATE "C",id LIMIT $5 OFFSET $6)
 SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(doc ORDER BY sort_key COLLATE "C",id),'[]'::jsonb) FROM listed`, append(values, normalize(args.Q), limit, args.Offset)...).Scan(&total, &items)
		if err != nil {
			return nil, err
		}
		return page(items, total, limit, args.Offset), nil
	case "get_track":
		if args.TrackID == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		var doc json.RawMessage
		err := s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+`) SELECT `+projection+` FROM visible WHERE id=$4`, append(values, args.TrackID)...).Scan(&doc)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, failure(404, "track_not_found")
		}
		return doc, err
	default:
		return nil, failure(404, "agent_tool_not_found")
	}
}
func (s *server) agentToolHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	u, err := s.agentIdentity(r)
	if err != nil {
		writeError(w, err)
		return
	}
	if r.Header.Get("Authorization") == "" {
		if err = requireClient(r); err != nil {
			writeError(w, err)
			return
		}
	}
	var raw json.RawMessage
	if err = readJSON(w, r, &raw); err != nil {
		writeError(w, err)
		return
	}
	args, err := agentParseArguments(r.PathValue("tool"), raw)
	if err != nil {
		writeError(w, err)
		return
	}
	result, err := s.agentTool(r, u, r.PathValue("tool"), args)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, 200, result)
}
func (s *server) agentMCP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	if origin := r.Header.Get("Origin"); origin != "" && !strings.EqualFold(origin, "http://"+r.Host) && !strings.EqualFold(origin, "https://"+r.Host) {
		writeError(w, failure(403, "origin_not_allowed"))
		return
	}
	u, err := s.agentIdentity(r)
	if err != nil {
		writeError(w, err)
		return
	}
	var request struct {
		JSONRPC string          `json:"jsonrpc"`
		ID      json.RawMessage `json:"id"`
		Method  string          `json:"method"`
		Params  json.RawMessage `json:"params"`
	}
	if err = readJSON(w, r, &request); err != nil {
		writeError(w, err)
		return
	}
	if request.JSONRPC != "2.0" {
		writeJSON(w, 400, object{"jsonrpc": "2.0", "id": request.ID, "error": object{"code": -32600, "message": "Invalid Request"}})
		return
	}
	if len(request.ID) == 0 {
		w.WriteHeader(202)
		return
	}
	response := object{"jsonrpc": "2.0", "id": request.ID}
	switch request.Method {
	case "initialize":
		response["result"] = object{"protocolVersion": "2025-03-26", "capabilities": object{"tools": object{}}, "serverInfo": object{"name": "WildString", "version": "0.9.0-go-preview"}}
	case "ping":
		response["result"] = object{}
	case "tools/list":
		var tools []object
		for _, tool := range agentTools {
			tools = append(tools, object{"name": tool["name"], "description": tool["description"], "inputSchema": tool["input_schema"], "annotations": object{"readOnlyHint": true, "destructiveHint": false, "idempotentHint": true, "openWorldHint": false}})
		}
		response["result"] = object{"tools": tools}
	case "tools/call":
		var params struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if json.Unmarshal(request.Params, &params) != nil {
			response["error"] = object{"code": -32602, "message": "Invalid params"}
			break
		}
		args, toolErr := agentParseArguments(params.Name, params.Arguments)
		var result any
		if toolErr == nil {
			result, toolErr = s.agentTool(r, u, params.Name, args)
		}
		if toolErr != nil {
			var api apiError
			if errors.As(toolErr, &api) {
				response["result"] = object{"isError": true, "content": []object{{"type": "text", "text": api.code}}}
			} else {
				response["error"] = object{"code": -32603, "message": "Internal error"}
			}
			break
		}
		data, marshalErr := json.Marshal(result)
		if marshalErr != nil {
			response["error"] = object{"code": -32603, "message": "Internal error"}
			break
		}
		response["result"] = object{"content": []object{{"type": "text", "text": string(data)}}, "structuredContent": result}
	default:
		response["error"] = object{"code": -32601, "message": "Method not found"}
	}
	writeJSON(w, 200, response)
}

package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const agentSchema = `
CREATE TABLE IF NOT EXISTS go_agent_conversations (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 title text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS go_agent_conversations_user ON go_agent_conversations(user_id,updated_at DESC);
CREATE TABLE IF NOT EXISTS go_agent_runs (
 id text PRIMARY KEY, conversation_id text NOT NULL REFERENCES go_agent_conversations ON DELETE CASCADE,
 created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS go_agent_messages (
 id text PRIMARY KEY, conversation_id text NOT NULL REFERENCES go_agent_conversations ON DELETE CASCADE,
 run_id text NOT NULL REFERENCES go_agent_runs ON DELETE CASCADE,
 role text NOT NULL CHECK(role IN ('user','assistant')), content text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(), position integer NOT NULL);`

func (s *server) registerAgent(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/connections", s.protected(s.agentConnections))
	mux.HandleFunc("GET /api/v1/agent/conversations", s.protected(s.agentConversations))
	mux.HandleFunc("POST /api/v1/agent/conversations", s.protected(s.agentCreateConversation))
	mux.HandleFunc("DELETE /api/v1/agent/conversations", s.protected(s.agentClearConversations))
	mux.HandleFunc("GET /api/v1/agent/conversations/{conversation}", s.protected(s.agentGetConversation))
	mux.HandleFunc("PATCH /api/v1/agent/conversations/{conversation}", s.protected(s.agentRenameConversation))
	mux.HandleFunc("DELETE /api/v1/agent/conversations/{conversation}", s.protected(s.agentDeleteConversation))
	mux.HandleFunc("POST /api/v1/agent/conversations/{conversation}/messages", s.protected(s.agentSendMessage))
	mux.HandleFunc("POST /api/v1/agent/conversations/{conversation}/runs/{run}/retry", s.protected(s.agentRetryRun))
	mux.HandleFunc("GET /api/v1/agent/conversations/{conversation}/runs/{run}/events", s.protected(s.agentRunEvents))
}

func agentID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}
func (s *server) agentConversations(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `SELECT (SELECT count(*) FROM go_agent_conversations WHERE user_id=$1),
 coalesce(jsonb_agg(doc ORDER BY updated_at DESC,id DESC),'[]'::jsonb) FROM
 (SELECT id,updated_at,jsonb_build_object('id',id,'title',title,'connection_id',connection_id,
 'created_at',created_at,'updated_at',updated_at) doc FROM go_agent_conversations
 WHERE user_id=$1 ORDER BY updated_at DESC,id DESC LIMIT $2 OFFSET $3) c`, u.ID, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentConversation(ctx context.Context, u user, id string) (json.RawMessage, error) {
	var result json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT jsonb_build_object('id',c.id,'title',c.title,'connection_id',c.connection_id,
 'context_summary',(SELECT to_jsonb(saved_context)-'conversation_id' FROM go_agent_contexts saved_context WHERE saved_context.conversation_id=c.id),
 'created_at',c.created_at,'updated_at',c.updated_at,
 'messages',coalesce((SELECT jsonb_agg(jsonb_build_object('id',m.id,'role',m.role,'content',m.content,
 'run_id',m.run_id,'created_at',m.created_at,'sources',m.sources) ORDER BY m.created_at,m.position,m.id)
 FROM go_agent_messages m WHERE m.conversation_id=c.id),'[]'::jsonb),
 'runs',coalesce((SELECT jsonb_agg(jsonb_build_object('id',r.id,'status',r.status,
 'connection_id',r.connection_id,'error_code',r.error_code,'tool_calls','[]'::jsonb,'draft_ids',r.draft_ids,
 'steps',r.steps,'created_at',r.created_at,'updated_at',r.updated_at) ORDER BY r.created_at DESC,r.id DESC)
 FROM go_agent_runs r WHERE r.conversation_id=c.id),'[]'::jsonb))
 FROM go_agent_conversations c WHERE c.id=$1 AND c.user_id=$2`, id, u.ID).Scan(&result)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "conversation_not_found")
	}
	return result, err
}
func (s *server) agentGetConversation(w http.ResponseWriter, r *http.Request, u user) error {
	doc, err := s.agentConversation(r.Context(), u, r.PathValue("conversation"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentCreateConversation(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Title        string  `json:"title"`
		ConnectionID *string `json:"connection_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	var connection *string
	if body.ConnectionID != nil && *body.ConnectionID != "" && *body.ConnectionID != "local" {
		c, err := s.agentConnection(r.Context(), u, *body.ConnectionID)
		if err != nil {
			return err
		}
		if !c.Enabled {
			return failure(403, "ai_connection_disabled")
		}
		connection = body.ConnectionID
	}
	title := strings.TrimSpace(body.Title)
	if title == "" {
		title = "新对话"
	}
	if utf8.RuneCountInString(title) > 200 {
		return failure(422, "invalid_request")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	_, err = s.db.Exec(r.Context(), `INSERT INTO go_agent_conversations(id,user_id,title,connection_id) VALUES($1,$2,$3,$4)`, id, u.ID, title, connection)
	if err != nil {
		return err
	}
	doc, err := s.agentConversation(r.Context(), u, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentRenameConversation(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Title string `json:"title"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Title = strings.TrimSpace(body.Title)
	if body.Title == "" || utf8.RuneCountInString(body.Title) > 200 {
		return failure(422, "invalid_request")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_conversations SET title=$1,updated_at=now() WHERE id=$2 AND user_id=$3`, body.Title, r.PathValue("conversation"), u.ID)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "conversation_not_found")
	}
	return s.agentGetConversation(w, r, u)
}
func (s *server) agentDeleteConversation(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("conversation")
	var found string
	err = tx.QueryRow(ctx, `SELECT id FROM go_agent_conversations WHERE id=$1 AND user_id=$2 FOR UPDATE`, id, u.ID).Scan(&found)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "conversation_not_found")
	}
	if err != nil {
		return err
	}
	var busy bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_agent_runs WHERE conversation_id=$1 AND status='running')`, id).Scan(&busy); err != nil {
		return err
	}
	if busy {
		return failure(409, "conversation_busy")
	}
	if _, err = tx.Exec(ctx, `DELETE FROM go_agent_conversations WHERE id=$1`, id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) agentClearConversations(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT id FROM go_agent_conversations WHERE user_id=$1 FOR UPDATE`, u.ID)
	if err != nil {
		return err
	}
	for rows.Next() {
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	var busy bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_agent_runs r JOIN go_agent_conversations c ON c.id=r.conversation_id WHERE c.user_id=$1 AND r.status='running')`, u.ID).Scan(&busy); err != nil {
		return err
	}
	if busy {
		return failure(409, "conversation_busy")
	}
	if _, err = tx.Exec(ctx, `DELETE FROM go_agent_conversations WHERE user_id=$1`, u.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

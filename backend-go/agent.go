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
	mux.HandleFunc("POST /api/v1/agent/reader/ask", s.protected(s.agentReaderAsk))
	s.registerReaderFonts(mux)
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

// A conversation ID never grants access to a book after its library grant is revoked.
// Use the same account and library rule for reading, editing and starting runs.
const visibleConversation = `c.user_id=$1 AND (c.scope='assistant' OR EXISTS (
 SELECT FROM books b JOIN book_libraries l ON l.id=b.library_id
 WHERE b.id=c.book_id AND ` + visibleBook + `)) AND c.id=$3`

func (s *server) conversationScope(ctx context.Context, u user, scope, book string) (*string, error) {
	if scope == "assistant" && book == "" {
		return nil, nil
	}
	if scope != "book" || book == "" || utf8.RuneCountInString(book) > 128 {
		return nil, failure(422, "invalid_conversation_scope")
	}
	var ok bool
	if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBook+`)`, u.ID, u.Profile, book).Scan(&ok); err != nil {
		return nil, err
	}
	if !ok {
		return nil, failure(404, "book_not_found")
	}
	return &book, nil
}

func (s *server) conversationFilter(r *http.Request, u user) (string, *string, error) {
	q := r.URL.Query()
	scope, book := q.Get("scope"), q.Get("book_id")
	if !q.Has("scope") {
		scope = "assistant"
	}
	if scope == "assistant" {
		book = ""
	}
	id, err := s.conversationScope(r.Context(), u, scope, book)
	return scope, id, err
}

func (s *server) agentConversations(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	if offset > 1000000 {
		return failure(422, "invalid_pagination")
	}
	scope, book, err := s.conversationFilter(r, u)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matching AS (
 SELECT id,title,connection_id,model_role,scope,book_id,created_at,updated_at FROM go_agent_conversations
 WHERE user_id=$1 AND scope=$2 AND ($3::text IS NULL OR book_id=$3))
 SELECT (SELECT count(*) FROM matching),coalesce(jsonb_agg(c ORDER BY updated_at DESC,id DESC),'[]'::jsonb)
 FROM (SELECT * FROM matching ORDER BY updated_at DESC,id DESC LIMIT $4 OFFSET $5) c`, u.ID, scope, book, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentConversation(ctx context.Context, u user, id string) (json.RawMessage, error) {
	var result json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT jsonb_build_object('id',c.id,'title',c.title,'connection_id',c.connection_id,'model_role',c.model_role,'scope',c.scope,'book_id',c.book_id,
 'context_summary',(SELECT to_jsonb(saved_context)-'conversation_id' FROM go_agent_contexts saved_context WHERE saved_context.conversation_id=c.id),
 'created_at',c.created_at,'updated_at',c.updated_at,
 'messages',coalesce((SELECT jsonb_agg(jsonb_build_object('id',m.id,'role',m.role,'content',m.content,
 'run_id',m.run_id,'created_at',m.created_at,'sources','[]'::jsonb,
 'archive_hits',coalesce((SELECT jsonb_agg(hit ORDER BY ord) FROM jsonb_array_elements(m.archive_hits) WITH ORDINALITY AS h(hit,ord)
 WHERE CASE hit->>'kind'
 WHEN 'podcast' THEN EXISTS(SELECT FROM podcast_episodes e JOIN podcast_displayed_access a USING(show_id)
   WHERE a.user_id=$1 AND e.id=hit->>'episode_id' AND e.show_id=hit->>'podcast_id')
 WHEN 'lyrics' THEN EXISTS(SELECT FROM tracks t JOIN libraries l ON l.id=t.library_id
   WHERE t.id=hit->>'track_id' AND NOT t.trashed AND t.metadata->>'status'='available' AND `+displayedLibrary+`)
 ELSE EXISTS(SELECT FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=hit->>'book_id' AND `+displayedBook+`
   AND CASE WHEN hit ? 'chapter_index' THEN EXISTS (SELECT FROM (`+bookChapterRows+`) ch
     WHERE ch.chapter_index=(hit->>'chapter_index')::int AND NOT ch.hidden)
   ELSE b.path<>'' END) END),'[]'),
 'partial',m.role='assistant' AND mr.status='running' AND mr.connection_id IS NOT NULL)
 || CASE m.sources->0->>'kind'
 WHEN 'reader' THEN jsonb_build_object('reader',m.sources->0->'scope')
 WHEN 'reader_card' THEN jsonb_build_object('card',m.sources->0->'card','passages',m.sources-0)
 WHEN 'book_passage' THEN jsonb_build_object('passages',m.sources)
 ELSE jsonb_build_object('sources',m.sources) END ORDER BY m.created_at,m.position,m.id)
 FROM go_agent_messages m JOIN go_agent_runs mr ON mr.id=m.run_id WHERE m.conversation_id=c.id),'[]'::jsonb),
 'runs',coalesce((SELECT jsonb_agg(jsonb_build_object('id',r.id,'status',r.status,
 'connection_id',r.connection_id,'error_code',r.error_code,'tool_calls','[]'::jsonb,'draft_ids',r.draft_ids,
 'steps',r.steps,'created_at',r.created_at,'updated_at',r.updated_at) ORDER BY r.created_at DESC,r.id DESC)
 FROM go_agent_runs r WHERE r.conversation_id=c.id),'[]'::jsonb))
 FROM go_agent_conversations c WHERE `+visibleConversation, u.ID, u.Profile, id).Scan(&result)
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
		Title string `json:"title"`
		Scope string `json:"scope"`
		Book  string `json:"book_id"`
		agentModelChoice
	}
	body.Scope = "assistant"
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	book, err := s.conversationScope(r.Context(), u, body.Scope, body.Book)
	if err != nil {
		return err
	}
	connection, err := body.resolve(r.Context(), s.db, u.ID, body.Title, nil)
	if err != nil {
		return err
	}
	if connection != nil {
		if _, err := s.agentConnection(r.Context(), u, *connection); err != nil {
			return err
		}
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
	_, err = s.db.Exec(r.Context(), `INSERT INTO go_agent_conversations(id,user_id,title,connection_id,scope,book_id,model_role) VALUES($1,$2,$3,$4,$5,$6,nullif($7,''))`, id, u.ID, title, connection, body.Scope, book, body.ModelRole)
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
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_conversations c SET title=$4,updated_at=now() WHERE `+visibleConversation, u.ID, u.Profile, r.PathValue("conversation"), body.Title)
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
	err = tx.QueryRow(ctx, `SELECT id FROM go_agent_conversations c WHERE `+visibleConversation+` FOR UPDATE`, u.ID, u.Profile, id).Scan(&found)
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
	scope, book, err := s.conversationFilter(r, u)
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT id FROM go_agent_conversations WHERE user_id=$1 AND scope=$2 AND ($3::text IS NULL OR book_id=$3) FOR UPDATE`, u.ID, scope, book)
	if err != nil {
		return err
	}
	ids, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	var busy bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM go_agent_runs WHERE conversation_id=ANY($1) AND status='running')`, ids).Scan(&busy); err != nil {
		return err
	}
	if busy {
		return failure(409, "conversation_busy")
	}
	if _, err = tx.Exec(ctx, `DELETE FROM go_agent_conversations WHERE id=ANY($1)`, ids); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

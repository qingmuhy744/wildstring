package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

const agentDraftSchema = `
CREATE TABLE IF NOT EXISTS go_agent_drafts (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 title text NOT NULL, payload jsonb NOT NULL, evidence jsonb NOT NULL DEFAULT '[]',
 status text NOT NULL DEFAULT 'pending', version integer NOT NULL DEFAULT 1, approved_version integer,
 result jsonb, idempotency_key text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS go_agent_drafts_user ON go_agent_drafts(user_id,updated_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS go_agent_draft_application_key ON go_agent_drafts(user_id,idempotency_key) WHERE idempotency_key IS NOT NULL;
ALTER TABLE go_agent_runs ADD COLUMN IF NOT EXISTS draft_ids jsonb NOT NULL DEFAULT '[]';
`

type agentEvidence struct {
	Source  string `json:"source"`
	Summary string `json:"summary"`
	URL     string `json:"url,omitempty"`
}
type agentPlaylistPayload struct {
	Name     string   `json:"name"`
	TrackIDs []string `json:"track_ids"`
}
type agentDraftInput struct {
	Kind     string               `json:"kind"`
	Title    string               `json:"title"`
	Payload  agentPlaylistPayload `json:"payload"`
	Evidence []agentEvidence      `json:"evidence"`
}

func (s *server) registerAgentDrafts(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/drafts", s.protected(s.agentDrafts))
	mux.HandleFunc("POST /api/v1/agent/drafts", s.protected(s.agentCreateDraftHTTP))
	mux.HandleFunc("GET /api/v1/agent/drafts/{draft}", s.protected(s.agentGetDraft))
	mux.HandleFunc("PATCH /api/v1/agent/drafts/{draft}", s.protected(s.agentPatchDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/reject", s.protected(s.agentRejectDraft))
	mux.HandleFunc("POST /api/v1/agent/drafts/{draft}/accept", s.protected(s.agentAcceptDraft))
}

const agentDraftJSON = `jsonb_build_object('id',id,'kind','playlist','title',title,'payload',payload,'evidence',evidence,
 'before','{}'::jsonb,'status',status,'version',version,'approved_version',approved_version,'result',result,
 'created_at',created_at,'updated_at',updated_at,'trace_id',id)`

func (s *server) agentDraft(ctx context.Context, u user, id string) (json.RawMessage, error) {
	var doc json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT `+agentDraftJSON+` FROM go_agent_drafts WHERE id=$1 AND user_id=$2`, id, u.ID).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "draft_not_found")
	}
	return doc, err
}
func (s *server) agentGetDraft(w http.ResponseWriter, r *http.Request, u user) error {
	doc, err := s.agentDraft(r.Context(), u, r.PathValue("draft"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentDrafts(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	status := r.URL.Query().Get("status")
	if status != "" && status != "pending" && status != "approved" && status != "applied" && status != "rejected" && status != "history" {
		return failure(422, "agent_invalid_input")
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_agent_drafts WHERE user_id=$1 AND ($2='' OR status=$2 OR ($2='history' AND status IN ('approved','applied','rejected')))),
 listed AS (SELECT *,`+agentDraftJSON+` doc FROM matched ORDER BY CASE WHEN status IN ('pending','approved') THEN 0 ELSE 1 END,updated_at DESC,id DESC LIMIT $3 OFFSET $4)
 SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(doc ORDER BY CASE WHEN status IN ('pending','approved') THEN 0 ELSE 1 END,updated_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, status, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func validateDraftInput(input *agentDraftInput) error {
	input.Title = strings.TrimSpace(input.Title)
	input.Payload.Name = strings.TrimSpace(input.Payload.Name)
	if input.Kind != "playlist" || input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Payload.Name == "" || utf8.RuneCountInString(input.Payload.Name) > 100 || len(input.Payload.TrackIDs) == 0 || len(input.Payload.TrackIDs) > 5000 || len(input.Evidence) > 20 {
		return failure(422, "agent_invalid_input")
	}
	seen := map[string]bool{}
	for _, id := range input.Payload.TrackIDs {
		if id == "" || len(id) > 128 || seen[id] {
			return failure(422, "agent_invalid_input")
		}
		seen[id] = true
	}
	for _, e := range input.Evidence {
		if strings.TrimSpace(e.Source) == "" || strings.TrimSpace(e.Summary) == "" || len(e.Source) > 200 || len(e.Summary) > 2000 {
			return failure(422, "agent_invalid_input")
		}
		if strings.TrimSpace(e.URL) != "" {
			parsed, err := url.Parse(e.URL)
			if err != nil || parsed.Scheme != "https" || parsed.Hostname() == "" || parsed.User != nil {
				return failure(422, "agent_invalid_input")
			}
		}
	}
	if input.Evidence == nil {
		input.Evidence = []agentEvidence{}
	}
	return nil
}
func visibleDraftTracks(ctx context.Context, db queryable, u user, ids []string) error {
	var count int
	err := db.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT count(*) FROM visible WHERE id=ANY($4::text[]) AND metadata->>'status'='available'`, u.ID, u.Profile, "", ids).Scan(&count)
	if err != nil {
		return err
	}
	if count != len(ids) {
		return failure(404, "track_not_found")
	}
	return nil
}
func (s *server) agentCreateDraft(ctx context.Context, u user, input agentDraftInput, observed map[string]bool) (json.RawMessage, string, error) {
	if err := validateDraftInput(&input); err != nil {
		return nil, "", err
	}
	if observed != nil {
		for _, id := range input.Payload.TrackIDs {
			if !observed[id] {
				return nil, "", failure(422, "agent_track_not_observed")
			}
		}
	}
	if err := visibleDraftTracks(ctx, s.db, u, input.Payload.TrackIDs); err != nil {
		return nil, "", err
	}
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	payload, err := json.Marshal(input.Payload)
	if err != nil {
		return nil, "", err
	}
	evidence, err := json.Marshal(input.Evidence)
	if err != nil {
		return nil, "", err
	}
	_, err = s.db.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,title,payload,evidence) VALUES($1,$2,$3,$4,$5)`, id, u.ID, input.Title, payload, evidence)
	if err != nil {
		return nil, "", err
	}
	doc, err := s.agentDraft(ctx, u, id)
	return doc, id, err
}
func (s *server) agentCreateDraftHTTP(w http.ResponseWriter, r *http.Request, u user) error {
	var input agentDraftInput
	if err := readJSON(w, r, &input); err != nil {
		return err
	}
	doc, _, err := s.agentCreateDraft(r.Context(), u, input, nil)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentPatchDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version  int                   `json:"version"`
		Title    *string               `json:"title"`
		Payload  *agentPlaylistPayload `json:"payload"`
		Evidence *[]agentEvidence      `json:"evidence"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var input agentDraftInput
	var payload, evidence []byte
	var status string
	var version int
	err = tx.QueryRow(ctx, `SELECT title,payload,evidence,status,version FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&input.Title, &payload, &evidence, &status, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version || status == "applied" || status == "rejected" {
		return failure(409, "draft_version_conflict")
	}
	input.Kind = "playlist"
	if err = json.Unmarshal(payload, &input.Payload); err != nil {
		return err
	}
	if err = json.Unmarshal(evidence, &input.Evidence); err != nil {
		return err
	}
	if body.Title != nil {
		input.Title = *body.Title
	}
	if body.Payload != nil {
		input.Payload = *body.Payload
	}
	if body.Evidence != nil {
		input.Evidence = *body.Evidence
	}
	if err = validateDraftInput(&input); err != nil {
		return err
	}
	if err = visibleDraftTracks(ctx, tx, u, input.Payload.TrackIDs); err != nil {
		return err
	}
	payload, _ = json.Marshal(input.Payload)
	evidence, _ = json.Marshal(input.Evidence)
	_, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET title=$1,payload=$2,evidence=$3,version=version+1,status='pending',approved_version=NULL,updated_at=now() WHERE id=$4`, input.Title, payload, evidence, r.PathValue("draft"))
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}
func (s *server) agentRejectDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version       int     `json:"version"`
		PreviewDigest *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_drafts SET status='rejected',approved_version=NULL,updated_at=now() WHERE id=$1 AND user_id=$2 AND version=$3 AND status='pending'`, r.PathValue("draft"), u.ID, body.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		if _, err = s.agentDraft(r.Context(), u, r.PathValue("draft")); err != nil {
			return err
		}
		return failure(409, "draft_version_conflict")
	}
	return s.agentGetDraft(w, r, u)
}
func (s *server) agentAcceptDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version        int     `json:"version"`
		IdempotencyKey string  `json:"idempotency_key"`
		PreviewDigest  *string `json:"preview_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.IdempotencyKey) < 8 || len(body.IdempotencyKey) > 128 {
		return failure(422, "agent_invalid_input")
	}
	for _, ch := range body.IdempotencyKey {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.ContainsRune("_.:-", ch)) {
			return failure(422, "agent_invalid_input")
		}
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var status string
	var version int
	var payload []byte
	var key *string
	err = tx.QueryRow(ctx, `SELECT status,version,payload,idempotency_key FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&status, &version, &payload, &key)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if status == "applied" && key != nil && *key == body.IdempotencyKey {
		if err = tx.Rollback(ctx); err != nil {
			return err
		}
		return s.agentGetDraft(w, r, u)
	}
	if version != body.Version || status != "pending" {
		return failure(409, "draft_version_conflict")
	}
	var playlist agentPlaylistPayload
	if err = json.Unmarshal(payload, &playlist); err != nil {
		return err
	}
	if err = visibleDraftTracks(ctx, tx, u, playlist.TrackIDs); err != nil {
		return err
	}
	playlistID, err := agentID()
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO playlists(id,user_id,name,kind) VALUES($1,$2,$3,'manual')`, playlistID, u.ID, playlist.Name)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position) SELECT $1,id,ordinality FROM unnest($2::text[]) WITH ORDINALITY tracks(id,ordinality)`, playlistID, playlist.TrackIDs)
	if err != nil {
		return err
	}
	result, _ := json.Marshal(object{"playlist_id": playlistID, "application_mode": "manual"})
	_, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET status='applied',approved_version=version,result=$1,idempotency_key=$2,updated_at=now() WHERE id=$3`, result, body.IdempotencyKey, r.PathValue("draft"))
	if err != nil {
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == "23505" {
			return failure(409, "agent_idempotency_conflict")
		}
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}

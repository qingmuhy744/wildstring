package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) agentBookPatchDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(403, "permission_denied")
	}
	var body struct {
		Version  int              `json:"version"`
		Title    *string          `json:"title"`
		Payload  *json.RawMessage `json:"payload"`
		Evidence *[]object        `json:"evidence"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	id := r.PathValue("draft")
	var input agentBookDraftInput
	var status string
	var version int
	err := s.db.QueryRow(r.Context(), `SELECT kind,title,payload,evidence,status,version FROM go_agent_book_drafts WHERE id=$3 AND `+visibleBookDraft, u.ID, u.Profile, id).Scan(&input.Kind, &input.Title, &input.Payload, &input.Evidence, &status, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "draft_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version || status == "applied" || status == "reverted" {
		return failure(409, "draft_version_conflict")
	}
	if body.Title != nil {
		input.Title = strings.TrimSpace(*body.Title)
	}
	if input.Title == "" || len([]rune(input.Title)) > 200 {
		return failure(422, "agent_invalid_input")
	}
	if body.Payload != nil {
		if json.Unmarshal(*body.Payload, &input.Payload) != nil || input.Payload == nil {
			return failure(422, "agent_invalid_input")
		}
	}
	if body.Evidence != nil {
		input.Evidence = *body.Evidence
	}
	if input.Evidence == nil {
		input.Evidence = []object{}
	}
	before, err := s.prepareAgentBookDraft(r, u, &input)
	if err != nil {
		return err
	}
	var preview any
	if input.Kind == "book_rule" {
		preview = input.Payload["preview_digest"]
	}
	if input.Kind == "book_curation_batch" {
		encoded, _ := json.Marshal(input.Payload)
		sum := sha256.Sum256(encoded)
		preview = hex.EncodeToString(sum[:])
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	result, err := tx.Exec(r.Context(), `UPDATE go_agent_book_drafts SET title=$4,payload=$5,evidence=$6,before_values=$7,preview_digest=$8,version=version+1,status='pending',approved_version=NULL,updated_at=now() WHERE id=$1 AND user_id=$2 AND version=$3 AND status NOT IN ('applied','reverted')`, id, u.ID, body.Version, input.Title, input.Payload, input.Evidence, before, preview)
	if err != nil {
		return err
	}
	if result.RowsAffected() != 1 {
		return failure(409, "draft_version_conflict")
	}
	if status == "rejected" {
		if err = agentNotify(r.Context(), tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	return s.agentBookGetDraft(w, r, u)
}

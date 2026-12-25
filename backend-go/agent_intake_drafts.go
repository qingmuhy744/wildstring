package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type agentIntakePayload struct {
	ItemID    string         `json:"item_id"`
	Version   int            `json:"version"`
	Overrides map[string]any `json:"overrides"`
}
type agentIntakeInput struct {
	Kind      string             `json:"kind"`
	Title     string             `json:"title"`
	Payload   agentIntakePayload `json:"payload"`
	Evidence  []agentEvidence    `json:"evidence"`
	LibraryID string             `json:"library_id"`
}

func (s *server) agentCreateIntakeDraft(r *http.Request, u user, raw json.RawMessage) (json.RawMessage, string, error) {
	if err := musicDeletePermission(u); err != nil {
		return nil, "", err
	}
	var input agentIntakeInput
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, "", err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Kind != "intake" || input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Payload.ItemID == "" || input.Payload.Version < 1 || input.Payload.Overrides == nil || len(input.Evidence) > 20 {
		return nil, "", failure(422, "agent_invalid_input")
	}
	if err := validateMusicOverrides(input.Payload.Overrides); err != nil {
		return nil, "", err
	}
	for _, evidence := range input.Evidence {
		test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{evidence}}
		if err := validateDraftInput(&test); err != nil {
			return nil, "", err
		}
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	library := selectedLibrary(r)
	if input.LibraryID != "" {
		if library != "" && library != input.LibraryID {
			return nil, "", failure(404, "intake_not_found")
		}
		library = input.LibraryID
	}
	var item musicReview
	row := tx.QueryRow(ctx, `SELECT `+musicReviewColumns+` FROM music_intake_reviews WHERE id=$4 AND library_id IN (SELECT l.id FROM libraries l WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3))`, u.ID, u.Profile, library, input.Payload.ItemID)
	item, err = readMusicReview(row)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, "", failure(404, "intake_not_found")
	}
	if err != nil {
		return nil, "", err
	}
	if item.State != "review" || item.Version != input.Payload.Version {
		return nil, "", failure(409, "metadata_version_conflict")
	}
	before := object{"item_id": item.ID, "library_id": item.Library, "version": item.Version, "metadata": agentEditableFields(item.Metadata), "issues": item.Issues}
	beforeRaw, _ := json.Marshal(before)
	payload, _ := json.Marshal(input.Payload)
	evidence, _ := json.Marshal(input.Evidence)
	if input.Evidence == nil {
		evidence = []byte(`[]`)
	}
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values) VALUES($1,$2,'intake',$3,$4,$5,$6)`, id, u.ID, input.Title, payload, evidence, beforeRaw); err != nil {
		return nil, "", err
	}
	if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
		return nil, "", err
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, "", err
	}
	doc, err := s.agentDraft(ctx, u, id)
	return doc, id, err
}

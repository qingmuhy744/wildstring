package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const albumDraftKind = "album_metadata"

type albumDraftChange struct {
	Album       string `json:"album_id"`
	Version     int    `json:"metadata_version"`
	Description string `json:"description"`
}

type albumDraftState struct {
	albumDraftChange
	Title   string   `json:"album_title"`
	Artists []string `json:"artists"`
	Library string   `json:"library_id"`
	Tracks  []string `json:"-"`
}

func parseAlbumDraft(raw json.RawMessage) (albumDraftChange, error) {
	var payload struct {
		Album       string  `json:"album_id"`
		Version     *int    `json:"metadata_version"`
		Description *string `json:"description"`
	}
	if err := decodeScopedArgs(raw, &payload); err != nil {
		return albumDraftChange{}, err
	}
	if payload.Album == "" || len(payload.Album) > 128 || payload.Version == nil || *payload.Version < 0 || payload.Description == nil {
		return albumDraftChange{}, failure(422, "agent_invalid_input")
	}
	text, err := cleanAlbumDescription(*payload.Description)
	return albumDraftChange{payload.Album, *payload.Version, text}, err
}

// Resolve the display name and artists from the same visible album as the catalog.
func currentDraftAlbum(ctx context.Context, tx pgx.Tx, u user, library, album string) (albumDraftState, error) {
	var state albumDraftState
	if err := agentReviewPermission(u); err != nil {
		return state, err
	}
	state.Album = album
	err := tx.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`), album AS (
 SELECT library_id,min(metadata->>'album') AS title,(array_agg(metadata->'album_artists' ORDER BY id))[1] AS artists,array_agg(id ORDER BY id) AS ids
 FROM visible WHERE metadata->>'status'='available' AND metadata->>'album_id'=$4 GROUP BY library_id)
 SELECT a.library_id,a.title,a.artists,a.ids,coalesce(m.version,0),coalesce(m.description,'') FROM album a
 LEFT JOIN music_album_metadata m ON m.library_id=a.library_id AND m.album_id=$4`, u.ID, u.Profile, library, album).Scan(&state.Library, &state.Title, &state.Artists, &state.Tracks, &state.Version, &state.Description)
	if errors.Is(err, pgx.ErrNoRows) {
		return state, failure(404, "album_not_found")
	}
	return state, err
}

func albumDraftPreview(before albumDraftState, change albumDraftChange) (string, error) {
	if before.Version != change.Version {
		return "", failure(409, "album_metadata_version_conflict")
	}
	if before.Description == change.Description {
		return "", failure(422, "agent_invalid_input")
	}
	return alignmentDigest([]any{before, change}), nil
}

func (s *server) createAlbumDraft(r *http.Request, u user, raw json.RawMessage, tool bool) (any, error) {
	var input struct {
		Kind     string          `json:"kind"`
		Library  string          `json:"library_id"`
		Title    string          `json:"title"`
		Payload  json.RawMessage `json:"payload"`
		Evidence []agentEvidence `json:"evidence"`
		Key      string          `json:"idempotency_key"`
		Summary  *bool           `json:"summary"`
	}
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Key != "" && !validDraftKey(input.Key) {
		return nil, failure(422, "agent_invalid_input")
	}
	if err := validateDraftEvidence(input.Evidence); err != nil {
		return nil, err
	}
	if input.Evidence == nil {
		input.Evidence = []agentEvidence{}
	}
	change, err := parseAlbumDraft(input.Payload)
	if err != nil {
		return nil, err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	before, err := currentDraftAlbum(ctx, tx, u, selectedLibrary(agentToolLibrary(r, input.Library)), change.Album)
	if err != nil {
		return nil, err
	}
	id := newID("album_")
	existing := false
	var fingerprint *string
	if input.Key != "" {
		id = importID(albumDraftKind, u.ID, input.Key)
		initial := alignmentDigest([]any{albumDraftKind, before.Library, input.Title, change})
		fingerprint = &initial
		var same bool
		err = tx.QueryRow(ctx, `SELECT creation_fingerprint=$3 FROM go_agent_drafts d WHERE id=$1 AND user_id=$2 AND `+visibleRevision, id, u.ID, initial).Scan(&same)
		if err == nil {
			if !same {
				return nil, failure(409, "draft_idempotency_conflict")
			}
			existing = true
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return nil, err
		}
	}
	if !existing {
		digest, err := albumDraftPreview(before, change)
		if err != nil {
			return nil, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,preview_digest,creation_fingerprint) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)`, id, u.ID, albumDraftKind, input.Title, change, input.Evidence, before, digest, fingerprint); err != nil {
			return nil, err
		}
		if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
			return nil, err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, err
	}
	doc, err := s.agentDraft(ctx, u, id)
	if err != nil || !tool {
		return doc, err
	}
	var result any = doc
	if !existing {
		result, err = s.agentMaybeAutoApply(r, u, id, albumDraftKind, doc)
		if err != nil {
			return nil, err
		}
	}
	if input.Summary != nil && !*input.Summary {
		return result, nil
	}
	var summary object
	if err = json.Unmarshal(result.(json.RawMessage), &summary); err != nil {
		return nil, err
	}
	delete(summary, "payload")
	delete(summary, "before")
	delete(summary, "evidence")
	return summary, nil
}

type albumDraftUndo struct {
	Kind    string           `json:"kind"`
	Library string           `json:"library_id"`
	Before  albumDraftChange `json:"before"`
	Tracks  []string         `json:"track_ids"`
}

func revertDraftAlbum(ctx context.Context, tx pgx.Tx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	var undo albumDraftUndo
	if err := json.Unmarshal(row.Raw, &undo); err != nil {
		return err
	}
	before := undo.Before
	current, err := currentDraftAlbum(ctx, tx, u, undo.Library, before.Album)
	if err != nil {
		return err
	}
	logical := current.Version
	key := "album:" + before.Album
	if previous, ok := alias[key]; ok && previous.physical == current.Version {
		logical = previous.logical
	}
	if logical != before.Version+1 {
		return agentRevertConflict{ObjectID: before.Album, Reason: "version_conflict", Expected: before.Version + 1, Current: &logical}
	}
	if err = saveAlbumDescription(ctx, tx, undo.Library, before.Album, before.Description, &current.Version, u.ID, "agent_revert", row.ID); err != nil {
		return err
	}
	alias[key] = agentRevertAlias{logical: before.Version, physical: current.Version + 1}
	return finishDraftRevert(ctx, tx, u, row, before.Album)
}

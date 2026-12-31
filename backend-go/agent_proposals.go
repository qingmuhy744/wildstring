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

// Apply the same live library checks to details, retries, lists and notifications.
// Earlier drafts do not store a library ID, so resolve it from the target tracks.
const visibleMusicDraft = `(d.kind IS NULL OR d.kind NOT IN ('metadata','metadata_batch') OR NOT EXISTS (
 SELECT 1 FROM jsonb_array_elements(CASE WHEN d.kind='metadata_batch' THEN d.payload->'items'
 ELSE jsonb_build_array(d.payload) END) target
 WHERE NOT EXISTS(SELECT 1 FROM tracks mt JOIN libraries ml ON ml.id=mt.library_id
 JOIN user_library_access g ON g.library_id=ml.id AND g.user_id=d.user_id WHERE mt.id=target->>'track_id' AND ml.enabled AND g.role IN ('editor','manager'))))`

type agentProposal struct {
	Kind      string          `json:"kind"`
	Title     string          `json:"title"`
	LibraryID string          `json:"library_id"`
	Payload   json.RawMessage `json:"payload"`
	Evidence  []agentEvidence `json:"evidence"`
	Key       *string         `json:"idempotency_key"`
	Summary   *bool           `json:"summary"`
}

// Preserve the original sorted, compact request representation across imports,
// including requests that have since been edited or expanded into a batch.
func agentCreationFingerprint(kind, library, title string, raw json.RawMessage) string {
	var selected any
	if library != "" {
		selected = library
	}
	var payload any
	_ = json.Unmarshal(raw, &payload)
	var encoded strings.Builder
	encoder := json.NewEncoder(&encoded)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode([]any{kind, selected, title, payload})
	return tokenHash(sqliteASCIIJSON(strings.TrimSuffix(encoded.String(), "\n")))
}

// Claim the creation key before checking mutable versions. A concurrent retry
// waits for the same transaction and never applies or notifies a second time.
func (input agentProposal) reserve(ctx context.Context, tx pgx.Tx, u user, library string) (string, bool, error) {
	id, err := agentID()
	if err != nil {
		return "", false, err
	}
	var fingerprint *string
	if input.Key != nil {
		if input.Kind == albumDraftKind {
			// Album drafts created before creation_key used this deterministic ID.
			id = importID(albumDraftKind, u.ID, *input.Key)
		}
		initial := agentCreationFingerprint(input.Kind, library, input.Title, input.Payload)
		fingerprint = &initial
	}
	result, err := tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,creation_key,creation_fingerprint)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT DO NOTHING`, id, u.ID, input.Kind, input.Title, input.Payload, input.Evidence, input.Key, fingerprint)
	if err != nil || result.RowsAffected() == 1 {
		return id, true, err
	}
	var existing *string
	var original, legacyAlbum bool
	err = tx.QueryRow(ctx, `SELECT id,creation_fingerprint,creation_key IS NULL AND kind='album_metadata',version=1 AND kind=$4 AND title=$5 AND payload=$6::jsonb
 FROM go_agent_drafts d WHERE user_id=$1 AND (creation_key=$2 OR id=$3) AND `+visibleRevision, u.ID, input.Key, id, input.Kind, input.Title, input.Payload).Scan(&id, &existing, &legacyAlbum, &original)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", false, failure(404, "draft_not_found")
	}
	if err != nil {
		return "", false, err
	}
	if legacyAlbum {
		previous := alignmentDigest([]any{input.Kind, library, input.Title, input.Payload})
		fingerprint = &previous
	}
	if (existing == nil && !original) || (existing != nil && *existing != *fingerprint) {
		return "", false, failure(409, "draft_idempotency_conflict")
	}
	return id, false, nil
}

func (s *server) createAgentProposal(r *http.Request, u user, raw json.RawMessage, tool bool, observed map[string]bool) (any, string, error) {
	var input agentProposal
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, "", err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Key != nil && !validDraftKey(*input.Key) {
		return nil, "", failure(422, "agent_invalid_input")
	}
	if input.Evidence == nil {
		input.Evidence = []agentEvidence{}
	}
	if input.Kind != "playlist" {
		if input.Kind == reviewKindBookTranscript {
			if err := s.agentRequireScope(r, u, "books:review"); err != nil {
				return nil, "", err
			}
			if len(input.Evidence) == 0 {
				return nil, "", failure(422, "agent_invalid_input")
			}
		} else if input.Kind == reviewKindPodcastTranscript {
			if err := agentPodcastReviewManager(u); err != nil {
				return nil, "", err
			}
		} else if err := agentReviewPermission(u); err != nil {
			return nil, "", err
		}
		if err := validateDraftEvidence(input.Evidence); err != nil {
			return nil, "", err
		}
	}
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	r = agentToolLibrary(r, input.LibraryID)
	library := selectedLibrary(r)
	var playlist agentPlaylistPayload
	var album albumDraftChange
	var state albumDraftState
	var batch agentMetadataBatch
	var review bookTranscriptReview
	switch input.Kind {
	case reviewKindBookTranscript:
		library = ""
		if err = decodeScopedArgs(input.Payload, &review); err != nil {
			return nil, "", err
		}
		if review.Reference != "" {
			if err = s.agentRequireScope(r, u, "books:text"); err != nil {
				return nil, "", err
			}
		}
		if observed != nil && (!observed[review.Book] || !observed[review.Job] || review.Reference != "" && !observed[review.Reference]) {
			return nil, "", failure(422, "agent_book_not_observed")
		}
	case "playlist":
		if err = decodeScopedArgs(input.Payload, &playlist); err != nil {
			return nil, "", err
		}
		draft := agentDraftInput{Kind: input.Kind, Title: input.Title, Payload: playlist, Evidence: input.Evidence}
		if err = validateDraftInput(&draft); err != nil {
			return nil, "", err
		}
		playlist = draft.Payload
		if observed != nil {
			for _, id := range append(playlist.TrackIDs, playlist.AddTrackIDs...) {
				if !observed[id] {
					return nil, "", failure(422, "agent_track_not_observed")
				}
			}
		}
	case albumDraftKind:
		album, err = parseAlbumDraft(input.Payload)
		if err != nil {
			return nil, "", err
		}
		if observed != nil && !observed[album.Album] {
			return nil, "", failure(422, "agent_album_not_observed")
		}
		state, err = currentDraftAlbum(ctx, tx, u, library, album.Album)
		if err != nil {
			return nil, "", err
		}
		library = state.Library
		input.Payload, _ = json.Marshal(album)
	case "metadata", "metadata_batch":
		batch, err = parseAgentMetadata(input.Kind, input.Payload)
		if err != nil {
			return nil, "", err
		}
		if observed != nil {
			for _, item := range batch.Items {
				if !observed[item.TrackID] {
					return nil, "", failure(422, "agent_track_not_observed")
				}
				if item.SourceID != "" && !observed[item.SourceID] {
					return nil, "", failure(422, "agent_candidate_not_observed")
				}
			}
		}
		if library == "" && input.Key != nil {
			err = tx.QueryRow(ctx, `WITH visible AS (`+visibleTracks+`) SELECT library_id FROM visible WHERE id=$4`, u.ID, u.Profile, library, batch.Items[0].TrackID).Scan(&library)
			if errors.Is(err, pgx.ErrNoRows) {
				return nil, "", failure(404, "track_not_found")
			}
			if err != nil {
				return nil, "", err
			}
		}
	default:
		return nil, "", failure(422, "agent_invalid_input")
	}
	id, created, err := input.reserve(ctx, tx, u, library)
	if err != nil {
		return nil, "", err
	}
	if created {
		var payload, before any
		var digest string
		switch input.Kind {
		case reviewKindBookTranscript:
			payload = review
			_, before, err = review.check(ctx, tx, u, false)
			digest = alignmentDigest([]any{before, payload})
		case "playlist":
			payload = playlist
			before, err = agentPlaylistBefore(ctx, tx, u, playlist, library)
		case albumDraftKind:
			payload, before = album, state
			digest, err = albumDraftPreview(state, album)
		case "metadata", "metadata_batch":
			payload, before, digest, err = s.previewAgentMetadata(r, tx, u, input.Kind, batch)
		}
		if err != nil {
			return nil, "", err
		}
		if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET payload=$2,before_values=$3,preview_digest=nullif($4,'') WHERE id=$1`, id, payload, before, digest); err != nil {
			return nil, "", err
		}
		if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
			return nil, "", err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, "", err
	}
	doc, err := s.agentDraft(ctx, u, id)
	if err != nil || !tool {
		return doc, id, err
	}
	var result any = doc
	if created {
		result, err = s.agentMaybeAutoApply(r, u, id, input.Kind, doc)
		if err != nil {
			return nil, "", err
		}
	}
	result, err = agentDraftProjection(result, input.Summary)
	return result, id, err
}

func agentDraftProjection(result any, summary *bool) (any, error) {
	if summary != nil && !*summary {
		return result, nil
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	var draft object
	if err = json.Unmarshal(data, &draft); err != nil {
		return nil, err
	}
	summarizeAgentDraft(draft)
	return draft, nil
}

func summarizeAgentDraft(draft map[string]any) {
	if draft["status"] == "pending" || draft["status"] == "approved" {
		payload, _ := draft["payload"].(map[string]any)
		items, _ := payload["items"].([]any)
		switch draft["kind"] {
		case "metadata_batch", "lyrics_batch":
			draft["track_count"] = len(items)
		case "playlist":
			if payload["operation"] != "patch" {
				tracks, _ := payload["track_ids"].([]any)
				draft["track_count"] = len(tracks)
			}
		case "book_curation_batch":
			draft["book_count"] = len(items)
		case "cover":
			if payload["book_id"] != nil {
				draft["book_count"] = 1
			}
			if payload["podcast_id"] != nil {
				draft["podcast_count"] = 1
			}
			if targets, ok := payload["targets"].([]any); ok {
				draft["track_count"] = len(targets)
			}
		}
	}
	delete(draft, "payload")
	delete(draft, "before")
	delete(draft, "before_values")
	delete(draft, "evidence")
	result, _ := draft["result"].(map[string]any)
	for field, count := range map[string]string{"track_ids": "track_count", "library_ids": "library_count", "book_ids": "book_count", "superseded_draft_ids": "superseded_count"} {
		if ids, ok := result[field].([]any); ok {
			result[count] = len(ids)
		}
		delete(result, field)
	}
	for _, field := range []string{"metadata_versions", "versions"} {
		if versions, ok := result[field].(map[string]any); ok && result["track_count"] == nil {
			result["track_count"] = len(versions)
		}
		delete(result, field)
	}
	delete(result, "rules")
}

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

func (s *server) agentPatchGeneralDraft(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version  int              `json:"version"`
		Title    *string          `json:"title"`
		Payload  json.RawMessage  `json:"payload"`
		Evidence *[]agentEvidence `json:"evidence"`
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
	var kind, title, status string
	var version int
	var payload, before, evidence json.RawMessage
	var digest *string
	err = tx.QueryRow(ctx, `SELECT kind,title,status,version,payload,before_values,evidence,preview_digest FROM go_agent_drafts WHERE id=$1 AND user_id=$2 FOR UPDATE`, r.PathValue("draft"), u.ID).Scan(&kind, &title, &status, &version, &payload, &before, &evidence, &digest)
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
		title = strings.TrimSpace(*body.Title)
		if title == "" || utf8.RuneCountInString(title) > 200 {
			return failure(422, "agent_invalid_input")
		}
	}
	if body.Evidence != nil {
		if len(*body.Evidence) > 20 {
			return failure(422, "agent_invalid_input")
		}
		for _, entry := range *body.Evidence {
			test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{entry}}
			if err = validateDraftInput(&test); err != nil {
				return err
			}
		}
		evidence, _ = json.Marshal(body.Evidence)
	}
	if kind == albumDraftKind {
		if len(body.Payload) > 0 {
			payload = body.Payload
		}
		change, parseErr := parseAlbumDraft(payload)
		if parseErr != nil {
			return parseErr
		}
		state, readErr := currentDraftAlbum(ctx, tx, u, selectedLibrary(r), change.Album)
		if readErr != nil {
			return readErr
		}
		preview, checkErr := albumDraftPreview(state, change)
		if checkErr != nil {
			return checkErr
		}
		before, _ = json.Marshal(state)
		payload, _ = json.Marshal(change)
		digest = &preview
	} else if len(body.Payload) > 0 && string(body.Payload) != "null" {
		switch kind {
		case "metadata", "metadata_batch":
			if err = agentReviewPermission(u); err != nil {
				return err
			}
			items, parseErr := parseAgentMetadataItems(kind, body.Payload)
			if parseErr != nil {
				return parseErr
			}
			entries := []object{}
			for _, item := range items {
				track, findErr := findTrack(ctx, tx, catalogArgs(r, u), item.TrackID)
				if findErr != nil {
					return findErr
				}
				current, observed, overrides, loadErr := loadMetadataEdit(ctx, tx, item.TrackID)
				if loadErr != nil {
					return loadErr
				}
				if current != item.MetadataVersion {
					return failure(409, "metadata_version_conflict")
				}
				effective := agentEditableFields(observed)
				for key, value := range agentEditableFields(overrides) {
					effective[key] = value
				}
				var metadata struct {
					Title string `json:"title"`
				}
				_ = json.Unmarshal(track.Metadata, &metadata)
				entries = append(entries, object{"track_id": item.TrackID, "title": metadata.Title, "metadata_version": current, "effective": effective, "overrides": agentEditableFields(overrides)})
			}
			var preview any = object{"count": len(entries), "items": entries}
			if kind == "metadata" {
				preview = entries[0]["effective"]
			}
			if coverID := metadataCoverID(kind, body.Payload); coverID != "" {
				cover, coverErr := s.agentCoverDraft(ctx, tx, u, coverID, true)
				if coverErr != nil {
					return coverErr
				}
				if _, coverErr = s.agentValidateCover(ctx, tx, r, u, cover); coverErr != nil {
					return coverErr
				}
				preview.(object)["cover"] = coverDraftDoc(cover)
			}
			before, _ = json.Marshal(preview)
			value := tokenHash(string(before))
			digest = &value
		case "lyrics":
			if err = userOwner(u); err != nil {
				return err
			}
			var value agentLyricPayload
			if err = decodeScopedArgs(body.Payload, &value); err != nil {
				return err
			}
			if value.CandidateID == "" || value.Version < 1 || len(value.FileVersion) != 64 || value.Offset < -60000 || value.Offset > 60000 {
				return failure(422, "agent_invalid_input")
			}
			var trackID, fileVersion string
			var candidateVersion, current int
			var candidateData object
			var candidateLyrics normalizedPluginLyrics
			err = tx.QueryRow(ctx, `SELECT track_id,data->>'file_version',(data->>'lyrics_version')::int,data,normalized FROM plugin_lyric_candidates WHERE id=$1`, value.CandidateID).Scan(&trackID, &fileVersion, &candidateVersion, &candidateData, &candidateLyrics)
			if errors.Is(err, pgx.ErrNoRows) {
				return failure(404, "lyric_candidate_not_found")
			}
			if err != nil {
				return err
			}
			track, findErr := findTrack(ctx, tx, catalogArgs(r, u), trackID)
			if findErr != nil {
				return findErr
			}
			if err = tx.QueryRow(ctx, `SELECT lyrics_version FROM tracks WHERE id=$1`, trackID).Scan(&current); err != nil {
				return err
			}
			if current != value.Version || candidateVersion != current {
				return failure(409, "lyrics_version_conflict")
			}
			if fileVersion != value.FileVersion || fileVersion != pluginTrackVersion(trackID, track) {
				return failure(409, "track_changed")
			}
			preview, stateErr := s.musicLyricsState(r, trackID, track, tx)
			if stateErr != nil {
				return stateErr
			}
			var metadata struct {
				Title string `json:"title"`
			}
			_ = json.Unmarshal(track.Metadata, &metadata)
			preview["title"], preview["provider"], preview["match"] = metadata.Title, candidateData["plugin_id"], candidateData["match"]
			if effective, ok := preview["effective"].(lyricsValue); ok {
				preview["current_lines"] = effective.Lines
			}
			preview["candidate_lines"], preview["candidate_quality"] = candidateLyrics.Lines, lyricQuality(candidateLyrics)
			before, _ = json.Marshal(preview)
			digest = nil
		case "lyrics_batch":
			if err = userOwner(u); err != nil {
				return err
			}
			var value agentLyricBatchPayload
			if err = decodeScopedArgs(body.Payload, &value); err != nil {
				return err
			}
			preview, previewErr := s.agentBuildLyricBatchPreview(r, tx, u, value, "")
			if previewErr != nil {
				return previewErr
			}
			before, _ = json.Marshal(preview)
			valueDigest := tokenHash(string(before))
			digest = &valueDigest
		case "intake":
			if err = musicDeletePermission(u); err != nil {
				return err
			}
			var value agentIntakePayload
			if err = decodeScopedArgs(body.Payload, &value); err != nil {
				return err
			}
			if value.ItemID == "" || value.Version < 1 || value.Overrides == nil {
				return failure(422, "agent_invalid_input")
			}
			if err = validateMusicOverrides(value.Overrides); err != nil {
				return err
			}
			row := tx.QueryRow(ctx, `SELECT `+musicReviewColumns+` FROM music_intake_reviews WHERE id=$4 AND library_id IN (SELECT l.id FROM libraries l WHERE `+allowedLibrary+` AND ($3='' OR l.id=$3))`, u.ID, u.Profile, selectedLibrary(r), value.ItemID)
			item, readErr := readMusicReview(row)
			if errors.Is(readErr, pgx.ErrNoRows) {
				return failure(404, "intake_not_found")
			}
			if readErr != nil {
				return readErr
			}
			if item.State != "review" || item.Version != value.Version {
				return failure(409, "metadata_version_conflict")
			}
			before, _ = json.Marshal(object{"item_id": item.ID, "library_id": item.Library, "version": item.Version, "metadata": agentEditableFields(item.Metadata), "issues": item.Issues})
			digest = nil
		default:
			return failure(422, "agent_invalid_input")
		}
		payload = body.Payload
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET title=$3,payload=$4,evidence=$5,before_values=$6,preview_digest=$7,version=version+1,status='pending',approved_version=NULL,updated_at=now() WHERE id=$1 AND user_id=$2`, r.PathValue("draft"), u.ID, title, payload, evidence, before, digest); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}

type agentCoverPatchContext struct{}

func (s *server) agentPatchCoverDraft(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		Version  int              `json:"version"`
		Title    *string          `json:"title"`
		Payload  json.RawMessage  `json:"payload"`
		Evidence *[]agentEvidence `json:"evidence"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Payload) > 0 && string(body.Payload) != "null" {
		return s.agentPatchCoverPayload(w, r, u, body.Version, body.Title, body.Payload, body.Evidence)
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	draft, err := s.agentCoverDraft(ctx, tx, u, r.PathValue("draft"), true)
	if err != nil {
		return err
	}
	if draft.Version != body.Version || draft.Status == "applied" || draft.Status == "reverted" {
		return failure(409, "draft_version_conflict")
	}
	title := draft.Title
	if body.Title != nil {
		title = strings.TrimSpace(*body.Title)
		if title == "" || utf8.RuneCountInString(title) > 200 {
			return failure(422, "agent_invalid_input")
		}
	}
	evidence := draft.Evidence
	if body.Evidence != nil {
		if len(*body.Evidence) > 20 {
			return failure(422, "agent_invalid_input")
		}
		for _, entry := range *body.Evidence {
			test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{entry}}
			if err = validateDraftInput(&test); err != nil {
				return err
			}
		}
		evidence, _ = json.Marshal(body.Evidence)
	}
	if _, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET title=$2,evidence=$3,status='pending',approved_version=NULL,version=version+1,updated_at=now() WHERE id=$1`, draft.ID, title, evidence); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.agentGetDraft(w, r, u)
}

func (s *server) agentPatchCoverPayload(w http.ResponseWriter, r *http.Request, u user, version int, title *string, payload json.RawMessage, evidence *[]agentEvidence) error {
	ctx := r.Context()
	old, err := s.agentCoverDraft(ctx, s.db, u, r.PathValue("draft"), false)
	if err != nil {
		return err
	}
	if old.Version != version || old.Status == "applied" || old.Status == "reverted" {
		return failure(409, "draft_version_conflict")
	}
	name := old.Title
	if title != nil {
		name = strings.TrimSpace(*title)
	}
	if name == "" || utf8.RuneCountInString(name) > 200 {
		return failure(422, "agent_invalid_input")
	}
	var entries []agentEvidence
	if err = json.Unmarshal(old.Evidence, &entries); err != nil {
		return err
	}
	if evidence != nil {
		entries = *evidence
	}
	requestBody, err := json.Marshal(object{"kind": "cover", "title": name, "payload": payload, "evidence": entries})
	if err != nil {
		return err
	}
	clone := r.Clone(context.WithValue(ctx, agentCoverPatchContext{}, true))
	prepared, err := agentCallHandler(clone, u, s.agentPrepareCoverDraft, "/api/v1/agent/metadata-review/cover", string(requestBody), nil, nil)
	if err != nil {
		return err
	}
	var created struct {
		ID string `json:"id"`
	}
	encoded, _ := json.Marshal(prepared)
	if err = json.Unmarshal(encoded, &created); err != nil {
		return err
	}
	fresh, err := s.agentCoverDraft(ctx, s.db, u, created.ID, false)
	if err != nil {
		return err
	}
	keep := false
	defer func() {
		if !keep {
			_, _ = s.db.Exec(context.Background(), `DELETE FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2`, fresh.ID, u.ID)
			_ = s.media.Remove(fresh.ImagePath)
		}
	}()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	current, err := s.agentCoverDraft(ctx, tx, u, old.ID, true)
	if err != nil {
		return err
	}
	if current.Version != version || current.Status == "applied" || current.Status == "reverted" {
		return failure(409, "draft_version_conflict")
	}
	result, err := tx.Exec(ctx, `UPDATE go_agent_cover_drafts AS d SET title=n.title,suggestion_id=n.suggestion_id,candidate_digest=n.candidate_digest,source_track_id=n.source_track_id,source_version=n.source_version,provider=n.provider,release_id=n.release_id,targets=n.targets,image_path=n.image_path,image_sha256=n.image_sha256,preview_digest=n.preview_digest,before_values=n.before_values,evidence=n.evidence,status='pending',approved_version=NULL,version=d.version+1,updated_at=now() FROM go_agent_cover_drafts n WHERE d.id=$1 AND d.user_id=$2 AND n.id=$3 AND n.user_id=$2`, old.ID, u.ID, fresh.ID)
	if err != nil {
		return err
	}
	if result.RowsAffected() != 1 {
		return failure(404, "draft_not_found")
	}
	if _, err = tx.Exec(ctx, `DELETE FROM go_agent_cover_drafts WHERE id=$1 AND user_id=$2`, fresh.ID, u.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	keep = true
	_ = s.media.Remove(current.ImagePath)
	return s.agentGetDraft(w, r, u)
}

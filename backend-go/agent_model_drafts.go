package main

import (
	"encoding/json"
	"net/http"
)

func observeAgentIDs(value any, observed map[string]bool) {
	switch value := value.(type) {
	case map[string]any:
		for key, item := range value {
			if key == "id" || key == "track_id" || key == "candidate_id" || key == "item_id" || key == "book_id" || key == "job_id" || key == "reference_book_id" {
				if id, ok := item.(string); ok && id != "" {
					observed[id] = true
				}
			}
			observeAgentIDs(item, observed)
		}
	case []any:
		for _, item := range value {
			observeAgentIDs(item, observed)
		}
	}
}
func (s *server) agentCreateModelDraft(r *http.Request, u user, raw json.RawMessage, observed map[string]bool) (any, string, error) {
	var envelope struct {
		Kind    string          `json:"kind"`
		Payload json.RawMessage `json:"payload"`
	}
	if err := json.Unmarshal(raw, &envelope); err != nil {
		return nil, "", failure(422, "agent_invalid_input")
	}
	switch envelope.Kind {
	case "playlist", "metadata", "metadata_batch", albumDraftKind, reviewKindBookTranscript:
		return s.createAgentProposal(r, u, raw, true, observed)
	case "lyrics":
		var payload agentLyricPayload
		if err := decodeScopedArgs(envelope.Payload, &payload); err != nil {
			return nil, "", err
		}
		if !observed[payload.CandidateID] {
			return nil, "", failure(422, "agent_candidate_not_observed")
		}
		doc, id, err := s.agentCreateLyricDraft(r, u, raw)
		if err != nil {
			return nil, "", err
		}
		result, err := s.agentMaybeAutoApply(r, u, id, envelope.Kind, doc)
		return result, id, err
	case "book_curation":
		var payload struct {
			BookID string `json:"book_id"`
		}
		if json.Unmarshal(envelope.Payload, &payload) != nil || !observed[payload.BookID] {
			return nil, "", failure(422, "agent_book_not_observed")
		}
		doc, id, err := s.agentCreateBookDraft(r, u, raw)
		return doc, id, err
	case "cover":
		var payload agentCoverPayload
		if json.Unmarshal(envelope.Payload, &payload) != nil {
			return nil, "", failure(422, "agent_invalid_input")
		}
		if payload.SuggestionID != "" && !observed[payload.SuggestionID] {
			return nil, "", failure(422, "agent_candidate_not_observed")
		}
		if payload.SourceTrackID != "" && !observed[payload.SourceTrackID] {
			return nil, "", failure(422, "agent_track_not_observed")
		}
		for _, id := range []string{payload.TrackID, payload.AlbumID, payload.BookID, payload.PodcastID, payload.UploadAssetID} {
			if id != "" && !observed[id] {
				return nil, "", failure(422, "agent_candidate_not_observed")
			}
		}
		for _, target := range payload.Targets {
			if !observed[target.TrackID] {
				return nil, "", failure(422, "agent_track_not_observed")
			}
		}
		doc, err := agentCallHandler(r, u, s.agentPrepareCoverDraft, "/api/v1/agent/drafts", string(raw), nil, nil)
		if err != nil {
			return nil, "", err
		}
		var result struct {
			ID string `json:"id"`
		}
		data, _ := json.Marshal(doc)
		if err = json.Unmarshal(data, &result); err != nil {
			return nil, "", err
		}
		applied, err := s.agentMaybeAutoApply(r, u, result.ID, "cover", doc)
		return applied, result.ID, err
	default:
		return nil, "", failure(422, "agent_invalid_input")
	}
}

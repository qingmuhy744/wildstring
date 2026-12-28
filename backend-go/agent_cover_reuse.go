package main

import (
	"encoding/json"
	"net/http"
)

func (s *server) agentPrepareReusedCover(r *http.Request, u user, title, sourceID string, version int, requested []agentCoverRequestedTarget, evidence []agentEvidence) (object, error) {
	ctx := r.Context()
	source, err := findTrack(ctx, s.db, catalogArgs(r, u), sourceID)
	if err != nil {
		return nil, err
	}
	if source.CoverPath == nil || source.Status != "available" {
		return nil, failure(409, "cover_candidate_changed")
	}
	current, _, _, err := loadMetadataEdit(ctx, s.db, sourceID)
	if err != nil {
		return nil, err
	}
	if current != version {
		return nil, failure(409, "metadata_version_conflict")
	}
	var sourceMetadata map[string]any
	if err = json.Unmarshal(source.Metadata, &sourceMetadata); err != nil {
		return nil, err
	}
	album, _ := sourceMetadata["album_id"].(string)
	if album == "" {
		return nil, failure(409, "cover_candidate_changed")
	}
	image, err := s.media.ReadFile(*source.CoverPath)
	if err != nil || len(image) == 0 || len(image) > 20*1024*1024 {
		return nil, failure(409, "cover_candidate_changed")
	}
	targets := []agentCoverTarget{}
	seen := map[string]bool{}
	for _, target := range requested {
		if target.TrackID == "" || target.MetadataVersion < 1 || seen[target.TrackID] {
			return nil, failure(422, "agent_invalid_input")
		}
		seen[target.TrackID] = true
		track, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), target.TrackID)
		if err != nil {
			return nil, err
		}
		var metadata map[string]any
		if err = json.Unmarshal(track.Metadata, &metadata); err != nil {
			return nil, err
		}
		if track.LibraryID != source.LibraryID || metadata["album_id"] != album || track.Status != "available" {
			return nil, failure(409, "cover_candidate_changed")
		}
		current, _, _, err := loadMetadataEdit(ctx, s.db, target.TrackID)
		if err != nil {
			return nil, err
		}
		if current != target.MetadataVersion {
			return nil, failure(409, "metadata_version_conflict")
		}
		coverSource, _ := json.Marshal(metadata["cover_source"])
		hasCover, _ := metadata["has_cover"].(bool)
		targets = append(targets, agentCoverTarget{TrackID: target.TrackID, MetadataVersion: current, CoverPath: track.CoverPath, CoverSource: coverSource, HasCover: hasCover})
	}
	id, err := agentID()
	if err != nil {
		return nil, err
	}
	if err = s.media.MkdirAll("provider-covers", 0700); err != nil {
		return nil, err
	}
	path := "provider-covers/reuse-" + id
	if err = s.media.WriteFile(path, image, 0600); err != nil {
		return nil, err
	}
	keep := false
	defer func() {
		if !keep {
			_ = s.media.Remove(path)
		}
	}()
	digest := tokenHash(*source.CoverPath + "\x00" + string(image))
	candidate := providerCoverSuggestion{Track: sourceID, Provider: "album_track", Version: version}
	before := object{"track_id": sourceID, "title": sourceMetadata["title"], "provider": "album_track", "has_cover": sourceMetadata["has_cover"], "items": []object{}}
	doc, err := s.agentSaveCoverDraft(ctx, u, title, candidate, digest, targets, path, before, evidence)
	if err != nil {
		return nil, err
	}
	keep = true
	return doc, nil
}

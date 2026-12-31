package main

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"maps"
	"net/http"
	"slices"

	"github.com/jackc/pgx/v5"
)

type agentMetadataItem struct {
	TrackID         string         `json:"track_id"`
	MetadataVersion int            `json:"metadata_version"`
	Overrides       map[string]any `json:"overrides"`
	SourceID        string         `json:"source_suggestion_id,omitempty"`
	SourceDigest    string         `json:"source_digest,omitempty"`
}
type agentMetadataBatch struct {
	Items        []agentMetadataItem `json:"items"`
	AlbumIDs     []string            `json:"album_ids,omitempty"`
	CoverDraftID string              `json:"cover_draft_id,omitempty"`
	Shared       map[string]any      `json:"shared_overrides,omitempty"`
}
type agentMetadataSnapshotItem struct {
	TrackID        string         `json:"track_id"`
	BeforeVersion  int            `json:"before_version"`
	AppliedVersion int            `json:"applied_version"`
	Overrides      map[string]any `json:"overrides"`
}
type agentMetadataSnapshot struct {
	AppliedVersion int                         `json:"applied_version"`
	Kind           string                      `json:"kind"`
	Items          []agentMetadataSnapshotItem `json:"items"`
	Cover          *agentMetadataCoverSnapshot `json:"cover,omitempty"`
}
type agentMetadataCoverSnapshot struct {
	ID          string             `json:"id"`
	Targets     []agentCoverTarget `json:"targets"`
	AppliedPath string             `json:"applied_path"`
	HadOverride map[string]bool    `json:"had_override"`
}

func parseAgentMetadata(kind string, raw json.RawMessage) (agentMetadataBatch, error) {
	var batch agentMetadataBatch
	if kind == "metadata" {
		var item agentMetadataItem
		if err := decodeScopedArgs(raw, &item); err != nil {
			return batch, err
		}
		if item.SourceID != "" || item.SourceDigest != "" {
			return batch, failure(422, "agent_invalid_input")
		}
		batch.Items = []agentMetadataItem{item}
	} else if err := decodeScopedArgs(raw, &batch); err != nil {
		return batch, err
	}
	if len(batch.Items) == 0 || len(batch.Items) > 500 || len(batch.AlbumIDs) > 20 || len(batch.CoverDraftID) > 128 || batch.Shared != nil && len(batch.Shared) == 0 {
		return batch, failure(422, "agent_invalid_input")
	}
	albums := map[string]bool{}
	for _, id := range batch.AlbumIDs {
		if id == "" || len(id) > 128 || albums[id] {
			return batch, failure(422, "agent_invalid_input")
		}
		albums[id] = true
	}
	seen := map[string]bool{}
	for i := range batch.Items {
		item := &batch.Items[i]
		if item.TrackID == "" || len(item.TrackID) > 128 || item.MetadataVersion < 1 || seen[item.TrackID] {
			return batch, failure(422, "agent_invalid_input")
		}
		seen[item.TrackID] = true
		if item.SourceID != "" || item.SourceDigest != "" {
			if _, err := hex.DecodeString(item.SourceDigest); err != nil || len(item.SourceDigest) != 64 || item.SourceID == "" || len(item.SourceID) > 128 {
				return batch, failure(422, "agent_invalid_input")
			}
		}
		if batch.Shared != nil {
			merged := maps.Clone(batch.Shared)
			maps.Copy(merged, item.Overrides)
			item.Overrides = merged
		}
		if len(item.Overrides) == 0 || validateMusicOverrides(item.Overrides) != nil {
			return batch, failure(422, "agent_invalid_input")
		}
	}
	batch.Shared = nil
	return batch, nil
}

// Check the original candidate, including the selected field values, each time
// a proposal is previewed or applied. An ID alone cannot satisfy a release lock.
func (item agentMetadataItem) checkSource(ctx context.Context, tx pgx.Tx, metadata map[string]any, apply bool) (object, error) {
	keys := slices.Collect(maps.Keys(item.Overrides))
	if item.SourceID == "" {
		err := providerReleaseConflict(ctx, tx, item.TrackID, "", "", keys)
		var api apiError
		if errors.As(err, &api) && api.code == "album_release_lock_conflict" {
			return nil, failure(409, "album_release_lock_requires_source")
		}
		return nil, err
	}
	candidate, err := agentReviewCandidate(ctx, tx, item.SourceID, item.TrackID, apply)
	if err != nil {
		var api apiError
		if errors.As(err, &api) && api.status == 404 {
			return nil, failure(409, "metadata_candidate_changed")
		}
		return nil, err
	}
	if candidate.Status != "pending" || candidate.MetadataVersion != item.MetadataVersion || candidate.Digest != item.SourceDigest || !agentCandidateMatches(candidate, metadata) {
		return nil, failure(409, "metadata_candidate_changed")
	}
	fields, err := agentDecodeObject(candidate.Fields)
	if err != nil {
		return nil, err
	}
	for key, value := range item.Overrides {
		original, ok := fields[key]
		want, _ := json.Marshal(original)
		got, _ := json.Marshal(value)
		if !ok || !bytes.Equal(want, got) {
			return nil, failure(409, "metadata_candidate_changed")
		}
	}
	var match struct {
		ReleaseID string `json:"release_id"`
	}
	if err = json.Unmarshal(candidate.Match, &match); err != nil {
		return nil, err
	}
	if err = providerReleaseConflict(ctx, tx, item.TrackID, candidate.Provider, match.ReleaseID, keys); err != nil {
		return nil, err
	}
	source := object{"suggestion_id": candidate.ID, "provider": candidate.Provider}
	if candidate.SourceURL != nil {
		if _, err = providerCoverURL(*candidate.SourceURL); err == nil {
			source["url"] = *candidate.SourceURL
		}
	}
	return source, nil
}

type agentMetadataTarget struct {
	track     trackRecord
	overrides map[string]any
	before    object
}

// Rebuilding a historical snapshot only reads the member's data. Live previews and
// mutations require edit access on every target.
type lookupDraftTrack func(context.Context, queryable, []any, string) (trackRecord, error)

func (batch agentMetadataBatch) targets(ctx context.Context, tx pgx.Tx, u user, library string, apply bool, lookup lookupDraftTrack) ([]agentMetadataTarget, error) {
	targets := make([]agentMetadataTarget, 0, len(batch.Items))
	for _, item := range batch.Items {
		track, err := lookup(ctx, tx, []any{u.ID, u.Profile, library}, item.TrackID)
		if err != nil {
			return nil, err
		}
		if track.Status != "available" {
			return nil, failure(404, "track_not_found")
		}
		library = track.LibraryID
		version, observed, overrides, err := loadMetadataEdit(ctx, tx, item.TrackID)
		if err != nil {
			return nil, err
		}
		if version != item.MetadataVersion {
			return nil, failure(409, "metadata_version_conflict")
		}
		var metadata map[string]any
		if err = json.Unmarshal(track.Metadata, &metadata); err != nil {
			return nil, err
		}
		album, _ := metadata["album_id"].(string)
		if len(batch.AlbumIDs) > 0 && !slices.Contains(batch.AlbumIDs, album) {
			return nil, failure(409, "album_membership_changed")
		}
		source, err := item.checkSource(ctx, tx, metadata, apply)
		if err != nil {
			return nil, err
		}
		target := agentMetadataTarget{track: track, overrides: overrides}
		if !apply {
			effective := agentEditableFields(observed)
			editable := agentEditableFields(overrides)
			maps.Copy(effective, editable)
			target.before = object{"track_id": item.TrackID, "title": metadata["title"], "album_id": album, "metadata_version": version, "effective": effective, "overrides": editable, "source": source}
		}
		targets = append(targets, target)
	}
	if len(batch.AlbumIDs) > 0 {
		var count int
		if err := tx.QueryRow(ctx, `SELECT count(*) FROM tracks WHERE library_id=$1 AND NOT trashed AND metadata->>'status'='available' AND metadata->>'album_id'=ANY($2::text[])`, library, batch.AlbumIDs).Scan(&count); err != nil {
			return nil, err
		}
		if count != len(targets) {
			return nil, failure(409, "album_membership_changed")
		}
	}
	return targets, nil
}

func (batch agentMetadataBatch) preview(ctx context.Context, tx pgx.Tx, u user, library, kind string, lookup lookupDraftTrack) (any, object, error) {
	targets, err := batch.targets(ctx, tx, u, library, false, lookup)
	if err != nil {
		return nil, nil, err
	}
	if kind == "metadata" {
		return batch.Items[0], object(targets[0].before["effective"].(map[string]any)), nil
	}
	entries := make([]object, 0, len(targets))
	for _, target := range targets {
		entries = append(entries, target.before)
	}
	return batch, object{"count": len(entries), "items": entries}, nil
}

func (s *server) previewAgentMetadata(r *http.Request, tx pgx.Tx, u user, kind string, batch agentMetadataBatch) (any, any, string, error) {
	payload, before, err := batch.preview(r.Context(), tx, u, selectedLibrary(r), kind, findEditableTrack)
	if err != nil {
		return nil, nil, "", err
	}
	if batch.CoverDraftID != "" {
		cover, err := s.agentCoverDraft(r.Context(), tx, u, batch.CoverDraftID, true)
		if err != nil {
			return nil, nil, "", err
		}
		if cover.SourceTrack == "" {
			return nil, nil, "", failure(422, "agent_invalid_input")
		}
		if _, err = s.agentValidateCover(r.Context(), tx, catalogArgs(r, u), cover); err != nil {
			return nil, nil, "", err
		}
		before["cover"] = coverDraftDoc(cover)
	}
	return payload, before, alignmentDigest([]any{before, payload}), nil
}

func (s *server) agentApplyMetadataDraft(ctx context.Context, tx *eventTx, r *http.Request, u user, kind string, raw, beforeRaw []byte) ([]string, []byte, error) {
	if err := agentReviewPermission(u); err != nil {
		return nil, nil, err
	}
	batch, err := parseAgentMetadata(kind, raw)
	if err != nil {
		return nil, nil, err
	}
	var cover *agentCoverDraft
	var coverCandidate providerCoverSuggestion
	if coverID := batch.CoverDraftID; coverID != "" {
		draft, coverErr := s.agentCoverDraft(ctx, tx, u, coverID, true)
		if coverErr != nil {
			return nil, nil, coverErr
		}
		if draft.SourceTrack == "" {
			return nil, nil, failure(422, "agent_invalid_input")
		}
		coverCandidate, coverErr = s.agentValidateCover(ctx, tx, catalogArgs(r, u), draft)
		if coverErr != nil {
			return nil, nil, coverErr
		}
		var preview struct {
			Cover struct {
				PreviewDigest string `json:"preview_digest"`
			} `json:"cover"`
		}
		if err = json.Unmarshal(beforeRaw, &preview); err != nil {
			return nil, nil, err
		}
		if preview.Cover.PreviewDigest != draft.PreviewDigest {
			return nil, nil, failure(409, "draft_preview_required")
		}
		cover = &draft
	}
	snapshots := agentMetadataSnapshot{Kind: kind, Items: []agentMetadataSnapshotItem{}}
	ids := []string{}
	targets, err := batch.targets(ctx, tx, u, selectedLibrary(r), true, findEditableTrack)
	if err != nil {
		return nil, nil, err
	}
	for i, item := range batch.Items {
		target := targets[i]
		version, overrides := item.MetadataVersion, target.overrides
		snapshot := agentMetadataSnapshotItem{TrackID: item.TrackID, BeforeVersion: version, AppliedVersion: version + 1, Overrides: overrides}
		merged := maps.Clone(overrides)
		maps.Copy(merged, item.Overrides)
		if _, err = saveMetadataWithHistory(ctx, tx, item.TrackID, version, merged, target.track, u.ID, "agent_draft", r.PathValue("draft")); err != nil {
			return nil, nil, err
		}
		if item.SourceID != "" {
			if _, err = tx.Exec(ctx, `UPDATE music_provider_suggestions SET status='applied' WHERE id=$1`, item.SourceID); err != nil {
				return nil, nil, err
			}
		}
		if snapshot.AppliedVersion > snapshots.AppliedVersion {
			snapshots.AppliedVersion = snapshot.AppliedVersion
		}
		snapshots.Items = append(snapshots.Items, snapshot)
		ids = append(ids, item.TrackID)
	}
	if cover != nil {
		hadOverride := map[string]bool{}
		for _, target := range cover.Targets {
			var exists bool
			if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM music_cover_overrides WHERE track_id=$1)`, target.TrackID).Scan(&exists); err != nil {
				return nil, nil, err
			}
			hadOverride[target.TrackID] = exists
		}
		changed := map[string]bool{}
		for _, id := range ids {
			changed[id] = true
		}
		if err = s.agentApplyCover(ctx, tx, *cover, coverCandidate, changed, r.Context().Value(agentAutomaticContext{}) == nil && r.Header.Get("Authorization") == ""); err != nil {
			return nil, nil, err
		}
		snapshots.Cover = &agentMetadataCoverSnapshot{ID: cover.ID, Targets: cover.Targets, AppliedPath: cover.ImagePath, HadOverride: hadOverride}
		for _, target := range cover.Targets {
			if !changed[target.TrackID] {
				ids = append(ids, target.TrackID)
			}
		}
	}
	result, err := json.Marshal(snapshots)
	return ids, result, err
}
func (snapshot agentMetadataSnapshot) trackIDs() []string {
	ids := make([]string, 0, len(snapshot.Items))
	for _, item := range snapshot.Items {
		ids = append(ids, item.TrackID)
	}
	if snapshot.Cover != nil {
		ids = append(ids, coverTargetIDs(snapshot.Cover.Targets)...)
	}
	return ids
}

func (s *server) agentRevertMetadata(ctx context.Context, tx *eventTx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var snapshot agentMetadataSnapshot
	if err := json.Unmarshal(row.Raw, &snapshot); err != nil {
		return err
	}
	if len(snapshot.Items) == 0 {
		return failure(409, "draft_not_revertible")
	}
	metadataTracks := map[string]bool{}
	for _, item := range snapshot.Items {
		if item.Overrides == nil {
			return failure(409, "draft_not_revertible")
		}
		metadataTracks[item.TrackID] = true
	}
	if snapshot.Cover != nil {
		for _, target := range snapshot.Cover.Targets {
			track, err := findEditableTrack(ctx, tx, []any{u.ID, u.Profile, ""}, target.TrackID)
			if err != nil {
				return err
			}
			var current int
			if err = tx.QueryRow(ctx, `SELECT coalesce(m.version,1) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1 FOR UPDATE OF t`, target.TrackID).Scan(&current); err != nil {
				return err
			}
			logical := current
			if entry, ok := alias["metadata:"+target.TrackID]; ok {
				if entry.physical != current {
					return agentRevertConflict{ObjectID: target.TrackID, Reason: "version_conflict", Expected: target.MetadataVersion + 1, Current: &current}
				}
				logical = entry.logical
			}
			if logical != target.MetadataVersion+1 || track.CoverPath == nil || *track.CoverPath != snapshot.Cover.AppliedPath {
				return agentRevertConflict{ObjectID: target.TrackID, Reason: "version_conflict", Expected: target.MetadataVersion + 1, Current: &logical}
			}
			if target.CoverPath != nil {
				if _, err = s.media.Stat(*target.CoverPath); err != nil {
					return failure(409, "cover_snapshot_unavailable")
				}
			}
		}
		for _, target := range snapshot.Cover.Targets {
			source := target.CoverSource
			if len(source) == 0 {
				source = json.RawMessage(`null`)
			}
			if _, err := tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=jsonb_set(jsonb_set(metadata,'{has_cover}',to_jsonb($3::boolean),true),'{cover_source}',$4::jsonb,true) WHERE id=$1`, target.TrackID, target.CoverPath, target.HasCover, source); err != nil {
				return err
			}
			if !snapshot.Cover.HadOverride[target.TrackID] {
				if _, err := tx.Exec(ctx, `DELETE FROM music_cover_overrides WHERE track_id=$1`, target.TrackID); err != nil {
					return err
				}
			}
			if !metadataTracks[target.TrackID] {
				var current int
				if err := tx.QueryRow(ctx, `UPDATE music_metadata SET version=version+1 WHERE track_id=$1 RETURNING version`, target.TrackID).Scan(&current); err != nil {
					return err
				}
				alias["metadata:"+target.TrackID] = agentRevertAlias{logical: target.MetadataVersion, physical: current}
			}
		}
		if _, err := tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1 AND user_id=$2`, snapshot.Cover.ID, u.ID); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, snapshot.Cover.ID); err != nil {
			return err
		}
	}
	for _, item := range snapshot.Items {
		track, err := findEditableTrack(ctx, tx, []any{u.ID, u.Profile, ""}, item.TrackID)
		if err != nil {
			return err
		}
		var locked string
		if err = tx.QueryRow(ctx, `SELECT id FROM tracks WHERE id=$1 FOR UPDATE`, item.TrackID).Scan(&locked); err != nil {
			return err
		}
		current, _, _, err := loadMetadataEdit(ctx, tx, item.TrackID)
		if err != nil {
			return err
		}
		key := "metadata:" + item.TrackID
		logical := current
		if entry, ok := alias[key]; ok {
			if entry.physical != current {
				return agentRevertConflict{ObjectID: item.TrackID, Reason: "version_conflict", Expected: item.AppliedVersion, Current: &current}
			}
			logical = entry.logical
		}
		if logical != item.AppliedVersion {
			return agentRevertConflict{ObjectID: item.TrackID, Reason: "version_conflict", Expected: item.AppliedVersion, Current: &logical}
		}
		if _, err = saveMetadataWithHistory(ctx, tx, item.TrackID, current, item.Overrides, track, u.ID, "agent_revert", row.ID); err != nil {
			return err
		}
		alias[key] = agentRevertAlias{logical: item.BeforeVersion, physical: current + 1}
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1`, row.ID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, row.ID, snapshot.Items[0].TrackID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, row.ID); err != nil {
		return err
	}
	return agentNotify(ctx, tx, u.ID, "draft.reverted", "草案已撤销", row.Title, &row.ID, true)
}

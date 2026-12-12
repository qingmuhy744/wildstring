package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type agentMetadataItem struct {
	TrackID         string         `json:"track_id"`
	MetadataVersion int            `json:"metadata_version"`
	Overrides       map[string]any `json:"overrides"`
}
type agentMetadataInput struct {
	Kind      string          `json:"kind"`
	Title     string          `json:"title"`
	Payload   json.RawMessage `json:"payload"`
	Evidence  []agentEvidence `json:"evidence"`
	LibraryID string          `json:"library_id"`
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

func metadataCoverID(kind string, raw []byte) string {
	if kind != "metadata_batch" {
		return ""
	}
	var payload struct {
		CoverDraftID string `json:"cover_draft_id"`
	}
	_ = json.Unmarshal(raw, &payload)
	return payload.CoverDraftID
}

func parseAgentMetadataItems(kind string, raw json.RawMessage) ([]agentMetadataItem, error) {
	var items []agentMetadataItem
	if kind == "metadata" {
		var item agentMetadataItem
		if err := decodeScopedArgs(raw, &item); err != nil {
			return nil, err
		}
		items = []agentMetadataItem{item}
	} else {
		var batch struct {
			Items        []agentMetadataItem `json:"items"`
			CoverDraftID string              `json:"cover_draft_id"`
		}
		if err := decodeScopedArgs(raw, &batch); err != nil {
			return nil, err
		}
		items = batch.Items
	}
	if len(items) == 0 || len(items) > 500 {
		return nil, failure(422, "agent_invalid_input")
	}
	seen := map[string]bool{}
	for _, item := range items {
		if item.TrackID == "" || item.MetadataVersion < 1 || len(item.Overrides) == 0 || seen[item.TrackID] {
			return nil, failure(422, "agent_invalid_input")
		}
		seen[item.TrackID] = true
		if err := validateMusicOverrides(item.Overrides); err != nil {
			return nil, err
		}
	}
	return items, nil
}
func (s *server) agentCreateMetadataDraft(r *http.Request, u user, raw json.RawMessage) (json.RawMessage, string, error) {
	if err := agentReviewPermission(u); err != nil {
		return nil, "", err
	}
	var input agentMetadataInput
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, "", err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || len(input.Evidence) > 20 {
		return nil, "", failure(422, "agent_invalid_input")
	}
	for _, evidence := range input.Evidence {
		test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{evidence}}
		if err := validateDraftInput(&test); err != nil {
			return nil, "", err
		}
	}
	items, err := parseAgentMetadataItems(input.Kind, input.Payload)
	if err != nil {
		return nil, "", err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	library := selectedLibrary(r)
	if input.LibraryID != "" {
		library = input.LibraryID
	}
	before := []object{}
	for _, item := range items {
		track, err := findTrack(ctx, tx, []any{u.ID, u.Profile, library}, item.TrackID)
		if err != nil {
			return nil, "", err
		}
		version, observed, overrides, err := loadMetadataEdit(ctx, tx, item.TrackID)
		if err != nil {
			return nil, "", err
		}
		if version != item.MetadataVersion {
			return nil, "", failure(409, "metadata_version_conflict")
		}
		effective := agentEditableFields(observed)
		for key, value := range agentEditableFields(overrides) {
			effective[key] = value
		}
		var trackData struct {
			Title string `json:"title"`
		}
		_ = json.Unmarshal(track.Metadata, &trackData)
		before = append(before, object{"track_id": item.TrackID, "title": trackData.Title, "metadata_version": version, "effective": effective, "overrides": agentEditableFields(overrides)})
	}
	var beforeDocument any = object{"count": len(before), "items": before}
	if input.Kind == "metadata" {
		beforeDocument = before[0]["effective"]
	}
	if coverID := metadataCoverID(input.Kind, input.Payload); coverID != "" {
		cover, coverErr := s.agentCoverDraft(ctx, tx, u, coverID, true)
		if coverErr != nil {
			return nil, "", coverErr
		}
		if _, coverErr = s.agentValidateCover(ctx, tx, r, u, cover); coverErr != nil {
			return nil, "", coverErr
		}
		beforeDocument.(object)["cover"] = coverDraftDoc(cover)
	}
	preview, _ := json.Marshal(beforeDocument)
	digest := tokenHash(string(preview))
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	evidence, _ := json.Marshal(input.Evidence)
	if input.Evidence == nil {
		evidence = []byte(`[]`)
	}
	if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,preview_digest) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, u.ID, input.Kind, input.Title, input.Payload, evidence, preview, digest); err != nil {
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
func (s *server) agentApplyMetadataDraft(ctx context.Context, tx pgx.Tx, r *http.Request, u user, kind string, raw, beforeRaw []byte) ([]string, []byte, error) {
	if err := agentReviewPermission(u); err != nil {
		return nil, nil, err
	}
	items, err := parseAgentMetadataItems(kind, raw)
	if err != nil {
		return nil, nil, err
	}
	var cover *agentCoverDraft
	var coverCandidate providerCoverSuggestion
	if coverID := metadataCoverID(kind, raw); coverID != "" {
		draft, coverErr := s.agentCoverDraft(ctx, tx, u, coverID, true)
		if coverErr != nil {
			return nil, nil, coverErr
		}
		coverCandidate, coverErr = s.agentValidateCover(ctx, tx, r, u, draft)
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
	for _, item := range items {
		track, err := findTrack(ctx, tx, catalogArgs(r, u), item.TrackID)
		if err != nil {
			return nil, nil, err
		}
		version, _, overrides, err := loadMetadataEdit(ctx, tx, item.TrackID)
		if err != nil {
			return nil, nil, err
		}
		if version != item.MetadataVersion {
			return nil, nil, failure(409, "metadata_version_conflict")
		}
		snapshot := agentMetadataSnapshotItem{TrackID: item.TrackID, BeforeVersion: version, AppliedVersion: version + 1, Overrides: overrides}
		merged := map[string]any{}
		for key, value := range overrides {
			merged[key] = value
		}
		for key, value := range item.Overrides {
			merged[key] = value
		}
		if _, err = saveMetadataEdit(ctx, tx, item.TrackID, version, merged, track); err != nil {
			return nil, nil, err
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
func (s *server) agentRevertMetadata(ctx context.Context, tx pgx.Tx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var snapshot agentMetadataSnapshot
	if err := json.Unmarshal(row.Raw, &snapshot); err != nil {
		return err
	}
	metadataTracks := map[string]bool{}
	for _, item := range snapshot.Items {
		metadataTracks[item.TrackID] = true
	}
	if snapshot.Cover != nil {
		for _, target := range snapshot.Cover.Targets {
			track, err := findTrack(ctx, tx, []any{u.ID, u.Profile, ""}, target.TrackID)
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
		track, err := findTrack(ctx, tx, []any{u.ID, u.Profile, ""}, item.TrackID)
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
		if _, err = saveMetadataEdit(ctx, tx, item.TrackID, current, item.Overrides, track); err != nil {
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

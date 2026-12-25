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

type agentLyricPayload struct {
	CandidateID string `json:"candidate_id"`
	Version     int    `json:"version"`
	FileVersion string `json:"file_version"`
	Offset      int64  `json:"offset_ms"`
}
type agentLyricInput struct {
	Kind      string            `json:"kind"`
	LibraryID string            `json:"library_id,omitempty"`
	Title     string            `json:"title"`
	Payload   agentLyricPayload `json:"payload"`
	Evidence  []agentEvidence   `json:"evidence"`
}
type agentLyricSnapshot struct {
	Kind           string              `json:"kind"`
	TrackID        string              `json:"track_id"`
	FileVersion    string              `json:"file_version"`
	StorageVersion string              `json:"storage_version"`
	BeforeVersion  int                 `json:"before_version"`
	AppliedVersion int                 `json:"applied_version"`
	Lyrics         json.RawMessage     `json:"lyrics"`
	Override       *agentLyricOverride `json:"override"`
}
type agentLyricOverride struct {
	Selection *string         `json:"selected_candidate,omitempty"`
	Bundle    json.RawMessage `json:"portable_bundle,omitempty"`
	Observed  json.RawMessage `json:"observed"`
	Text      string          `json:"text"`
}

func (s *server) agentCreateLyricDraft(r *http.Request, u user, raw json.RawMessage) (json.RawMessage, string, error) {
	if err := userOwner(u); err != nil {
		return nil, "", err
	}
	var input agentLyricInput
	if err := decodeScopedArgs(raw, &input); err != nil {
		return nil, "", err
	}
	input.Title = strings.TrimSpace(input.Title)
	if input.Kind != "lyrics" || input.Title == "" || utf8.RuneCountInString(input.Title) > 200 || input.Payload.CandidateID == "" || input.Payload.Version < 1 || len(input.Payload.FileVersion) != 64 || input.Payload.Offset < -60000 || input.Payload.Offset > 60000 || len(input.Evidence) > 20 {
		return nil, "", failure(422, "agent_invalid_input")
	}
	for _, evidence := range input.Evidence {
		test := agentDraftInput{Kind: "playlist", Title: "validation", Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: []agentEvidence{evidence}}
		if err := validateDraftInput(&test); err != nil {
			return nil, "", err
		}
	}
	if input.LibraryID != "" {
		r = agentToolLibrary(r, input.LibraryID)
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback(ctx)
	var trackID, fileVersion string
	var candidateVersion, version int
	var candidateData object
	var candidateLyrics normalizedPluginLyrics
	err = tx.QueryRow(ctx, `SELECT track_id,data->>'file_version',(data->>'lyrics_version')::int,data,normalized FROM plugin_lyric_candidates WHERE id=$1`, input.Payload.CandidateID).Scan(&trackID, &fileVersion, &candidateVersion, &candidateData, &candidateLyrics)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, "", failure(404, "lyric_candidate_not_found")
	}
	if err != nil {
		return nil, "", err
	}
	track, err := findTrack(ctx, tx, catalogArgs(r, u), trackID)
	if err != nil {
		return nil, "", err
	}
	if err = tx.QueryRow(ctx, `SELECT lyrics_version FROM tracks WHERE id=$1`, trackID).Scan(&version); err != nil {
		return nil, "", err
	}
	if version != input.Payload.Version || candidateVersion != version {
		return nil, "", failure(409, "lyrics_version_conflict")
	}
	if input.Payload.FileVersion != fileVersion || fileVersion != pluginTrackVersion(trackID, track) {
		return nil, "", failure(409, "track_changed")
	}
	before, err := s.musicLyricsState(r, trackID, track, tx)
	if err != nil {
		return nil, "", err
	}
	var meta struct {
		Title string `json:"title"`
	}
	_ = json.Unmarshal(track.Metadata, &meta)
	before["title"], before["provider"], before["match"] = meta.Title, candidateData["plugin_id"], candidateData["match"]
	if effective, ok := before["effective"].(lyricsValue); ok {
		before["current_lines"] = effective.Lines
	}
	before["candidate_lines"] = candidateLyrics.Lines
	before["candidate_quality"] = lyricQuality(candidateLyrics)
	id, err := agentID()
	if err != nil {
		return nil, "", err
	}
	payload, _ := json.Marshal(input.Payload)
	evidence, _ := json.Marshal(input.Evidence)
	if input.Evidence == nil {
		evidence = []byte(`[]`)
	}
	beforeData, _ := json.Marshal(before)
	if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values) VALUES($1,$2,'lyrics',$3,$4,$5,$6)`, id, u.ID, input.Title, payload, evidence, beforeData); err != nil {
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

func (s *server) agentApplyLyricDraft(ctx context.Context, tx pgx.Tx, r *http.Request, u user, raw, beforeRaw []byte) (string, []byte, error) {
	if err := userOwner(u); err != nil {
		return "", nil, err
	}
	var input agentLyricPayload
	if err := json.Unmarshal(raw, &input); err != nil {
		return "", nil, err
	}
	var trackID, fileVersion string
	var candidateVersion int
	var value normalizedPluginLyrics
	err := tx.QueryRow(ctx, `SELECT track_id,normalized,data->>'file_version',(data->>'lyrics_version')::int FROM plugin_lyric_candidates WHERE id=$1`, input.CandidateID).Scan(&trackID, &value, &fileVersion, &candidateVersion)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", nil, failure(404, "lyric_candidate_not_found")
	}
	if err != nil {
		return "", nil, err
	}
	var current int
	var old json.RawMessage
	if err = tx.QueryRow(ctx, `SELECT lyrics_version,lyrics FROM tracks WHERE id=$1 FOR UPDATE`, trackID).Scan(&current, &old); err != nil {
		return "", nil, err
	}
	track, err := findTrack(ctx, tx, catalogArgs(r, u), trackID)
	if err != nil {
		return "", nil, err
	}
	if input.Version != current || candidateVersion != current {
		return "", nil, failure(409, "lyrics_version_conflict")
	}
	if input.FileVersion != fileVersion || fileVersion != pluginTrackVersion(trackID, track) {
		return "", nil, failure(409, "track_changed")
	}
	var preview struct {
		FileVersion string `json:"file_version"`
	}
	if err = json.Unmarshal(beforeRaw, &preview); err != nil {
		return "", nil, err
	}
	currentState, err := s.musicLyricsState(r, trackID, track, tx)
	if err != nil {
		return "", nil, err
	}
	if preview.FileVersion != currentState["file_version"] {
		return "", nil, failure(409, "lyrics_file_changed")
	}
	snapshot := agentLyricSnapshot{Kind: "lyrics", TrackID: trackID, FileVersion: fileVersion, BeforeVersion: current, AppliedVersion: current + 1, Lyrics: old}
	var saved agentLyricOverride
	err = tx.QueryRow(ctx, `SELECT observed,text,selected_candidate,portable_bundle FROM music_lyric_overrides WHERE track_id=$1 AND lyrics_version=$2`, trackID, current).Scan(&saved.Observed, &saved.Text, &saved.Selection, &saved.Bundle)
	if err == nil {
		snapshot.Override = &saved
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return "", nil, err
	}
	shift := func(lines []normalizedLyricLine) {
		for i := range lines {
			line := &lines[i]
			if line.Time != nil {
				*line.Time = max(0, *line.Time+input.Offset)
			}
			for j := range line.Words {
				line.Words[j].Start = max(0, line.Words[j].Start+input.Offset)
				line.Words[j].End = max(0, line.Words[j].End+input.Offset)
			}
		}
	}
	shift(value.Lines)
	for _, lines := range value.Layers {
		shift(lines)
	}
	value.Source = "online"
	if _, err = tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1`, trackID, value); err != nil {
		return "", nil, err
	}
	currentState, err = s.musicLyricsState(r, trackID, track, tx)
	if err != nil {
		return "", nil, err
	}
	snapshot.StorageVersion = currentState["file_version"].(string)
	data, err := json.Marshal(snapshot)
	return trackID, data, err
}

func (s *server) agentRevertLyric(ctx context.Context, tx pgx.Tx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	var snapshot agentLyricSnapshot
	if err := json.Unmarshal(row.Raw, &snapshot); err != nil {
		return err
	}
	if snapshot.Kind == reviewKindLyricsRevision {
		if err := musicEditor(u); err != nil {
			return err
		}
	} else if err := userOwner(u); err != nil {
		return err
	}
	if err := s.agentRestoreLyric(ctx, tx, u, snapshot, alias); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_drafts SET status='reverted',version=version+1,reverted_at=now(),revert_values=NULL,updated_at=now() WHERE id=$1`, row.ID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, row.ID, snapshot.TrackID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type IN ('draft.pending','draft.applied')`, u.ID, row.ID); err != nil {
		return err
	}
	return agentNotify(ctx, tx, u.ID, "draft.reverted", "草案已撤销", row.Title, &row.ID, true)
}

func (s *server) agentRestoreLyric(ctx context.Context, tx pgx.Tx, u user, snapshot agentLyricSnapshot, alias map[string]agentRevertAlias) error {
	var current int
	err := tx.QueryRow(ctx, `SELECT lyrics_version FROM tracks WHERE id=$1 FOR UPDATE`, snapshot.TrackID).Scan(&current)
	if errors.Is(err, pgx.ErrNoRows) {
		return agentRevertConflict{ObjectID: snapshot.TrackID, Reason: "version_conflict", Expected: snapshot.AppliedVersion}
	}
	if err != nil {
		return err
	}
	track, err := findTrack(ctx, tx, []any{u.ID, u.Profile, ""}, snapshot.TrackID)
	if err != nil {
		return err
	}
	if pluginTrackVersion(snapshot.TrackID, track) != snapshot.FileVersion {
		return failure(409, "lyrics_file_changed")
	}
	key := "lyrics:" + snapshot.TrackID
	logical := current
	if entry, ok := alias[key]; ok {
		if entry.physical != current {
			return agentRevertConflict{ObjectID: snapshot.TrackID, Reason: "version_conflict", Expected: snapshot.AppliedVersion, Current: &current}
		}
		logical = entry.logical
	}
	if logical != snapshot.AppliedVersion {
		return agentRevertConflict{ObjectID: snapshot.TrackID, Reason: "version_conflict", Expected: snapshot.AppliedVersion, Current: &logical}
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, "/", nil)
	if err != nil {
		return err
	}
	state, err := s.musicLyricsState(request, snapshot.TrackID, track, tx)
	if err != nil {
		return err
	}
	if snapshot.StorageVersion != state["file_version"] {
		return failure(409, "lyrics_file_changed")
	}
	if _, err = tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1`, snapshot.TrackID, snapshot.Lyrics); err != nil {
		return err
	}
	if snapshot.Override == nil {
		_, err = tx.Exec(ctx, `DELETE FROM music_lyric_overrides WHERE track_id=$1`, snapshot.TrackID)
	} else {
		_, err = tx.Exec(ctx, `INSERT INTO music_lyric_overrides(track_id,observed,text,lyrics_version,selected_candidate,portable_bundle) VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,text=excluded.text,lyrics_version=excluded.lyrics_version,selected_candidate=excluded.selected_candidate,portable_bundle=excluded.portable_bundle`, snapshot.TrackID, snapshot.Override.Observed, snapshot.Override.Text, current+1, snapshot.Override.Selection, snapshot.Override.Bundle)
	}
	if err != nil {
		return err
	}
	alias[key] = agentRevertAlias{logical: snapshot.BeforeVersion, physical: current + 1}
	return nil
}

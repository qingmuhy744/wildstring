package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type revisionReference struct {
	ID      string `json:"draft_id"`
	Version int    `json:"draft_version"`
	Digest  string `json:"preview_digest"`
}
type lyricRevision struct {
	alignmentBase
	Track   string `json:"track_id"`
	Patches []struct {
		ID     string `json:"line_id"`
		Before string `json:"before"`
		After  string `json:"after"`
		Reason string `json:"reason"`
	} `json:"patches"`
}

// Use the original line identifiers through review and alignment. Only the
// approved primary text changes; translations and unaffected words survive.
func (change lyricRevision) revise(doc object, t trackRecord) (alignmentPayload, object, error) {
	var empty alignmentPayload
	if change.alignmentBase != lyricsBase(doc) {
		return empty, nil, failure(409, "lyrics_version_conflict")
	}
	if len(change.Patches) == 0 || len(change.Patches) > 50 {
		return empty, nil, failure(422, "agent_invalid_input")
	}
	payload, err := alignmentInput(doc, t, nil)
	if err != nil {
		return empty, nil, err
	}
	snap := &payload.Snapshot
	snap.Effective.Lines = slices.Clone(snap.Effective.Lines)
	available := map[string]int{}
	for i, line := range snap.Lines {
		if line.Sung {
			available[line.ID] = i
		}
	}
	before := []object{}
	for _, patch := range change.Patches {
		i, ok := available[patch.ID]
		if !ok {
			return empty, nil, failure(422, "invalid_lyric_line")
		}
		delete(available, patch.ID)
		info, row := &snap.Lines[i], &snap.Effective.Lines[i]
		after := strings.TrimSpace(patch.After)
		if patch.Before != info.Text || utf8.RuneCountInString(info.Text) > 512 || after == "" || after == info.Text || utf8.RuneCountInString(after) > 512 ||
			strings.ContainsAny(after, "\n\r\x00") || lyricStamp.MatchString(after) || lyricWordTime.MatchString(after) || lyricMeta.MatchString(after) ||
			strings.TrimSpace(patch.Reason) == "" || utf8.RuneCountInString(patch.Reason) > 300 {
			return empty, nil, failure(422, "invalid_lyric_patch")
		}
		before = append(before, object{"index": i, "time_ms": info.Time, "text": info.Text, "word_timed": len(row.Words) > 0})
		_, translation, hasTranslation := strings.Cut(row.Text, "\n")
		sep := ""
		if hasTranslation {
			sep = "\n"
		}
		row.Text, row.Words, info.Text = after+sep+translation, nil, after
	}
	var sung lyricsValue
	for _, line := range snap.Lines {
		if line.Sung {
			sung.Lines = append(sung.Lines, lyricLine{TimeMS: line.Time, Text: line.Text})
		}
	}
	payload.Text = musicLyricsText(sung)
	snap.Digest = musicLyricDigest(snap.Effective)
	if len(musicLyricsText(snap.Effective)) > 512*1024 {
		return empty, nil, failure(422, "invalid_lyrics")
	}
	return payload, object{"title": payload.Title, "artists": payload.Artists, "patches": before}, nil
}

func approvedRevision(ctx context.Context, db queryable, u user, ref *revisionReference, doc object, t trackRecord) (alignmentPayload, error) {
	var change lyricRevision
	var approved bool
	var digest *string
	query := `SELECT payload,status='approved' AND version=$3 AND approved_version=$3,preview_digest FROM go_agent_drafts
 WHERE id=$1 AND user_id=$2 AND kind='lyrics_revision' AND payload->>'track_id'=$4`
	if _, locked := db.(pgx.Tx); locked {
		query += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, query, ref.ID, u.ID, ref.Version, doc["track_id"]).Scan(&change, &approved, &digest)
	if errors.Is(err, pgx.ErrNoRows) {
		return alignmentPayload{}, failure(404, "draft_not_found")
	}
	if err != nil {
		return alignmentPayload{}, err
	}
	if !approved {
		return alignmentPayload{}, failure(409, "draft_approval_required")
	}
	if digest == nil || ref.Digest != *digest {
		return alignmentPayload{}, failure(409, "draft_preview_required")
	}
	payload, _, err := change.revise(doc, t)
	payload.Snapshot.Revision = ref
	return payload, err
}

func (s *server) createLyricRevision(r *http.Request, u user, raw json.RawMessage, tool bool) (any, error) {
	if err := s.agentRequireScope(r, u, "lyrics:review"); err != nil {
		return nil, err
	}
	var body struct {
		Kind     string          `json:"kind"`
		Title    string          `json:"title"`
		Library  string          `json:"library_id"`
		Payload  lyricRevision   `json:"payload"`
		Evidence []agentEvidence `json:"evidence"`
		Key      string          `json:"idempotency_key"`
		Summary  *bool           `json:"summary"`
	}
	if err := decodeScopedArgs(raw, &body); err != nil {
		return nil, err
	}
	if len(body.Evidence) == 0 || len(body.Key) > 128 {
		return nil, failure(422, "agent_invalid_input")
	}
	input := agentDraftInput{Kind: "playlist", Title: body.Title, Payload: agentPlaylistPayload{Name: "validation", TrackIDs: []string{}}, Evidence: body.Evidence}
	if err := validateDraftInput(&input); err != nil {
		return nil, err
	}
	if body.Library != "" {
		r = agentToolLibrary(r, body.Library)
	}
	ctx := r.Context()
	r = r.Clone(ctx)
	r.SetPathValue("track", body.Payload.Track)
	t, doc, err := s.alignmentState(r, u, s.db)
	if err != nil {
		return nil, err
	}
	if t.Status != "available" {
		return nil, failure(404, "track_not_found")
	}
	id := newID("rev_")
	if body.Key != "" {
		id = importID("lyrics_revision", u.ID, body.Key)
	}
	digest := alignmentDigest(body.Payload)
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	var same bool
	err = tx.QueryRow(ctx, `SELECT title=$3 AND payload=$4 AND evidence=$5 FROM go_agent_drafts WHERE id=$1 AND user_id=$2`, id, u.ID, input.Title, body.Payload, body.Evidence).Scan(&same)
	if errors.Is(err, pgx.ErrNoRows) {
		_, before, err := body.Payload.revise(doc, t)
		if err != nil {
			return nil, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO go_agent_drafts(id,user_id,kind,title,payload,evidence,before_values,preview_digest) VALUES($1,$2,'lyrics_revision',$3,$4,$5,$6,$7)`, id, u.ID, input.Title, body.Payload, body.Evidence, before, digest); err != nil {
			return nil, err
		}
		if err = agentNotify(ctx, tx, u.ID, "draft.pending", "草案待确认", input.Title, &id, false); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	} else if !same {
		return nil, failure(409, "agent_idempotency_conflict")
	}
	if err = tx.Commit(ctx); err != nil {
		return nil, err
	}
	data, err := s.agentDraft(ctx, u, id)
	if err != nil {
		return nil, err
	}
	if tool && (body.Summary == nil || *body.Summary) {
		var item object
		if err = json.Unmarshal(data, &item); err != nil {
			return nil, err
		}
		delete(item, "payload")
		delete(item, "before")
		delete(item, "evidence")
		item["patch_count"] = len(body.Payload.Patches)
		return item, nil
	}
	return data, nil
}

// Scope and library coverage apply to summaries, counters and notifications too.
const visibleRevision = visibleMusicDraft + ` AND (d.kind IS DISTINCT FROM 'book_transcript_review' OR EXISTS(
 SELECT 1 FROM users bu JOIN book_libraries bl ON bl.id=d.before_values->>'library_id' WHERE bu.id=d.user_id
 AND bu.enabled AND bu.profile IN ('owner','librarian','editor') AND (bl.personal_owner=bu.id OR (bl.personal_owner IS NULL AND (bu.profile='owner' OR
 EXISTS(SELECT 1 FROM book_library_grants g WHERE g.library_id=bl.id AND g.user_id=bu.id AND (g.can_edit OR g.can_manage))))))) AND (d.kind IS DISTINCT FROM 'album_metadata' OR EXISTS(
 SELECT 1 FROM users au JOIN libraries al ON al.id=d.before_values->>'library_id'
 WHERE au.id=d.user_id AND au.enabled AND al.enabled AND (au.profile='owner' OR
 (au.profile='librarian' AND EXISTS(SELECT 1 FROM user_library_access a WHERE a.user_id=au.id AND a.library_id=al.id))))) AND (d.kind IS DISTINCT FROM 'podcast_transcript_review' OR EXISTS(SELECT 1 FROM users manager WHERE manager.id=d.user_id AND manager.enabled AND manager.profile IN ('owner','librarian'))) AND (d.kind IS DISTINCT FROM 'lyrics_revision' OR EXISTS(
 SELECT 1 FROM tracks rt JOIN libraries rl ON rl.id=rt.library_id JOIN users ru ON ru.id=d.user_id
 WHERE rt.id=d.payload->>'track_id' AND NOT rt.trashed AND rl.enabled AND ru.enabled AND ru.profile!='listener'
 AND (ru.profile='owner' OR EXISTS(SELECT 1 FROM user_library_access a WHERE a.user_id=ru.id AND a.library_id=rl.id))))`

func (s *server) revisionClause(r *http.Request, u user) (string, error) {
	scopes, err := s.agentAllowedScopes(r, u)
	if err != nil {
		return "", err
	}
	clause := visibleRevision
	if !containsAgentScope(scopes, "books:review") {
		clause += " AND d.kind IS DISTINCT FROM 'book_transcript_review'"
	}
	if !containsAgentScope(scopes, "lyrics:review") {
		clause += " AND d.kind IS DISTINCT FROM 'lyrics_revision'"
	}
	if !containsAgentScope(scopes, "library:manage") {
		clause += " AND d.kind IS DISTINCT FROM 'podcast_transcript_review'"
	}
	return clause, nil
}

func (s *server) saveReviewedLyrics(r *http.Request, tx pgx.Tx, u user, t trackRecord, doc object, preview lyricPreview, source, ref string) ([]byte, error) {
	ctx := r.Context()
	id := doc["track_id"].(string)
	version := doc["version"].(int) + 1
	var snapshot agentLyricSnapshot
	if preview.Revision != nil {
		snapshot = agentLyricSnapshot{Kind: reviewKindLyricsRevision, TrackID: id, FileVersion: pluginTrackVersion(id, t), BeforeVersion: version - 1, AppliedVersion: version, Lyrics: t.Lyrics}
		var saved agentLyricOverride
		err := tx.QueryRow(ctx, `SELECT observed,text,selected_candidate,portable_bundle FROM music_lyric_overrides WHERE track_id=$1 AND lyrics_version=$2`, id, version-1).Scan(&saved.Observed, &saved.Text, &saved.Selection, &saved.Bundle)
		if err == nil {
			snapshot.Override = &saved
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return nil, err
		}
	}
	if _, err := tx.Exec(ctx, `INSERT INTO music_lyric_overrides(track_id,observed,text,lyrics_version,portable_bundle) VALUES($1,$2,$3,$4,$5)
 ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,text=excluded.text,lyrics_version=excluded.lyrics_version,selected_candidate=NULL,portable_bundle=excluded.portable_bundle`, id, doc["observed"], preview.Text, version, preview.Bundle); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `UPDATE tracks SET lyrics=$2,lyrics_version=$3 WHERE id=$1`, id, preview.Bundle, version); err != nil {
		return nil, err
	}
	note, _ := json.Marshal(object{"object_kind": "track_lyrics", "source": source, "source_ref": ref, "before_version": version - 1, "after_version": version, "changed_fields": []string{"lyrics"}})
	if _, err := insertTrackHistory(ctx, tx, id, t.LibraryID, u.ID, "track_lyrics", object{"lyrics": t.Lyrics}, object{"lyrics": preview.Bundle}, string(note)); err != nil {
		return nil, err
	}
	if preview.Revision == nil {
		return nil, nil
	}
	state, err := s.musicLyricsState(r, id, t, tx)
	if err != nil {
		return nil, err
	}
	snapshot.StorageVersion = state["file_version"].(string)
	return json.Marshal(snapshot)
}

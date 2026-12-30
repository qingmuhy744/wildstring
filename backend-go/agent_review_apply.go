package main

import (
	"context"
	"encoding/json"
	"errors"
	"maps"
	"net/http"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"
)

type reviewField struct {
	Field        string `json:"field"`
	SuggestionID string `json:"suggestion_id"`
	Digest       string `json:"candidate_digest"`
}

type agentReviewItem struct {
	TrackID         string        `json:"track_id"`
	MetadataVersion int           `json:"metadata_version"`
	Fields          []reviewField `json:"fields"`
	CoverID         string        `json:"cover_suggestion_id,omitempty"`
	CoverDigest     string        `json:"cover_digest,omitempty"`
	CoverSHA        string        `json:"cover_sha256,omitempty"`
	AlbumCover      bool          `json:"apply_cover_to_album,omitempty"`
}

type reviewRequest struct {
	Items          []agentReviewItem `json:"items"`
	IdempotencyKey string            `json:"idempotency_key"`
	FillOnly       bool              `json:"fill_only"`
}

type reviewCover struct {
	Candidate providerCoverSuggestion
	Path      string
}

func (s *server) agentReviewAccept(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body reviewRequest
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Items) == 0 || len(body.Items) > 500 || len(body.IdempotencyKey) < 8 || len(body.IdempotencyKey) > 128 {
		return failure(422, "agent_invalid_input")
	}
	for _, ch := range body.IdempotencyKey {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.ContainsRune("_.:-", ch)) {
			return failure(422, "agent_invalid_input")
		}
	}
	slices.SortFunc(body.Items, func(a, b agentReviewItem) int { return strings.Compare(a.TrackID, b.TrackID) })
	for i, item := range body.Items {
		if item.TrackID == "" || item.MetadataVersion < 1 || len(item.Fields) > 40 || i > 0 && item.TrackID == body.Items[i-1].TrackID {
			return failure(422, "agent_invalid_input")
		}
		if item.CoverID == "" {
			if len(item.Fields) == 0 || item.AlbumCover || item.CoverDigest != "" || item.CoverSHA != "" {
				return failure(422, "invalid_suggestion_fields")
			}
		} else if body.FillOnly || len(body.Items) != 1 || len(item.CoverDigest) != 64 || len(item.CoverSHA) != 64 {
			return failure(422, "invalid_suggestion_fields")
		}
		slices.SortFunc(item.Fields, func(a, b reviewField) int { return strings.Compare(a.Field, b.Field) })
		for n, f := range item.Fields {
			if f.Field == "" || f.Field == "cover" || f.SuggestionID == "" || len(f.Digest) != 64 || n > 0 && f.Field == item.Fields[n-1].Field {
				return failure(422, "invalid_suggestion_fields")
			}
		}
	}
	ctx := r.Context()
	payload, _ := json.Marshal(body)
	fingerprint := tokenHash(string(payload))
	var previous string
	var receipt json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT fingerprint,result FROM go_agent_review_receipts WHERE user_id=$1 AND idempotency_key=$2`, u.ID, body.IdempotencyKey).Scan(&previous, &receipt)
	if err == nil {
		if previous != fingerprint {
			return failure(409, "agent_idempotency_conflict")
		}
		writeJSON(w, 200, receipt)
		return nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	// Do all remote I/O before taking locks. Only publish the staged image on commit.
	var cover reviewCover
	first := body.Items[0]
	if first.CoverID != "" {
		cover.Candidate, err = s.loadProviderCover(ctx, r, u, first.CoverID)
		if err != nil {
			return err
		}
		if cover.Candidate.Track != first.TrackID || cover.Candidate.Version != first.MetadataVersion {
			return failure(409, "cover_candidate_changed")
		}
		cover.Path, err = s.prepareReviewedCover(ctx, cover.Candidate, first.CoverSHA)
		if err != nil {
			return err
		}
		defer func() {
			if cover.Path != "" {
				_ = s.media.Remove(cover.Path)
			}
		}()
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	args := catalogArgs(r, u)
	if first.AlbumCover {
		// Expand against the original album, before editing its title or artists.
		rows, err := tx.Query(ctx, `WITH visible AS (`+displayedTracks+` AND `+canEditMusic+`)
   SELECT v.id,coalesce(m.version,1) FROM visible v JOIN visible src ON v.library_id=src.library_id
   AND v.metadata->>'album_id'=src.metadata->>'album_id' LEFT JOIN music_metadata m ON m.track_id=v.id
   WHERE src.id=$4 AND coalesce(src.metadata->>'album_id','')<>'' AND v.id<>src.id AND v.metadata->>'status'='available' ORDER BY v.id`, append(args, first.TrackID)...)
		if err != nil {
			return err
		}
		for rows.Next() {
			var extra agentReviewItem
			if err = rows.Scan(&extra.TrackID, &extra.MetadataVersion); err != nil {
				rows.Close()
				return err
			}
			body.Items = append(body.Items, extra)
		}
		if err = rows.Err(); err != nil {
			return err
		}
	}
	undo := []reviewUndoItem{}
	results := []object{}
	for _, item := range body.Items {
		entry, err := applyReviewItem(ctx, tx, args, u.ID, item, body.FillOnly, cover)
		if err != nil {
			var p apiError
			if errors.As(err, &p) && (p.status == 409 || p.status == 404) {
				writeJSON(w, 200, object{"status": "conflict", "conflicts": []object{{"track_id": item.TrackID, "error_code": p.code}}})
				return nil
			}
			return err
		}
		undo = append(undo, entry)
		results = append(results, object{"track_id": item.TrackID, "metadata_version": entry.Version})
	}
	response := object{"status": "applied", "items": results}
	if err = commitReview(ctx, tx, u.ID, body.IdempotencyKey, fingerprint, response, undo); err != nil {
		return err
	}
	cover.Path = ""
	s.refreshMusicPortable(ctx, reviewTrackIDs(undo)...)
	writeJSON(w, 200, response)
	return nil
}

func applyReviewItem(ctx context.Context, tx pgx.Tx, args []any, actor string, item agentReviewItem, fillOnly bool, cover reviewCover) (reviewUndoItem, error) {
	id := item.TrackID
	var entry reviewUndoItem
	track, err := findEditableTrack(ctx, tx, args, id)
	if err != nil {
		return entry, err
	}
	if track.Status != "available" {
		return entry, failure(409, "metadata_version_conflict")
	}
	var current object
	if err = json.Unmarshal(track.Metadata, &current); err != nil {
		return entry, err
	}
	before, err := readReviewState(ctx, tx, id, track, cover.Path != "")
	if err != nil {
		return entry, err
	}
	after := reviewState{Overrides: maps.Clone(before.Overrides), Origins: maps.Clone(before.Origins)}
	// A source can supply several fields. Check its identity, version and release once.
	groups := map[string][]reviewField{}
	for _, f := range item.Fields {
		groups[f.SuggestionID] = append(groups[f.SuggestionID], f)
	}
	if item.CoverID != "" {
		groups[item.CoverID] = append(groups[item.CoverID], reviewField{"cover", item.CoverID, item.CoverDigest})
	}
	used := slices.Sorted(maps.Keys(groups))
	changes := object{}
	for _, sid := range used {
		source, err := agentReviewCandidate(ctx, tx, sid, id, true)
		if err != nil {
			return entry, err
		}
		if source.Status != "pending" || source.MetadataVersion != item.MetadataVersion || !agentCandidateMatches(source, current) {
			return entry, failure(409, "metadata_candidate_changed")
		}
		values, err := agentDecodeObject(source.Fields)
		if err != nil {
			return entry, err
		}
		diff, fill, _ := providerDiff(current, values)
		origin := source.Provider + ":"
		if source.SourceURL != nil {
			origin += *source.SourceURL
		}
		var keys []string
		for _, f := range groups[sid] {
			if source.Digest != f.Digest {
				return entry, failure(409, "metadata_candidate_changed")
			}
			if f.Field == "cover" && sid == item.CoverID {
				if source.CoverInvalid || source.CoverURL == nil || *source.CoverURL != cover.Candidate.URL {
					return entry, failure(409, "cover_candidate_changed")
				}
				continue
			}
			value, ok := diff[f.Field]
			if !ok || fillOnly && !slices.Contains(fill, f.Field) {
				return entry, failure(422, "invalid_suggestion_fields")
			}
			keys = append(keys, f.Field)
			changes[f.Field] = value
			after.Origins[f.Field] = origin
		}
		var match struct {
			ReleaseID string `json:"release_id"`
		}
		if err = json.Unmarshal(source.Match, &match); err != nil {
			return entry, err
		}
		if err = providerReleaseConflict(ctx, tx, id, source.Provider, match.ReleaseID, keys); err != nil {
			return entry, err
		}
	}
	if err = validateMusicOverrides(changes); err != nil {
		return entry, err
	}
	maps.Copy(after.Overrides, changes)
	version := item.MetadataVersion
	saved, err := saveMetadataEdit(ctx, tx, id, version, after.Overrides, track)
	if err != nil {
		return entry, err
	}
	after.AlbumID = stringField(saved, "album_id")
	if _, err = tx.Exec(ctx, `UPDATE music_metadata SET origins=$2 WHERE track_id=$1`, id, after.Origins); err != nil {
		return entry, err
	}
	if cover.Path != "" {
		if err = setProviderCover(ctx, tx, id, version+1, cover.Candidate, cover.Path); err != nil {
			return entry, err
		}
		after.Cover = &reviewArtwork{Path: &cover.Path, Source: "online", Present: true, Override: true}
	}
	ref := strings.Join(used, ",")
	if len(used) == 0 {
		ref = cover.Candidate.ID
	}
	hid, err := recordReviewState(ctx, tx, id, track.LibraryID, actor, version, before, after, "provider", ref)
	if err != nil {
		return entry, err
	}
	entry = reviewUndoItem{TrackID: id, Version: version + 1, HistoryID: hid}
	// Cover-only neighbours keep their independent text suggestions.
	if len(used) == 0 {
		_, err = tx.Exec(ctx, `UPDATE music_provider_suggestions SET metadata_version=$2+1 WHERE track_id=$1 AND metadata_version=$2 AND status='pending'`, id, version)
		return entry, err
	}
	err = tx.QueryRow(ctx, `WITH settled AS (
 UPDATE music_provider_suggestions SET status=CASE WHEN id=ANY($2) THEN 'applied' ELSE 'stale' END
 WHERE track_id=$1 AND status='pending' RETURNING id,metadata_version)
 SELECT ARRAY(SELECT id FROM settled WHERE metadata_version=$3)`, id, used, version).Scan(&entry.Suggestions)
	return entry, err
}

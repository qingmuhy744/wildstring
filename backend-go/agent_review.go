package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

const agentReviewSchema = `
CREATE TABLE IF NOT EXISTS go_agent_review_receipts (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, idempotency_key text NOT NULL,
 fingerprint text NOT NULL, result jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,idempotency_key));
`

func (s *server) registerAgentReview(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/metadata-review/albums", s.protected(s.agentReviewAlbums))
	mux.HandleFunc("GET /api/v1/agent/metadata-review", s.protected(s.agentReview))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/reject", s.protected(s.agentReviewReject))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/accept", s.protected(s.agentReviewAccept))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/stale/purge", s.protected(s.agentReviewPurge))
}
func agentReviewPermission(u user) error {
	if !u.editsMusic {
		return failure(403, "admin_required")
	}
	return nil
}

type agentCandidate struct {
	ID              string          `json:"id"`
	TrackID         string          `json:"-"`
	MetadataVersion int             `json:"metadata_version"`
	Provider        string          `json:"provider"`
	SourceURL       *string         `json:"source_url"`
	CoverURL        *string         `json:"cover_url"`
	Fields          json.RawMessage `json:"fields"`
	Match           json.RawMessage `json:"match"`
	Status          string          `json:"-"`
	Digest          string          `json:"candidate_digest"`
	Stale           bool            `json:"stale"`
}

func (c *agentCandidate) fingerprint() string {
	data, _ := json.Marshal([]any{c.ID, c.TrackID, c.MetadataVersion, c.Provider, c.SourceURL, c.CoverURL, c.Fields, c.Match})
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}
func agentDecodeObject(data []byte) (map[string]any, error) {
	var value map[string]any
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	if err := d.Decode(&value); err != nil {
		return nil, err
	}
	return value, nil
}
func agentEditableFields(value map[string]any) map[string]any {
	result := map[string]any{}
	for key, v := range value {
		if _, ok := metadataArrays[key]; ok {
			result[key] = v
		} else if metadataStrings[key] || metadataNumbers[key] || key == "external_ids" {
			result[key] = v
		}
	}
	return result
}
func (s *server) agentReviewAlbums(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	pending, err := s.pendingProviderCounts(r.Context(), catalogArgs(r, u), displayedLibrary)
	if err != nil {
		return err
	}
	var total int
	var items []json.RawMessage
	err = s.db.QueryRow(r.Context(), `WITH visible AS (`+displayedTracks+` AND `+canEditMusic+`),grouped AS (
 SELECT v.metadata->>'album_id' id,min(v.metadata->>'album') title,(array_agg(v.metadata->'album_artists' ORDER BY v.id))[1] artists,count(*) count
 FROM visible v JOIN jsonb_object_keys($6::jsonb) p(id) ON p.id=v.id WHERE v.metadata->>'status'='available' AND coalesce(v.metadata->>'album_id','')<>'' GROUP BY v.metadata->>'album_id'),
 listed AS (SELECT * FROM grouped ORDER BY title COLLATE "C",id LIMIT $4 OFFSET $5)
 SELECT (SELECT count(*) FROM grouped),coalesce(jsonb_agg(jsonb_build_object('id',id,'title',title,'artists',coalesce(artists,'[]'::jsonb),'count',count) ORDER BY title COLLATE "C",id),'[]'::jsonb) FROM listed`, append(catalogArgs(r, u), limit, offset, pending)...).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentReview(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 500)
	if err != nil {
		return err
	}
	q := r.URL.Query()
	albumID, trackID, batchID := q.Get("album_id"), q.Get("track_id"), q.Get("batch_id")
	if trackID != "" {
		track, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), trackID)
		if err != nil {
			return err
		}
		var data struct {
			AlbumID string `json:"album_id"`
		}
		if err = json.Unmarshal(track.Metadata, &data); err != nil {
			return err
		}
		albumID = data.AlbumID
	}
	ctx := r.Context()
	var ids []string
	var total int
	err = s.db.QueryRow(ctx, `WITH visible AS (`+displayedTracks+` AND `+canEditMusic+`),
	matched AS (
	 SELECT id, row_number() OVER (ORDER BY coalesce((metadata->>'disc_number')::int,1),
	  coalesce((metadata->>'track_number')::int,2147483647),sort_key COLLATE "C",id)-1 pos
	 FROM visible v WHERE v.metadata->>'status'='available'
	  AND (($4<>'' AND v.metadata->>'album_id'=$4) OR ($4='' AND $5<>'' AND v.id=$5)
	   OR ($6<>'' AND EXISTS(SELECT FROM music_provider_batch_members bm JOIN music_provider_batches b ON b.id=bm.batch_id
	     WHERE bm.track_id=v.id AND bm.batch_id=$6 AND b.library_id=v.library_id)))),
	paging AS (SELECT coalesce((SELECT pos/$7::bigint*$7 FROM matched WHERE id=$5),$8::bigint) start)
	SELECT (SELECT count(*) FROM matched), start,
	 ARRAY(SELECT id FROM matched ORDER BY pos LIMIT $7 OFFSET start) FROM paging`,
		append(catalogArgs(r, u), albumID, trackID, batchID, limit, offset)...).Scan(&total, &offset, &ids)
	if err != nil {
		return err
	}

	providers := object{}
	suggestions := map[string][]agentCandidate{}
	rows, err := s.db.Query(ctx, `SELECT id,track_id,metadata_version,provider,source_url,cover_url,fields,match,status
	 FROM music_provider_suggestions WHERE track_id=ANY($1) AND status='pending' ORDER BY created_at DESC,id DESC`, ids)
	if err != nil {
		return err
	}
	for rows.Next() {
		var c agentCandidate
		if err = rows.Scan(&c.ID, &c.TrackID, &c.MetadataVersion, &c.Provider, &c.SourceURL, &c.CoverURL, &c.Fields, &c.Match, &c.Status); err != nil {
			rows.Close()
			return err
		}
		c.Digest = c.fingerprint()
		fields, err := agentDecodeObject(c.Fields)
		if err != nil {
			rows.Close()
			return err
		}
		c.Fields, _ = json.Marshal(agentEditableFields(fields))
		providers[c.Provider] = c.Provider
		suggestions[c.TrackID] = append(suggestions[c.TrackID], c)
	}
	if err = rows.Err(); err != nil {
		return err
	}

	rows, err = s.db.Query(ctx, `SELECT t.id,t.library_id,t.metadata,coalesce(m.version,1),
	  coalesce(m.observed,t.metadata),coalesce(m.overrides,'{}'::jsonb),t.relative_path,t.size_bytes,t.mtime_ns,c.files
	 FROM unnest($1::text[]) WITH ORDINALITY page(id,pos)
	 JOIN tracks t ON t.id=page.id LEFT JOIN music_metadata m ON m.track_id=t.id
	 LEFT JOIN (SELECT track_id, array_agg(data->>'file_version') files
	   FROM plugin_lyric_candidates c JOIN tracks v ON v.id=c.track_id
	   WHERE c.track_id=ANY($1) AND c.data->>'lyrics_version'=v.lyrics_version::text
	   GROUP BY track_id) c ON c.track_id=t.id ORDER BY page.pos`, ids)
	if err != nil {
		return err
	}
	items := []object{}
	for rows.Next() {
		var id, library string
		var metadata, observed, overrides object
		var version int
		var file trackRecord
		var lyricFiles []string
		if err = rows.Scan(&id, &library, &metadata, &version, &observed, &overrides, &file.RelativePath, &file.Size, &file.Mtime, &lyricFiles); err != nil {
			rows.Close()
			return err
		}
		candidates := suggestions[id]
		if candidates == nil {
			candidates = []agentCandidate{}
		}
		for i, c := range candidates {
			candidates[i].Stale = c.MetadataVersion != version || !agentCandidateMatches(c, metadata)
		}
		lyricCount := 0
		if len(lyricFiles) > 0 {
			signature := pluginTrackVersion(id, file)
			for _, version := range lyricFiles {
				if version == signature {
					lyricCount++
				}
			}
		}
		items = append(items, object{"id": id, "library_id": library, "title": metadata["title"], "album": metadata["album"], "album_id": metadata["album_id"], "artists": metadata["artists"], "metadata_version": version, "has_cover": metadata["has_cover"], "disc_number": metadata["disc_number"], "track_number": metadata["track_number"], "current": agentEditableFields(metadata), "original": agentEditableFields(observed), "overrides": agentEditableFields(overrides), "suggestions": candidates, "lyric_candidate_count": lyricCount})
	}
	if err = rows.Err(); err != nil {
		return err
	}
	result := page(items, total, limit, offset)
	result["album_id"] = albumID
	if batchID != "" {
		result["batch_id"] = batchID
	}
	result["provider_names"] = providers
	var releaseLock json.RawMessage
	if albumID != "" {
		err = s.db.QueryRow(r.Context(), `WITH visible AS (`+visibleTracks+` AND `+canEditMusic+`) SELECT to_jsonb(l) FROM music_album_release_locks l JOIN visible v ON v.library_id=l.library_id AND v.metadata->>'album_id'=l.album_id WHERE l.album_id=$4 LIMIT 1`, append(catalogArgs(r, u), albumID)...).Scan(&releaseLock)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	if len(releaseLock) > 0 {
		result["release_lock"] = releaseLock
	} else {
		result["release_lock"] = nil
	}
	writeJSON(w, 200, result)
	return nil
}
func agentReviewCandidate(ctx context.Context, db queryable, id, trackID string, lock bool) (agentCandidate, error) {
	var c agentCandidate
	sql := `SELECT id,track_id,metadata_version,provider,source_url,cover_url,fields,match,status FROM music_provider_suggestions WHERE id=$1 AND track_id=$2`
	if lock {
		sql += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, sql, id, trackID).Scan(&c.ID, &c.TrackID, &c.MetadataVersion, &c.Provider, &c.SourceURL, &c.CoverURL, &c.Fields, &c.Match, &c.Status)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, failure(404, "suggestion_not_found")
	}
	if err != nil {
		return c, err
	}
	c.Digest = c.fingerprint()
	return c, nil
}
func (s *server) agentReviewReject(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		AlbumID         string `json:"album_id"`
		TrackID         string `json:"track_id"`
		SuggestionID    string `json:"suggestion_id"`
		MetadataVersion int    `json:"metadata_version"`
		CandidateDigest string `json:"candidate_digest"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if (body.AlbumID == "" && body.TrackID == "") || (body.AlbumID != "" && body.TrackID != "") {
		return failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if body.SuggestionID != "" {
		if body.TrackID == "" || body.MetadataVersion < 1 || body.CandidateDigest == "" {
			return failure(422, "missing_reject_fields")
		}
		if _, err = findEditableTrack(ctx, tx, catalogArgs(r, u), body.TrackID); err != nil {
			return err
		}
		candidate, err := agentReviewCandidate(ctx, tx, body.SuggestionID, body.TrackID, true)
		if err != nil {
			return err
		}
		version, _, _, err := loadMetadataEdit(ctx, tx, body.TrackID)
		if err != nil {
			return err
		}
		if version != body.MetadataVersion {
			return failure(409, "metadata_version_conflict")
		}
		if candidate.Digest != body.CandidateDigest {
			return failure(409, "metadata_candidate_changed")
		}
	}
	result, err := tx.Exec(ctx, `WITH visible AS (`+visibleTracks+` AND `+canEditMusic+`) UPDATE music_provider_suggestions s SET status='rejected' FROM visible v WHERE s.track_id=v.id AND s.status='pending' AND v.metadata->>'status'='available' AND ($4='' OR v.metadata->>'album_id'=$4) AND ($5='' OR v.id=$5) AND ($6='' OR s.id=$6)`, append(catalogArgs(r, u), body.AlbumID, body.TrackID, body.SuggestionID)...)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "ignored", "ignored_count": result.RowsAffected(), "already_ignored": result.RowsAffected() == 0})
	return nil
}
func (s *server) agentReviewPurge(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `WITH visible AS (`+visibleTracks+` AND `+canEditMusic+`) SELECT s.id,s.metadata_version,coalesce(m.version,1),s.match,t.metadata,`+providerHasChanges+` FROM visible t JOIN music_provider_suggestions s ON s.track_id=t.id AND s.status='pending' LEFT JOIN music_metadata m ON m.track_id=t.id`, catalogArgs(r, u)...)
	if err != nil {
		return err
	}
	stale := []string{}
	remaining := 0
	for rows.Next() {
		var id string
		var before, current int
		var match, metadata []byte
		var changed bool
		if err = rows.Scan(&id, &before, &current, &match, &metadata, &changed); err != nil {
			rows.Close()
			return err
		}
		var values map[string]any
		if err = json.Unmarshal(metadata, &values); err != nil {
			rows.Close()
			return err
		}
		if !changed || before != current || !agentCandidateMatches(agentCandidate{Match: match}, values) {
			stale = append(stale, id)
		} else {
			remaining++
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `UPDATE music_provider_suggestions SET status='stale' WHERE id=ANY($1::text[]) AND status='pending'`, stale); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "purged", "purged_count": len(stale), "remaining_pending": remaining})
	return nil
}

func agentLookupFingerprint(track map[string]any) string {
	values := map[string]any{}
	for _, key := range []string{"title", "artists", "album", "album_artists", "duration_ms", "external_ids"} {
		values[key] = track[key]
	}
	var output bytes.Buffer
	encoder := json.NewEncoder(&output)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode(values)
	sum := sha256.Sum256(bytes.TrimSuffix(output.Bytes(), []byte("\n")))
	return hex.EncodeToString(sum[:])
}
func agentCandidateMatches(candidate agentCandidate, track map[string]any) bool {
	var match struct {
		InputFingerprint string `json:"input_fingerprint"`
	}
	return json.Unmarshal(candidate.Match, &match) == nil && match.InputFingerprint != "" && match.InputFingerprint == agentLookupFingerprint(track)
}

type agentReviewItem struct {
	TrackID         string   `json:"track_id"`
	SuggestionID    string   `json:"suggestion_id"`
	MetadataVersion int      `json:"metadata_version"`
	CandidateDigest string   `json:"candidate_digest"`
	Fields          []string `json:"fields"`
}

func (s *server) agentReviewAccept(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentReviewPermission(u); err != nil {
		return err
	}
	var body struct {
		Items          []agentReviewItem `json:"items"`
		IdempotencyKey string            `json:"idempotency_key"`
		CoverDraftID   *string           `json:"cover_draft_id"`
	}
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

	seen := map[string]bool{}
	for i := range body.Items {
		item := &body.Items[i]
		if item.TrackID == "" || len(item.TrackID) > 128 || item.SuggestionID == "" || len(item.SuggestionID) > 128 || item.MetadataVersion < 1 || len(item.CandidateDigest) != 64 || len(item.Fields) == 0 || len(item.Fields) > 40 || seen[item.TrackID] {
			return failure(422, "agent_invalid_input")
		}
		seen[item.TrackID] = true
		fields := map[string]bool{}
		for _, field := range item.Fields {
			if fields[field] {
				return failure(422, "invalid_suggestion_fields")
			}
			fields[field] = true
		}
		sort.Strings(item.Fields)
	}
	sort.Slice(body.Items, func(i, j int) bool { return body.Items[i].TrackID < body.Items[j].TrackID })
	fingerprintBytes, _ := json.Marshal([]any{body.Items, body.CoverDraftID})
	fingerprint := tokenHash(string(fingerprintBytes))
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var previous string
	var receipt []byte
	err = tx.QueryRow(ctx, `SELECT fingerprint,result FROM go_agent_review_receipts WHERE user_id=$1 AND idempotency_key=$2`, u.ID, body.IdempotencyKey).Scan(&previous, &receipt)
	if err == nil {
		if previous != fingerprint {
			return failure(409, "agent_idempotency_conflict")
		}
		if err = tx.Rollback(ctx); err != nil {
			return err
		}
		writeJSON(w, 200, json.RawMessage(receipt))
		return nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	type prepared struct {
		item      agentReviewItem
		track     trackRecord
		overrides map[string]any
		source    string
	}
	items := []prepared{}
	conflicts := []object{}
	targetLibrary := selectedLibrary(r)
	for _, item := range body.Items {
		track, findErr := findEditableTrack(ctx, tx, catalogArgs(r, u), item.TrackID)
		if findErr != nil {
			var problem apiError
			if errors.As(findErr, &problem) {
				conflicts = append(conflicts, object{"track_id": item.TrackID, "error_code": "track_not_found"})
				continue
			}
			return findErr
		}
		if targetLibrary != "" && targetLibrary != track.LibraryID {
			return failure(422, "library_required")
		}
		targetLibrary = track.LibraryID
		candidate, candidateErr := agentReviewCandidate(ctx, tx, item.SuggestionID, item.TrackID, true)
		if candidateErr != nil {
			var problem apiError
			if errors.As(candidateErr, &problem) {
				conflicts = append(conflicts, object{"track_id": item.TrackID, "error_code": "suggestion_not_found"})
				continue
			}
			return candidateErr
		}
		version, _, overrides, err := loadMetadataEdit(ctx, tx, item.TrackID)
		if err != nil {
			return err
		}
		var metadata map[string]any
		if err = json.Unmarshal(track.Metadata, &metadata); err != nil {
			return err
		}
		code := ""
		if track.Status != "available" || version != item.MetadataVersion || candidate.MetadataVersion != item.MetadataVersion || !agentCandidateMatches(candidate, metadata) {
			code = "metadata_version_conflict"
		} else if candidate.Status != "pending" || candidate.Digest != item.CandidateDigest {
			code = "metadata_candidate_changed"
		}
		if code != "" {
			conflicts = append(conflicts, object{"track_id": item.TrackID, "error_code": code})
			continue
		}
		var match struct {
			ReleaseID string `json:"release_id"`
		}
		_ = json.Unmarshal(candidate.Match, &match)
		if lockErr := providerReleaseConflict(ctx, tx, item.TrackID, candidate.Provider, match.ReleaseID, item.Fields); lockErr != nil {
			var problem apiError
			if errors.As(lockErr, &problem) {
				conflicts = append(conflicts, object{"track_id": item.TrackID, "error_code": problem.code})
				continue
			}
			return lockErr
		}
		fields, err := agentDecodeObject(candidate.Fields)
		if err != nil {
			return err
		}
		changes := map[string]any{}
		for _, field := range item.Fields {
			value, ok := fields[field]
			if !ok {
				return failure(422, "invalid_suggestion_fields")
			}
			changes[field] = value
		}
		if err = validateMusicOverrides(changes); err != nil {
			return err
		}
		for key, value := range changes {
			overrides[key] = value
		}
		items = append(items, prepared{item, track, overrides, candidate.Provider + ":" + *candidate.SourceURL})
	}
	var cover *agentCoverDraft
	var coverCandidate providerCoverSuggestion
	if body.CoverDraftID != nil {
		draft, coverErr := s.agentCoverDraft(ctx, tx, u, *body.CoverDraftID, true)
		if coverErr != nil {
			return coverErr
		}
		coverCandidate, coverErr = s.agentValidateCover(ctx, tx, catalogArgs(r, u), draft)
		if coverErr != nil {
			var problem apiError
			if errors.As(coverErr, &problem) {
				conflicts = append(conflicts, object{"track_id": draft.SourceTrack, "error_code": problem.code})
			} else {
				return coverErr
			}
		}
		cover = &draft
	}
	if len(conflicts) > 0 {
		writeJSON(w, 200, object{"status": "conflict", "conflicts": conflicts})
		return nil
	}
	results := []object{}
	metadataUpdated := map[string]bool{}
	for _, entry := range items {
		saved, err := saveMetadataWithHistory(ctx, tx, entry.item.TrackID, entry.item.MetadataVersion, entry.overrides, entry.track, u.ID, entry.source, entry.item.SuggestionID)
		if err != nil {
			var problem apiError
			if errors.As(err, &problem) && problem.status == 409 {
				writeJSON(w, 200, object{"status": "conflict", "conflicts": []object{{"track_id": entry.item.TrackID, "error_code": problem.code}}})
				return nil
			}
			return err
		}
		_, err = tx.Exec(ctx, `UPDATE music_provider_suggestions SET status=CASE WHEN id=$1 THEN 'applied' ELSE 'stale' END WHERE track_id=$2 AND status='pending'`, entry.item.SuggestionID, entry.item.TrackID)
		if err != nil {
			return err
		}
		results = append(results, object{"track_id": entry.item.TrackID, "metadata_version": saved["version"]})
		metadataUpdated[entry.item.TrackID] = true
	}
	if cover != nil {
		if err = s.agentApplyCover(ctx, tx, *cover, coverCandidate, metadataUpdated, true); err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `UPDATE go_agent_cover_drafts SET idempotency_key=$1 WHERE id=$2`, "cover-combined:"+cover.ID, cover.ID)
		if err != nil {
			return err
		}
	}
	response := object{"status": "applied", "items": results}
	raw, err := json.Marshal(response)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_review_receipts(user_id,idempotency_key,fingerprint,result) VALUES($1,$2,$3,$4)`, u.ID, body.IdempotencyKey, fingerprint, raw)
	if err != nil {
		var p *pgconn.PgError
		if errors.As(err, &p) && p.Code == "23505" {
			return failure(409, "agent_idempotency_conflict")
		}
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, response)
	return nil
}

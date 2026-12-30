package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

const agentReviewSchema = `
CREATE TABLE IF NOT EXISTS go_agent_review_receipts (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, idempotency_key text NOT NULL,
 fingerprint text NOT NULL, result jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id,idempotency_key));
ALTER TABLE go_agent_review_receipts ADD COLUMN IF NOT EXISTS undo_id text;
ALTER TABLE go_agent_review_receipts ADD COLUMN IF NOT EXISTS undo_items jsonb;
CREATE UNIQUE INDEX IF NOT EXISTS review_undo ON go_agent_review_receipts(undo_id) WHERE undo_id IS NOT NULL;
`

func (s *server) registerAgentReview(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/metadata-review/albums", s.protected(s.agentReviewAlbums))
	mux.HandleFunc("GET /api/v1/agent/metadata-review", s.protected(s.agentReview))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/reject", s.protected(s.agentReviewReject))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/accept", s.protected(s.agentReviewAccept))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/undo", s.protected(s.agentReviewUndo))
	mux.HandleFunc("POST /api/v1/agent/metadata-review/stale/purge", s.protected(s.agentReviewPurge))
}
func agentReviewPermission(u user) error {
	if !u.editsMusic {
		return failure(403, "admin_required")
	}
	return nil
}

type agentCandidate struct {
	ID              string            `json:"id"`
	TrackID         string            `json:"-"`
	MetadataVersion int               `json:"metadata_version"`
	Provider        string            `json:"provider"`
	SourceURL       *string           `json:"source_url"`
	CoverURL        *string           `json:"cover_url"`
	Fields          json.RawMessage   `json:"fields"`
	Match           json.RawMessage   `json:"match"`
	Status          string            `json:"-"`
	Digest          string            `json:"candidate_digest"`
	FillFields      []string          `json:"fill_fields"`
	FieldKeys       map[string]string `json:"field_keys"`
	CoverInvalid    bool              `json:"-"`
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
	scope := displayedLibrary + ` AND (($4<>'' AND t.metadata->>'album_id'=$4) OR ($4='' AND $5<>'' AND t.id=$5)
	   OR ($6<>'' AND EXISTS(SELECT FROM music_provider_batch_members bm JOIN music_provider_batches b ON b.id=bm.batch_id
	     WHERE bm.track_id=t.id AND bm.batch_id=$6 AND b.library_id=t.library_id)))`
	args := append(catalogArgs(r, u), albumID, trackID, batchID)
	pending, err := s.pendingProviderCounts(ctx, args, scope)
	if err != nil {
		return err
	}
	var ids []string
	var total int
	var releaseLock json.RawMessage
	err = s.db.QueryRow(ctx, `WITH visible AS (`+displayedTracks+` AND `+canEditMusic+`),
	matched AS (
	 SELECT v.id, row_number() OVER (ORDER BY coalesce((metadata->>'disc_number')::int,1),
	  coalesce((metadata->>'track_number')::int,2147483647),sort_key COLLATE "C",v.id)-1 pos
	 FROM visible v JOIN jsonb_object_keys($8::jsonb) p(id) ON p.id=v.id),
	paging AS (SELECT coalesce((SELECT pos/$6::bigint*$6 FROM matched WHERE id=$5),$7::bigint) start)
	SELECT (SELECT count(*) FROM matched),start,
	 ARRAY(SELECT id FROM matched ORDER BY pos LIMIT $6 OFFSET start),
	 (SELECT to_jsonb(l) FROM music_album_release_locks l JOIN visible v ON v.library_id=l.library_id AND v.metadata->>'album_id'=l.album_id WHERE l.album_id=$4 LIMIT 1)
	 FROM paging`, append(catalogArgs(r, u), albumID, trackID, limit, offset, pending)...).Scan(&total, &offset, &ids, &releaseLock)
	if err != nil {
		return err
	}
	providers := object{}
	suggestions := map[string][]agentCandidate{}
	rows, err := s.db.Query(ctx, `SELECT id,track_id,metadata_version,provider,source_url,cover_url,fields,match,status,cover_invalid
	 FROM music_provider_suggestions WHERE track_id=ANY($1) AND status='pending' ORDER BY created_at DESC,id DESC`, ids)
	if err != nil {
		return err
	}
	for rows.Next() {
		var c agentCandidate
		if err = rows.Scan(&c.ID, &c.TrackID, &c.MetadataVersion, &c.Provider, &c.SourceURL, &c.CoverURL, &c.Fields, &c.Match, &c.Status, &c.CoverInvalid); err != nil {
			rows.Close()
			return err
		}
		c.Digest = c.fingerprint()
		providers[c.Provider] = c.Provider
		suggestions[c.TrackID] = append(suggestions[c.TrackID], c)
	}
	if err = rows.Err(); err != nil {
		return err
	}

	rows, err = s.db.Query(ctx, `WITH albums AS (
	 SELECT library_id,metadata->>'album_id' album_id,count(*) n FROM tracks
	 WHERE NOT trashed AND metadata->>'status'='available' AND (library_id,metadata->>'album_id') IN
	  (SELECT library_id,metadata->>'album_id' FROM tracks WHERE id=ANY($1))
	 GROUP BY 1,2)
	SELECT t.id,t.library_id,t.metadata,coalesce(m.version,1),coalesce(a.n,1),
	  coalesce(m.observed,t.metadata),coalesce(m.overrides,'{}'::jsonb),t.relative_path,t.size_bytes,t.mtime_ns,c.files
	 FROM unnest($1::text[]) WITH ORDINALITY page(id,pos)
	 JOIN tracks t ON t.id=page.id LEFT JOIN albums a ON a.library_id=t.library_id AND a.album_id=t.metadata->>'album_id' LEFT JOIN music_metadata m ON m.track_id=t.id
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
		var version, albumSize int
		var file trackRecord
		var lyricFiles []string
		if err = rows.Scan(&id, &library, &metadata, &version, &albumSize, &observed, &overrides, &file.RelativePath, &file.Size, &file.Mtime, &lyricFiles); err != nil {
			rows.Close()
			return err
		}
		candidates := []agentCandidate{}
		for _, c := range suggestions[id] {
			if c.MetadataVersion != version || !agentCandidateMatches(c, metadata) {
				continue
			}
			fields, err := agentDecodeObject(c.Fields)
			if err != nil {
				rows.Close()
				return err
			}
			changed, fill, keys := providerDiff(metadata, fields)
			if c.CoverInvalid || c.CoverURL != nil && *c.CoverURL == "" {
				c.CoverURL = nil
			}
			if len(changed) == 0 && c.CoverURL == nil {
				continue
			}
			c.Fields, _ = json.Marshal(changed)
			c.FillFields, c.FieldKeys = fill, keys
			candidates = append(candidates, c)
		}
		if len(candidates) == 0 {
			continue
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
		items = append(items, object{"id": id, "library_id": library, "title": metadata["title"], "album": metadata["album"], "album_id": metadata["album_id"], "artists": metadata["artists"], "metadata_version": version, "has_cover": metadata["has_cover"], "disc_number": metadata["disc_number"], "track_number": metadata["track_number"], "current": agentEditableFields(metadata), "original": agentEditableFields(observed), "overrides": agentEditableFields(overrides), "album_track_count": albumSize, "suggestions": candidates, "lyric_candidate_count": lyricCount, "lyric_file_version": pluginTrackVersion(id, file)})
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
	result["release_lock"] = releaseLock
	writeJSON(w, 200, result)
	return nil
}
func agentReviewCandidate(ctx context.Context, db queryable, id, trackID string, lock bool) (agentCandidate, error) {
	var c agentCandidate
	sql := `SELECT id,track_id,metadata_version,provider,source_url,cover_url,fields,match,status,cover_invalid FROM music_provider_suggestions WHERE id=$1 AND track_id=$2`
	if lock {
		sql += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, sql, id, trackID).Scan(&c.ID, &c.TrackID, &c.MetadataVersion, &c.Provider, &c.SourceURL, &c.CoverURL, &c.Fields, &c.Match, &c.Status, &c.CoverInvalid)
	if errors.Is(err, pgx.ErrNoRows) {
		return c, failure(404, "suggestion_not_found")
	}
	if err != nil {
		return c, err
	}
	c.Digest = c.fingerprint()
	return c, nil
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
	rows, err := tx.Query(ctx, `WITH visible AS (`+visibleTracks+` AND `+canEditMusic+`) SELECT s.id,s.metadata_version,coalesce(m.version,1),s.match,t.metadata,s.fields,(not s.cover_invalid AND coalesce(s.cover_url,'')<>'') FROM visible t JOIN music_provider_suggestions s ON s.track_id=t.id AND s.status='pending' LEFT JOIN music_metadata m ON m.track_id=t.id`, catalogArgs(r, u)...)
	if err != nil {
		return err
	}
	stale := []string{}
	remaining := 0
	for rows.Next() {
		var id string
		var before, current int
		var match, metadata []byte
		var cover bool
		var fields object
		if err = rows.Scan(&id, &before, &current, &match, &metadata, &fields, &cover); err != nil {
			rows.Close()
			return err
		}
		var values map[string]any
		if err = json.Unmarshal(metadata, &values); err != nil {
			rows.Close()
			return err
		}
		changed, _, _ := providerDiff(values, fields)
		if (!cover && len(changed) == 0) || before != current || !agentCandidateMatches(agentCandidate{Match: match}, values) {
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

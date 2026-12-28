package main

import (
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

func init() {
	const manage = "library:manage"
	text := object{"type": "string"}
	track := object{"track_id": text, "library_id": text}
	album := object{"album_id": text, "library_id": text}
	version := object{"type": "integer", "minimum": 1}
	registerExtendedAgentTool("get_metadata_suggestions", "library:read", "Read previously queued metadata candidates and evidence.", true, track, []string{"track_id"}, agentProviderSuggestionTool(false))
	registerExtendedAgentTool("request_metadata_refresh", "tasks:write", "Queue metadata and cover candidates for visible tracks.", false,
		object{"track_ids": object{"type": "array", "items": text, "minItems": 1, "maxItems": 100}, "force": object{"type": "boolean"}, "library_id": text}, []string{"track_ids"}, (*server).agentProviderRefresh)
	registerExtendedAgentTool("get_album_release_lock", manage, "Read an album release lock.", true, album, []string{"album_id"}, agentProviderLock("GET"))
	registerExtendedAgentTool("set_album_release_lock", manage, "Save an album release lock.", false,
		object{"album_id": text, "library_id": text, "provider": text, "release_id": text, "source_url": text, "snapshot": object{"type": "object"}, "version": version}, []string{"album_id", "provider", "release_id"}, agentProviderLock("PUT"))
	registerExtendedAgentTool("clear_album_release_lock", manage, "Clear an album release lock.", false,
		object{"album_id": text, "library_id": text, "version": version}, []string{"album_id"}, agentProviderLock("DELETE"))
	registerExtendedAgentTool("get_cover_candidates", manage, "Read the saved cover candidates for an accessible track.", true, track, []string{"track_id"}, agentProviderSuggestionTool(true))
	registerExtendedAgentTool("get_cover_preview", manage, "Read a thumbnail for a cover candidate.", true,
		object{"suggestion_id": text, "library_id": text}, []string{"suggestion_id"}, (*server).agentProviderCover)
}

func agentProviderSuggestionTool(cover bool) extendedAgentTool {
	return func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
		return s.agentProviderSuggestions(r, u, raw, cover)
	}
}

func agentToolLibrary(r *http.Request, library string) *http.Request {
	if library == "" {
		return r
	}
	clone := r.Clone(r.Context())
	clone.Header.Set("X-Wildstring-Library", library)
	return clone
}

func (s *server) agentProviderSuggestions(r *http.Request, u user, raw json.RawMessage, cover bool) (any, error) {
	if err := agentReviewPermission(u); err != nil {
		return nil, err
	}
	var args struct {
		Track   string `json:"track_id"`
		Library string `json:"library_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.Track == "" {
		return nil, failure(422, "agent_invalid_input")
	}
	r = agentToolLibrary(r, args.Library)
	ctx := r.Context()
	track, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), args.Track)
	if err != nil {
		return nil, err
	}
	var metadata map[string]any
	if err = json.Unmarshal(track.Metadata, &metadata); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(ctx, `SELECT s.id,s.track_id,s.metadata_version,s.provider,s.source_url,s.cover_url,
 s.fields,s.match,s.status,s.created_at,coalesce(m.version,1)
 FROM music_provider_suggestions s LEFT JOIN music_metadata m ON m.track_id=s.track_id WHERE s.track_id=$1
 AND (NOT $2 OR (s.cover_url IS NOT NULL AND s.status<>'ignored')) ORDER BY s.created_at DESC,s.id LIMIT 30`, args.Track, cover)
	if err != nil {
		return nil, err
	}
	items := []object{}
	defer rows.Close()
	for rows.Next() {
		var c agentCandidate
		var created time.Time
		var version int
		if err = rows.Scan(&c.ID, &c.TrackID, &c.MetadataVersion, &c.Provider, &c.SourceURL, &c.CoverURL, &c.Fields, &c.Match, &c.Status, &created, &version); err != nil {
			return nil, err
		}
		digest := c.fingerprint()
		if c.SourceURL != nil {
			if _, err = providerCoverURL(*c.SourceURL); err != nil {
				c.SourceURL = nil
			}
		}
		fields, err := agentDecodeObject(c.Fields)
		if err != nil {
			return nil, err
		}
		items = append(items, object{"id": c.ID, "track_id": c.TrackID, "provider": c.Provider, "source_url": c.SourceURL, "fields": agentEditableFields(fields), "match": c.Match,
			"metadata_version": c.MetadataVersion, "current_metadata_version": version, "stale": c.MetadataVersion != version || !agentCandidateMatches(c, metadata),
			"status": c.Status, "created_at": created, "candidate_digest": digest})
	}
	return object{"track_id": args.Track, "items": items, "total": len(items)}, rows.Err()
}

func (s *server) agentProviderRefresh(r *http.Request, u user, raw json.RawMessage) (any, error) {
	if err := musicEditor(u); err != nil {
		return nil, err
	}
	if err := s.agentRequireScope(r, u, "library:read"); err != nil {
		return nil, err
	}
	var args struct {
		TrackIDs []string `json:"track_ids"`
		Force    bool     `json:"force"`
		Library  string   `json:"library_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if len(args.TrackIDs) == 0 || len(args.TrackIDs) > 100 {
		return nil, failure(422, "agent_invalid_input")
	}
	r = agentToolLibrary(r, args.Library)
	for _, id := range uniqueProviderIDs(args.TrackIDs) {
		track, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), id)
		if err != nil {
			return nil, err
		}
		if selectedLibrary(r) == "" {
			r = agentToolLibrary(r, track.LibraryID)
		}
	}
	body, _ := json.Marshal(object{"track_ids": args.TrackIDs, "force": args.Force})
	return agentCallHandler(r, u, s.providerQueue, "/api/v1/manage/providers/query", string(body), nil, nil)
}

func agentProviderLock(method string) extendedAgentTool {
	return func(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
		var args struct {
			Album    string `json:"album_id"`
			Library  string `json:"library_id"`
			Provider string `json:"provider"`
			Release  string `json:"release_id"`
			URL      string `json:"source_url"`
			Snapshot object `json:"snapshot"`
			Version  *int   `json:"version"`
		}
		if err := decodeScopedArgs(raw, &args); err != nil {
			return nil, err
		}
		if args.Album == "" {
			return nil, failure(422, "agent_invalid_input")
		}
		r = agentToolLibrary(r, args.Library).Clone(r.Context())
		r.Method = method
		query := url.Values{}
		if args.Version != nil {
			query.Set("version", strconv.Itoa(*args.Version))
		}
		body, _ := json.Marshal(object{"provider": args.Provider, "release_id": args.Release, "source_url": args.URL, "snapshot": args.Snapshot, "version": args.Version})
		return agentCallHandler(r, u, s.manageReleaseLock, "/api/v1/manage/albums/"+args.Album+"/release-lock", string(body), map[string]string{"album": args.Album}, query)
	}
}

func (s *server) agentProviderCover(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		ID      string `json:"suggestion_id"`
		Library string `json:"library_id"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.ID == "" {
		return nil, failure(422, "agent_invalid_input")
	}
	ctx := r.Context()
	candidate, err := s.loadProviderCover(ctx, agentToolLibrary(r, args.Library), u, args.ID)
	if err != nil {
		return nil, err
	}
	config, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return nil, err
	}
	image, err := s.fetchProviderCover(ctx, config, creds, candidate.URL, 350)
	if err != nil {
		return nil, failure(502, providerRequestError(err).Code)
	}
	return object{"suggestion_id": args.ID, "metadata_version": candidate.Version,
		"image": object{"mime_type": "image/jpeg", "data": base64.StdEncoding.EncodeToString(image)}}, nil
}

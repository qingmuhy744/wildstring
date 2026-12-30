package main

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

const providerReleaseSchema = `
CREATE TABLE IF NOT EXISTS music_album_release_locks (
 library_id text NOT NULL REFERENCES libraries ON DELETE CASCADE, album_id text NOT NULL,
 provider text NOT NULL, release_id text NOT NULL, source_url text NOT NULL, snapshot jsonb NOT NULL DEFAULT '{}',
 version integer NOT NULL DEFAULT 1, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(library_id,album_id));
`

func (s *server) registerReleaseLocks(mux *http.ServeMux) {
	for _, method := range []string{"GET", "PUT", "DELETE"} {
		mux.HandleFunc(method+" /api/v1/manage/albums/{album}/release-lock", s.protected(s.manageReleaseLock))
	}
}

func (s *server) manageReleaseLock(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	ctx := r.Context()
	args := catalogArgs(r, u)
	album := r.PathValue("album")
	var library string
	err := s.db.QueryRow(ctx, `WITH visible AS (`+visibleTracks+` AND `+canEditMusic+`) SELECT library_id FROM visible WHERE metadata->>'album_id'=$4
	 AND metadata->>'status'='available' LIMIT 1`, append(args, album)...).Scan(&library)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "album_not_found")
	}
	if err != nil {
		return err
	}
	const read = `SELECT to_jsonb(l) FROM music_album_release_locks l WHERE library_id=$1 AND album_id=$2`
	var result object
	switch r.Method {
	case "GET":
		err = s.db.QueryRow(ctx, read, library, album).Scan(&result)
		if errors.Is(err, pgx.ErrNoRows) {
			writeJSON(w, 200, object{"album_id": album, "locked": false})
			break
		}
		if err != nil {
			return err
		}
		result["locked"] = true
		writeJSON(w, 200, result)
	case "PUT":
		var body struct {
			Provider string `json:"provider"`
			Release  string `json:"release_id"`
			URL      string `json:"source_url"`
			Snapshot object `json:"snapshot"`
			Version  *int   `json:"version"`
		}
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		body.Provider, body.Release = strings.TrimSpace(body.Provider), strings.TrimSpace(body.Release)
		if body.Provider == "" || len(body.Provider) > 100 || body.Release == "" || len(body.Release) > 256 || len(body.URL) > 2048 ||
			(body.Version != nil && *body.Version < 1) {
			return failure(422, "invalid_release_lock")
		}
		if body.URL != "" {
			if u, err := providerCoverURL(body.URL); err != nil || u.Scheme != "https" {
				return failure(422, "invalid_release_lock")
			}
		}
		if body.Snapshot == nil {
			body.Snapshot = object{}
		}
		err = s.db.QueryRow(ctx, `WITH saved AS (
		 INSERT INTO music_album_release_locks(library_id,album_id,provider,release_id,source_url,snapshot)
		 SELECT $1,$2,$3,$4,$5,$6 WHERE $7::integer IS NULL OR EXISTS
		 (SELECT 1 FROM music_album_release_locks WHERE library_id=$1 AND album_id=$2)
		 ON CONFLICT(library_id,album_id) DO UPDATE SET provider=excluded.provider,release_id=excluded.release_id,
		   source_url=excluded.source_url,snapshot=excluded.snapshot,version=music_album_release_locks.version+1,updated_at=now()
		 WHERE $7::integer IS NULL OR music_album_release_locks.version=$7 RETURNING *) SELECT to_jsonb(saved) FROM saved`,
			library, album, body.Provider, body.Release, body.URL, body.Snapshot, body.Version).Scan(&result)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "release_lock_version_conflict")
		}
		if err != nil {
			return err
		}
		result["locked"] = true
		writeJSON(w, 200, result)
	case "DELETE":
		var version *int
		if raw := r.URL.Query().Get("version"); raw != "" {
			v, err := strconv.Atoi(raw)
			if err != nil || v < 1 {
				return failure(422, "invalid_release_lock")
			}
			version = &v
		}
		tag, err := s.db.Exec(ctx, `DELETE FROM music_album_release_locks WHERE library_id=$1 AND album_id=$2 AND ($3::int IS NULL OR version=$3)`, library, album, version)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			if err = s.db.QueryRow(ctx, read, library, album).Scan(&result); errors.Is(err, pgx.ErrNoRows) {
				return failure(404, "release_lock_not_found")
			}
			if err != nil {
				return err
			}
			return failure(409, "release_lock_version_conflict")
		}
		writeJSON(w, 200, object{"album_id": album, "cleared": true})
	}
	return nil
}

func providerReleaseConflict(ctx context.Context, tx pgx.Tx, trackID, provider, release string, keys []string) error {
	for _, key := range keys {
		switch key {
		case "album", "album_artists", "track_total", "disc_total", "release_date", "original_date", "external_ids", "cover":
			var conflict bool
			err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM music_album_release_locks l JOIN tracks t
			 ON t.library_id=l.library_id AND t.metadata->>'album_id'=l.album_id WHERE t.id=$1 AND (l.provider<>$2 OR l.release_id<>$3))`,
				trackID, provider, release).Scan(&conflict)
			if err != nil {
				return err
			}
			if conflict {
				return failure(409, "album_release_lock_conflict")
			}
			return nil
		}
	}
	return nil
}

type providerCoverSuggestion struct {
	ID, Track, URL, Provider, Release string
	Version                           int
	Library                           string
	CoverPath                         *string
}

func (s *server) loadProviderCover(ctx context.Context, r *http.Request, u user, id string) (providerCoverSuggestion, error) {
	var candidate providerCoverSuggestion
	candidate.ID = id
	var invalid bool
	err := s.db.QueryRow(ctx, `SELECT track_id,cover_url,provider,coalesce(match->>'release_id',''),metadata_version,cover_invalid
	 FROM music_provider_suggestions WHERE id=$1 AND cover_url IS NOT NULL`, id).
		Scan(&candidate.Track, &candidate.URL, &candidate.Provider, &candidate.Release, &candidate.Version, &invalid)
	if errors.Is(err, pgx.ErrNoRows) {
		return candidate, failure(404, "suggestion_not_found")
	}
	if err != nil {
		return candidate, err
	}
	track, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), candidate.Track)
	if err != nil {
		return candidate, err
	}
	if invalid {
		return candidate, errProviderCoverGone
	}
	candidate.Library, candidate.CoverPath = track.LibraryID, track.CoverPath
	return candidate, nil
}

func (s *server) providerCoverPreview(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	candidate, err := s.loadProviderCover(ctx, r, u, r.PathValue("suggestion"))
	if err != nil {
		return err
	}
	image, err := s.providerPreview(ctx, candidate)
	if err != nil {
		return err
	}
	data := image.thumbnail
	if r.URL.Query().Get("size") == "original" {
		data = image.original
	}
	w.Header().Set("X-Cover-SHA256", image.sha)
	privateJPEG(w, r, data, "private, no-store")
	return nil
}

func (s *server) prepareProviderCover(ctx context.Context, candidate providerCoverSuggestion) (string, error) {
	image, err := s.providerPreview(ctx, candidate)
	if err != nil {
		return "", err
	}
	return s.saveProviderCover(image.original)
}

func (s *server) saveProviderCover(image []byte) (string, error) {
	if err := s.media.MkdirAll("provider-covers", 0700); err != nil {
		return "", err
	}
	id, err := agentID()
	if err != nil {
		return "", err
	}
	path := "provider-covers/" + id + ".jpg"
	return path, s.media.WriteFile(path, image, 0600)
}

func setProviderCover(ctx context.Context, tx pgx.Tx, id string, expected int, candidate providerCoverSuggestion, path string) error {
	var current string
	var version int
	if err := tx.QueryRow(ctx, `SELECT t.id,coalesce(m.version,1) FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id
	 WHERE t.id=$1 FOR UPDATE OF t`, id).Scan(&current, &version); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "track_not_found")
		}
		return err
	}
	if version != expected {
		return failure(409, "metadata_version_conflict")
	}
	if err := providerReleaseConflict(ctx, tx, id, candidate.Provider, candidate.Release, []string{"cover"}); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO music_cover_overrides(track_id,original_path,original_source,original_has_cover)
		SELECT id,cover_path,metadata->>'cover_source',coalesce((metadata->>'has_cover')::boolean,false) FROM tracks WHERE id=$1
		ON CONFLICT(track_id) DO NOTHING`, id); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `UPDATE tracks SET cover_path=$2,metadata=metadata||'{"cover_source":"online","has_cover":true}'::jsonb WHERE id=$1`, id, path)
	return err
}

func (s *server) providerApplyCover(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 {
		return failure(422, "invalid_metadata_version")
	}
	ctx := r.Context()
	candidate, err := s.loadProviderCover(ctx, r, u, r.PathValue("suggestion"))
	if err != nil {
		return err
	}
	if candidate.Version != body.Version {
		return failure(409, "metadata_version_conflict")
	}
	path, err := s.prepareProviderCover(ctx, candidate)
	if err != nil {
		return err
	}
	saved := false
	defer func() {
		if !saved {
			_ = s.media.Remove(path)
		}
	}()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err = setProviderCover(ctx, tx, candidate.Track, body.Version, candidate, path); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	saved = true
	s.refreshMusicPortable(ctx, candidate.Track)
	writeJSON(w, 200, object{"applied": true})
	return nil
}

var providerProbing sync.Mutex

func (s *server) providerNetworkTest(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Mode string  `json:"proxy_mode"`
		URL  *string `json:"proxy_url"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return failure(422, "invalid_proxy_settings")
	}
	if body.Mode != "environment" && body.Mode != "custom" && body.Mode != "direct" {
		return failure(422, "invalid_proxy_settings")
	}
	if !providerProbing.TryLock() {
		return failure(409, "network_test_running")
	}
	defer providerProbing.Unlock()
	ctx := r.Context()
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	cfg.ProxyMode = body.Mode
	if body.URL != nil && *body.URL != "" {
		creds.ProxyURL = *body.URL
	}
	if _, err = parseProviderProxy(creds.ProxyURL); err != nil {
		return err
	}
	if body.Mode == "custom" && creds.ProxyURL == "" {
		return failure(422, "proxy_not_configured")
	}
	const sample = "76df3287-6cda-33eb-8e9a-044b5e15ffdd"
	specs := []struct {
		id, endpoint, field string
		configured          bool
		values              url.Values
	}{
		{"musicbrainz", musicBrainzAPI + "artist/bfcc6d75-a6a5-4bc6-8282-47aec8531818", "id", true, url.Values{"fmt": {"json"}}},
		{"lastfm", lastfmAPI, "artist", creds.APIKey != "", url.Values{"method": {"artist.getInfo"}, "artist": {"Cher"}, "api_key": {creds.APIKey}, "format": {"json"}}},
		{"caa", coverArchiveAPI + sample, "images", true, nil},
		{"acoustid", acoustidAPI, "results", creds.AcoustID != "", url.Values{"client": {creds.AcoustID}, "trackid": {"9ff43b6a-4f16-427c-93c2-92307ca505e0"}}},
	}
	items := make([]object, len(specs))
	var waiting sync.WaitGroup
	for i, spec := range specs {
		waiting.Go(func() {
			start := time.Now()
			u, _ := url.Parse(spec.endpoint)
			domain := u.Hostname()
			checks := []object{}
			item := object{"provider": spec.id, "domain": domain, "status": "unconfigured", "code": spec.id + "_not_configured", "scope": "functional_api", "elapsed_ms": 0,
				"via_proxy": body.Mode == "custom", "checks": checks}
			items[i] = item
			if !spec.configured {
				return
			}
			if body.Mode == "environment" {
				req, _ := http.NewRequest(http.MethodGet, spec.endpoint, nil)
				proxy, _ := http.ProxyFromEnvironment(req)
				item["via_proxy"] = proxy != nil
			}
			value, err := s.requestProvider(ctx, cfg, creds, spec.endpoint, spec.values, false)
			stage := "api"
			if err == nil && value[spec.field] == nil {
				err = providerRemoteError{"provider_invalid_response", 200, false}
			}
			if err == nil {
				checks = append(checks, object{"name": stage, "status": "ok", "code": "valid_response", "scope": "functional_api", "domain": domain, "http_status": 200})
				switch spec.id {
				case "caa":
					stage = "image_download_decode"
					_, err = s.fetchProviderCover(ctx, cfg, creds, archiveCover(value), 250)
					if err == nil {
						checks = append(checks, object{"name": stage, "status": "ok", "code": "image_decoded", "scope": "cover_download", "domain": domain})
					}
				case "lastfm":
					checks = append(checks, object{"name": "personal_authorization", "status": "unverified", "code": "separate_user_authorization", "scope": "personal_account", "domain": domain})
				case "acoustid":
					checks = append(checks, object{"name": "local_fingerprint", "status": "unverified", "code": "separate_local_capability", "scope": "audio_recognition", "domain": domain})
				}
			}
			if err == nil {
				item["status"], item["code"], item["http_status"] = "ok", "reachable", 200
			} else {
				failed := providerRequestError(err)
				item["status"], item["code"] = "error", failed.Code
				failureDetail := object{"name": stage, "status": "error", "code": failed.Code, "scope": "functional_api", "domain": domain}
				if failed.Status != 0 {
					item["http_status"], failureDetail["http_status"] = failed.Status, failed.Status
				}
				checks = append(checks, failureDetail)
			}
			item["checks"], item["elapsed_ms"] = checks, time.Since(start).Milliseconds()
		})
	}
	waiting.Wait()
	writeJSON(w, 200, object{"proxy_mode": body.Mode, "items": items})
	return nil
}

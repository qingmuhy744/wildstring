package main

import (
	"context"
	"encoding/json"
	"errors"
	"maps"
	"net/http"
	"slices"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const providerTaskSchema = `
CREATE TABLE IF NOT EXISTS music_provider_jobs (
 id text PRIMARY KEY, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE, metadata_version integer NOT NULL,
 status text NOT NULL DEFAULT 'queued', error text, warnings jsonb NOT NULL DEFAULT '[]', options jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
 next_attempt timestamptz NOT NULL DEFAULT now(), attempts integer NOT NULL DEFAULT 0, acknowledged_at timestamptz);
CREATE INDEX IF NOT EXISTS music_provider_jobs_track ON music_provider_jobs(track_id);
CREATE UNIQUE INDEX IF NOT EXISTS music_provider_one_active ON music_provider_jobs(track_id) WHERE status IN ('queued','running');
CREATE TABLE IF NOT EXISTS music_provider_intents (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, metadata_version integer NOT NULL, options jsonb NOT NULL);
CREATE TABLE IF NOT EXISTS music_provider_batches (id text PRIMARY KEY, library_id text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS music_provider_batch_members (
 batch_id text NOT NULL REFERENCES music_provider_batches ON DELETE CASCADE, job_id text NOT NULL, track_id text NOT NULL,
 title text NOT NULL, position integer NOT NULL, PRIMARY KEY(batch_id,track_id));
CREATE TABLE IF NOT EXISTS music_provider_suggestions (
 id text PRIMARY KEY, job_id text REFERENCES music_provider_jobs ON DELETE CASCADE, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
 metadata_version integer NOT NULL, provider text NOT NULL, source_url text NOT NULL, cover_url text,
 fields jsonb NOT NULL, match jsonb NOT NULL DEFAULT '{}', status text NOT NULL DEFAULT 'pending', created_at timestamptz NOT NULL DEFAULT now());
ALTER TABLE music_provider_suggestions
 ALTER COLUMN job_id DROP NOT NULL,
 ADD COLUMN IF NOT EXISTS content_hash text NOT NULL DEFAULT '',
 ADD COLUMN IF NOT EXISTS cover_invalid boolean NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS music_provider_suggestions_track ON music_provider_suggestions(track_id,created_at DESC);
`

type providerOptions struct {
	Sources     []string `json:"sources"`
	Title       string   `json:"query_title"`
	Artist      string   `json:"query_artist"`
	Mode        string   `json:"mode"`
	Force       bool     `json:"force"`
	Interactive bool     `json:"interactive"`
}
type providerSource struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Kind string `json:"kind"`
}
type providerJob struct {
	ID, Track         string
	Version, Attempts int
	Options           providerOptions
}
type providerCandidate struct {
	Provider, URL, Cover string
	Fields, Match        object
}

func (s *server) registerProviders(mux *http.ServeMux) {
	prefix := "/api/v1/manage/providers"
	for route, handler := range map[string]actorHandler{
		"GET ": s.providerConfig, "PUT ": s.saveProviderConfig,
		"POST /network-test": s.providerNetworkTest, "GET /sources": s.providerSources,
		"POST /query": s.providerQueue, "POST /refresh": s.providerQueue, "GET /refresh/{batch}": s.providerProgress,
		"GET /tasks": s.providerTasks, "GET /jobs": s.providerTasks,
		"POST /tasks/history/clear": s.providerArchive, "POST /tasks/attention/clear": s.providerArchive,
		"POST /tasks/clear-queued": s.providerArchive, "POST /tasks/tracks/{track}/review": s.providerArchive,
		"POST /tasks/{job}/retry": s.providerArchive, "GET /tracks/{track}": s.providerResults,
		"POST /suggestions/{suggestion}/apply": s.providerApply,
		"POST /suggestions/{suggestion}/cover": s.providerApplyCover, "GET /suggestions/{suggestion}/cover-preview": s.providerCoverPreview,
	} {
		method, path, _ := strings.Cut(route, " ")
		mux.HandleFunc(method+" "+prefix+path, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
			switch {
			case path == "/sources" || path == "" && method == "GET":
				if !u.editsMusic && u.Profile != "owner" {
					return failure(403, "metadata_write_required")
				}
			case path == "" || path == "/network-test":
				if err := userOwner(u); err != nil {
					return err
				}
			case strings.HasPrefix(path, "/tracks/") || strings.HasPrefix(path, "/suggestions/"):
				// A concrete resource identifies the library in these handlers.
			default:
				if err := s.requireMusicEditor(r, u, selectedLibrary(r)); err != nil {
					return err
				}
			}
			return handler(w, r, u)
		}))
	}
}

func (s *server) availableProviderSources(ctx context.Context, cfg providerSettings, creds providerCredentials) ([]providerSource, error) {
	items := []providerSource{}
	for _, id := range cfg.Priority {
		switch {
		case id == "musicbrainz" && cfg.MusicBrainz:
			items = append(items, providerSource{id, "MusicBrainz", "builtin"})
		case id == "lastfm" && cfg.LastFM && creds.APIKey != "":
			items = append(items, providerSource{id, "Last.fm", "builtin"})
		}
	}
	rows, err := s.db.Query(ctx, `SELECT manifest FROM source_plugins WHERE enabled AND metadata_enabled AND manifest->'capabilities' ? 'metadata' ORDER BY priority,id`)
	if err != nil {
		return nil, err
	}
	manifests, err := pgx.CollectRows(rows, pgx.RowTo[pluginManifest])
	if err != nil {
		return nil, err
	}
	for _, p := range manifests {
		if pluginAvailable(p) {
			items = append(items, providerSource{p.ID, p.Name, "plugin"})
		}
	}
	return items, nil
}

func (s *server) providerSources(w http.ResponseWriter, r *http.Request, u user) error {
	cfg, creds, _, err := s.loadProviders(r.Context(), s.db, false)
	if err != nil {
		return err
	}
	items, err := s.availableProviderSources(r.Context(), cfg, creds)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

// Metadata refresh and lyric scans accept the same explicit track selection.
func validScanTrackIDs(scope string, ids []string) bool {
	if scope != "tracks" {
		return ids == nil
	}
	return len(ids) > 0 && len(ids) <= 500 && !slices.ContainsFunc(ids, func(id string) bool {
		return strings.TrimSpace(id) == "" || len(id) > 128
	})
}

func (s *server) providerQueue(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		providerOptions
		TrackIDs []string `json:"track_ids"`
		Scope    string   `json:"scope"`
		ID       string   `json:"id"`
	}
	refresh := strings.HasSuffix(r.URL.Path, "/refresh")
	body.Mode = "all"
	if refresh {
		body.Mode = "missing"
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Title, body.Artist = strings.TrimSpace(body.Title), strings.TrimSpace(body.Artist)
	if refresh {
		if !slices.Contains([]string{"library", "album", "track", "tracks"}, body.Scope) ||
			(body.Scope == "library" || body.Scope == "tracks") != (body.ID == "") || !validScanTrackIDs(body.Scope, body.TrackIDs) ||
			len(body.ID) > 128 || (body.Mode != "missing" && body.Mode != "all") || body.Title != "" || body.Artist != "" {
			return failure(422, "invalid_refresh_scope")
		}
		body.Interactive = body.Scope == "track"
	} else {
		if len(body.TrackIDs) == 0 || len(body.TrackIDs) > 100 || body.Scope != "" || body.ID != "" || len(body.Title) > 1200 || len(body.Artist) > 1200 {
			return failure(422, "invalid_request")
		}
		if (body.Title != "" || body.Artist != "") && len(body.TrackIDs) != 1 {
			return failure(422, "invalid_query_override")
		}
	}
	if body.TrackIDs != nil {
		body.TrackIDs = uniqueProviderIDs(body.TrackIDs)
	}
	ctx := r.Context()
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	if !cfg.Enabled {
		return failure(409, "providers_disabled")
	}
	sources, err := s.availableProviderSources(ctx, cfg, creds)
	if err != nil {
		return err
	}
	if body.Scope == "tracks" && len(sources) == 0 {
		return failure(409, "providers_disabled")
	}
	if body.Sources != nil {
		if len(body.Sources) == 0 || len(body.Sources) > 20 {
			return failure(422, "invalid_provider_sources")
		}
		for _, id := range body.Sources {
			if !slices.ContainsFunc(sources, func(src providerSource) bool { return src.ID == id }) {
				return failure(422, "invalid_provider_sources")
			}
		}
		body.Sources = uniqueProviderIDs(body.Sources)
	}
	lib := selectedLibrary(r)
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT t.id,t.metadata->>'title',coalesce(m.version,1) FROM tracks t JOIN libraries l ON l.id=t.library_id
	 LEFT JOIN music_metadata m ON m.track_id=t.id WHERE l.enabled AND t.library_id=$1 AND NOT t.trashed AND t.metadata->>'status'='available'
	 AND ($2='library' OR ($2='album' AND t.metadata->>'album_id'=$3) OR ($2='track' AND t.id=$3)
	      OR ($2 IN ('','tracks') AND t.id=ANY($4))) ORDER BY t.id FOR UPDATE OF t`, lib, body.Scope, body.ID, body.TrackIDs)
	if err != nil {
		return err
	}
	type target struct {
		ID, Title string
		Version   int
	}
	tracks, err := pgx.CollectRows(rows, pgx.RowToStructByPos[target])
	if err != nil {
		return err
	}
	if (body.TrackIDs != nil && len(tracks) != len(body.TrackIDs)) || ((body.Scope == "track" || body.Scope == "album") && len(tracks) == 0) {
		return failure(404, "track_not_found")
	}
	result := object{"queued": 0, "already_active": 0, "total": len(tracks)}
	batch, err := agentID()
	if err != nil {
		return err
	}
	if refresh {
		if _, err = tx.Exec(ctx, "INSERT INTO music_provider_batches(id,library_id) VALUES($1,$2)", batch, lib); err != nil {
			return err
		}
		result["batch_id"] = batch
	}
	added, upgraded, intents := 0, 0, 0
	for i, track := range tracks {
		job, changed, err := enqueueProviderTrack(ctx, tx, track.ID, track.Version, body.providerOptions)
		if err != nil {
			return err
		}
		switch changed {
		case "added":
			added++
		case "upgraded":
			upgraded++
		case "intent":
			intents++
		}
		if refresh {
			if _, err = tx.Exec(ctx, "INSERT INTO music_provider_batch_members VALUES($1,$2,$3,$4,$5)", batch, job, track.ID, track.Title, i); err != nil {
				return err
			}
		}
	}
	result["queued"], result["already_active"] = added, len(tracks)-added
	if upgraded > 0 {
		result["upgraded"] = upgraded
	}
	if intents > 0 {
		result["refresh_intents"] = intents
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.providerWake.notify()
	writeJSON(w, 200, result)
	return nil
}

func uniqueProviderIDs(values []string) []string {
	seen := map[string]bool{}
	result := make([]string, 0, len(values))
	for _, id := range values {
		if !seen[id] {
			result = append(result, id)
			seen[id] = true
		}
	}
	return result
}

func enqueueProviderTrack(ctx context.Context, tx pgx.Tx, track string, version int, requested providerOptions) (string, string, error) {
	id, err := agentID()
	if err != nil {
		return "", "", err
	}
	if _, err = tx.Exec(ctx, "INSERT INTO music_provider_seen VALUES($1) ON CONFLICT DO NOTHING", track); err != nil {
		return "", "", err
	}
	tag, err := tx.Exec(ctx, `INSERT INTO music_provider_jobs(id,track_id,metadata_version,options)
	 VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, id, track, version, requested)
	if err != nil {
		return "", "", err
	}
	if tag.RowsAffected() > 0 {
		return id, "added", nil
	}
	var status string
	var previousVersion int
	var options providerOptions
	err = tx.QueryRow(ctx, `SELECT id,status,metadata_version,options FROM music_provider_jobs
	 WHERE track_id=$1 AND status IN ('queued','running') FOR UPDATE`, track).Scan(&id, &status, &previousVersion, &options)
	if errors.Is(err, pgx.ErrNoRows) {
		return enqueueProviderTrack(ctx, tx, track, version, requested)
	}
	if err != nil {
		return "", "", err
	}
	merged := options
	if requested.Interactive || len(requested.Sources) > 0 {
		merged.Sources, merged.Title, merged.Artist = requested.Sources, requested.Title, requested.Artist
	}
	if requested.Mode == "all" {
		merged.Mode = "all"
	}
	merged.Force, merged.Interactive = merged.Force || requested.Force, merged.Interactive || requested.Interactive
	if previousVersion == version && !requested.Force && options.Mode == merged.Mode && options.Interactive == merged.Interactive &&
		options.Title == merged.Title && options.Artist == merged.Artist && slices.Equal(options.Sources, merged.Sources) {
		return id, "", nil
	}
	if status == "queued" {
		_, err = tx.Exec(ctx, `UPDATE music_provider_jobs SET options=$2,metadata_version=$3,updated_at=now(),
		 next_attempt=CASE WHEN $4 THEN now() ELSE next_attempt END WHERE id=$1`, id, merged, version, requested.Interactive)
		return id, "upgraded", err
	}
	_, err = tx.Exec(ctx, `INSERT INTO music_provider_intents VALUES($1,$2,$3)
	 ON CONFLICT(track_id) DO UPDATE SET metadata_version=excluded.metadata_version,options=excluded.options`, track, version, merged)
	return id, "intent", err
}

const providerBatchRows = `SELECT m.job_id id,m.track_id,coalesce(t.metadata->>'title',m.title) title,
 coalesce(j.status,'stale') status,CASE WHEN j.id IS NULL THEN 'refresh_target_removed' ELSE j.error END error,
 coalesce(j.warnings::text,'[]') warnings,m.position
 FROM music_provider_batch_members m LEFT JOIN music_provider_jobs j ON j.id=m.job_id LEFT JOIN tracks t ON t.id=m.track_id WHERE m.batch_id=$1`

func (s *server) providerProgress(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("batch")
	var ok bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM music_provider_batches WHERE id=$1 AND library_id=$2)", id, selectedLibrary(r)).Scan(&ok); err != nil {
		return err
	}
	if !ok {
		return failure(404, "refresh_batch_not_found")
	}
	rows, err := s.db.Query(ctx, `WITH jobs AS (`+providerBatchRows+`) SELECT jsonb_build_object('total',(SELECT count(*) FROM jobs),
	 'truncated',(SELECT count(*)>1000 FROM jobs),'counts',coalesce((SELECT jsonb_object_agg(status,n) FROM (SELECT status,count(*) n FROM jobs GROUP BY status) c),'{}'),
	 'items',coalesce((SELECT jsonb_agg(to_jsonb(i)-'position') FROM (SELECT * FROM jobs ORDER BY position LIMIT 1000) i),'[]'))`, id)
	if err != nil {
		return err
	}
	result, err := pgx.CollectExactlyOneRow(rows, pgx.RowTo[object])
	if err != nil {
		return err
	}
	counts, _ := result["counts"].(map[string]any)
	delete(result, "counts")
	for _, status := range []string{"queued", "running", "completed", "failed", "no_match", "stale"} {
		result[status] = 0
		if n, ok := counts[status]; ok {
			result[status] = n
		}
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) pendingProviderCounts(ctx context.Context, args []any, visibility string) (map[string]int, error) {
	ids, err := pendingProviderIDs(ctx, s.db, args, visibility)
	if err != nil {
		return nil, err
	}
	counts := make(map[string]int, len(ids))
	for id, suggestions := range ids {
		counts[id] = len(suggestions)
	}
	return counts, nil
}

// Check the same Go lookup fingerprint as acceptance. Group before decoding so a
// track's lookup data is read and hashed just once, even with multiple sources.
func pendingProviderIDs(ctx context.Context, db musicQueryRows, args []any, visibility string) (map[string][]string, error) {
	rows, err := db.Query(ctx, `SELECT t.id,t.metadata,jsonb_agg(jsonb_build_object(
   'id',s.id,'fingerprint',s.match->>'input_fingerprint','fields',s.fields,'cover',NOT s.cover_invalid AND coalesce(trim(s.cover_url),'')<>''))
  FROM tracks t JOIN libraries l ON l.id=t.library_id
  JOIN music_provider_suggestions s ON s.track_id=t.id AND s.status='pending'
  LEFT JOIN music_metadata m ON m.track_id=t.id
  WHERE `+visibility+` AND `+canEditMusic+` AND ($3='' OR l.id=$3) AND NOT t.trashed
  AND t.metadata->>'status'='available' AND s.metadata_version=coalesce(m.version,1) GROUP BY t.id`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	ids := map[string][]string{}
	for rows.Next() {
		var id string
		var metadata object
		var suggestions []struct {
			ID          string
			Fingerprint string
			Fields      object
			Cover       bool
		}
		if err = rows.Scan(&id, &metadata, &suggestions); err != nil {
			return nil, err
		}
		current := agentLookupFingerprint(metadata)
		for _, item := range suggestions {
			if item.Fingerprint != current {
				continue
			}
			if !item.Cover {
				if changed, _, _ := providerDiff(metadata, item.Fields); len(changed) == 0 {
					continue
				}
			}
			ids[id] = append(ids[id], item.ID)
		}
	}
	return ids, rows.Err()
}

const providerTaskRows = `SELECT j.id,t.id track_id,t.metadata->>'title' title,j.status,j.error,j.warnings::text warnings,
 extract(epoch from j.created_at) created_at,extract(epoch from j.updated_at) updated_at,
 extract(epoch from j.acknowledged_at) acknowledged_at,
 count(*) OVER (PARTITION BY j.track_id) job_count,coalesce(p.value::int,0) suggestion_count,
 CASE WHEN j.status='failed' OR j.warnings<>'[]' THEN 1 ELSE 0 END has_issue,
 CASE WHEN j.acknowledged_at IS NULL AND (j.status='failed' OR j.warnings<>'[]') THEN 1 ELSE 0 END requires_attention
 FROM music_provider_jobs j JOIN tracks t ON t.id=j.track_id
 LEFT JOIN jsonb_each_text($7::jsonb) p ON p.key=j.track_id WHERE t.library_id=$1`

func (s *server) providerTasks(w http.ResponseWriter, r *http.Request, u user) error {
	q := r.URL.Query()
	view := q.Get("view")
	if view == "" {
		view = "queue"
	}
	if view != "queue" && view != "history" && view != "attention" && view != "active" {
		return failure(422, "invalid_task_view")
	}
	limit, offset, err := pageValues(r, 50)
	if err != nil {
		return err
	}
	if !q.Has("limit") {
		limit = 20
	}
	jobs := strings.HasSuffix(r.URL.Path, "/jobs")
	pending, err := s.pendingProviderCounts(r.Context(), catalogArgs(r, u), allowedLibrary)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `WITH counted AS (`+providerTaskRows+`), all_jobs AS (
  SELECT * FROM counted WHERE $2='' OR id IN (SELECT job_id FROM music_provider_batch_members WHERE batch_id=$2)
 ), latest AS (
	 SELECT DISTINCT ON (track_id) * FROM all_jobs ORDER BY track_id,(status IN ('queued','running')) DESC,updated_at DESC,id DESC
	 ), selected AS (SELECT * FROM latest WHERE CASE $3 WHEN 'history' THEN status NOT IN ('queued','running') AND (acknowledged_at IS NOT NULL OR (suggestion_count=0 AND requires_attention=0))
	 WHEN 'attention' THEN requires_attention=1 WHEN 'active' THEN status IN ('queued','running')
	 ELSE status IN ('queued','running') OR (acknowledged_at IS NULL AND (suggestion_count>0 OR requires_attention=1)) END),
	 page AS (SELECT * FROM selected ORDER BY updated_at DESC,id LIMIT $4 OFFSET $5)
	 SELECT jsonb_build_object('items',CASE WHEN $6::boolean THEN coalesce((SELECT jsonb_agg(to_jsonb(j)) FROM
	 (SELECT * FROM all_jobs ORDER BY updated_at DESC,id LIMIT 20) j),'[]') ELSE coalesce((SELECT jsonb_agg(to_jsonb(page)) FROM page),'[]') END,
	 'total',(SELECT count(*) FROM selected),'view',$3::text,'limit',$4::int,'offset',$5::int,
	 'queued',(SELECT count(*) FROM all_jobs WHERE status='queued'),'running',(SELECT count(*) FROM all_jobs WHERE status='running'),
	 'snapshot_at',extract(epoch from now()),'retention_days',30,'counts',jsonb_build_object(
	  'active',(SELECT count(*) FROM latest WHERE status IN ('queued','running')),
	  'pending',(SELECT count(*) FROM latest WHERE acknowledged_at IS NULL AND suggestion_count>0 AND requires_attention=0),
	  'attention',(SELECT count(*) FROM latest WHERE requires_attention=1),
	  'history',(SELECT count(*) FROM latest WHERE status NOT IN ('queued','running') AND (acknowledged_at IS NOT NULL OR (suggestion_count=0 AND requires_attention=0)))))`,
		selectedLibrary(r), q.Get("batch_id"), view, limit, offset, jobs, pending)
	if err != nil {
		return err
	}
	result, err := pgx.CollectExactlyOneRow(rows, pgx.RowTo[json.RawMessage])
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

// A rejected suggestion belongs to its track even after its job is cleared.
// Detach those rows before the job's ON DELETE CASCADE removes other history.
const clearProviderHistory = `
 WITH expired AS (
   SELECT j.id FROM music_provider_jobs j JOIN tracks t ON t.id=j.track_id
   WHERE ($1::text IS NULL OR t.library_id=$1) AND j.updated_at<=coalesce(to_timestamp($2),now()-interval '30 days')
    AND j.status NOT IN ('queued','running')
    AND (j.acknowledged_at IS NOT NULL OR ($1 IS NOT NULL AND j.status<>'failed' AND j.warnings='[]'))
    AND NOT EXISTS(SELECT FROM music_provider_suggestions s WHERE s.job_id=j.id AND s.status='pending')
 ), retained AS (
   UPDATE music_provider_suggestions s SET job_id=NULL FROM expired e WHERE s.job_id=e.id AND s.status='rejected'
 )
 DELETE FROM music_provider_jobs j USING expired e WHERE j.id=e.id`

func (s *server) providerArchive(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	lib := selectedLibrary(r)
	if id := r.PathValue("job"); id != "" {
		var track string
		var version int
		var options providerOptions
		err := s.db.QueryRow(ctx, `SELECT j.track_id,coalesce(m.version,1),j.options FROM music_provider_jobs j JOIN tracks t ON t.id=j.track_id
		 LEFT JOIN music_metadata m ON m.track_id=t.id WHERE j.id=$1 AND t.library_id=$2 AND j.status IN ('failed','no_match','stale')`,
			id, lib).Scan(&track, &version, &options)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "provider_task_not_found")
		}
		if err != nil {
			return err
		}
		tx, err := s.db.Begin(ctx)
		if err != nil {
			return err
		}
		defer tx.Rollback(ctx)
		options.Interactive = true
		next, _, err := enqueueProviderTrack(ctx, tx, track, version, options)
		if err != nil {
			return err
		}
		if err = tx.Commit(ctx); err != nil {
			return err
		}
		s.providerWake.notify()
		writeJSON(w, 200, object{"id": next, "status": "queued"})
		return nil
	}
	var body struct {
		Through float64 `json:"through"`
		Batch   string  `json:"batch_id"`
		View    string  `json:"view"`
	}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
	}
	if body.Through == 0 {
		body.Through = float64(time.Now().UnixNano()) / 1e9
	}
	var rows int64
	switch {
	case strings.HasSuffix(r.URL.Path, "/clear-queued"):
		tag, err := s.db.Exec(ctx, `UPDATE music_provider_jobs j SET status='stale',error='refresh_cancelled',updated_at=now(),acknowledged_at=now()
		 FROM tracks t WHERE j.track_id=t.id AND t.library_id=$1 AND j.status='queued'`, lib)
		if err != nil {
			return err
		}
		rows = tag.RowsAffected()
	case strings.HasSuffix(r.URL.Path, "/history/clear"):
		tag, err := s.db.Exec(ctx, clearProviderHistory, lib, body.Through)
		if err != nil {
			return err
		}
		rows = tag.RowsAffected()
	default:
		tag, err := s.db.Exec(ctx, `UPDATE music_provider_jobs j SET acknowledged_at=now() FROM tracks t WHERE j.track_id=t.id
		 AND t.library_id=$1 AND j.updated_at<=to_timestamp($2) AND j.status NOT IN ('queued','running')
		 AND ($3='' OR EXISTS(SELECT 1 FROM music_provider_batch_members b WHERE b.batch_id=$3 AND b.job_id=j.id))
		 AND ($4='' OR t.id=$4) AND j.acknowledged_at IS NULL`, lib, body.Through, body.Batch, r.PathValue("track"))
		if err != nil {
			return err
		}
		rows = tag.RowsAffected()
	}
	writeJSON(w, 200, object{"cleared": rows, "updated": rows, "cancelled": rows})
	return nil
}

func (s *server) providerResults(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("track")
	track, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	sources, err := s.availableProviderSources(ctx, cfg, creds)
	if err != nil {
		return err
	}
	names := map[string]string{"musicbrainz": "MusicBrainz", "lastfm": "Last.fm"}
	priority := make([]string, 0, len(sources))
	for _, source := range sources {
		names[source.ID] = source.Name
		priority = append(priority, source.ID)
	}
	var suggestions []object
	var jobs json.RawMessage
	current := providerMetadata(track.Metadata)
	err = s.db.QueryRow(ctx, `SELECT
	 (SELECT coalesce(jsonb_agg(to_jsonb(s)),'[]') FROM (
	   SELECT s.id,s.track_id,s.metadata_version,s.provider,s.source_url,s.fields,s.match,s.status,s.created_at,
	    CASE WHEN NOT s.cover_invalid THEN nullif(trim(s.cover_url),'') END cover_url
	   FROM music_provider_suggestions s LEFT JOIN music_metadata m ON m.track_id=s.track_id
	   WHERE s.track_id=$1 AND s.status='pending' AND s.metadata_version=coalesce(m.version,1) AND s.match->>'input_fingerprint'=$3
	    AND $4='available'
	   ORDER BY array_position($2::text[],s.provider) NULLS LAST,coalesce((s.match->>'score')::numeric,0) DESC,s.created_at DESC,s.id) s),
	 (SELECT coalesce(jsonb_agg(to_jsonb(j)),'[]') FROM (
	   SELECT id,status,error,warnings::text warnings,extract(epoch from updated_at) updated_at FROM music_provider_jobs WHERE track_id=$1 ORDER BY created_at DESC LIMIT 10) j)`,
		id, priority, agentLookupFingerprint(current), track.Status).Scan(&suggestions, &jobs)
	if err != nil {
		return err
	}
	visible := suggestions[:0]
	for _, item := range suggestions {
		changed, _, _ := providerDiff(current, remoteObject(item["fields"]))
		if len(changed) == 0 && item["cover_url"] == nil {
			continue
		}
		display := object{}
		for _, key := range []string{"title", "artists", "album"} {
			display[key] = current[key]
			if value, ok := changed[key]; ok {
				display[key] = value
			}
		}
		item["display"], item["fields"] = display, changed
		visible = append(visible, item)
		if len(visible) == 30 {
			break
		}
	}
	writeJSON(w, 200, object{"suggestions": visible, "jobs": jobs, "provider_names": names, "available_sources": sources})
	return nil
}

func (s *server) providerApply(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int      `json:"version"`
		Fields  []string `json:"fields"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.Fields) == 0 || len(body.Fields) > 30 {
		return failure(422, "invalid_suggestion_fields")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var id, provider, release, fingerprint string
	var version int
	var snapshot []byte
	var sourceURL string
	suggestion := r.PathValue("suggestion")
	err = tx.QueryRow(ctx, `SELECT track_id,metadata_version,fields,provider,source_url,coalesce(match->>'release_id',''),coalesce(match->>'input_fingerprint','')
		FROM music_provider_suggestions WHERE id=$1 AND status='pending' FOR UPDATE`,
		suggestion).Scan(&id, &version, &snapshot, &provider, &sourceURL, &release, &fingerprint)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "suggestion_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version {
		return failure(409, "metadata_version_conflict")
	}
	track, err := findEditableTrack(ctx, tx, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	current := providerMetadata(track.Metadata)
	if track.Status != "available" || agentLookupFingerprint(current) != fingerprint {
		return failure(409, "metadata_candidate_changed")
	}
	fields, err := agentDecodeObject(snapshot)
	if err != nil {
		return err
	}
	fields, _, _ = providerDiff(current, fields)
	_, _, overrides, err := loadMetadataEdit(ctx, tx, id)
	if err != nil {
		return err
	}
	chosen := make(map[string]any, len(body.Fields))
	for _, key := range body.Fields {
		value, ok := fields[key]
		if !ok {
			return failure(422, "invalid_suggestion_fields")
		}
		chosen[key] = value
	}
	if err = validateMusicOverrides(chosen); err != nil {
		return err
	}
	maps.Copy(overrides, chosen)
	if err = providerReleaseConflict(ctx, tx, id, provider, release, body.Fields); err != nil {
		return err
	}
	doc, err := saveMetadataWithHistory(ctx, tx, id, version, overrides, track, u.ID, provider+":"+sourceURL, suggestion)
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "UPDATE music_provider_suggestions SET status='applied' WHERE id=$1", suggestion); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.refreshMusicPortable(ctx, id)
	writeJSON(w, 200, doc)
	return nil
}

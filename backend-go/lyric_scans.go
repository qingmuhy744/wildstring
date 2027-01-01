package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const lyricScanSchema = `
CREATE TABLE IF NOT EXISTS go_lyric_scan_settings (
 singleton boolean PRIMARY KEY CHECK(singleton), default_profile text NOT NULL DEFAULT 'low',
 low_seconds integer NOT NULL DEFAULT 10, medium_seconds integer NOT NULL DEFAULT 5, high_seconds integer NOT NULL DEFAULT 2,
 version integer NOT NULL DEFAULT 1);
INSERT INTO go_lyric_scan_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS go_lyric_locks (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, locked boolean NOT NULL, version integer NOT NULL);
CREATE TABLE IF NOT EXISTS go_lyric_batches (
 id text PRIMARY KEY, library_id text NOT NULL, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 options jsonb NOT NULL, status text NOT NULL, total integer NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(), next_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS go_lyric_items (
 id text PRIMARY KEY, batch_id text NOT NULL REFERENCES go_lyric_batches ON DELETE CASCADE, track_id text NOT NULL,
 title text NOT NULL, position integer NOT NULL, status text NOT NULL DEFAULT 'queued', error text,
 job_id text, candidate_id text, quality jsonb, baseline jsonb, results jsonb NOT NULL DEFAULT '{}', previous jsonb,
 fingerprint text, applied_version integer, updated_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX IF NOT EXISTS go_lyric_items_queue ON go_lyric_items(batch_id,position) WHERE status='queued';
CREATE TABLE IF NOT EXISTS go_lyric_scan_seen (
 track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, fingerprint text NOT NULL, options_hash text NOT NULL);
`

type lyricScanPrefs struct {
	Profile string `json:"default_profile"`
	Low     int    `json:"low_seconds"`
	Medium  int    `json:"medium_seconds"`
	High    int    `json:"high_seconds"`
	Version int    `json:"version"`
}

type lyricScanOptions struct {
	Scope      string            `json:"scope"`
	ScopeID    *string           `json:"scope_id"`
	TrackIDs   []string          `json:"track_ids,omitempty"`
	Mode       string            `json:"mode"`
	Goal       int               `json:"goal"`
	Preference string            `json:"preference"`
	Profile    string            `json:"rate_profile"`
	Interval   int               `json:"interval_seconds"`
	Force      bool              `json:"force"`
	Plugins    []string          `json:"plugin_ids"`
	Providers  []lyricScanPlugin `json:"providers,omitempty"`
}
type lyricScanPlugin struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Version int    `json:"version"`
}
type lyricScanQuality struct {
	Level               int     `json:"level"`
	Label               string  `json:"label"`
	Words               bool    `json:"word_timed"`
	Bilingual           bool    `json:"bilingual"`
	WordCoverage        float64 `json:"word_coverage"`
	TimedCoverage       float64 `json:"timed_coverage"`
	TimelineMonotonic   *bool   `json:"timeline_monotonic"`
	TranslationCoverage float64 `json:"translation_coverage"`
	Lines               int     `json:"lines"`
	Version             int     `json:"version,omitempty"`
	FileVersion         string  `json:"file_version,omitempty"`
}

func (s *server) registerLyricScans(mux *http.ServeMux) {
	for pattern, handler := range map[string]actorHandler{
		"GET /api/v1/manage/lyric-scan-settings":              s.lyricScanSettings,
		"PUT /api/v1/manage/lyric-scan-settings":              s.lyricScanSettings,
		"GET /api/v1/manage/lyric-scans":                      s.lyricScanList,
		"GET /api/v1/manage/lyric-scans/sources":              s.lyricScanSources,
		"POST /api/v1/manage/lyric-scans":                     s.createLyricScan,
		"POST /api/v1/manage/lyric-scans/preview":             s.createLyricScan,
		"GET /api/v1/manage/lyric-scans/{scan}":               s.lyricScanDetail,
		"POST /api/v1/manage/lyric-scans/{scan}/control":      s.lyricScanControl,
		"POST /api/v1/manage/lyric-scans/{scan}/apply":        s.applyLyricScan,
		"POST /api/v1/manage/lyric-scan-items/{item}/restore": s.restoreLyricScan,
		"GET /api/v1/manage/tracks/{track}/lyric-lock":        s.lyricLock,
		"PUT /api/v1/manage/tracks/{track}/lyric-lock":        s.lyricLock,
	} {
		mux.HandleFunc(pattern, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
			if strings.HasSuffix(pattern, "/lyric-scan-settings") || strings.HasSuffix(pattern, "/sources") {
				if r.Method != "GET" || !u.editsMusic {
					if err := userOwner(u); err != nil {
						return err
					}
				}
			} else if r.PathValue("track") == "" {
				if err := s.requireMusicEditor(r, u, selectedLibrary(r)); err != nil {
					return err
				}
			}
			return handler(w, r, u)
		}))
	}
}
func (s *server) loadLyricScanPrefs(ctx context.Context) (lyricScanPrefs, error) {
	var prefs lyricScanPrefs
	err := s.db.QueryRow(ctx, `SELECT default_profile,low_seconds,medium_seconds,high_seconds,version FROM go_lyric_scan_settings WHERE singleton`).
		Scan(&prefs.Profile, &prefs.Low, &prefs.Medium, &prefs.High, &prefs.Version)
	return prefs, err
}
func (s *server) lyricScanSettings(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	if r.Method == "PUT" {
		prefs := lyricScanPrefs{"low", 10, 5, 2, 0}
		if err := readJSON(w, r, &prefs); err != nil {
			return err
		}
		if prefs.Version < 1 || !slices.Contains([]string{"low", "medium", "high"}, prefs.Profile) || prefs.High < 1 ||
			prefs.Low > 120 || prefs.Low < prefs.Medium || prefs.Medium < prefs.High {
			return failure(422, "invalid_lyric_scan_settings")
		}
		tag, err := s.db.Exec(ctx, `UPDATE go_lyric_scan_settings SET default_profile=$1,low_seconds=$2,medium_seconds=$3,
		 high_seconds=$4,version=version+1 WHERE singleton AND version=$5`, prefs.Profile, prefs.Low, prefs.Medium, prefs.High, prefs.Version)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(409, "lyric_scan_settings_conflict")
		}
	}
	settings, err := s.loadLyricScanPrefs(ctx)
	if err != nil {
		return err
	}
	writeJSON(w, 200, settings)
	return nil
}

func (s *server) availableLyricPlugins(ctx context.Context) ([]lyricScanPlugin, error) {
	rows, err := s.db.Query(ctx, `SELECT manifest,version FROM source_plugins WHERE enabled AND lyrics_enabled
	 AND manifest->'capabilities' ? 'lyrics' ORDER BY priority,id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []lyricScanPlugin{}
	for rows.Next() {
		var p pluginManifest
		var v int
		if err := rows.Scan(&p, &v); err != nil {
			return nil, err
		}
		if pluginAvailable(p) {
			items = append(items, lyricScanPlugin{p.ID, p.Name, v})
		}
	}
	return items, rows.Err()
}
func (s *server) lyricScanSources(w http.ResponseWriter, r *http.Request, u user) error {
	items, err := s.availableLyricPlugins(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) createLyricScan(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	opts := lyricScanOptions{Scope: "library", Mode: "upgrade", Goal: 5, Preference: "timing", Interval: 10}
	if err := readJSON(w, r, &opts); err != nil {
		return err
	}
	if opts.Providers != nil || !slices.Contains([]string{"library", "album", "tracks"}, opts.Scope) || !validScanTrackIDs(opts.Scope, opts.TrackIDs) ||
		(opts.Scope == "album") != (opts.ScopeID != nil) || (opts.ScopeID != nil && (len(*opts.ScopeID) == 0 || len(*opts.ScopeID) > 200)) ||
		!slices.Contains([]string{"missing", "upgrade"}, opts.Mode) || opts.Goal < 1 || opts.Goal > 5 ||
		!slices.Contains([]string{"timing", "bilingual"}, opts.Preference) || opts.Interval < 1 || opts.Interval > 120 ||
		!slices.Contains([]string{"", "low", "medium", "high", "custom"}, opts.Profile) {
		return failure(422, "lyric_scan_invalid_scope")
	}
	if opts.Scope == "tracks" {
		opts.TrackIDs = uniqueProviderIDs(opts.TrackIDs)
	}
	sources, err := s.availableLyricPlugins(ctx)
	if err != nil {
		return err
	}
	if opts.Plugins != nil {
		if len(opts.Plugins) == 0 || len(opts.Plugins) > 20 {
			return failure(422, "lyric_scan_invalid_providers")
		}
		for _, id := range opts.Plugins {
			if !slices.ContainsFunc(sources, func(source lyricScanPlugin) bool { return source.ID == id }) {
				return failure(422, "lyric_scan_invalid_providers")
			}
		}
		sources = slices.DeleteFunc(sources, func(p lyricScanPlugin) bool { return !slices.Contains(opts.Plugins, p.ID) })
	}
	lib := selectedLibrary(r)
	const selection = `FROM tracks t JOIN libraries l ON l.id=t.library_id WHERE l.enabled AND NOT t.trashed AND t.metadata->>'status'='available'
	 AND t.library_id=$1 AND ($2::text IS NULL OR t.metadata->>'album_id'=$2) AND ($3::text[] IS NULL OR t.id=ANY($3))`
	if strings.HasSuffix(r.URL.Path, "/preview") {
		var total int
		if err = s.db.QueryRow(ctx, "SELECT count(*) "+selection, lib, opts.ScopeID, opts.TrackIDs).Scan(&total); err != nil {
			return err
		}
		if opts.Scope == "tracks" && total != len(opts.TrackIDs) {
			return failure(404, "track_not_found")
		}
		writeJSON(w, 200, object{"total": total, "options": opts})
		return nil
	}
	if len(sources) == 0 {
		return failure(409, "source_plugins_disabled")
	}
	opts.Providers = sources
	prefs, err := s.loadLyricScanPrefs(ctx)
	if err != nil {
		return err
	}
	if opts.Profile == "" {
		opts.Profile = prefs.Profile
	}
	if opts.Profile != "custom" {
		opts.Interval = map[string]int{"low": prefs.Low, "medium": prefs.Medium, "high": prefs.High}[opts.Profile]
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, "SELECT 1 FROM go_lyric_scan_settings WHERE singleton FOR UPDATE"); err != nil {
		return err
	}
	var active int
	if err = tx.QueryRow(ctx, "SELECT count(*) FROM go_lyric_batches WHERE status IN ('running','paused')").Scan(&active); err != nil {
		return err
	}
	if active >= 10 {
		return failure(409, "lyric_scan_queue_full")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO go_lyric_batches(id,library_id,user_id,options,status,total) VALUES($1,$2,$3,$4,'running',0)`, id, lib, u.ID, opts); err != nil {
		return err
	}
	tag, err := tx.Exec(ctx, `INSERT INTO go_lyric_items(id,batch_id,track_id,title,position)
	 SELECT md5($4||':'||t.id),$4,t.id,t.metadata->>'title',
	 row_number() OVER(ORDER BY t.metadata->>'album_id',t.metadata->>'disc_number',t.metadata->>'track_number',t.id) `+selection, lib, opts.ScopeID, opts.TrackIDs, id)
	if err != nil {
		return err
	}
	if opts.Scope == "tracks" && tag.RowsAffected() != int64(len(opts.TrackIDs)) {
		return failure(404, "track_not_found")
	}
	if _, err = tx.Exec(ctx, `UPDATE go_lyric_batches SET total=$2,status=CASE WHEN $2::integer=0 THEN 'completed' ELSE 'running' END WHERE id=$1`, id, tag.RowsAffected()); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.writeLyricScan(w, r, id)
}

const lyricScanSummary = `jsonb_build_object('id',b.id,'options',b.options,'status',b.status,'total',b.total,
 'created_at',extract(epoch from b.created_at),'updated_at',extract(epoch from b.updated_at),
 'counts',coalesce((SELECT jsonb_object_agg(status,n) FROM (SELECT status,count(*) n FROM go_lyric_items WHERE batch_id=b.id GROUP BY status) counts),'{}'),
 'cooldowns',coalesce((SELECT jsonb_agg(jsonb_build_object('plugin_id',p.plugin_id,
   'cooldown_until',extract(epoch from p.cooldown_until),'reason','source_plugin_rate_limited'))
   FROM go_plugin_pacing p WHERE p.cooldown_until>now()),'[]'))`

func (s *server) lyricScanList(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT `+lyricScanSummary+` FROM go_lyric_batches b WHERE library_id=$1 ORDER BY created_at DESC LIMIT 30`, selectedLibrary(r))
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) lyricScanDetail(w http.ResponseWriter, r *http.Request, u user) error {
	return s.writeLyricScan(w, r, r.PathValue("scan"))
}
func (s *server) writeLyricScan(w http.ResponseWriter, r *http.Request, id string) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var result json.RawMessage
	err = s.db.QueryRow(r.Context(), `SELECT `+lyricScanSummary+` || jsonb_build_object('offset',$4::int,'limit',$3::int,'items',
	 coalesce((SELECT jsonb_agg(item) FROM (SELECT to_jsonb(i)-'fingerprint'-'previous'-'applied_version' ||
	 jsonb_build_object('lyric_lock',jsonb_build_object('locked',coalesce(l.locked,false),'version',coalesce(l.version,1))) item
	 FROM go_lyric_items i LEFT JOIN go_lyric_locks l ON l.track_id=i.track_id WHERE i.batch_id=b.id
	 ORDER BY i.position LIMIT $3 OFFSET $4) q),'[]')) FROM go_lyric_batches b WHERE b.id=$1 AND b.library_id=$2`,
		id, selectedLibrary(r), limit, offset).Scan(&result)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "lyric_scan_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) lyricScanControl(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Action string `json:"action"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	id := r.PathValue("scan")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var status string
	err = tx.QueryRow(ctx, `SELECT status FROM go_lyric_batches WHERE id=$1 AND library_id=$2 FOR UPDATE`, id, selectedLibrary(r)).Scan(&status)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "lyric_scan_not_found")
	}
	if err != nil {
		return err
	}
	next := ""
	switch body.Action {
	case "pause":
		if status == "running" {
			next = "paused"
		}
	case "resume":
		if status == "paused" {
			next = "running"
		}
	case "cancel":
		if status == "running" || status == "paused" {
			next = "cancelled"
			_, err = tx.Exec(ctx, "UPDATE go_lyric_items SET status='cancelled',updated_at=now() WHERE batch_id=$1 AND status IN ('queued','running')", id)
		}
	case "retry_failed":
		if status != "running" {
			tag, e := tx.Exec(ctx, `UPDATE go_lyric_items SET status='queued',error=NULL,job_id=NULL,updated_at=now()
			 WHERE batch_id=$1 AND (status='failed' OR error IS NOT NULL) AND status NOT IN ('applied','restored')`, id)
			err = e
			if err == nil && tag.RowsAffected() > 0 {
				next = "running"
			}
		}
	default:
		return failure(422, "invalid_request")
	}
	if err != nil {
		return err
	}
	if next == "" {
		return failure(409, "lyric_scan_state_conflict")
	}
	if _, err = tx.Exec(ctx, "UPDATE go_lyric_batches SET status=$2,next_at=now(),updated_at=now() WHERE id=$1", id, next); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.writeLyricScan(w, r, id)
}

func (s *server) lyricLock(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("track")
	if _, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), id); err != nil {
		return err
	}
	result := struct {
		Locked  bool `json:"locked"`
		Version int  `json:"version"`
	}{Version: 1}
	if r.Method == "PUT" {
		var body struct {
			Locked  *bool `json:"locked"`
			Version int   `json:"version"`
		}
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		if body.Locked == nil || body.Version < 1 {
			return failure(422, "invalid_request")
		}
		err := s.db.QueryRow(ctx, `INSERT INTO go_lyric_locks(track_id,locked,version)
		 SELECT $1,$2,2 WHERE $3::integer=1 OR EXISTS(SELECT 1 FROM go_lyric_locks WHERE track_id=$1)
		 ON CONFLICT(track_id) DO UPDATE SET locked=excluded.locked,version=go_lyric_locks.version+1
		 WHERE go_lyric_locks.version=$3 RETURNING locked,version`, id, *body.Locked, body.Version).Scan(&result.Locked, &result.Version)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(409, "lyric_lock_version_conflict")
		}
		if err != nil {
			return err
		}
	} else {
		err := s.db.QueryRow(ctx, "SELECT locked,version FROM go_lyric_locks WHERE track_id=$1", id).Scan(&result.Locked, &result.Version)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	writeJSON(w, 200, result)
	return nil
}

func lyricQuality(value normalizedPluginLyrics) lyricScanQuality {
	var result lyricScanQuality
	var timed, words, translated int
	last, ordered := int64(-1), true
	translationTimes := map[int64]bool{}
	for _, line := range value.Layers["translation"] {
		if line.Time != nil && strings.TrimSpace(line.Text) != "" {
			translationTimes[*line.Time] = true
		}
	}
	for _, line := range value.Lines {
		if strings.TrimSpace(line.Text) == "" {
			continue
		}
		result.Lines++
		if line.Time != nil {
			timed++
			ordered = ordered && *line.Time >= last
			last = *line.Time
		}
		if len(line.Words) > 0 {
			words++
		}
		if line.Translation != "" || (line.Time != nil && translationTimes[*line.Time]) {
			translated++
		}
	}
	denominator := float64(max(result.Lines, 1))
	result.TimedCoverage = float64(timed) / denominator
	if timed > 0 {
		result.TimelineMonotonic = &ordered
	}
	result.WordCoverage, result.TranslationCoverage = float64(words)/denominator, float64(translated)/denominator
	if result.Lines > 0 {
		result.Level = 1
	}
	if value.Kind == "synced" && result.TimedCoverage >= 0.8 && ordered {
		result.Words, result.Bilingual = result.WordCoverage >= 0.8, result.TranslationCoverage >= 0.8
		result.Level = 2
		if result.Words {
			result.Level = 4
		}
		if result.Bilingual {
			result.Level++
		}
	}
	result.Label = []string{"无歌词", "静态歌词", "逐行动态", "双语逐行动态", "逐字动态", "双语逐字动态"}[result.Level]
	return result
}
func (q lyricScanQuality) reaches(goal int) bool {
	switch goal {
	case 3:
		return q.Bilingual
	case 4:
		return q.Words
	case 5:
		return q.Words && q.Bilingual
	default:
		return q.Level >= goal
	}
}
func (q lyricScanQuality) rank(preference string) int {
	if preference == "bilingual" {
		return [...]int{0, 1, 2, 4, 3, 5}[q.Level]
	}
	return q.Level
}

type lyricScanWork struct {
	ID, Batch, Track, Actor string
	Options                 lyricScanOptions
}

func (s *server) runLyricScans(ctx context.Context) {
	_, _ = s.db.Exec(ctx, "UPDATE go_lyric_items SET status='queued' WHERE status='running'")
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if err := s.processLyricScan(ctx); err != nil && ctx.Err() == nil {
				s.diagnosticEmit(ctx, "WARNING", "lyric.scan.worker.failed", "outbound", object{}, err)
			}
		}
	}
}
func (s *server) processLyricScan(ctx context.Context) error {
	// Claim one item at a time so pause and cancel take effect between skips.
	for range 50 {
		var work lyricScanWork
		err := s.db.QueryRow(ctx, `WITH picked AS (
		 SELECT i.id,b.user_id,b.options FROM go_lyric_batches b CROSS JOIN LATERAL (
		  SELECT id,position FROM go_lyric_items WHERE batch_id=b.id AND status='queued'
		  ORDER BY position LIMIT 1 FOR UPDATE SKIP LOCKED) i
		 WHERE b.status='running' AND b.next_at<=now() ORDER BY b.created_at,i.position
		 LIMIT 1 FOR UPDATE OF b SKIP LOCKED)
		 UPDATE go_lyric_items i SET status='running',updated_at=now() FROM picked p WHERE i.id=p.id
		 RETURNING i.id,i.batch_id,i.track_id,p.user_id,p.options`).Scan(&work.ID, &work.Batch, &work.Track, &work.Actor, &work.Options)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		skipped, err := s.lookupLyricScanItem(ctx, work)
		if err != nil && ctx.Err() == nil {
			_, markErr := s.db.Exec(ctx, `UPDATE go_lyric_items SET status='failed',error='lyric_scan_worker_failed',updated_at=now()
			 WHERE id=$1 AND status='running'`, work.ID)
			err = errors.Join(err, markErr)
		}
		_, finishErr := s.db.Exec(ctx, `UPDATE go_lyric_batches b SET status='completed',updated_at=now() WHERE b.id=$1 AND b.status='running'
		 AND NOT EXISTS(SELECT 1 FROM go_lyric_items i WHERE i.batch_id=b.id AND i.status='queued')
		 AND NOT EXISTS(SELECT 1 FROM go_lyric_items i WHERE i.batch_id=b.id AND i.status='running')`, work.Batch)
		if !skipped || err != nil || finishErr != nil {
			return errors.Join(err, finishErr)
		}
	}
	return nil
}
func (s *server) lookupLyricScanItem(ctx context.Context, w lyricScanWork) (bool, error) {
	actor, err := s.agentRunActor(ctx, w.Actor)
	var track trackRecord
	if err == nil {
		track, err = findEditableTrack(ctx, s.db, []any{actor.ID, actor.Profile, ""}, w.Track)
	}
	status := "no_match"
	reason := ""
	var baseline, quality *lyricScanQuality
	var blocked []lyricSourceFailure
	result := object{}
	job, candidate, fingerprint := "", "", ""
	encodedOptions, _ := json.Marshal(w.Options.Providers)
	hash := importID(string(encodedOptions), w.Options.Mode, strconv.Itoa(w.Options.Goal), w.Options.Preference)
	finish := func() error {
		_, err := s.db.Exec(ctx, `UPDATE go_lyric_items i SET status=CASE WHEN b.status='paused' THEN 'queued' ELSE $2 END,
		 error=nullif($3,''),baseline=$4,quality=$5,job_id=nullif($6,''),candidate_id=nullif($7,''),fingerprint=$8,results=$9,updated_at=now()
		 FROM go_lyric_batches b WHERE i.id=$1 AND i.batch_id=b.id AND i.status='running'`,
			w.ID, status, reason, baseline, quality, job, candidate, fingerprint, result)
		if err == nil && len(blocked) == 0 && (status == "ready" || status == "review" || status == "no_match") {
			_, err = s.db.Exec(ctx, `INSERT INTO go_lyric_scan_seen SELECT id,$2,$3 FROM tracks WHERE id=$1
			 ON CONFLICT(track_id) DO UPDATE SET fingerprint=excluded.fingerprint,options_hash=excluded.options_hash`, w.Track, fingerprint, hash)
		}
		return err
	}
	if err != nil || track.Status != "available" {
		status, reason = "stale", "track_unavailable"
		return false, finish()
	}
	var version int
	var locked bool
	var seenFingerprint, seenOptions string
	if err = s.db.QueryRow(ctx, `SELECT t.lyrics_version,coalesce(l.locked,false),coalesce(h.fingerprint,''),coalesce(h.options_hash,'')
	 FROM tracks t LEFT JOIN go_lyric_locks l ON l.track_id=t.id LEFT JOIN go_lyric_scan_seen h ON h.track_id=t.id
	 WHERE t.id=$1`, w.Track).Scan(&version, &locked, &seenFingerprint, &seenOptions); err != nil {
		return false, err
	}
	var previous normalizedPluginLyrics
	_ = json.Unmarshal(track.Lyrics, &previous)
	q := lyricQuality(previous)
	q.Version, q.FileVersion = version, pluginTrackVersion(w.Track, track)
	baseline = &q
	fingerprint = importID(agentLookupFingerprint(providerMetadata(track.Metadata)), q.FileVersion, strconv.Itoa(version))
	switch {
	case locked:
		status = "locked"
		return true, finish()
	case !w.Options.Force && (q.reaches(w.Options.Goal) || (w.Options.Mode == "missing" && q.Level > 0)):
		status = "skipped_goal"
		return true, finish()
	case !w.Options.Force && seenFingerprint == fingerprint && seenOptions == hash:
		status = "skipped_scanned"
		return true, finish()
	}
	ids := []string{}
	for _, p := range w.Options.Providers {
		config, err := getPlugin(ctx, s.db, p.ID, false, false)
		if err != nil || config.Version != p.Version || !config.Enabled || !config.LyricsEnabled {
			result[p.ID] = object{"status": "failed", "error": "source_plugin_configuration_changed"}
		} else {
			ids = append(ids, p.ID)
			result[p.ID] = object{"status": "no_match"}
		}
	}
	if len(ids) == 0 {
		status, reason = "failed", "source_plugins_disabled"
		return false, finish()
	}
	job, err = agentID()
	if err != nil {
		return false, err
	}
	tag, err := s.db.Exec(ctx, `INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids,status) VALUES($1,$2,$3,$4,'running') ON CONFLICT DO NOTHING`,
		job, w.Track, w.Actor, ids)
	if err != nil {
		return false, err
	}
	if tag.RowsAffected() == 0 {
		status, job = "queued", ""
		return false, finish()
	}
	pluginCtx := pluginLookupContext(ctx, w.Batch, time.Duration(w.Options.Interval)*time.Second, false)
	if blocked, err = s.lookupPluginLyrics(pluginCtx, job, w.Track, w.Actor, ids); err != nil {
		_, _ = s.db.Exec(ctx, "UPDATE plugin_lyric_jobs SET status='failed' WHERE id=$1", job)
		status, reason = "failed", "source_plugin_worker_failed"
		return false, finish()
	}
	for _, problem := range blocked {
		result[problem.source] = object{"status": "failed", "error": problem.code}
	}
	rows, err := s.db.Query(ctx, `SELECT id,data->>'plugin_id',coalesce((data->'match'->>'score')::numeric,0)::float8,coalesce((data#>>'{match,version_mismatch}')::boolean,false),normalized
	 FROM plugin_lyric_candidates WHERE job_id=$1 ORDER BY id`, job)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	bestRank, bestScore := -1, 0.0
	for rows.Next() {
		var id, source string
		var match float64
		var mismatch bool
		var value normalizedPluginLyrics
		if err = rows.Scan(&id, &source, &match, &mismatch, &value); err != nil {
			return false, err
		}
		if current, _ := result[source].(object); current["status"] != "ready" {
			result[source] = object{"status": "review"}
		}
		if mismatch {
			if status == "no_match" {
				status = "review"
			}
			continue
		}
		c := lyricQuality(value)
		if c.Level <= 0 || (q.Words && !c.Words) || (q.Bilingual && !c.Bilingual) || c.rank(w.Options.Preference) <= q.rank(w.Options.Preference) {
			continue
		}
		rank := c.rank(w.Options.Preference)
		ready := match >= 0.9 && c.reaches(w.Options.Goal)
		if ready {
			rank += 10
		}
		if rank > bestRank || (rank == bestRank && match > bestScore) {
			candidate, quality, bestRank, bestScore = id, &c, rank, match
			status = "review"
			if ready {
				status = "ready"
				result[source] = object{"status": "ready"}
			}
		}
	}
	if err = rows.Err(); err != nil {
		return false, err
	}
	rows.Close()
	if len(blocked) > 0 && status == "no_match" {
		status, reason = "failed", blocked[0].code
	}
	return false, finish()
}

func providerMetadata(raw json.RawMessage) object {
	var values object
	_ = json.Unmarshal(raw, &values)
	return values
}

func (s *server) applyLyricScan(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		IDs []string `json:"item_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) == 0 || len(body.IDs) > 100 {
		return failure(422, "invalid_request")
	}
	body.IDs = uniqueProviderIDs(body.IDs)
	ctx := r.Context()
	batch := r.PathValue("scan")
	var found int
	if err := s.db.QueryRow(ctx, `SELECT count(*) FROM go_lyric_items i JOIN go_lyric_batches b ON b.id=i.batch_id
	 WHERE b.id=$1 AND b.library_id=$2 AND i.id=ANY($3)`, batch, selectedLibrary(r), body.IDs).Scan(&found); err != nil {
		return err
	}
	if found != len(body.IDs) {
		return failure(404, "lyric_scan_item_not_found")
	}
	items := []object{}
	for _, id := range body.IDs {
		if err := s.applyLyricScanItem(ctx, r, u, id, false); err != nil {
			var failureValue apiError
			if !errors.As(err, &failureValue) || failureValue.status >= 500 {
				return err
			}
			items = append(items, object{"id": id, "status": "conflict", "error": failureValue.code})
		} else {
			items = append(items, object{"id": id, "status": "applied"})
		}
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) restoreLyricScan(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.applyLyricScanItem(r.Context(), r, u, r.PathValue("item"), true); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) applyLyricScanItem(ctx context.Context, r *http.Request, u user, id string, restore bool) error {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var track, status string
	var candidate *string
	var applied *int
	var previous json.RawMessage
	var baseline lyricScanQuality
	err = tx.QueryRow(ctx, `SELECT i.track_id,i.status,i.candidate_id,i.applied_version,coalesce(i.previous,'null'),coalesce(i.baseline,'{}')
	 FROM go_lyric_items i JOIN go_lyric_batches b ON b.id=i.batch_id WHERE i.id=$1 AND b.library_id=$2 FOR UPDATE OF i`,
		id, selectedLibrary(r)).Scan(&track, &status, &candidate, &applied, &previous, &baseline)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "lyric_scan_item_not_found")
	}
	if err != nil {
		return err
	}
	if (!restore && (status != "ready" || candidate == nil)) || (restore && (status != "applied" || applied == nil)) {
		return failure(409, "lyric_scan_item_not_ready")
	}
	var version int
	var locked bool
	if err = tx.QueryRow(ctx, `SELECT t.lyrics_version,coalesce(l.locked,false) FROM tracks t LEFT JOIN go_lyric_locks l ON l.track_id=t.id
	 WHERE t.id=$1 FOR UPDATE OF t`, track).Scan(&version, &locked); err != nil {
		return err
	}
	record, err := findEditableTrack(ctx, tx, catalogArgs(r, u), track)
	if err != nil {
		return err
	}
	if locked && !restore {
		return failure(409, "lyric_track_locked")
	}
	if baseline.FileVersion != pluginTrackVersion(track, record) ||
		(restore && *applied != version) || (!restore && version != baseline.Version) {
		return failure(409, "lyrics_version_conflict")
	}
	if restore {
		if _, err = tx.Exec(ctx, `UPDATE tracks SET lyrics=NULLIF($2::jsonb,'null'),lyrics_version=lyrics_version+1 WHERE id=$1`, track, previous); err != nil {
			return err
		}
		// The scan temporarily hides the manual edit. Restore its association with
		// the new version so resetting lyrics still reads the original file text.
		if _, err = tx.Exec(ctx, `UPDATE music_lyric_overrides SET lyrics_version=$3
			WHERE track_id=$1 AND lyrics_version=$2`, track, baseline.Version, version+1); err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, "UPDATE go_lyric_items SET status='restored',updated_at=now() WHERE id=$1", id); err != nil {
			return err
		}
	} else {
		tag, err := tx.Exec(ctx, `UPDATE tracks t SET lyrics=c.normalized||'{"source":"online"}'::jsonb,lyrics_version=lyrics_version+1
		 FROM plugin_lyric_candidates c WHERE c.id=$2 AND c.track_id=t.id AND t.id=$1
		 AND c.data#>>'{match,version_mismatch}' IS DISTINCT FROM 'true'`, track, *candidate)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			return failure(404, "lyric_candidate_not_found")
		}
		if _, err = tx.Exec(ctx, `UPDATE go_lyric_items SET status='applied',previous=$2,applied_version=$3,updated_at=now() WHERE id=$1`,
			id, record.Lyrics, version+1); err != nil {
			return err
		}
	}
	return tx.Commit(ctx)
}

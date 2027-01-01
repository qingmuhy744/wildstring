package main

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func remoteObject(value any) object {
	valueMap, _ := value.(map[string]any)
	return valueMap
}
func remoteItems(value any) []any {
	items, _ := value.([]any)
	return items
}
func remoteText(value any) string {
	text, _ := value.(string)
	return text
}

type providerAutoScan struct {
	next  time.Time
	empty int
}

func (s *server) runProviders(ctx context.Context) {
	_, err := s.db.Exec(ctx, `UPDATE music_provider_jobs SET status='queued' WHERE status='running';
	 UPDATE go_lastfm_outbox SET status=CASE WHEN kind='scrobble' THEN 'queued' ELSE 'cancelled' END WHERE status='sending'`)
	if err != nil {
		s.diagnosticEmit(ctx, "ERROR", "provider.recovery.failed", "outbound", object{}, err)
	}
	tick := time.NewTicker(time.Second)
	hour := time.NewTicker(time.Hour)
	defer tick.Stop()
	defer hour.Stop()
	var scan providerAutoScan
	wake := s.providerWake.subscribe()
	for {
		select {
		case <-ctx.Done():
			return
		case <-hour.C:
			_, _ = s.db.Exec(ctx, `DELETE FROM music_provider_cache WHERE expires_at<now();
			 DELETE FROM go_lastfm_state WHERE expires_at<now();
			 DELETE FROM go_lastfm_outbox WHERE status NOT IN ('queued','sending') AND updated_at<now()-interval '30 days'`)
			_, _ = s.db.Exec(ctx, clearProviderHistory, nil, nil)
		case <-wake:
			// Keep the one-second cadence for Last.fm and queued jobs, even
			// when many uploads finish together. Only AutoNew backs off.
			wake = s.providerWake.subscribe()
			scan = providerAutoScan{}
		case now := <-tick.C:
			cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
			if err != nil || !cfg.Enabled {
				continue
			}
			if cfg.AutoNew {
				err = s.enqueueNewProviderTracks(ctx, now, &scan)
			}
			if err == nil {
				_, err = s.deliverLastfm(ctx, cfg, creds)
			}
			if err == nil {
				err = s.processProviderJob(ctx, cfg, creds)
			}
			if err != nil && ctx.Err() == nil {
				s.diagnosticEmit(ctx, "ERROR", "provider.worker.failed", "outbound", object{}, err)
			}
		}
	}
}

func (s *server) enqueueNewProviderTracks(ctx context.Context, now time.Time, scan *providerAutoScan) error {
	if now.Before(scan.next) {
		return nil
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT t.id,coalesce(m.version,1) FROM tracks t JOIN libraries l ON l.id=t.library_id
	 LEFT JOIN music_metadata m ON m.track_id=t.id WHERE l.enabled AND t.metadata->>'status'='available'
	 AND NOT EXISTS(SELECT 1 FROM music_provider_seen s WHERE s.track_id=t.id) ORDER BY t.id LIMIT 20 FOR UPDATE OF t SKIP LOCKED`)
	if err != nil {
		return err
	}
	tracks, err := pgx.CollectRows(rows, pgx.RowToStructByPos[struct {
		ID      string
		Version int
	}])
	if err != nil {
		return err
	}
	for _, t := range tracks {
		if _, _, err = enqueueProviderTrack(ctx, tx, t.ID, t.Version, providerOptions{Mode: "missing"}); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if len(tracks) > 0 {
		*scan = providerAutoScan{}
	} else {
		delays := [...]time.Duration{5 * time.Second, 15 * time.Second, time.Minute}
		scan.next = now.Add(delays[scan.empty])
		scan.empty = min(scan.empty+1, len(delays)-1)
	}
	return nil
}

func (s *server) processProviderJob(ctx context.Context, cfg providerSettings, creds providerCredentials) error {
	var job providerJob
	err := s.db.QueryRow(ctx, `UPDATE music_provider_jobs SET status='running',updated_at=now()
	 WHERE id=(SELECT id FROM music_provider_jobs WHERE status='queued' AND next_attempt<=now()
	 ORDER BY coalesce((options->>'interactive')::boolean,false) DESC,coalesce((options->>'force')::boolean,false) DESC,
	 created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING id,track_id,metadata_version,attempts,options`).
		Scan(&job.ID, &job.Track, &job.Version, &job.Attempts, &job.Options)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	ctx = diagnosticTrace(ctx, job.ID)
	s.diagnosticEmit(ctx, "INFO", "provider.task.started", "outbound", object{}, nil)
	items, warnings, retry, fetchErr := s.lookupProviderCandidates(ctx, cfg, creds, job)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	status, reason := "completed", ""
	switch {
	case fetchErr != nil:
		status, reason = "failed", "provider_unavailable"
		s.diagnosticEmit(ctx, "ERROR", "provider.task.failed", "outbound", object{"code": reason}, fetchErr)
	case len(items) == 0 && len(warnings) > 0:
		status, reason = "failed", warnings[0]
		if retry && job.Attempts < 3 {
			status = "queued"
		}
	case len(items) == 0:
		status = "no_match"
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var version int
	var current object
	err = tx.QueryRow(ctx, `SELECT coalesce(m.version,1),t.metadata FROM tracks t LEFT JOIN music_metadata m ON m.track_id=t.id
	 WHERE t.id=$1 FOR UPDATE OF t`, job.Track).Scan(&version, &current)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	if version != job.Version {
		status, reason = "stale", "metadata_version_conflict"
	}
	if status == "completed" {
		if err = saveProviderCandidates(ctx, tx, job, current, items); err != nil {
			return err
		}
	}
	if _, err = tx.Exec(ctx, `UPDATE music_provider_jobs SET status=$2,error=nullif($3,''),warnings=$4::jsonb,attempts=attempts+1,
	 updated_at=now(),next_attempt=now()+$5::integer*interval '1 second' WHERE id=$1`, job.ID, status, reason, warnings,
		15*(1<<min(job.Attempts, 4))); err != nil {
		return err
	}
	if status != "queued" {
		var intent providerOptions
		var nextVersion int
		err = tx.QueryRow(ctx, `DELETE FROM music_provider_intents WHERE track_id=$1 RETURNING options,metadata_version`, job.Track).Scan(&intent, &nextVersion)
		if err == nil {
			next, _, err := enqueueProviderTrack(ctx, tx, job.Track, nextVersion, intent)
			if err != nil {
				return err
			}
			if _, err = tx.Exec(ctx, `UPDATE music_provider_batch_members SET job_id=$2 WHERE job_id=$1 AND batch_id IN
			 (SELECT id FROM music_provider_batches WHERE created_at>=(SELECT updated_at FROM music_provider_jobs WHERE id=$1)-interval '10 minutes')`, job.ID, next); err != nil {
				return err
			}
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.diagnosticEmit(ctx, "INFO", "provider.task.finished", "outbound", object{"stage": status, "code": reason}, nil)
	return nil
}

func saveProviderCandidates(ctx context.Context, tx pgx.Tx, job providerJob, current object, items []providerCandidate) error {
	if _, err := tx.Exec(ctx, `UPDATE music_provider_suggestions SET status='stale' WHERE track_id=$1 AND status='pending'
	 AND (metadata_version<>$2 OR provider=ANY($3::text[]) OR $3::text[] IS NULL)`, job.Track, job.Version, job.Options.Sources); err != nil {
		return err
	}
	rejected := map[string]bool{}
	if !job.Options.Force {
		rows, err := tx.Query(ctx, `SELECT id,content_hash,provider,coalesce(cover_url,''),CASE WHEN content_hash='' THEN fields END,match->'cover_providers'
		 FROM music_provider_suggestions WHERE track_id=$1 AND status='rejected' AND match->>'input_fingerprint'=$2`,
			job.Track, agentLookupFingerprint(current))
		if err != nil {
			return err
		}
		history, err := pgx.CollectRows(rows, pgx.RowToStructByPos[struct {
			ID, Hash, Provider, Cover string
			Fields                    object
			CoverProviders            []string
		}])
		if err != nil {
			return err
		}
		for _, old := range history {
			if old.Hash == "" {
				// Pre-upgrade candidates included unchanged fields. Compare the
				// same effective changes and persist the key on first lookup.
				_, _, keys := providerDiff(current, old.Fields)
				old.Hash = providerContentHash(old.Provider, keys, old.Cover)
				if _, err = tx.Exec(ctx, "UPDATE music_provider_suggestions SET content_hash=$2 WHERE id=$1", old.ID, old.Hash); err != nil {
					return err
				}
			}
			rejected[old.Hash] = true
			// Cover-only duplicates share one stored URL. Remember each of
			// those sources even when the next scan returns a different order.
			for _, provider := range old.CoverProviders {
				rejected[providerContentHash(provider, map[string]string{}, old.Cover)] = true
			}
		}
	}
	type proposal struct {
		providerCandidate
		hash string
	}
	var pending []proposal
	covers := map[string][]string{}
	for _, item := range items {
		changed, _, keys := providerDiff(current, item.Fields)
		hash := providerContentHash(item.Provider, keys, item.Cover)
		if rejected[hash] {
			continue
		}
		if item.Cover != "" && !slices.Contains(covers[item.Cover], item.Provider) {
			covers[item.Cover] = append(covers[item.Cover], item.Provider)
		}
		item.Fields = changed
		pending = append(pending, proposal{item, hash})
	}
	for _, item := range pending {
		if item.Cover != "" {
			if providers := covers[item.Cover]; len(providers) > 0 {
				item.Match["cover_providers"] = providers
				delete(covers, item.Cover)
			} else {
				item.Cover = ""
			}
		}
		if len(item.Fields) == 0 && item.Cover == "" {
			continue
		}
		id, err := agentID()
		if err != nil {
			return err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO music_provider_suggestions(id,job_id,track_id,metadata_version,provider,source_url,cover_url,fields,match,content_hash)
		 VALUES($1,$2,$3,$4,$5,$6,nullif($7,''),$8,$9,$10)`, id, job.ID, job.Track, job.Version, item.Provider, item.URL, item.Cover, item.Fields, item.Match, item.hash); err != nil {
			return err
		}
	}
	return nil
}

func (s *server) lookupProviderCandidates(ctx context.Context, cfg providerSettings, creds providerCredentials, job providerJob) ([]providerCandidate, []string, bool, error) {
	// Automatic enrichment works on the job's stored track, without a user session.
	var t trackRecord
	err := s.db.QueryRow(ctx, `SELECT t.metadata,t.relative_path,t.size_bytes,t.mtime_ns,t.cover_path,t.library_id,coalesce((t.metadata->>'duration_ms')::bigint,0) FROM tracks t JOIN libraries l ON l.id=t.library_id WHERE t.id=$1 AND NOT t.trashed AND l.enabled`, job.Track).Scan(&t.Metadata, &t.RelativePath, &t.Size, &t.Mtime, &t.CoverPath, &t.LibraryID, &t.Duration)
	if err != nil {
		return nil, nil, false, err
	}
	var meta struct {
		Title   string
		Artists []string
		Album   string
	}
	if err = json.Unmarshal(t.Metadata, &meta); err != nil {
		return nil, nil, false, err
	}
	title, artists := meta.Title, meta.Artists
	if job.Options.Title != "" {
		title = job.Options.Title
	}
	if job.Options.Artist != "" {
		artists = []string{job.Options.Artist}
	}
	artist := ""
	if len(artists) > 0 {
		artist = artists[0]
	}
	_, _, manual, err := loadMetadataEdit(ctx, s.db, job.Track)
	if err != nil {
		return nil, nil, false, err
	}
	var current object
	if err = json.Unmarshal(t.Metadata, &current); err != nil {
		return nil, nil, false, err
	}
	sources, err := s.availableProviderSources(ctx, cfg, creds)
	if err != nil {
		return nil, nil, false, err
	}
	items := []providerCandidate{}
	warnings := []string{}
	retry := false
	fingerprint := agentLookupFingerprint(current)
	for _, source := range sources {
		if job.Options.Sources != nil && !slices.Contains(job.Options.Sources, source.ID) {
			continue
		}
		var found []providerCandidate
		var err error
		switch source.ID {
		case "musicbrainz":
			found, err = s.musicBrainzCandidates(ctx, cfg, creds, t, title, artist, job.Options)
		case "lastfm":
			if artist != "" {
				found, err = s.lastfmCandidates(ctx, cfg, creds, title, artist, job.Options.Force)
			}
		default:
			found, err = s.pluginMetadataCandidates(ctx, source.ID, title, artist, t.Duration, job.Options.Interactive)
		}
		if err != nil {
			remote := providerRequestError(err)
			warnings = append(warnings, source.ID+":"+remote.Code)
			retry = retry || remote.Retry
			s.diagnosticEmit(ctx, "WARNING", "provider.lookup.failed", "outbound", object{"service": source.ID, "code": remote.Code, "http_status": remote.Status}, nil)
		}
		for _, item := range found {
			item.Match["input_fingerprint"] = fingerprint
			if job.Options.Mode == "missing" {
				for key := range item.Fields {
					_, existing := providerValue(current[key])
					if _, overridden := manual[key]; overridden || existing != "" {
						delete(item.Fields, key)
					}
				}
				if t.CoverPath != nil {
					item.Cover = ""
				}
			}
			if len(item.Fields) > 0 || item.Cover != "" {
				items = append(items, item)
			}
		}
	}
	return items, warnings, retry, nil
}

var musicBrainzID = regexp.MustCompile(`^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$`)
var audioFingerprint = regexp.MustCompile(`^[A-Za-z0-9_-]+={0,2}$`)

func (s *server) providerFingerprint(ctx context.Context, t trackRecord) (url.Values, error) {
	file, err := s.media.Open(t.RelativePath)
	if err != nil {
		return nil, providerRemoteError{"fingerprint_source_unavailable", 0, false}
	}
	defer file.Close()
	stat, err := file.Stat()
	if err != nil || stat.Size() != t.Size || stat.ModTime().UnixNano() != t.Mtime {
		return nil, providerRemoteError{"fingerprint_source_changed", 0, false}
	}
	ctx, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx, "fpcalc", "-json", "-length", "120", "/dev/fd/3")
	command.ExtraFiles = []*os.File{file}
	var log bytes.Buffer
	command.Stderr = &log
	raw, err := command.Output()
	if err != nil && strings.TrimSpace(log.String()) != "ERROR: Error decoding audio frame (End of file)" {
		return nil, providerRemoteError{"fingerprint_failed", 0, false}
	}
	var result struct {
		Duration    float64
		Fingerprint string
	}
	if len(raw) > 65536 || json.Unmarshal(raw, &result) != nil || result.Duration < 1 || result.Duration > 172800 ||
		len(result.Fingerprint) < 10 || len(result.Fingerprint) > 64002 || !audioFingerprint.MatchString(result.Fingerprint) {
		return nil, providerRemoteError{"fingerprint_invalid_output", 0, false}
	}
	return url.Values{"duration": {strconv.Itoa(int(result.Duration))}, "fingerprint": {result.Fingerprint}, "meta": {"recordingids"}}, nil
}

func (s *server) musicBrainzCandidates(ctx context.Context, cfg providerSettings, creds providerCredentials, t trackRecord, title, artist string, opt providerOptions) ([]providerCandidate, error) {
	recordings := []any{}
	fingerprints := map[string]object{}
	var lookupError error
	if cfg.AcoustID && creds.AcoustID != "" && opt.Title == "" && opt.Artist == "" {
		values, err := s.providerFingerprint(ctx, t)
		if err == nil {
			values.Set("client", creds.AcoustID)
			result, err := s.cachedProvider(ctx, cfg, creds, acoustidAPI, values, opt.Force, nil)
			lookupError = err
			for _, value := range remoteItems(result["results"]) {
				match := remoteObject(value)
				score, _ := match["score"].(float64)
				if score < 0.82 {
					continue
				}
				for _, v := range remoteItems(match["recordings"]) {
					id := remoteText(remoteObject(v)["id"])
					if !musicBrainzID.MatchString(id) || fingerprints[id] != nil || len(fingerprints) >= 3 {
						continue
					}
					fingerprints[id] = object{"score": score, "method": "acoustid", "acoustid_id": match["id"]}
					record, err := s.cachedProvider(ctx, cfg, creds, musicBrainzAPI+"recording/"+id, url.Values{"fmt": {"json"}, "inc": {"artists+releases+genres"}}, opt.Force, nil)
					if err == nil {
						recordings = append(recordings, map[string]any(record))
					} else {
						lookupError = err
					}
				}
			}
		} else {
			lookupError = err
		}
	}
	if len(recordings) == 0 {
		escape := strings.NewReplacer(`\`, `\\`, `"`, `\"`)
		query := `recording:"` + escape.Replace(title) + `"`
		if artist != "" {
			query += ` AND artist:"` + escape.Replace(artist) + `"`
		}
		result, err := s.cachedProvider(ctx, cfg, creds, musicBrainzAPI+"recording", url.Values{"query": {query}, "fmt": {"json"}, "limit": {"8"}}, opt.Force, nil)
		if err != nil {
			return nil, err
		}
		recordings = remoteItems(result["recordings"])
	}
	items := []providerCandidate{}
	for _, value := range recordings {
		recording := remoteObject(value)
		id := remoteText(recording["id"])
		name := remoteText(recording["title"])
		if !musicBrainzID.MatchString(id) || name == "" {
			continue
		}
		names := artistCredits(recording["artist-credit"])
		match := fingerprints[id]
		if match == nil {
			if normalize(name) != normalize(title) || (artist != "" && !slices.ContainsFunc(names, func(v string) bool { return normalize(v) == normalize(artist) })) {
				if !opt.Interactive {
					continue
				}
			}
			match = object{}
		}
		fields := object{"title": name, "artists": names, "external_ids": object{"recording": id}}
		genre := []string{}
		for _, v := range remoteItems(recording["genres"]) {
			if name := remoteText(remoteObject(v)["name"]); name != "" {
				genre = append(genre, name)
			}
		}
		if len(genre) > 0 {
			fields["genres"] = genre
		}
		if date := remoteText(recording["first-release-date"]); date != "" {
			fields["original_date"] = date
		}
		releases := remoteItems(recording["releases"])
		if len(releases) == 0 {
			items = append(items, providerCandidate{"musicbrainz", "https://musicbrainz.org/recording/" + id, "", fields, match})
		}
		for _, r := range releases[:min(3, len(releases))] {
			release := remoteObject(r)
			releaseID := remoteText(release["id"])
			if !musicBrainzID.MatchString(releaseID) {
				continue
			}
			version := object{}
			for key, value := range fields {
				version[key] = value
			}
			version["album"], version["release_date"], version["album_artists"] = release["title"], release["date"], artistCredits(release["artist-credit"])
			version["external_ids"] = object{"recording": id, "release": releaseID}
			if labels := remoteItems(release["label-info"]); len(labels) > 0 {
				label := remoteObject(labels[0])
				version["label"], version["catalog_number"] = remoteObject(label["label"])["name"], label["catalog-number"]
			}
			releaseMatch := object{"release_id": releaseID}
			for key, value := range match {
				releaseMatch[key] = value
			}
			for _, media := range remoteItems(release["media"]) {
				medium := remoteObject(media)
				for _, v := range remoteItems(medium["tracks"]) {
					track := remoteObject(v)
					if remoteText(remoteObject(track["recording"])["id"]) == id || len(remoteItems(medium["tracks"])) == 1 {
						version["track_number"], version["disc_number"] = track["position"], medium["position"]
						version["track_total"] = medium["track-count"]
						break
					}
				}
			}
			cover := ""
			if cfg.CAA && (t.CoverPath == nil || opt.Mode == "all") && len(items) < 3 {
				art, err := s.cachedProvider(ctx, cfg, creds, coverArchiveAPI+releaseID, nil, opt.Force, nil)
				if err == nil {
					cover = archiveCover(art)
				}
			}
			items = append(items, providerCandidate{"musicbrainz", "https://musicbrainz.org/release/" + releaseID, cover, version, releaseMatch})
			if len(items) >= 8 {
				return items, lookupError
			}
		}
	}
	return items, lookupError
}

func artistCredits(raw any) []string {
	names := []string{}
	for _, v := range remoteItems(raw) {
		entry := remoteObject(v)
		name := remoteText(entry["name"])
		if name == "" {
			name = remoteText(remoteObject(entry["artist"])["name"])
		}
		if name != "" {
			names = append(names, name)
		}
	}
	return names
}

func archiveCover(payload object) string {
	var fallback string
	for _, entry := range remoteItems(payload["images"]) {
		image := remoteObject(entry)
		address := remoteText(image["image"])
		if address == "" {
			address = remoteText(remoteObject(image["thumbnails"])["500"])
		}
		if _, err := providerCoverURL(address); err != nil {
			continue
		}
		if image["front"] == true {
			return address
		}
		if fallback == "" {
			fallback = address
		}
	}
	return fallback
}

func (s *server) lastfmCandidates(ctx context.Context, cfg providerSettings, creds providerCredentials, title, artist string, force bool) ([]providerCandidate, error) {
	query := url.Values{"method": {"track.getInfo"}, "track": {title}, "artist": {artist}, "format": {"json"}}
	payload, err := s.cachedProvider(ctx, cfg, creds, lastfmAPI, query, force, nil)
	if err != nil {
		return nil, err
	}
	track := remoteObject(payload["track"])
	name, mainArtist := remoteText(track["name"]), remoteText(remoteObject(track["artist"])["name"])
	if name == "" || mainArtist == "" {
		return nil, nil
	}
	fields := object{"title": name, "artists": []string{mainArtist}}
	if album := remoteText(remoteObject(track["album"])["title"]); album != "" {
		fields["album"] = album
	}
	genres := []string{}
	for _, v := range remoteItems(remoteObject(track["toptags"])["tag"]) {
		if tag := remoteText(remoteObject(v)["name"]); tag != "" {
			genres = append(genres, tag)
		}
	}
	if len(genres) > 0 {
		fields["tags"] = genres
	}
	return []providerCandidate{{"lastfm", "https://www.last.fm/music/" + url.PathEscape(mainArtist) + "/_/" + url.PathEscape(name), "", fields, object{}}}, nil
}

func (s *server) pluginMetadataCandidates(ctx context.Context, id, title, artist string, duration int64, interactive bool) ([]providerCandidate, error) {
	p, err := getPlugin(ctx, s.db, id, true, false)
	if err != nil {
		return nil, err
	}
	if !p.Enabled || !p.MetadataEnabled {
		return nil, nil
	}
	var raw []json.RawMessage
	keyword := strings.TrimSpace(title + " " + artist)
	interval := 5 * time.Second
	if interactive {
		interval = pluginWasmDefaultPace
	}
	ctx = pluginLookupContext(ctx, "", interval, interactive)
	search, err := s.callPlugin(ctx, p, "search", keyword)
	if err != nil {
		return nil, err
	}
	if json.Unmarshal(search, &raw) != nil {
		return nil, providerRemoteError{"source_plugin_invalid_response", 0, false}
	}
	raw = raw[:min(len(raw), pluginSearchLimit)]
	if len(raw) == 0 {
		return nil, nil
	}
	details, err := s.callPlugin(ctx, p, "metadata", object{"candidates": raw, "include_release": true})
	if err != nil {
		return nil, err
	}
	type pluginCandidate struct {
		Release  string `json:"release_id"`
		ID       string `json:"id"`
		URL      string `json:"source_url"`
		Cover    string `json:"cover_url"`
		Fields   object `json:"fields"`
		Duration int64  `json:"duration_ms"`
	}
	var matches []pluginCandidate
	decoder := json.NewDecoder(bytes.NewReader(details))
	decoder.UseNumber()
	if decoder.Decode(&matches) != nil {
		return nil, providerRemoteError{"source_plugin_invalid_response", 0, false}
	}
	result := []providerCandidate{}
	for _, candidate := range matches[:min(len(matches), pluginSearchLimit)] {
		if candidate.ID == "" || len(candidate.ID) > 300 {
			continue
		}
		if _, err := providerCoverURL(candidate.URL); err != nil || !strings.HasPrefix(candidate.URL, "https://") {
			continue
		}
		if _, err := providerCoverURL(candidate.Cover); err != nil {
			candidate.Cover = ""
		}
		if err := validateMusicOverrides(candidate.Fields); err != nil {
			continue
		}
		match := object{}
		if normalize(remoteText(candidate.Fields["title"])) == normalize(title) {
			score := 0.75
			for _, name := range stringList(candidate.Fields["artists"]) {
				if normalize(name) == normalize(artist) && artist != "" {
					score += 0.15
					break
				}
			}
			if candidate.Duration > 0 && duration > 0 && (candidate.Duration-duration) < 5000 && (duration-candidate.Duration) < 5000 {
				score += 0.1
			}
			match["score"] = score
		}
		if len(match) == 0 && !interactive {
			continue
		}
		if release := strings.TrimSpace(candidate.Release); release != "" && len(release) <= 256 {
			match["release_id"] = release
		}
		result = append(result, providerCandidate{id, candidate.URL, candidate.Cover, candidate.Fields, match})
	}
	// saveProviderCandidates keeps the first suggestion for a shared cover.
	slices.SortStableFunc(result, func(a, b providerCandidate) int {
		left, _ := a.Match["score"].(float64)
		right, _ := b.Match["score"].(float64)
		return cmp.Compare(right, left)
	})
	return result, nil
}

func providerCoverURL(raw string) (*url.URL, error) {
	u, err := url.Parse(raw)
	if err != nil || len(raw) > 4096 || validatePodcastURL(u) != nil {
		return nil, failure(422, "invalid_cover")
	}
	return u, nil
}

func (s *server) fetchProviderCover(ctx context.Context, cfg providerSettings, creds providerCredentials, raw string, size int) ([]byte, error) {
	rawBytes, err := s.downloadProviderCover(ctx, cfg, creds, raw)
	if err != nil {
		return nil, err
	}
	data, err := normalizedPicture(rawBytes, size, false)
	if err != nil {
		return nil, providerRemoteError{"image_decode_failed", http.StatusOK, false}
	}
	return data, nil
}

func (s *server) downloadProviderCover(ctx context.Context, cfg providerSettings, creds providerCredentials, raw string) ([]byte, error) {
	u, err := providerCoverURL(raw)
	if err != nil {
		return nil, err
	}
	host := u.Hostname()
	archive := host == "coverartarchive.org" || host == "archive.org" || strings.HasSuffix(host, ".archive.org")
	if archive && u.Scheme == "http" {
		u.Scheme = "https"
	}
	if u.Scheme != "https" {
		return nil, failure(422, "invalid_cover")
	}
	// Operator-configured proxies can resolve their own private network. Use the
	// pinned public network client for third-party plugin image and redirect hosts.
	if !archive {
		cfg.ProxyMode = "direct"
	}
	client := s.providerClient(cfg.ProxyMode, creds.ProxyURL, func(v *url.URL) bool {
		h := v.Hostname()
		return h == host || (archive && (h == "archive.org" || h == "coverartarchive.org" || strings.HasSuffix(h, ".archive.org")))
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "image/jpeg,image/png,image/webp")
	res, err := client.Do(req)
	if err != nil {
		return nil, providerRemoteError{"image_download_failed", 0, true}
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, providerRemoteError{"image_download_failed", res.StatusCode, res.StatusCode >= 500}
	}
	rawBytes, err := io.ReadAll(io.LimitReader(res.Body, (8<<20)+1))
	if err != nil || len(rawBytes) > 8<<20 {
		return nil, providerRemoteError{"image_download_failed", res.StatusCode, false}
	}
	return rawBytes, nil
}

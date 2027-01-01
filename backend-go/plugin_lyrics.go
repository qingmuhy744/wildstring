package main

import (
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const pluginLyricsSchema = `
CREATE TABLE IF NOT EXISTS plugin_lyric_jobs (
 id text PRIMARY KEY, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, plugin_ids text[] NOT NULL,
 status text NOT NULL DEFAULT 'queued', warnings text[] NOT NULL DEFAULT '{}',
 created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS plugin_lyric_active ON plugin_lyric_jobs(track_id)
 WHERE status IN ('queued','running');
CREATE TABLE IF NOT EXISTS plugin_lyric_candidates (
 id text PRIMARY KEY, track_id text NOT NULL REFERENCES tracks ON DELETE CASCADE,
 job_id text NOT NULL REFERENCES plugin_lyric_jobs ON DELETE CASCADE,
 data jsonb NOT NULL, normalized jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
`

func (s *server) registerPluginLyrics(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/online-lyrics", s.protected(s.pluginLyrics))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/online-lyrics", s.protected(s.queuePluginLyrics))
	mux.HandleFunc("POST /api/v1/manage/lyric-candidates/{candidate}/apply", s.protected(s.applyPluginLyrics))
}

func (s *server) pluginLyrics(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("track")
	ctx := r.Context()
	if _, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), id); err != nil {
		return err
	}
	var items, jobs, sources json.RawMessage
	err := s.db.QueryRow(ctx, `SELECT
		(SELECT coalesce(jsonb_agg(data),'[]'::jsonb) FROM
			(SELECT data FROM plugin_lyric_candidates WHERE track_id=$1 ORDER BY created_at DESC,id LIMIT 50) candidates),
		(SELECT coalesce(jsonb_agg(to_jsonb(jobs)),'[]'::jsonb) FROM
			(SELECT id,status,warnings FROM plugin_lyric_jobs WHERE track_id=$1 ORDER BY created_at DESC,id LIMIT 5) jobs),
		(SELECT coalesce(jsonb_agg(jsonb_build_object('id',id,'name',manifest->>'name') ORDER BY priority,id),'[]'::jsonb)
			FROM source_plugins WHERE enabled AND lyrics_enabled)`, id).Scan(&items, &jobs, &sources)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items, "jobs": jobs, "sources": sources})
	return nil
}

func (s *server) queuePluginLyrics(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		PluginIDs []string `json:"plugin_ids"`
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 16<<10))
	if err != nil {
		return failure(422, "invalid_request")
	}
	if len(data) > 0 && json.Unmarshal(data, &body) != nil {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	id := r.PathValue("track")
	record, err := findEditableTrack(ctx, s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	if record.Status != "available" {
		return failure(409, "track_unavailable")
	}
	rows, err := s.db.Query(ctx, `SELECT id FROM source_plugins WHERE enabled AND lyrics_enabled AND ($1::text[] IS NULL OR id=ANY($1))
		ORDER BY priority,id`, body.PluginIDs)
	if err != nil {
		return err
	}
	plugins, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	if len(plugins) == 0 {
		return failure(409, "source_plugin_disabled")
	}
	job, err := agentID()
	if err != nil {
		return err
	}
	result, err := s.db.Exec(ctx, `INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids)
		VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, job, id, u.ID, plugins)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		if err := s.db.QueryRow(ctx, `SELECT id FROM plugin_lyric_jobs WHERE track_id=$1 ORDER BY created_at DESC LIMIT 1`, id).Scan(&job); err != nil {
			return err
		}
	}
	writeJSON(w, 200, object{"id": job, "track_id": id, "status": "queued"})
	return nil
}

type normalizedLyricWord struct {
	Text  string `json:"text"`
	Start int64  `json:"start_ms"`
	End   int64  `json:"end_ms"`
}
type normalizedLyricLine struct {
	Text         string                `json:"text"`
	Time         *int64                `json:"time_ms"`
	Translation  string                `json:"translation,omitempty"`
	Romanization string                `json:"romanization,omitempty"`
	Words        []normalizedLyricWord `json:"words,omitempty"`
}
type normalizedPluginLyrics struct {
	Kind   string                           `json:"kind"`
	Format string                           `json:"format"`
	Lines  []normalizedLyricLine            `json:"lines"`
	Layers map[string][]normalizedLyricLine `json:"layers,omitempty"`
	Source string                           `json:"source,omitempty"`
}

func lyricLinesValid(lines []normalizedLyricLine) bool {
	if len(lines) > 5000 {
		return false
	}
	for _, line := range lines {
		if len([]rune(line.Text)) > 2000 || (line.Time != nil && (*line.Time < 0 || *line.Time > 86_400_000)) || len(line.Words) > 2000 {
			return false
		}
		for _, word := range line.Words {
			if word.Start < 0 || word.End < word.Start || word.End > 86_400_000 || len([]rune(word.Text)) > 2000 {
				return false
			}
		}
	}
	return true
}
func (l normalizedPluginLyrics) valid() bool {
	if (l.Kind != "plain" && l.Kind != "synced") || len(l.Lines) == 0 || !lyricLinesValid(l.Lines) {
		return false
	}
	for name, lines := range l.Layers {
		if (name != "translation" && name != "romanization") || !lyricLinesValid(lines) {
			return false
		}
	}
	return true
}

func pluginTrackVersion(id string, track trackRecord) string {
	return tokenHash(fmt.Sprintf("%s\x00%s\x00%d\x00%d", id, track.RelativePath, track.Size, track.Mtime))
}

var (
	lyricWordLineRE = regexp.MustCompile(`^\[(\d+),(\d+)\](.*)$`)
	lyricYRCWordRE  = regexp.MustCompile(`\((\d+),(\d+),\d+\)([^(\r\n]*)`)
	lyricKRCWordRE  = regexp.MustCompile(`<(\d+),(\d+),\d+>([^<\r\n]*)`)
	lyricQRCWordRE  = regexp.MustCompile(`(.*?)\((\d+),(\d+)\)`)
	lyricLRCTimeRE  = regexp.MustCompile(`^\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?\]`)
)

func parseOnlineLyricText(text, formatName, source string) normalizedPluginLyrics {
	if formatName == "" {
		formatName = "lrc"
	}
	if strings.ContainsRune(text, 0) || len(text) > 1<<20 {
		return normalizedPluginLyrics{Kind: "plain", Format: formatName, Source: source}
	}
	var wordRE *regexp.Regexp
	switch formatName {
	case "yrc":
		wordRE = lyricYRCWordRE
	case "krc":
		wordRE = lyricKRCWordRE
	case "qrc":
		wordRE = lyricQRCWordRE
	}
	if wordRE != nil {
		var lines []normalizedLyricLine
		for _, rawLine := range strings.Split(text, "\n") {
			if len(lines) >= 5000 {
				break
			}
			m := lyricWordLineRE.FindStringSubmatch(strings.TrimSpace(rawLine))
			if m == nil {
				continue
			}
			start, err1 := strconv.ParseInt(m[1], 10, 64)
			dur, err2 := strconv.ParseInt(m[2], 10, 64)
			if err1 != nil || err2 != nil || start < 0 || start+dur > 86_400_000 {
				continue
			}
			end := start + dur
			matches := wordRE.FindAllStringSubmatch(m[3], 2001)
			var words []normalizedLyricWord
			var lineText strings.Builder
			for _, wm := range matches {
				var wText string
				var at, length int64
				if formatName == "qrc" {
					wText = wm[1]
					at, _ = strconv.ParseInt(wm[2], 10, 64)
					length, _ = strconv.ParseInt(wm[3], 10, 64)
				} else {
					at, _ = strconv.ParseInt(wm[1], 10, 64)
					length, _ = strconv.ParseInt(wm[2], 10, 64)
					wText = wm[3]
					if formatName == "krc" {
						at += start
					}
				}
				if at < start || length < 0 || at+length > end+1000 {
					words = nil
					break
				}
				words = append(words, normalizedLyricWord{Text: wText, Start: at, End: at + length})
				lineText.WriteString(wText)
			}
			if len(words) > 0 {
				t := start
				lines = append(lines, normalizedLyricLine{Time: &t, Text: lineText.String(), Words: words})
			}
		}
		if len(lines) > 0 {
			sort.SliceStable(lines, func(i, j int) bool {
				return *lines[i].Time < *lines[j].Time
			})
			return normalizedPluginLyrics{Kind: "synced", Format: formatName, Source: source, Lines: lines}
		}
	}
	var synced, plain []normalizedLyricLine
	for _, rawLine := range strings.Split(text, "\n") {
		if len(synced) >= 5000 || len(plain) >= 5000 {
			break
		}
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}
		var times []int64
		rest := line
		for {
			m := lyricLRCTimeRE.FindStringSubmatch(rest)
			if m == nil {
				break
			}
			mins, _ := strconv.ParseInt(m[1], 10, 64)
			secs, _ := strconv.ParseInt(m[2], 10, 64)
			var ms int64
			if m[3] != "" {
				frac := m[3]
				for len(frac) < 3 {
					frac += "0"
				}
				ms, _ = strconv.ParseInt(frac[:3], 10, 64)
			}
			t := mins*60_000 + secs*1000 + ms
			if t >= 0 && t <= 86_400_000 {
				times = append(times, t)
			}
			rest = rest[len(m[0]):]
		}
		rest = strings.TrimSpace(rest)
		if len(times) > 0 {
			for _, t := range times {
				tv := t
				synced = append(synced, normalizedLyricLine{Time: &tv, Text: rest})
			}
		} else if !strings.HasPrefix(line, "[") || !strings.HasSuffix(line, "]") {
			plain = append(plain, normalizedLyricLine{Text: line})
		}
	}
	if len(synced) > 0 {
		sort.SliceStable(synced, func(i, j int) bool {
			return *synced[i].Time < *synced[j].Time
		})
		return normalizedPluginLyrics{Kind: "synced", Format: formatName, Source: source, Lines: synced}
	}
	return normalizedPluginLyrics{Kind: "plain", Format: formatName, Source: source, Lines: plain}
}

func normalizeOnlineBundle(formatName, original, translation, romanization, source string) normalizedPluginLyrics {
	result := parseOnlineLyricText(original, formatName, source)
	for field, text := range map[string]string{"translation": translation, "romanization": romanization} {
		if strings.TrimSpace(text) == "" {
			continue
		}
		layer := parseOnlineLyricText(text, "lrc", source)
		if len(layer.Lines) == 0 {
			continue
		}
		if result.Layers == nil {
			result.Layers = map[string][]normalizedLyricLine{}
		}
		result.Layers[field] = layer.Lines
		if result.Kind != "synced" || layer.Kind != "synced" {
			continue
		}
		for _, line := range layer.Lines {
			pos := nearestLyricLine(len(result.Lines), *line.Time, func(i int) int64 { return *result.Lines[i].Time })
			if pos < 0 {
				continue
			}
			original := &result.Lines[pos]
			if field == "translation" {
				addLyricLayer(&original.Translation, original.Text, line.Text)
			} else {
				addLyricLayer(&original.Romanization, original.Text, line.Text)
			}
		}
	}
	return result
}

func (s *server) runPluginLyricJobs(ctx context.Context) {
	if _, err := s.db.Exec(ctx, "UPDATE plugin_lyric_jobs SET status='queued' WHERE status='running'"); err != nil {
		log.Printf("recover plugin lyric jobs: %v", err)
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if err := s.processPluginLyrics(ctx); err != nil && ctx.Err() == nil {
				log.Printf("plugin lyric job: %v", err)
			}
		}
	}
}

func (s *server) processPluginLyrics(ctx context.Context) error {
	var job, trackID, actor string
	var plugins []string
	err := s.db.QueryRow(ctx, `UPDATE plugin_lyric_jobs SET status='running' WHERE id=(
		SELECT id FROM plugin_lyric_jobs WHERE status='queued' ORDER BY created_at,id FOR UPDATE SKIP LOCKED LIMIT 1
	) RETURNING id,track_id,user_id,plugin_ids`).Scan(&job, &trackID, &actor, &plugins)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	_, err = s.lookupPluginLyrics(ctx, job, trackID, actor, plugins)
	if err == nil || ctx.Err() != nil {
		return err
	}
	_, statusErr := s.db.Exec(ctx, "UPDATE plugin_lyric_jobs SET status='failed',warnings=ARRAY['source_plugin_worker_failed'] WHERE id=$1", job)
	return errors.Join(err, statusErr)
}

var (
	lyricVersionSuffix = regexp.MustCompile(`(?:\s*(?:\([^()]*\)|\[[^\[\]]*\]|【[^【】]*】))+$`)
	lyricLive          = regexp.MustCompile(`\blive\b|现场|演唱会|音乐节`)
	lyricBacking       = regexp.MustCompile(`伴奏|instrumental|karaoke`)
)

type pluginLyricSong struct {
	ID         string   `json:"id"`
	Title      string   `json:"title"`
	Artists    []string `json:"artists"`
	Duration   int64    `json:"duration_ms"`
	URL        string   `json:"source_url"`
	raw        json.RawMessage
	score      float64
	difference *int64
	mismatch   bool
}

// Rank all local matches before spending the per-source lyric request budget.
func matchPluginLyrics(title string, artists []string, duration int64, candidates []json.RawMessage) []pluginLyricSong {
	title = normalize(title)
	mainTitle := lyricVersionSuffix.ReplaceAllString(title, "")
	live, backing := lyricLive.MatchString(title), lyricBacking.MatchString(title)
	names := make(map[string]bool, len(artists))
	for _, artist := range artists {
		if name := normalize(artist); name != "" {
			names[name] = true
		}
	}
	var matches []pluginLyricSong
	for _, raw := range candidates[:min(pluginSearchLimit, len(candidates))] {
		var song pluginLyricSong
		if json.Unmarshal(raw, &song) != nil || song.ID == "" {
			continue
		}
		name := normalize(song.Title)
		if name == "" || backing != lyricBacking.MatchString(name) {
			continue
		}
		exact := name == title
		if !exact && (mainTitle == "" || lyricVersionSuffix.ReplaceAllString(name, "") != mainTitle) {
			continue
		}
		artistMatched := slices.ContainsFunc(song.Artists, func(a string) bool { return names[normalize(a)] })
		if !artistMatched && (len(artists) > 0 || !exact) {
			continue
		}
		song.score = 0.85
		if duration > 0 && song.Duration > 0 {
			delta := max(song.Duration-duration, duration-song.Duration)
			song.difference = &delta
			bothLive := live && lyricLive.MatchString(name)
			switch {
			case delta <= 2500 && (exact || bothLive):
				song.score = 1
			case exact && delta <= 6000:
				// A near match remains available for review.
			case artistMatched && (delta > 6000 || bothLive):
				song.mismatch, song.score = true, 0.6
			default:
				continue
			}
		} else if !exact {
			continue
		}
		song.raw = raw
		matches = append(matches, song)
	}
	slices.SortStableFunc(matches, func(a, b pluginLyricSong) int {
		if a.score != b.score {
			return cmp.Compare(b.score, a.score)
		}
		if a.difference == nil && b.difference != nil {
			return 1
		}
		if a.difference != nil && b.difference == nil {
			return -1
		}
		if a.difference == nil {
			return 0
		}
		return cmp.Compare(*a.difference, *b.difference)
	})
	if len(matches) > 2 && matches[0].mismatch {
		return matches[:2]
	}
	return matches[:min(3, len(matches))]
}

type lyricSourceFailure struct{ source, code string }

func (s *server) lookupPluginLyrics(ctx context.Context, job, id, actor string, pluginIDs []string) ([]lyricSourceFailure, error) {
	var blocked []lyricSourceFailure
	var role string
	err := s.db.QueryRow(ctx, "SELECT profile FROM users WHERE id=$1 AND enabled", actor).Scan(&role)
	if err != nil {
		return nil, err
	}
	t, err := findEditableTrack(ctx, s.db, []any{actor, role, ""}, id)
	if err != nil {
		return nil, err
	}
	var track struct {
		Title   string
		Artists []string
	}
	if err := json.Unmarshal(t.Metadata, &track); err != nil {
		return nil, err
	}
	var lyricVersion int
	if err := s.db.QueryRow(ctx, "SELECT lyrics_version FROM tracks WHERE id=$1", id).Scan(&lyricVersion); err != nil {
		return nil, err
	}
	found := 0
	warnings := []string{}
	rate, _ := ctx.Value(pluginRateKey{}).(pluginRateOptions)
	paced := false
	for _, pluginID := range pluginIDs {
		p, err := getPlugin(ctx, s.db, pluginID, true, false)
		if err != nil || !p.Enabled || !p.LyricsEnabled {
			continue
		}
		// Stop only this source when the account or service needs to recover.
		failed := func(err error, fallback string) bool {
			code := providerRequestError(err).Code
			if code == pluginRateLimited || code == pluginAuthFailed {
				blocked = append(blocked, lyricSourceFailure{pluginID, code})
				warnings = append(warnings, code)
				return true
			}
			warnings = append(warnings, fallback)
			return false
		}
		// Charge a batch once, at the first search not blocked by a source cooldown.
		if rate.batch != "" && !paced {
			tag, err := s.db.Exec(ctx, `UPDATE go_lyric_batches SET next_at=now()+$2::interval
			 WHERE id=$1 AND status='running' AND NOT EXISTS (
			  SELECT FROM go_plugin_pacing WHERE plugin_id=$3 AND cooldown_until>now())`, rate.batch, rate.interval, pluginID)
			if err != nil {
				return nil, err
			}
			paced = tag.RowsAffected() > 0
		}
		raw, err := s.callPlugin(ctx, p, "search", strings.TrimSpace(track.Title+" "+strings.Join(track.Artists, " ")))
		if err != nil {
			failed(err, "source_plugin_worker_failed")
			continue
		}
		var candidates []json.RawMessage
		if json.Unmarshal(raw, &candidates) != nil {
			warnings = append(warnings, "source_plugin_invalid_response")
			continue
		}
		for _, song := range matchPluginLyrics(track.Title, track.Artists, t.Duration, candidates) {
			if upstream, err := url.Parse(song.URL); err != nil || upstream.User != nil || upstream.Hostname() == "" ||
				(upstream.Scheme != "http" && upstream.Scheme != "https") {
				song.URL = ""
			}
			lyrics, err := s.callPlugin(ctx, p, "lyrics", song.raw)
			if err != nil {
				if failed(err, "source_plugin_no_lyrics") {
					break
				}
				continue
			}
			var reply struct {
				Normalized   *normalizedPluginLyrics `json:"normalized"`
				Format       string                  `json:"format"`
				Original     string                  `json:"original"`
				Translation  string                  `json:"translation"`
				Romanization string                  `json:"romanization"`
			}
			trimmed := strings.TrimSpace(string(lyrics))
			if trimmed == "" || trimmed == "null" {
				warnings = append(warnings, "source_plugin_no_lyrics")
				continue
			}
			if json.Unmarshal(lyrics, &reply) != nil {
				continue
			}
			var full normalizedPluginLyrics
			if reply.Normalized != nil {
				full = *reply.Normalized
			} else if strings.TrimSpace(reply.Original) != "" {
				full = normalizeOnlineBundle(reply.Format, reply.Original, reply.Translation, reply.Romanization, "online")
			} else {
				warnings = append(warnings, "source_plugin_no_lyrics")
				continue
			}
			if !full.valid() {
				continue
			}
			preview := full
			preview.Lines = preview.Lines[:min(100, len(preview.Lines))]
			preview.Layers = nil
			candidateID := importID(job, pluginID, song.ID)
			metadata := object{"id": candidateID, "plugin_id": pluginID, "source_url": song.URL, "source_id": song.ID,
				"line_count": len(full.Lines), "lyrics_version": lyricVersion, "file_version": pluginTrackVersion(id, t),
				"match":      object{"title": song.Title, "artists": song.Artists, "score": song.score, "version_mismatch": song.mismatch, "duration_difference_ms": song.difference},
				"normalized": preview}
			if song.Artists == nil {
				metadata["match"].(object)["artists"] = []string{}
			}
			if _, err := s.db.Exec(ctx, `INSERT INTO plugin_lyric_candidates(id,track_id,job_id,data,normalized)
				VALUES($1,$2,$3,$4,$5) ON CONFLICT DO NOTHING`, candidateID, id, job, metadata, full); err != nil {
				return nil, err
			}
			found++
		}
	}
	status := "completed"
	if found == 0 {
		status = "no_match"
		if len(blocked) > 0 {
			status = "failed"
		}
	}
	_, err = s.db.Exec(ctx, "UPDATE plugin_lyric_jobs SET status=$2,warnings=$3 WHERE id=$1", job, status, warnings)
	return blocked, err
}

func (s *server) applyPluginLyrics(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version     int    `json:"version"`
		FileVersion string `json:"file_version"`
		Offset      int64  `json:"offset_ms"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.FileVersion) != 64 || body.Offset < -900_000 || body.Offset > 900_000 {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	input := agentLyricPayload{CandidateID: r.PathValue("candidate"), Version: body.Version, FileVersion: body.FileVersion, Offset: body.Offset}
	snapshot, err := s.applyLyricCandidate(ctx, tx, r, u, input, nil)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.refreshMusicPortable(ctx, snapshot.TrackID)
	writeJSON(w, 200, object{"candidate_id": input.CandidateID, "track_id": snapshot.TrackID, "version": snapshot.AppliedVersion})
	return nil
}

// Direct selection and reviewed drafts share the same original, timed layers and history.
func (s *server) applyLyricCandidate(ctx context.Context, tx pgx.Tx, r *http.Request, u user, input agentLyricPayload, expected *string) (agentLyricSnapshot, error) {
	var trackID, fileVersion string
	var candidateVersion int
	var value lyricsValue
	err := tx.QueryRow(ctx, `SELECT track_id,normalized,coalesce(data->>'source_id',''),coalesce(data->>'source_url',''),data->>'file_version',(data->>'lyrics_version')::int FROM plugin_lyric_candidates WHERE id=$1`, input.CandidateID).Scan(&trackID, &value, &value.SourceID, &value.SourceURL, &fileVersion, &candidateVersion)
	if errors.Is(err, pgx.ErrNoRows) {
		return agentLyricSnapshot{}, failure(404, "lyric_candidate_not_found")
	}
	if err != nil {
		return agentLyricSnapshot{}, err
	}
	var current int
	var old json.RawMessage
	if err = tx.QueryRow(ctx, `SELECT lyrics_version,lyrics FROM tracks WHERE id=$1 FOR UPDATE`, trackID).Scan(&current, &old); err != nil {
		return agentLyricSnapshot{}, err
	}
	track, err := findEditableTrack(ctx, tx, catalogArgs(r, u), trackID)
	if err != nil {
		return agentLyricSnapshot{}, err
	}
	if input.Version != current || candidateVersion != current {
		return agentLyricSnapshot{}, failure(409, "lyrics_version_conflict")
	}
	if input.FileVersion != fileVersion || fileVersion != pluginTrackVersion(trackID, track) {
		return agentLyricSnapshot{}, failure(409, "track_changed")
	}
	currentState, err := s.musicLyricsState(r, trackID, track, tx)
	if err != nil {
		return agentLyricSnapshot{}, err
	}
	if expected != nil && *expected != currentState["file_version"] {
		return agentLyricSnapshot{}, failure(409, "lyrics_file_changed")
	}
	snapshot := agentLyricSnapshot{Kind: "lyrics", TrackID: trackID, FileVersion: fileVersion, BeforeVersion: current, AppliedVersion: current + 1, Lyrics: old}
	var saved agentLyricOverride
	err = tx.QueryRow(ctx, `SELECT observed,text,selected_candidate,portable_bundle FROM music_lyric_overrides WHERE track_id=$1 AND lyrics_version=$2`, trackID, current).Scan(&saved.Observed, &saved.Text, &saved.Selection, &saved.Bundle)
	if err == nil {
		snapshot.Override = &saved
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return agentLyricSnapshot{}, err
	}

	var before lyricEditSnapshot
	if snapshot.Override != nil {
		before = lyricEditSnapshot{Text: &saved.Text, Selection: saved.Selection, Bundle: saved.Bundle, Lyrics: old}
	}
	online := "online"
	offset := int(input.Offset)
	value.Source = &online
	value.Offset = &offset
	value.shift(offset)
	text := musicLyricsText(value)
	selection, _ := json.Marshal(object{"id": input.CandidateID, "offset_ms": offset})
	raw := string(selection)
	bundle, err := json.Marshal(value)
	if err != nil {
		return snapshot, err
	}
	next := lyricEditSnapshot{Text: &text, Selection: &raw, Bundle: bundle, Lyrics: bundle}
	source := "online_lyrics"
	if expected != nil {
		source = "agent_draft"
	}
	if err := storeLyricsEdit(ctx, tx, trackID, track.LibraryID, u.ID, current, currentState["observed"].(lyricsValue), before, next, source, input.CandidateID); err != nil {
		return snapshot, err
	}
	// PostgreSQL normalizes JSONB including whitespace. Use the stored signature for undo.
	state, err := s.musicLyricsState(r, trackID, track, tx)
	if err != nil {
		return snapshot, err
	}
	snapshot.StorageVersion = state["file_version"].(string)
	return snapshot, nil
}

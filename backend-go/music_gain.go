package main

import (
	"context"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type gainJSONFloat float64

func (f gainJSONFloat) MarshalJSON() ([]byte, error) {
	v := float64(f)
	if math.IsNaN(v) || math.IsInf(v, 0) {
		return nil, errors.New("non-finite float")
	}
	s := strconv.FormatFloat(v, 'f', -1, 64)
	if !strings.ContainsAny(s, ".eE") {
		s += ".0"
	}
	return []byte(s), nil
}

type musicGainSettings struct {
	Version int           `json:"version"`
	Mode    string        `json:"mode"`
	Preamp  gainJSONFloat `json:"preamp_db"`
	Prevent bool          `json:"prevent_clipping"`
}
type musicGainAdjustment struct {
	Version int     `json:"version"`
	Gain    float64 `json:"gain_db"`
}

func (s *server) registerMusicGain(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/playback/gain-settings", s.protected(s.musicGainSettings))
	mux.HandleFunc("PUT /api/v1/playback/gain-settings", s.protected(s.saveMusicGainSettings))
	mux.HandleFunc("GET /api/v1/tracks/{track}/playback-gain", s.protected(s.musicGain))
	mux.HandleFunc("PUT /api/v1/tracks/{track}/playback-gain", s.protected(s.adjustMusicGain))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/analyze-loudness", s.protected(s.queueMusicLoudness))
}
func loadMusicGainSettings(ctx context.Context, db queryable, u user) (musicGainSettings, error) {
	settings := musicGainSettings{Mode: "off", Prevent: true}
	err := db.QueryRow(ctx, "SELECT version,mode,preamp_db,prevent_clipping FROM music_gain_settings WHERE user_id=$1", u.ID).Scan(&settings.Version, &settings.Mode, &settings.Preamp, &settings.Prevent)
	if errors.Is(err, pgx.ErrNoRows) {
		return settings, nil
	}
	return settings, err
}
func (s *server) musicGainSettings(w http.ResponseWriter, r *http.Request, u user) error {
	v, err := loadMusicGainSettings(r.Context(), s.db, u)
	if err != nil {
		return err
	}
	writeJSON(w, 200, v)
	return nil
}
func validDBValue(v float64) bool { return !math.IsNaN(v) && !math.IsInf(v, 0) && v >= -12 && v <= 12 }
func (s *server) saveMusicGainSettings(w http.ResponseWriter, r *http.Request, u user) error {
	var body musicGainSettings
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 0 || (body.Mode != "off" && body.Mode != "track" && body.Mode != "album") || !validDBValue(float64(body.Preamp)) {
		return failure(422, "invalid_gain_settings")
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err := tx.Exec(r.Context(), "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", "music-gain-settings:"+u.ID); err != nil {
		return err
	}
	old, err := loadMusicGainSettings(r.Context(), tx, u)
	if err != nil {
		return err
	}
	if old.Version != body.Version {
		return failure(409, "playback_gain_version_conflict")
	}
	body.Version++
	_, err = tx.Exec(r.Context(), `INSERT INTO music_gain_settings(user_id,version,mode,preamp_db,prevent_clipping) VALUES($1,$2,$3,$4,$5) ON CONFLICT(user_id) DO UPDATE SET version=excluded.version,mode=excluded.mode,preamp_db=excluded.preamp_db,prevent_clipping=excluded.prevent_clipping`, u.ID, body.Version, body.Mode, body.Preamp, body.Prevent)
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 200, body)
	return nil
}

var gainNumber = regexp.MustCompile(`^[+-]?(?:\d+(?:\.\d*)?|\.\d+)`)

func parseGainTag(value string, low, high float64) *float64 {
	v := gainNumber.FindString(strings.TrimSpace(value))
	n, err := strconv.ParseFloat(v, 64)
	if err != nil || math.IsNaN(n) || math.IsInf(n, 0) || n < low || n > high {
		return nil
	}
	return &n
}
func (s *server) gainTags(ctx context.Context, t trackRecord) map[string]*float64 {
	result := map[string]*float64{"track_gain": nil, "album_gain": nil, "track_peak": nil, "album_peak": nil}
	if strings.HasPrefix(t.RelativePath, "gdrive/") {
		return result
	}
	f, err := s.openTrack(t)
	if err != nil {
		return result
	}
	defer f.Close()
	probe, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(probe, "ffprobe", "-v", "error", "-show_entries", "format_tags:stream_tags", "-of", "json", "/dev/fd/3")
	cmd.ExtraFiles = []*os.File{f}
	data, err := cmd.Output()
	if err != nil {
		return result
	}
	var raw struct {
		Format struct {
			Tags map[string]string `json:"tags"`
		} `json:"format"`
		Streams []struct {
			Tags map[string]string `json:"tags"`
		} `json:"streams"`
	}
	if json.Unmarshal(data, &raw) != nil {
		return result
	}
	maps := []map[string]string{raw.Format.Tags}
	for _, stream := range raw.Streams {
		maps = append(maps, stream.Tags)
	}
	for _, tags := range maps {
		for key, value := range tags {
			key = strings.TrimPrefix(strings.ToLower(key), "replaygain_")
			if _, ok := result[key]; !ok || result[key] != nil {
				continue
			}
			low, high := -60.0, 60.0
			if strings.HasSuffix(key, "peak") {
				low, high = 0, 64
			}
			result[key] = parseGainTag(value, low, high)
		}
	}
	return result
}
func musicFileVersion(t trackRecord) string {
	return importID(t.RelativePath, strconv.FormatInt(t.Size, 10), strconv.FormatInt(t.Mtime, 10))
}
func (s *server) musicGainDocument(r *http.Request, u user, t trackRecord) (object, error) {
	ctx := r.Context()
	settings, err := loadMusicGainSettings(ctx, s.db, u)
	if err != nil {
		return nil, err
	}
	var metadata struct {
		AlbumID string `json:"album_id"`
	}
	if err := json.Unmarshal(t.Metadata, &metadata); err != nil {
		return nil, err
	}
	id := r.PathValue("track")
	tags := s.gainTags(ctx, t)
	track, album := musicGainAdjustment{}, musicGainAdjustment{}
	for _, item := range []struct {
		scope, target string
		adjustment    *musicGainAdjustment
	}{{"track", id, &track}, {"album", metadata.AlbumID, &album}} {
		if item.target == "" {
			continue
		}
		err := s.db.QueryRow(ctx, "SELECT version,gain_db FROM music_gain_adjustments WHERE user_id=$1 AND scope=$2 AND target_id=$3", u.ID, item.scope, item.target).Scan(&item.adjustment.Version, &item.adjustment.Gain)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return nil, err
		}
	}
	var status, version string
	var message *string
	var analyzedGain, analyzedPeak *float64
	err = s.db.QueryRow(ctx, "SELECT file_version,status,error,track_gain,track_peak FROM music_loudness WHERE track_id=$1", id).Scan(&version, &status, &message, &analyzedGain, &analyzedPeak)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return nil, err
	}
	if err != nil || version != musicFileVersion(t) {
		status = "none"
		message = nil
	} else if status == "completed" {
		if tags["track_gain"] == nil {
			tags["track_gain"] = analyzedGain
		}
		if tags["track_peak"] == nil {
			tags["track_peak"] = analyzedPeak
		}
	}
	selected := "off"
	gain, peak := tags["track_gain"], tags["track_peak"]
	if settings.Mode != "off" {
		selected = "track"
	}
	if settings.Mode == "album" && tags["album_gain"] != nil {
		gain, peak, selected = tags["album_gain"], tags["album_peak"], "album"
	}
	requested := track.Gain + album.Gain
	if settings.Mode != "off" {
		requested += float64(settings.Preamp)
		if gain != nil {
			requested += *gain
		}
	}
	raw := math.Pow(10, requested/20)
	factor := math.Max(.001, math.Min(32, raw))
	if settings.Prevent {
		cap := 1.0
		if peak != nil && *peak > 0 {
			cap = 1 / *peak
		}
		factor = math.Min(factor, cap)
	}
	var albumID any
	if metadata.AlbumID != "" {
		albumID = metadata.AlbumID
	}
	return object{"track_id": id, "album_id": albumID, "settings": settings, "tags": tags, "selected_mode": selected, "analysis": object{"status": status, "error": message}, "track": track, "album": album, "requested_db": requested, "applied_db": gainJSONFloat(20 * math.Log10(factor)), "factor": gainJSONFloat(factor), "limited": factor < raw-1e-9, "peak_known": peak != nil, "can_analyze": musicManager(ctx, s.db, u, t.LibraryID, false) == nil}, nil
}
func (s *server) musicGain(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	doc, err := s.musicGainDocument(r, u, t)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) adjustMusicGain(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int     `json:"version"`
		Scope   string  `json:"scope"`
		Gain    float64 `json:"gain_db"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 0 || (body.Scope != "track" && body.Scope != "album") || !validDBValue(body.Gain) {
		return failure(422, "invalid_gain_adjustment")
	}
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	target := r.PathValue("track")
	if body.Scope == "album" {
		var m struct {
			AlbumID string `json:"album_id"`
		}
		if err := json.Unmarshal(t.Metadata, &m); err != nil {
			return err
		}
		target = m.AlbumID
		if target == "" {
			return failure(422, "playback_gain_album_missing")
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", "music-gain:"+u.ID+":"+body.Scope+":"+target); err != nil {
		return err
	}
	version := 0
	err = tx.QueryRow(r.Context(), "SELECT version FROM music_gain_adjustments WHERE user_id=$1 AND scope=$2 AND target_id=$3", u.ID, body.Scope, target).Scan(&version)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if version != body.Version {
		return failure(409, "playback_gain_version_conflict")
	}
	_, err = tx.Exec(r.Context(), `INSERT INTO music_gain_adjustments(user_id,scope,target_id,version,gain_db) VALUES($1,$2,$3,$4,$5) ON CONFLICT(user_id,scope,target_id) DO UPDATE SET version=excluded.version,gain_db=excluded.gain_db`, u.ID, body.Scope, target, version+1, body.Gain)
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	doc, err := s.musicGainDocument(r, u, t)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) queueMusicLoudness(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), r.PathValue("track"))
	if err != nil {
		return err
	}
	if err = musicManager(r.Context(), s.db, u, t.LibraryID, false); err != nil {
		return err
	}
	if t.Status != "available" {
		return failure(404, "track_not_found")
	}
	if _, err = exec.LookPath("ffmpeg"); err != nil {
		return failure(409, "loudness_tool_missing")
	}
	_, err = s.db.Exec(r.Context(), `INSERT INTO music_loudness(track_id,user_id,file_version,status) VALUES($1,$2,$3,'queued') ON CONFLICT(track_id) DO UPDATE SET user_id=excluded.user_id,file_version=excluded.file_version,status='queued',error=NULL,updated_at=now() WHERE music_loudness.status NOT IN ('queued','running')`, r.PathValue("track"), u.ID, musicFileVersion(t))
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"status": "queued"})
	return nil
}
func (s *server) workMusicLoudness(ctx context.Context) error {
	var id, userID, version string
	err := s.db.QueryRow(ctx, `UPDATE music_loudness SET status='running',updated_at=now() WHERE track_id=(SELECT track_id FROM music_loudness WHERE status='queued' ORDER BY updated_at FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING track_id,user_id,file_version`).Scan(&id, &userID, &version)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	failed := func(code string) {
		_, _ = s.db.Exec(context.Background(), "UPDATE music_loudness SET status='failed',error=$2,updated_at=now() WHERE track_id=$1 AND file_version=$3", id, code, version)
	}
	var profile string
	var enabled bool
	if err = s.db.QueryRow(ctx, "SELECT profile,enabled FROM users WHERE id=$1", userID).Scan(&profile, &enabled); err != nil || !enabled {
		failed("library_access_required")
		return nil
	}
	t, err := findTrack(ctx, s.db, []any{userID, profile, ""}, id)
	if err != nil || musicManager(ctx, s.db, user{ID: userID, Profile: profile}, t.LibraryID, false) != nil || musicFileVersion(t) != version {
		failed("loudness_source_changed")
		return nil
	}
	f, release, err := s.openMusicAnalysisFile(ctx, id, t)
	if err != nil {
		failed("loudness_source_changed")
		return nil
	}
	defer release()
	analysis, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	cmd := exec.CommandContext(analysis, "ffmpeg", "-hide_banner", "-nostats", "-i", "/dev/fd/3", "-af", "loudnorm=I=-18:TP=-1.0:LRA=11:print_format=json", "-f", "null", "-")
	cmd.ExtraFiles = []*os.File{f}
	out, err := cmd.CombinedOutput()
	if ctx.Err() != nil {
		_, _ = s.db.Exec(context.Background(), "UPDATE music_loudness SET status='queued' WHERE track_id=$1 AND file_version=$2", id, version)
		return ctx.Err()
	}
	if err != nil {
		failed("loudness_analysis_failed")
		return nil
	}
	i, j := strings.LastIndex(string(out), "{"), strings.LastIndex(string(out), "}")
	if i < 0 || j < i {
		failed("loudness_silence_or_invalid")
		return nil
	}
	var result struct {
		I    string `json:"input_i"`
		Peak string `json:"input_tp"`
	}
	if json.Unmarshal(out[i:j+1], &result) != nil {
		failed("loudness_silence_or_invalid")
		return nil
	}
	loud := parseGainTag(result.I, -100, 0)
	peak := parseGainTag(result.Peak, -120, 24)
	info, statErr := f.Stat()
	if loud == nil || peak == nil {
		failed("loudness_silence_or_invalid")
		return nil
	}
	if statErr != nil || info.Size() != t.Size || info.ModTime().UnixNano() != t.Mtime {
		failed("loudness_source_changed")
		return nil
	}
	gain := math.Max(-60, math.Min(60, -18-*loud))
	linear := math.Pow(10, *peak/20)
	_, err = s.db.Exec(ctx, "UPDATE music_loudness SET status='completed',track_gain=$2,track_peak=$3,error=NULL,updated_at=now() WHERE track_id=$1 AND file_version=$4", id, gain, linear, version)
	return err
}

func (s *server) runMusicLoudness(ctx context.Context) {
	_, _ = s.db.Exec(ctx, "UPDATE music_loudness SET status='queued',error=NULL WHERE status='running'")
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		if err := s.workMusicLoudness(ctx); err != nil && ctx.Err() != nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

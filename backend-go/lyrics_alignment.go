package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"github.com/jackc/pgx/v5"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

func (s *server) registerLyricsAlignment(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/lyrics/alignments", s.protected(s.listLyricsAlignments))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/lyrics/alignments", s.protected(s.createLyricsAlignment))
	mux.HandleFunc("GET /api/v1/manage/tracks/{track}/lyrics/alignments/{job}", s.protected(s.getLyricsAlignment))
	mux.HandleFunc("POST /api/v1/manage/tracks/{track}/lyrics/alignments/{job}/apply", s.protected(s.applyLyricsAlignment))
}

// Match Python's sorted, UTF-8 json.dumps, including its spaces after separators.
func alignmentDigest(v any) string {
	data, _ := json.Marshal(v)
	var sorted any
	_ = json.Unmarshal(data, &sorted)
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(sorted)
	h := sha256.New()
	quoted, escaped := false, false
	data = bytes.TrimSpace(buf.Bytes())
	start := 0
	for i, b := range data {
		if escaped {
			escaped = false
			continue
		}
		if b == '\\' {
			escaped = true
		} else if b == '"' {
			quoted = !quoted
		} else if !quoted && (b == ',' || b == ':') {
			h.Write(data[start : i+1])
			h.Write([]byte(" "))
			start = i + 1
		}
	}
	h.Write(data[start:])
	return hex.EncodeToString(h.Sum(nil))
}

type alignmentAudio struct {
	Library string `json:"library_id"`
	Size    int64  `json:"size_bytes"`
	Mtime   int64  `json:"mtime_ns"`
}
type alignmentBase struct {
	Version int    `json:"version"`
	File    string `json:"file_version"`
	Source  string `json:"source_digest"`
}
type alignmentLine struct {
	ID   string `json:"line_id"`
	Text string `json:"text"`
	Time *int   `json:"time_ms"`
	Sung bool   `json:"sung"`
}
type alignmentSnapshot struct {
	alignmentBase
	Effective lyricsValue        `json:"effective"`
	Digest    string             `json:"draft_digest"`
	Text      *string            `json:"draft_text"`
	Duration  int64              `json:"duration_ms"`
	Headers   []string           `json:"headers"`
	Lines     []alignmentLine    `json:"lines"`
	Revision  *revisionReference `json:"revision"`
}
type alignmentPayload struct {
	Audio    alignmentAudio    `json:"audio"`
	Snapshot alignmentSnapshot `json:"snapshot"`
	Text     string            `json:"lyrics_text"`
	IDs      []string          `json:"lyrics_line_ids"`
	Mode     string            `json:"lyrics_mode"`
	Lead     int               `json:"lyrics_lead_ms"`
	Title    string            `json:"track_title"`
	Artists  []string          `json:"track_artists"`
}
type alignmentSchedule struct {
	Mode   string `json:"mode"`
	Worker string `json:"worker_id"`
}
type alignmentDiagnostic struct {
	ID         string   `json:"line_id"`
	Text       *string  `json:"text,omitempty"`
	Time       *int     `json:"time_ms,omitempty"`
	End        *int     `json:"end_ms,omitempty"`
	Confidence *float64 `json:"confidence"`
	Low        *bool    `json:"low_confidence"`
}
type alignmentResult struct {
	Bundle      lyricsValue           `json:"bundle"`
	Diagnostics []alignmentDiagnostic `json:"line_diagnostics"`
}

func (result alignmentResult) valid(snap alignmentSnapshot) bool {
	if result.Bundle.Kind != "synced" || len(result.Bundle.Lines) != len(result.Diagnostics) {
		return false
	}
	previous, i := 0, 0
	for _, expected := range snap.Lines {
		if !expected.Sung {
			continue
		}
		if i >= len(result.Diagnostics) {
			return false
		}
		line, d := result.Bundle.Lines[i], result.Diagnostics[i]
		if line.TimeMS == nil || line.EndMS == nil || *line.TimeMS < previous || *line.EndMS < *line.TimeMS || int64(*line.EndMS) > snap.Duration ||
			d.ID != expected.ID || line.Text != expected.Text || d.Low == nil || d.Confidence == nil || *d.Confidence < 0 || *d.Confidence > 1 ||
			d.Text != nil && *d.Text != line.Text || d.Time != nil && *d.Time != *line.TimeMS || d.End != nil && *d.End != *line.EndMS {
			return false
		}
		remaining, at := line.Text, int64(*line.TimeMS)
		for _, word := range line.Words {
			_, rest, found := strings.Cut(remaining, word.Text)
			if !found || word.Text == "" || word.Start < at || word.End < word.Start || word.End > int64(*line.EndMS) {
				return false
			}
			remaining, at = rest, word.End
		}
		previous = *line.TimeMS
		i++
	}
	return i > 0 && i == len(result.Diagnostics)
}

var alignmentCredit = regexp.MustCompile(`(?i)^(?:(?:作?词|作?曲|编曲|制作|出品|监制|录音|混音|母带|和声|合声|和音|配唱|电?吉他|木吉他|电?贝斯|贝司|爵士?鼓|鼓手?|弦乐|键盘|钢琴|笛|箫|琵琶|古筝|二胡|唢呐|打击乐|采样|合成器|企划|统筹|发行|版权|宣发|视觉|封面|文案|演唱|原唱|翻唱|人声|声乐|OP|SP|Lyrics?|Composed|Arranged|Producer|Produced|Mixed|Mastered|Recorded|Vocal|Music|Bass|Guitar|Drums?)[^:：]{0,48}[:：]|[\[(【]?\s*(?:hook|verse|chorus|bridge|intro|outro|pre-?chorus|interlude|solo)\s*(?:\d+\s*)?(?:[\])】]\s*)?[:：]?$|纯音乐[，,\s]*请欣赏$|instrumental$)|工作室|录音棚|Copyright|版权所有`)

func alignmentInput(doc object, t trackRecord, text *string) (alignmentPayload, error) {
	var meta struct {
		Title   string
		Artists []string
	}
	if err := json.Unmarshal(t.Metadata, &meta); err != nil {
		return alignmentPayload{}, err
	}
	payload := alignmentPayload{Title: meta.Title, Artists: meta.Artists, Mode: "align", Audio: alignmentAudio{t.LibraryID, t.Size, t.Mtime}}
	snap := &payload.Snapshot
	snap.alignmentBase = lyricsBase(doc)
	snap.Effective = doc["effective"].(lyricsValue)
	source := doc["text"].(string)
	if text != nil && *text != source {
		edited, err := parseMusicLyrics(*text)
		if err != nil {
			return payload, err
		}
		if edited.Kind == snap.Effective.Kind && len(edited.Lines) == len(snap.Effective.Lines) {
			if err = moveLyricLayers(snap.Effective.Lines, edited.Lines, snap.Effective.Layers); err != nil {
				return payload, err
			}
			edited.Layers = snap.Effective.Layers
			for i, line := range edited.Lines {
				old := snap.Effective.Lines[i]
				if old.Text != line.Text {
					old.Words = nil
					old.Text = line.Text
				}
				if old.TimeMS != nil && line.TimeMS != nil {
					if err = shiftLyricLine(&old, *line.TimeMS-*old.TimeMS); err != nil {
						return payload, err
					}
				}
				edited.Lines[i] = old
			}
		}
		source, snap.Text, snap.Effective = *text, text, edited
	}
	if snap.Effective.Kind == "synced" {
		payload.Mode = "calibrate"
	}
	snap.Digest = musicLyricDigest(snap.Effective)
	snap.Duration = t.Duration
	for _, line := range strings.Split(source, "\n") {
		if lyricMeta.MatchString(strings.TrimSpace(line)) && !lyricOffset.MatchString(line) {
			snap.Headers = append(snap.Headers, line)
		}
	}
	var sung lyricsValue
	snap.Lines = sourceLyricLines(snap.Effective, snap.Digest)
	for _, line := range snap.Lines {
		if line.Sung {
			sung.Lines = append(sung.Lines, lyricLine{TimeMS: line.Time, Text: line.Text})
			payload.IDs = append(payload.IDs, line.ID)
		}
	}
	if len(sung.Lines) == 0 {
		return payload, failure(422, "lyrics_required")
	}
	payload.Text = musicLyricsText(sung)
	return payload, nil
}
func lyricsBase(doc object) alignmentBase {
	return alignmentBase{doc["version"].(int), doc["file_version"].(string), doc["source_digest"].(string)}
}
func (s *server) alignmentState(r *http.Request, u user, db queryable) (trackRecord, object, error) {
	id := r.PathValue("track")
	t, err := findEditableTrack(r.Context(), db, catalogArgs(r, u), id)
	if err != nil {
		return t, nil, err
	}
	doc, err := s.musicLyricsState(r, id, t, db)
	return t, doc, err
}
func (s *server) listLyricsAlignments(w http.ResponseWriter, r *http.Request, u user) error {
	_, doc, err := s.alignmentState(r, u, s.db)
	if err != nil {
		return err
	}
	var id string
	var snap alignmentSnapshot
	err = s.db.QueryRow(r.Context(), `SELECT id,extra_options_json->'snapshot' FROM compute_jobs j WHERE track_id=$1 AND requested_by_user_id=$2 AND status IN ('queued','running','completed')
 AND NOT EXISTS (SELECT 1 FROM lyric_alignment_applications a WHERE a.job_id=j.id) ORDER BY created_at DESC LIMIT 1`, r.PathValue("track"), u.ID).Scan(&id, &snap)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	draft := ""
	if snap.Revision != nil {
		draft = snap.Revision.ID
	}
	if id == "" || snap.alignmentBase != lyricsBase(doc) || draft != r.URL.Query().Get("draft_id") {
		writeJSON(w, 200, object{"job_id": nil})
		return nil
	}
	writeJSON(w, 200, object{"job_id": id, "draft_digest": snap.Digest, "draft_text": snap.Text})
	return nil
}

func (s *server) alignmentTarget(r *http.Request, actor user, library string, schedule alignmentSchedule) (*string, error) {
	if schedule.Mode == "dedicated" && actor.Profile != "owner" {
		return nil, failure(403, "owner_required")
	}
	var available, canSwitch bool
	err := s.db.QueryRow(r.Context(), `SELECT count(*)>0,coalesce(bool_or((w.capabilities_json->>'after_chunk')::boolean),false)
 FROM transcription_workers w JOIN worker_libraries g ON g.worker_id=w.id JOIN users u ON u.id=w.owner_user_id
 WHERE g.library_id=$1 AND w.revoked_at IS NULL AND w.protocol_version=$2 AND u.enabled AND u.profile='owner' AND w.capabilities_json->'job_types' ? 'lyrics_align'
 AND ($3!='dedicated' OR w.id=$4)`, library, computeProtocolVersion, schedule.Mode, schedule.Worker).Scan(&available, &canSwitch)
	if err != nil {
		return nil, err
	}
	if schedule.Mode == "dedicated" {
		if !available {
			return nil, failure(409, "worker_unavailable")
		}
		return &schedule.Worker, nil
	}
	if schedule.Mode != "after_episode" && schedule.Mode != "after_chunk" {
		return nil, failure(422, "invalid_schedule_mode")
	}
	if !available {
		return nil, failure(409, "lyrics_worker_required")
	}
	if schedule.Mode == "after_chunk" && !canSwitch {
		return nil, failure(409, "after_chunk_unavailable")
	}
	return nil, nil
}

func (s *server) createLyricsAlignment(w http.ResponseWriter, r *http.Request, u user) error {
	var req struct {
		alignmentBase
		Mode     string             `json:"mode"`
		Schedule alignmentSchedule  `json:"schedule"`
		Text     *string            `json:"text"`
		Revision *revisionReference `json:"revision"`
	}
	req.Schedule.Mode = "after_episode"
	if err := readJSON(w, r, &req); err != nil {
		return err
	}
	if req.Version < 1 || len(req.File) != 64 || len(req.Source) != 64 {
		return failure(422, "invalid_lyrics")
	}
	t, doc, err := s.alignmentState(r, u, s.db)
	if err != nil {
		return err
	}
	if req.alignmentBase != lyricsBase(doc) {
		return failure(409, "lyrics_version_conflict")
	}
	if t.Status != "available" {
		return failure(404, "track_not_found")
	}
	var payload alignmentPayload
	if req.Revision != nil {
		if req.Text != nil || req.Revision.ID == "" || req.Revision.Version < 1 || len(req.Revision.Digest) != 64 {
			return failure(422, "invalid_alignment_revision")
		}
		payload, err = approvedRevision(r.Context(), s.db, u, req.Revision, doc, t)
	} else {
		payload, err = alignmentInput(doc, t, req.Text)
	}
	if err != nil {
		return err
	}
	if req.Mode != payload.Mode {
		return failure(422, "invalid_alignment_mode")
	}
	target, err := s.alignmentTarget(r, u, t.LibraryID, req.Schedule)
	if err != nil {
		return err
	}
	id := newID("cj_")
	tag, err := s.db.Exec(r.Context(), `INSERT INTO compute_jobs(id,track_id,requested_by_user_id,job_type,mode,target_worker,audio_fetch_mode,extract_voiceprints,extra_options_json)
 VALUES($1,$2,$3,'lyrics_align',$4,$5,'nas_only',false,$6) ON CONFLICT DO NOTHING`, id, r.PathValue("track"), u.ID, req.Schedule.Mode, target, payload)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "lyrics_job_active")
	}
	s.workerQueue.notify()
	writeJSON(w, 202, object{"job_id": id, "draft_digest": payload.Snapshot.Digest})
	return nil
}

func sourceLyricLines(v lyricsValue, digest string) []alignmentLine {
	lines := make([]alignmentLine, len(v.Lines))
	for i, ln := range v.Lines {
		primary, _, _ := strings.Cut(ln.Text, "\n")
		primary = strings.TrimSpace(primary)
		lines[i] = alignmentLine{ID: digest[:16] + "-" + strconv.Itoa(i+1), Text: primary, Time: ln.TimeMS, Sung: strings.IndexFunc(primary, unicode.IsLetter) >= 0 && !alignmentCredit.MatchString(primary)}
	}
	return lines
}

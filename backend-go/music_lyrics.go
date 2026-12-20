package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

type lyricLine struct {
	TimeMS *int   `json:"time_ms"`
	Text   string `json:"text"`
}
type lyricsValue struct {
	Kind   string      `json:"kind"`
	Source *string     `json:"source"`
	Lines  []lyricLine `json:"lines"`
}

var lyricStamp = regexp.MustCompile(`\[(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?\]`)
var lyricMeta = regexp.MustCompile(`^\[[A-Za-z][A-Za-z0-9_]*:.*\]$`)
var lyricBadStamp = regexp.MustCompile(`^\[\d+:`)
var lyricOffset = regexp.MustCompile(`(?i)\[offset:([+-]?\d{1,8})\]`)
var lyricWordTime = regexp.MustCompile(`<\d{1,4}:[0-5]\d(?:[.:]\d{1,3})?>`)

func noneMusicLyrics() lyricsValue                      { return lyricsValue{Kind: "none", Lines: []lyricLine{}} }
func parseMusicLyrics(text string) (lyricsValue, error) { return parseMusicLyricsMode(text, true) }

func parseMusicLyricsMode(text string, strict bool) (lyricsValue, error) {
	empty := noneMusicLyrics()
	if len(text) > 512*1024 || strings.ContainsRune(text, 0) {
		return empty, failure(422, "invalid_lyrics")
	}
	text = strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n")
	lines := strings.Split(text, "\n")
	if len(lines) > 5000 {
		return empty, failure(422, "invalid_lyrics")
	}
	all := lyricStamp.FindAllStringSubmatch(text, -1)
	if len(all) > 5000 {
		return empty, failure(422, "invalid_lyrics")
	}
	offset := 0
	if matches := lyricOffset.FindAllStringSubmatch(text, -1); len(matches) > 0 {
		offset, _ = strconv.Atoi(matches[len(matches)-1][1])
	}
	plain := []lyricLine{}
	grouped := map[int][]string{}
	for _, line := range lines {
		line = strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(line), "\ufeff"))
		if line == "" {
			continue
		}
		stamps := lyricStamp.FindAllStringSubmatch(line, -1)
		if len(stamps) == 0 {
			if strict && (lyricBadStamp.MatchString(line) || len(all) > 0 && !lyricMeta.MatchString(line)) {
				return empty, failure(422, "invalid_lyrics")
			}
			if !lyricMeta.MatchString(line) {
				plain = append(plain, lyricLine{Text: line})
			}
			continue
		}
		body := strings.TrimSpace(lyricWordTime.ReplaceAllString(lyricStamp.ReplaceAllString(line, ""), ""))
		for _, stamp := range stamps {
			minutes, _ := strconv.Atoi(stamp[1])
			seconds, _ := strconv.Atoi(stamp[2])
			fraction, _ := strconv.Atoi((stamp[3] + "000")[:3])
			ms := max(0, (minutes*60+seconds)*1000+fraction-offset)
			duplicate := false
			for _, old := range grouped[ms] {
				if old == body {
					duplicate = true
				}
			}
			if !duplicate {
				grouped[ms] = append(grouped[ms], body)
			}
		}
	}
	source := "user"
	if len(grouped) > 0 {
		times := make([]int, 0, len(grouped))
		for ms := range grouped {
			times = append(times, ms)
		}
		sort.Ints(times)
		out := []lyricLine{}
		for _, ms := range times {
			stamp := ms
			out = append(out, lyricLine{TimeMS: &stamp, Text: strings.Join(grouped[ms], "\n")})
		}
		return lyricsValue{Kind: "synced", Source: &source, Lines: out}, nil
	}
	if len(plain) > 0 {
		return lyricsValue{Kind: "plain", Source: &source, Lines: plain}, nil
	}
	return empty, nil
}
func lyricValue(raw []byte) lyricsValue {
	result := noneMusicLyrics()
	if len(raw) > 0 && string(raw) != "null" {
		_ = json.Unmarshal(raw, &result)
		if result.Lines == nil {
			result.Lines = []lyricLine{}
		}
	}
	return result
}
func musicLyricsText(v lyricsValue) string {
	out := []string{}
	for _, line := range v.Lines {
		prefix := ""
		if line.TimeMS != nil {
			ms := *line.TimeMS
			prefix = fmt.Sprintf("[%02d:%02d.%03d]", ms/60000, ms/1000%60, ms%1000)
		}
		for _, part := range strings.Split(line.Text, "\n") {
			out = append(out, prefix+part)
		}
	}
	return strings.Join(out, "\n")
}
func musicLyricDigest(v lyricsValue) string {
	// Match Python json.dumps(value, sort_keys=True, ensure_ascii=False) SHA-256.
	var sb strings.Builder
	enc := func(s string) string {
		b, _ := json.Marshal(s)
		// Go escapes <, >, & by default; Python ensure_ascii=False does not.
		out := string(b)
		out = strings.ReplaceAll(out, `\u003c`, "<")
		out = strings.ReplaceAll(out, `\u003e`, ">")
		out = strings.ReplaceAll(out, `\u0026`, "&")
		return out
	}
	sb.WriteString(`{"kind": `)
	sb.WriteString(enc(v.Kind))
	sb.WriteString(`, "lines": [`)
	for i, line := range v.Lines {
		if i > 0 {
			sb.WriteString(`, `)
		}
		sb.WriteString(`{"text": `)
		sb.WriteString(enc(line.Text))
		sb.WriteString(`, "time_ms": `)
		if line.TimeMS == nil {
			sb.WriteString("null")
		} else {
			sb.WriteString(strconv.Itoa(*line.TimeMS))
		}
		sb.WriteByte('}')
	}
	sb.WriteString(`], "source": `)
	if v.Source == nil {
		sb.WriteString("null")
	} else {
		sb.WriteString(enc(*v.Source))
	}
	sb.WriteByte('}')
	sum := sha256.Sum256([]byte(sb.String()))
	return hex.EncodeToString(sum[:])
}

func (s *server) musicLyricsState(r *http.Request, id string, t trackRecord, db queryable) (object, error) {
	var version int
	var observed []byte
	var override *string
	err := db.QueryRow(r.Context(), `SELECT t.lyrics_version,CASE WHEN o.lyrics_version=t.lyrics_version THEN o.observed ELSE t.lyrics END,CASE WHEN o.lyrics_version=t.lyrics_version THEN o.text ELSE NULL END FROM tracks t LEFT JOIN music_lyric_overrides o ON o.track_id=t.id WHERE t.id=$1`, id).Scan(&version, &observed, &override)
	if err != nil {
		return nil, err
	}
	obs := lyricValue(observed)
	signature := fmt.Sprintf("%s\x00%d\x00%d\x00%s", t.RelativePath, t.Size, t.Mtime, observed)
	storage, release, _, storageErr := s.musicStorageRoot(r.Context(), t.LibraryID)
	if storageErr != nil {
		return nil, storageErr
	}
	defer release()
	f, err := storage.Open(t.RelativePath)
	if err == nil {
		if info, e := f.Stat(); e == nil {
			signature += fmt.Sprintf("\x00%d\x00%d", info.Size(), info.ModTime().UnixNano())
		}
		f.Close()
	} else {
		signature += "\x00missing"
	}
	digest := sha256.Sum256([]byte(signature))
	effective := obs
	text := musicLyricsText(obs)
	if override != nil {
		effective, err = parseMusicLyrics(*override)
		if err != nil {
			return nil, err
		}
		text = *override
	}
	return object{"track_id": id, "version": version, "file_version": hex.EncodeToString(digest[:]), "override": override, "observed": obs, "observed_text": musicLyricsText(obs), "effective": effective, "source_digest": musicLyricDigest(effective), "text": text, "selected_candidate": nil}, nil
}
func (s *server) musicLyricsEditor(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	id := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	doc, err := s.musicLyricsState(r, id, t, s.db)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) previewMusicLyrics(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	id := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	var body struct {
		Text *string `json:"text"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Text == nil {
		doc, err := s.musicLyricsState(r, id, t, s.db)
		if err != nil {
			return err
		}
		writeJSON(w, 200, doc["observed"])
		return nil
	}
	parsed, err := parseMusicLyrics(*body.Text)
	if err != nil {
		return err
	}
	writeJSON(w, 200, parsed)
	return nil
}
func (s *server) saveMusicLyrics(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil {
		return err
	}
	id := r.PathValue("track")
	t, err := findTrack(r.Context(), s.db, catalogArgs(r, u), id)
	if err != nil {
		return err
	}
	var body struct {
		Version     int     `json:"version"`
		FileVersion string  `json:"file_version"`
		Text        *string `json:"text"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || len(body.FileVersion) != 64 {
		return failure(422, "invalid_lyrics")
	}
	var parsed lyricsValue
	if body.Text != nil {
		parsed, err = parseMusicLyrics(*body.Text)
		if err != nil {
			return err
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	var locked int
	if err = tx.QueryRow(r.Context(), "SELECT lyrics_version FROM tracks WHERE id=$1 FOR UPDATE", id).Scan(&locked); err != nil {
		return err
	}
	doc, err := s.musicLyricsState(r, id, t, tx)
	if err != nil {
		return err
	}
	if locked != body.Version || doc["file_version"] != body.FileVersion {
		return failure(409, "lyrics_version_conflict")
	}
	var effective any
	if body.Text == nil {
		effective = doc["observed"]
		_, err = tx.Exec(r.Context(), "DELETE FROM music_lyric_overrides WHERE track_id=$1", id)
	} else {
		effective = parsed
		_, err = tx.Exec(r.Context(), `INSERT INTO music_lyric_overrides(track_id,observed,text,lyrics_version) VALUES($1,$2,$3,$4) ON CONFLICT(track_id) DO UPDATE SET observed=excluded.observed,text=excluded.text,lyrics_version=excluded.lyrics_version`, id, doc["observed"], *body.Text, locked+1)
	}
	if err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), "UPDATE tracks SET lyrics=$2,lyrics_version=lyrics_version+1 WHERE id=$1", id, effective); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.refreshMusicPortable(r.Context(), id)
	doc, err = s.musicLyricsState(r, id, t, s.db)
	if err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}

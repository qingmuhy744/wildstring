package main

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"unicode/utf8"
)

//go:embed catalog_essentials.json
var catalogEssentials []byte

type catalogGapReference struct {
	Title string `json:"title"`
	Album string `json:"album"`
	Year  string `json:"year"`
}

func (s *server) catalogGaps(w http.ResponseWriter, r *http.Request, u user) error {
	body := struct {
		Artist string `json:"artist"`
		Limit  int    `json:"limit"`
	}{Limit: 10}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Artist = strings.TrimSpace(body.Artist)
	if body.Artist == "" || utf8.RuneCountInString(body.Artist) > 100 || body.Limit < 3 || body.Limit > 50 {
		return failure(422, "invalid_request")
	}
	name := normalize(body.Artist)
	var references map[string][]catalogGapReference
	if err := json.Unmarshal(catalogEssentials, &references); err != nil {
		return err
	}
	targets := references[body.Artist]
	if targets == nil {
		for key, items := range references {
			artist := normalize(key)
			if artist == name || (utf8.RuneCountInString(name) >= 2 && (strings.Contains(artist, name) || strings.Contains(name, artist))) {
				targets = items
				break
			}
		}
	}
	targets = targets[:min(len(targets), body.Limit)]
	matched, missing := []object{}, []object{}
	if len(targets) == 0 {
		writeJSON(w, 200, object{"artist": body.Artist, "scope": "top0", "total_target": 0, "matched_count": 0, "missing_count": 0,
			"coverage_percent": 0, "matched": matched, "missing": missing, "summary": fmt.Sprintf("暂未收录【%s】的代表作参考榜单。", body.Artist)})
		return nil
	}
	type localTrack struct {
		ID, Title, Format string
		Album             *string
		Duration          int64
		Artists           []string
	}
	type match struct {
		track localTrack
		score float64
	}
	best := make([]match, len(targets))
	terms := make([]string, len(targets))
	for i, reference := range targets {
		terms[i] = normalize(reference.Title)
	}
	rows, err := s.db.Query(r.Context(), `WITH visible AS (`+displayedTracks+`) SELECT id,metadata->>'title',coalesce(metadata->>'format',''),
	 metadata->>'album',coalesce((metadata->>'duration_ms')::bigint,0),coalesce(metadata->'artists','[]')
	 FROM visible WHERE metadata->>'status'='available' ORDER BY id`, catalogArgs(r, u)...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var current localTrack
		if err = rows.Scan(&current.ID, &current.Title, &current.Format, &current.Album, &current.Duration, &current.Artists); err != nil {
			return err
		}
		credits := normalize(strings.Join(current.Artists, " "))
		if !strings.Contains(credits, name) && musicTextSimilarity(name, credits) <= 0.6 {
			continue
		}
		title := normalize(current.Title)
		for i, term := range terms {
			score := musicTextSimilarity(term, title)
			if utf8.RuneCountInString(term) >= 2 && utf8.RuneCountInString(title) >= 2 && (strings.Contains(term, title) || strings.Contains(title, term)) {
				score = max(score, 0.85)
			}
			if score >= 0.7 && score > best[i].score {
				best[i] = match{current, score}
			}
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	for i, reference := range targets {
		if item := best[i].track; item.ID != "" {
			matched = append(matched, object{"title": reference.Title, "matched_title": item.Title, "track_id": item.ID,
				"album": item.Album, "duration_ms": item.Duration, "format": item.Format})
		} else {
			missing = append(missing, object{"title": reference.Title, "album": reference.Album, "year": reference.Year, "rank": i + 1, "reason": "本地曲库暂缺"})
		}
	}
	pct := 100 * len(matched) / len(targets)
	writeJSON(w, 200, object{"artist": body.Artist, "scope": fmt.Sprintf("top%d", len(targets)), "total_target": len(targets), "matched_count": len(matched),
		"missing_count": len(missing), "coverage_percent": pct, "matched": matched, "missing": missing,
		"summary": fmt.Sprintf("【%s】的 %d 首参考代表作已收录 %d 首（%d%%），暂缺 %d 首。", body.Artist, len(targets), len(matched), pct, len(missing))})
	return nil
}

func musicTextSimilarity(a, b string) float64 {
	if a == b {
		return 1
	}
	x, y := []rune(a), []rune(b)
	if len(x) == 0 || len(y) == 0 || len(x) > 600 || len(y) > 600 {
		return 0
	}
	length := make([]int, len(y)+1)
	for _, left := range x {
		previous := 0
		for j, right := range y {
			value := length[j+1]
			if left == right {
				length[j+1] = previous + 1
			} else {
				length[j+1] = max(value, length[j])
			}
			previous = value
		}
	}
	return float64(2*length[len(y)]) / float64(len(x)+len(y))
}

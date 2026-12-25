package main

import (
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

var recapCitationRE = regexp.MustCompile(`\[\s*([0-9]+(?:\s*[,，、]\s*[0-9]+)*)\s*\]`)
var recapNumberRE = regexp.MustCompile(`[0-9]+`)
var recapSpaceBeforePunctRE = regexp.MustCompile(`[ \t]+([，。！？,.!?])`)

func parseListeningAnswer(content string, passages []object) (any, []object) {
	idSet := map[int]bool{}
	for _, m := range recapCitationRE.FindAllStringSubmatch(content, -1) {
		if len(m) < 2 {
			continue
		}
		for _, numStr := range recapNumberRE.FindAllString(m[1], -1) {
			if len(numStr) <= 2 {
				if n, err := strconv.Atoi(numStr); err == nil {
					idSet[n] = true
				}
			}
		}
	}
	sources := []object{}
	for i, p := range passages {
		if idSet[i+1] {
			sources = append(sources, p)
		}
	}
	cleaned := recapCitationRE.ReplaceAllString(content, "")
	cleaned = strings.TrimSpace(recapSpaceBeforePunctRE.ReplaceAllString(cleaned, "$1"))
	if cleaned == "" || len(sources) == 0 {
		return nil, passages
	}
	return cleaned, sources
}

func (s *server) recapBookAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}
	var body struct {
		ChapterIndex int    `json:"chapter_index"`
		PositionMS   int64  `json:"position_ms"`
		ConnectionID string `json:"connection_id"`
		Question     string `json:"question"`
		Locale       string `json:"locale"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.ChapterIndex < 0 || body.PositionMS < 0 {
		return failure(http.StatusUnprocessableEntity, "reader_invalid_position")
	}
	if body.Locale == "" {
		body.Locale = "zh"
	}
	if body.Locale != "zh" && body.Locale != "en" {
		return failure(http.StatusUnprocessableEntity, "invalid_locale")
	}
	if len([]rune(body.Question)) > 500 {
		return failure(http.StatusUnprocessableEntity, "invalid_question")
	}

	files, err := s.bookAudioFiles(r, bookID)
	if err != nil {
		return err
	}
	allChapters := bookAudioChapters(files)
	// Gather up to 2 most recent visible chapters <= body.ChapterIndex.
	type chItem struct {
		index    int
		duration int64
	}
	window := []chItem{}
	for i := len(allChapters) - 1; i >= 0 && len(window) < 2; i-- {
		ch := allChapters[i]
		if ch.Hidden || ch.Index > body.ChapterIndex {
			continue
		}
		window = append(window, chItem{index: ch.Index, duration: ch.Duration})
	}
	if len(window) == 0 || window[0].index != body.ChapterIndex {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	if body.PositionMS > window[0].duration {
		return failure(http.StatusUnprocessableEntity, "reader_invalid_position")
	}

	// Count audio time strictly backward (including silence), capped at 300s / 3200 chars / 60 passages.
	remainingMS := int64(300_000)
	remainingChars := 3200
	rev := []object{}
	for _, ch := range window {
		cutoff := body.PositionMS
		if ch.index != body.ChapterIndex {
			cutoff = ch.duration
		}
		lines, err := s.completedBookTranscriptSegments(r, bookID, ch.index)
		if err != nil {
			return err
		}
		floorSec := float64(cutoff-remainingMS) / 1000.0
		if floorSec < 0 {
			floorSec = 0
		}
		cutoffSec := float64(cutoff) / 1000.0
		stop := false
		for i := len(lines) - 1; i >= 0; i-- {
			ln := lines[i]
			if ln.Start < floorSec {
				break
			}
			if !(ln.Start < ln.End && ln.End <= cutoffSec) {
				continue
			}
			runes := []rune(ln.Text)
			if len(runes) > 240 {
				runes = runes[:240]
			}
			if len(runes) > remainingChars || len(rev) == 60 {
				stop = true
				break
			}
			rev = append(rev, object{
				"chapter_index": ch.index,
				"start_ms":      int64(ln.Start * 1000),
				"text":          string(runes),
			})
			remainingChars -= len(runes)
		}
		if stop {
			break
		}
		remainingMS -= cutoff
		if remainingMS <= 0 {
			break
		}
	}
	passages := make([]object, len(rev))
	for i := range rev {
		passages[i] = rev[len(rev)-1-i]
	}
	writeJSON(w, http.StatusOK, object{
		"passages": passages,
		"summary":  nil,
	})
	return nil
}

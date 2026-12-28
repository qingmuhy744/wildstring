package main

import (
	"net/http"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"
)

var agentBookNoisyTitle = regexp.MustCompile(`(?i)FLAC|MP3|320K|[0-9]+\s*CD|分轨|原著|作者|演播|[【\[《(（]|^\S+\s+-\s+`)

type agentBookCandidate struct {
	id, title, series, folder string
	authors                   []string
	audio, ebook, pending     bool
	extra                     object
}

func (s *server) agentBookCandidates(r *http.Request, library string, seeds []string) ([]object, error) {
	rows, err := s.db.Query(r.Context(), `SELECT b.id,b.title,b.authors,b.extra_metadata,b.path<>'',EXISTS(SELECT 1 FROM book_audio_files f WHERE f.book_id=b.id),EXISTS(SELECT 1 FROM book_skipped_files k WHERE k.book_id=b.id AND k.status='pending'),COALESCE((SELECT s.id||':'||g.source_group||'/placeholder' FROM book_audio_groups g JOIN book_sources s ON s.id=g.source_id WHERE g.book_id=b.id LIMIT 1),(SELECT s.id||':'||e.source_path FROM book_ebook_sources e JOIN book_sources s ON s.id=e.source_id WHERE e.book_id=b.id LIMIT 1),'') FROM books b WHERE b.library_id=$1 AND b.trashed_at IS NULL ORDER BY lower(b.title),b.id`, library)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	all := []agentBookCandidate{}
	for rows.Next() {
		var b agentBookCandidate
		if err = rows.Scan(&b.id, &b.title, &b.authors, &b.extra, &b.ebook, &b.audio, &b.pending, &b.folder); err != nil {
			return nil, err
		}
		b.series, _ = b.extra["series_name"].(string)
		if b.folder != "" {
			b.folder = filepath.Dir(b.folder)
		}
		all = append(all, b)
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	byID := map[string]agentBookCandidate{}
	for _, b := range all {
		byID[b.id] = b
	}
	eligible := map[string]bool{}
	if len(seeds) > 0 {
		for _, id := range seeds {
			seed, ok := byID[id]
			if !ok {
				return nil, failure(404, "book_not_found")
			}
			eligible[id] = true
			for _, candidate := range all {
				if agentBookNeighbors(seed, candidate) {
					eligible[candidate.id] = true
				}
			}
		}
	}
	result := []object{}
	for _, b := range all {
		if len(seeds) > 0 && !eligible[b.id] {
			continue
		}
		reasons := []string{}
		if agentBookNoisyTitle.MatchString(b.title) {
			reasons = append(reasons, "noisy_title")
		}
		narrators, _ := b.extra["narrators"].([]any)
		if (b.ebook || b.audio) && len(b.authors) == 0 || b.audio && len(narrators) == 0 {
			reasons = append(reasons, "missing_credits")
		}
		if b.pending {
			reasons = append(reasons, "pending_skipped_files")
		}
		if b.series == "" {
			for _, other := range all {
				if other.id != b.id && agentBookNeighbors(b, other) && (other.series != "" || bookSeriesNumber.MatchString(other.title)) {
					reasons = append(reasons, "unassigned_series_sibling")
					break
				}
			}
		}
		if b.audio != b.ebook && b.folder != "" {
			for _, other := range all {
				if other.id != b.id && other.folder == b.folder && other.audio == b.ebook && other.ebook == b.audio {
					reasons = append(reasons, "unpaired_same_dir_carrier")
					break
				}
			}
		}
		if len(reasons) > 0 {
			result = append(result, object{"book_id": b.id, "reasons": reasons})
			if len(result) == 30 {
				break
			}
		}
	}
	return result, nil
}
func agentBookNeighbors(a, b agentBookCandidate) bool {
	if a.id == b.id {
		return true
	}
	if a.folder != "" && a.folder == b.folder {
		return true
	}
	if a.series != "" && strings.EqualFold(a.series, b.series) {
		return true
	}
	left, right := []rune(normalize(a.title)), []rune(normalize(b.title))
	return utf8.RuneCountInString(a.title) >= 2 && len(left) >= 2 && len(right) >= 2 && string(left[:2]) == string(right[:2])
}

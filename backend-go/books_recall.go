package main

import (
	"net/http"
	"slices"
	"strconv"
	"strings"
)

type bookMention struct {
	Spine   int    `json:"spine_index"`
	Title   string `json:"chapter_title"`
	Block   int    `json:"block_index"`
	Offset  int    `json:"char_offset"`
	Length  int    `json:"match_length"`
	Excerpt string `json:"excerpt"`
}

func (s *server) recallBookText(w http.ResponseWriter, r *http.Request, u user) error {
	params := r.URL.Query()
	q := strings.TrimSpace(params.Get("q"))
	needle := []rune(q)
	length := len(needle)
	spine, e1 := strconv.Atoi(params.Get("spine_index"))
	block, e2 := strconv.Atoi(params.Get("block_index"))
	offset, e3 := strconv.Atoi(params.Get("char_offset"))
	if length < 1 || length > 120 || e1 != nil || e2 != nil || e3 != nil || spine < 0 || block < 0 || offset < 0 {
		return failure(422, "invalid_request")
	}
	_, _, _, _, chapters, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if spine >= len(chapters) {
		return failure(422, "invalid_request")
	}
	var first *bookMention
	recent := make([]bookMention, 0, 3)
	total := 0
	for i, chapter := range chapters[:spine+1] {
		for _, b := range chapter.Blocks {
			if i == spine && b.BlockIndex > block {
				break
			}
			text := []rune(b.Text)
			if i == spine && b.BlockIndex == block {
				// Clip before matching so even the last excerpt cannot reveal later text.
				if offset > len(text) {
					return failure(422, "invalid_request")
				}
				text = text[:offset]
			}
			for pos := 0; pos+length <= len(text); pos++ {
				if !slices.Equal(text[pos:pos+length], needle) {
					continue
				}
				total++
				mention := bookMention{i, chapter.Title, b.BlockIndex, pos, length, string(text[max(0, pos-35):min(len(text), pos+length+55)])}
				if first == nil {
					first = &mention
				} else {
					recent = recent[:min(3, len(recent)+1)]
					copy(recent[1:], recent)
					recent[0] = mention
				}
			}
			if i == spine && b.BlockIndex == block {
				writeJSON(w, 200, object{"query": q, "total_before": total, "first_mention": first, "recent_mentions": recent})
				return nil
			}
		}
	}
	return failure(422, "invalid_request")
}

package main

import (
	"encoding/json"
	"fmt"
	"html"
	"net/http"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

var archiveKinds = []string{"podcast", "ebook", "audiobook", "note", "lyrics"}

type archiveResult struct {
	Items         []map[string]any `json:"items"`
	Count         int              `json:"count"`
	Limit         int              `json:"limit"`
	Truncated     bool             `json:"truncated"`
	NotesIncluded bool             `json:"notes_included"`
}

func (s *server) agentSearchArchive(r *http.Request, u user, raw json.RawMessage, notesAllowed bool) (archiveResult, error) {
	var fields map[string]json.RawMessage
	var q string
	var requested []string
	var result archiveResult
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return result, failure(422, "agent_invalid_input")
	}
	for key := range fields {
		if key != "q" && key != "kinds" && key != "limit" {
			return result, agentInputIssue{trimText(key, 80), "Only q, kinds and limit are accepted"}
		}
	}
	if json.Unmarshal(fields["q"], &q) != nil {
		return result, agentInputIssue{"q", "Provide a search string"}
	}
	q = strings.TrimSpace(q)
	if q == "" || utf8.RuneCountInString(q) > 200 || strings.ContainsRune(q, 0) {
		return result, agentInputIssue{"q", "Use 1 to 200 characters after trimming"}
	}
	limit := 12
	if value, ok := fields["limit"]; ok {
		if string(value) == "null" || json.Unmarshal(value, &limit) != nil || limit < 1 || limit > 30 {
			return result, agentInputIssue{"limit", "Use an integer from 1 to 30"}
		}
	}
	kinds := map[string]bool{}
	if value, ok := fields["kinds"]; ok {
		if json.Unmarshal(value, &requested) != nil || len(requested) == 0 || len(requested) > len(archiveKinds) {
			return result, agentInputIssue{"kinds", "Choose one to five archive kinds"}
		}
		for _, kind := range requested {
			if !slices.Contains(archiveKinds, kind) || kinds[kind] {
				return result, agentInputIssue{"kinds", "Choose distinct kinds from the schema"}
			}
			kinds[kind] = true
		}
		if kinds["note"] && !notesAllowed {
			return result, failure(403, "permission_required")
		}
	} else {
		for _, kind := range archiveKinds {
			kinds[kind] = kind != "note" || notesAllowed
		}
	}
	// Keep one extra candidate per kind to report truncation without a count scan.
	groups := map[string][]map[string]any{}
	if kinds["ebook"] || kinds["audiobook"] || kinds["note"] {
		hits, err := s.agentArchiveBooks(r, u, q, kinds, limit+1)
		if err != nil {
			return result, err
		}
		for _, hit := range hits {
			kind := hit["kind"].(string)
			groups[kind] = append(groups[kind], hit)
		}
	}
	if kinds["podcast"] {
		rows, err := s.db.Query(r.Context(), archivePodcasts, u.ID, q, limit+1)
		if err != nil {
			return result, err
		}
		groups["podcast"], err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (map[string]any, error) {
			var hit map[string]any
			var seg object
			var aliases map[string]string
			if err := row.Scan(&hit, &seg, &aliases); err != nil {
				return nil, err
			}
			if seg == nil {
				hit["snippet"] = html.UnescapeString(hit["snippet"].(string))
			} else if speaker := reviewedSpeaker(seg, aliases); speaker != "" {
				hit["speaker"] = trimText(speaker, 80)
			}
			return hit, nil
		})
		if err != nil {
			return result, err
		}
	}
	if kinds["lyrics"] {
		rows, err := s.db.Query(r.Context(), archiveLyrics, u.ID, u.Profile, "", q, limit+1)
		if err != nil {
			return result, err
		}
		groups["lyrics"], err = pgx.CollectRows(rows, pgx.RowTo[map[string]any])
		if err != nil {
			return result, err
		}
	}
	// Interleave ranked lists so a common phrase in one medium cannot fill the page.
	const maxArchiveItems = 30
	result = archiveResult{Items: make([]map[string]any, 0, maxArchiveItems), Limit: limit, NotesIncluded: kinds["note"]}
	for rank := 0; ; rank++ {
		before := result.Count
		for _, kind := range archiveKinds {
			if rank >= len(groups[kind]) {
				continue
			}
			if result.Count == limit {
				result.Truncated = true
				return result, nil
			}
			result.Items = append(result.Items, groups[kind][rank])
			result.Count++
		}
		if result.Count == before {
			return result, nil
		}
	}
}

// One match per episode, preferring the first precise timestamp over show notes.
const archivePodcasts = `
 SELECT jsonb_strip_nulls(jsonb_build_object('kind','podcast','podcast_id',p.id,'podcast_title',left(p.title,200),
   'episode_id',e.id,'episode_title',left(coalesce(e.metadata->>'title',''),200),'start_sec',seg->'start',
   'snippet',substr(body,greatest(1,strpos(lower(body),lower($2))-20),240))),seg,t.speaker_map_json
 FROM podcast_displayed_access a JOIN podcast_shows p ON p.id=a.show_id JOIN podcast_episodes e ON e.show_id=p.id
 LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id AND t.status='ready'
 LEFT JOIN LATERAL (
   SELECT seg FROM jsonb_array_elements(coalesce(nullif(nullif(t.polished_segments_json,'null'),'[]'),t.raw_segments_json)) seg
   WHERE strpos(lower(seg->>'text'),lower($2))>0 LIMIT 1
 ) matched ON true
 CROSS JOIN LATERAL (SELECT regexp_replace(e.metadata->>'description','<[^>]+>','','g') AS notes) plain
 CROSS JOIN LATERAL (SELECT coalesce(seg->>'text',
   CASE WHEN strpos(lower(notes),lower($2))>0 THEN notes
        WHEN strpos(lower(e.metadata->>'title'),lower($2))>0 THEN e.metadata->>'title' END) AS body) excerpt
 WHERE a.user_id=$1 AND body IS NOT NULL
 ORDER BY e.published_at DESC,e.id LIMIT $3`

const archiveLyrics = `
 WITH visible AS (` + displayedTracks + `)
 SELECT jsonb_strip_nulls(jsonb_build_object('kind','lyrics','track_id',id,'title',left(coalesce(metadata->>'title',''),200),
   'artist',left(coalesce(nullif(metadata->>'artist_credit',''),metadata->'artists'->>0,''),200),
   'album_id',coalesce(metadata->>'album_id',''),'start_ms',line->'time_ms',
   'snippet',substr(line->>'text',greatest(1,strpos(lower(line->>'text'),lower($4))-20),240)))
 FROM visible CROSS JOIN LATERAL (
   SELECT line FROM jsonb_array_elements(nullif(lyrics->'lines','null')) line
   WHERE strpos(lower(line->>'text'),lower($4))>0 LIMIT 1
 ) matched
 WHERE metadata->>'status'='available'
 ORDER BY sort_key COLLATE "C",id LIMIT $5`

// Different searches in one run can return the same location with different excerpts.
func (refs *agentReferences) addArchiveHits(hits []map[string]any) {
	for _, hit := range hits {
		if len(refs.archiveHits) == 6 {
			break
		}
		duplicate := slices.ContainsFunc(refs.archiveHits, func(saved map[string]any) bool {
			for _, key := range []string{"kind", "book_id", "episode_id", "track_id", "chapter_index", "start_sec", "start_ms", "page", "spine_index", "block_index", "char_offset"} {
				// JSON vector coordinates are float64, keyword positions can be int.
				if fmt.Sprint(hit[key]) != fmt.Sprint(saved[key]) {
					return false
				}
			}
			return true
		})
		if !duplicate {
			refs.archiveHits = append(refs.archiveHits, hit)
		}
	}
}

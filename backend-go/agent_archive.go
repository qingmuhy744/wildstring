package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

var archiveKinds = []string{"podcast", "ebook", "audiobook", "note", "lyrics"}

type archiveResult struct {
	Items            []map[string]any  `json:"items"`
	Count            int               `json:"count"`
	Limit            int               `json:"limit"`
	Truncated        bool              `json:"truncated"`
	NotesIncluded    bool              `json:"notes_included"`
	SpoilerProtected bool              `json:"spoiler_protected,omitempty"`
	Boundaries       map[string]object `json:"progress_boundaries,omitempty"`
	Hint             string            `json:"hint,omitempty"`
}

func (s *server) agentSearchArchive(r *http.Request, u user, raw json.RawMessage, scopes []string) (archiveResult, error) {
	var fields map[string]json.RawMessage
	var q string
	var requested []string
	var result archiveResult
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return result, failure(422, "agent_invalid_input")
	}
	for key := range fields {
		if key != "q" && key != "kinds" && key != "limit" && key != "allow_spoilers" {
			return result, agentInputIssue{trimText(key, 80), "Only q, kinds, limit and allow_spoilers are accepted"}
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
	var allowSpoilers bool
	if value, ok := fields["allow_spoilers"]; ok && (string(value) == "null" || json.Unmarshal(value, &allowSpoilers) != nil) {
		return result, agentInputIssue{"allow_spoilers", "Use true or false"}
	}
	booksAllowed := containsAgentScope(scopes, "books:text")
	notesAllowed := containsAgentScope(scopes, "notes:read")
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
		if kinds["note"] && !notesAllowed || (kinds["ebook"] || kinds["audiobook"]) && !booksAllowed {
			return result, failure(403, "permission_required")
		}
	} else {
		for _, kind := range archiveKinds {
			kinds[kind] = (kind != "note" || notesAllowed) && (kind != "ebook" && kind != "audiobook" || booksAllowed)
		}
	}
	bookVector, podcastVector, err := s.archiveVectors(r.Context(), u, q, kinds)
	if err != nil {
		return result, err
	}
	// Keep one extra candidate per kind to report truncation without a count scan.
	groups := map[string][]map[string]any{}
	if kinds["ebook"] || kinds["audiobook"] || kinds["note"] {
		hits, err := s.agentArchiveBooks(r, u, q, kinds, limit+1, bookVector)
		if err != nil {
			return result, err
		}
		if !allowSpoilers {
			hits, err = s.protectArchiveBooks(r.Context(), u, hits, &result, containsAgentScope(scopes, "personal:read"))
			if err != nil {
				return result, err
			}
		}
		for _, hit := range hits {
			kind := hit["kind"].(string)
			groups[kind] = append(groups[kind], hit)
		}
	}
	if kinds["podcast"] {
		hits, err := s.podcastContentMatches(r.Context(), u.ID, q, podcastVector, limit+1)
		if err != nil {
			return result, err
		}
		for _, hit := range hits {
			groups["podcast"] = append(groups["podcast"], hit)
		}
	}
	if kinds["lyrics"] {
		rows, err := s.db.Query(r.Context(), archiveLyrics, u.ID, u.Profile, "", q, limit+1, catalogLikePattern(q))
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
	result.Items, result.Limit, result.NotesIncluded = make([]map[string]any, 0, maxArchiveItems), limit, kinds["note"]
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

const archiveLyrics = `
 WITH visible AS (` + displayedTracks + `), matched AS (
   SELECT DISTINCT ON (source_id) source_id,body,location
   FROM archive_search_live WHERE source_kind='lyrics'
     AND lower(body) LIKE lower($6) AND strpos(lower(body),lower($4))>0
   ORDER BY source_id,ordinal
 )
 SELECT jsonb_strip_nulls(jsonb_build_object('kind','lyrics','track_id',id,'title',left(coalesce(metadata->>'title',''),200),
   'artist',left(coalesce(nullif(metadata->>'artist_credit',''),metadata->'artists'->>0,''),200),
   'album_id',coalesce(metadata->>'album_id',''),'start_ms',location->'time_ms',
   'snippet',substr(body,greatest(1,strpos(lower(body),lower($4))-20),240)))
 FROM visible JOIN matched ON source_id=id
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

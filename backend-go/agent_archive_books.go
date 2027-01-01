package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"
)

var archiveBookSources = []struct {
	kind    string
	indexes []string
}{
	{"ebook", []string{"text", "pdf"}},
	{"audiobook", []string{"audio"}},
	{"note", []string{"notes"}},
}

// The query text needs one encoder round trip regardless of the number
// of requested media. Only search indexes that have an eligible node.
func (s *server) archiveVectors(ctx context.Context, u user, q string, kinds map[string]bool) (string, string, error) {
	var indexes []string
	for _, source := range archiveBookSources {
		if kinds[source.kind] {
			indexes = append(indexes, source.indexes...)
		}
	}
	var library, kind, podcastLibrary string
	var err error
	if len(indexes) > 0 {
		library, kind, err = s.bookQuerySource(ctx, u, "", "", indexes)
		if err != nil {
			return "", "", err
		}
	}
	if kinds["podcast"] {
		podcastLibrary, err = s.podcastQuerySource(ctx, u.ID)
		if err != nil {
			return "", "", err
		}
	}
	if library == "" {
		if podcastLibrary == "" {
			return "", "", nil
		}
		vector, err := s.queryEmbedding(ctx, u.ID, podcastLibrary, "", "podcast", q)
		return "", vector, err
	}
	vector, err := s.queryEmbedding(ctx, u.ID, library, "", kind, q)
	if podcastLibrary != "" {
		return vector, vector, err
	}
	return vector, "", err
}

func (s *server) agentArchiveBooks(r *http.Request, u user, q string, kinds map[string]bool, limit int, vector string) ([]map[string]any, error) {
	ctx := r.Context()
	var err error
	needle := strings.ToLower(q)
	var result []map[string]any
	for _, source := range archiveBookSources {
		kind := source.kind
		if !kinds[kind] {
			continue
		}
		var exact, semantic []object
		if vector != "" {
			semantic, err = s.semanticBookMatches(ctx, u, "", "", source.indexes, q, vector)
			if err != nil {
				return nil, err
			}
		}
		switch kind {
		case "ebook":
			exact, err = s.archiveBookText(ctx, u, needle, limit)
		case "audiobook":
			exact, err = s.archiveBookTranscripts(ctx, u, needle, limit, semantic)
			semantic = slices.DeleteFunc(semantic, func(hit object) bool { return hit["chapter_title"] == nil })
		case "note":
			exact, err = s.keywordBookNotes(ctx, u, "", q, limit)
		}
		if err != nil {
			return nil, err
		}
		hits := fuseBookMatches(exact, semantic, func(hit object) string {
			switch kind {
			case "note":
				return hit["id"].(string)
			case "audiobook":
				return fmt.Sprint(hit["book_id"], ":", hit["chapter_index"], ":", hit["start"])
			default:
				return fmt.Sprint(hit["book_id"], ":", hit["spine_index"], ":", hit["block_index"], ":", hit["page"])
			}
		})
		count := 0
		for _, hit := range hits {
			book := hit["book_id"].(string)
			item := object{"kind": kind, "book_id": book, "book_title": trimText(hit["book_title"].(string), 200), "match_kind": hit["match_kind"]}
			excerpt := stringField(hit, "excerpt")
			if kind == "audiobook" {
				excerpt = noteExcerpt(hit["text"].(string), needle, 40)
			}
			item["snippet"] = trimText(excerpt, 240)
			if kind == "note" {
				item["note_kind"] = hit["kind"]
			}
			switch {
			case kind == "audiobook":
				item["chapter_index"], item["chapter_title"], item["start_sec"] = hit["chapter_index"], trimText(hit["chapter_title"].(string), 200), hit["start"]
			case hit["kind"] == "bookmark" && hit["spine_index"] == nil:
				// Existing bookmark vectors omit listening anchors.
				var chapter int
				var title string
				var seconds float64
				err := s.db.QueryRow(ctx, `SELECT c.chapter_index,c.chapter_title,(p.state->>'position_ms')::float8 / 1000
                  FROM book_personal_items p JOIN books b ON b.id=p.book_id CROSS JOIN LATERAL (`+bookChapterRows+`) c
                  WHERE p.book_id=$1 AND p.user_id=$2 AND p.id=$3 AND p.state->>'kind'='audio'
                    AND NOT c.hidden AND c.chapter_index=(p.state->>'chapter_index')::int`,
					book, u.ID, strings.TrimPrefix(hit["id"].(string), "mark:")).Scan(&chapter, &title, &seconds)
				if errors.Is(err, pgx.ErrNoRows) {
					continue
				}
				if err != nil {
					return nil, err
				}
				item["format"] = "audiobook"
				item["chapter_index"], item["chapter_title"], item["start_sec"] = chapter, trimText(title, 200), seconds
			case hit["book_format"] == "pdf":
				item["format"], item["page"] = "pdf", hit["page"]
				if item["page"] == nil {
					item["page"] = hit["spine_index"]
				}
			default:
				item["format"] = "ebook"
				item["spine_index"], item["block_index"], item["char_offset"] = hit["spine_index"], hit["block_index"], hit["char_offset"]
			}
			result = append(result, item)
			count++
			if count == limit {
				break
			}
		}
	}
	return result, nil
}

// LIKE exposes the trigram access path. strpos gives the exact Unicode
// position, including for queries too short to have any trigrams.
const archiveEbookText = `SELECT b.id,b.title,s.spine_index,s.block_index,pos-1,
    substr(s.body,greatest(1,pos-35),240)
 FROM archive_search_live s JOIN books b ON b.id=s.source_id JOIN book_libraries l ON l.id=b.library_id
 CROSS JOIN LATERAL (SELECT strpos(lower(s.body),$3) pos) found
 WHERE s.source_kind='ebook' AND ` + displayedBook + ` AND lower(s.body) LIKE $5 AND pos>0
 ORDER BY b.title,b.id,s.spine_index,s.ordinal LIMIT $4`

func (s *server) archiveBookText(ctx context.Context, u user, needle string, limit int) ([]object, error) {
	rows, err := s.db.Query(ctx, archiveEbookText, u.ID, u.Profile, needle, limit, catalogLikePattern(needle))
	if err != nil {
		return nil, err
	}
	hits, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) {
		var id, title, text string
		var spine, block, offset int
		if err := row.Scan(&id, &title, &spine, &block, &offset, &text); err != nil {
			return nil, err
		}
		return object{"book_id": id, "book_title": title, "spine_index": spine, "block_index": block, "char_offset": offset, "excerpt": text, "match_kind": "exact"}, nil
	})
	if err != nil || len(hits) == limit {
		return hits, err
	}
	rows, err = s.db.Query(ctx, `SELECT b.id,b.title,b.library_id,b.path,b.sha256 FROM books b JOIN book_libraries l ON l.id=b.library_id
  WHERE `+displayedBook+` AND lower(right(b.path,4))='.pdf' ORDER BY b.title,b.id`, u.ID, u.Profile)
	if err != nil {
		return nil, err
	}
	type pdfBook struct{ ID, Title, Library, Path, SHA string }
	pdfs, err := pgx.CollectRows(rows, pgx.RowToStructByPos[pdfBook])
	if err != nil {
		return nil, err
	}
	for _, book := range pdfs {
		pages, err := s.archivePDFPages(ctx, book.Library, book.Path, book.SHA)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			continue
		}
		for page, text := range pages {
			if strings.Contains(strings.ToLower(text), needle) {
				hits = append(hits, object{"book_id": book.ID, "book_title": book.Title, "book_format": "pdf", "page": page,
					"excerpt": noteExcerpt(text, needle, 40), "match_kind": "exact"})
				if len(hits) == limit {
					return hits, nil
				}
			}
		}
	}
	return hits, nil
}

// Archive reads never populate the text cache or fetch a remote original.
func (s *server) archivePDFPages(ctx context.Context, library, path, sha string) ([]string, error) {
	if !validatePDFSHA256(sha) {
		return nil, nil
	}
	if pages := s.readPDFTextCache(sha); pages != nil || strings.HasPrefix(path, "gdrive/") {
		return pages, nil
	}
	root, release, err := s.bookStorageRoot(ctx, library)
	if err != nil {
		return nil, err
	}
	defer release()
	file, err := root.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return extractPDFText(ctx, file)
}

func (s *server) archiveBookTranscripts(ctx context.Context, u user, needle string, limit int, semantic []object) ([]object, error) {
	// Check vector hits against the same signed, visible chapter as exact hits.
	// Bound the keyword list independently so stale vectors cannot displace it.
	rows, err := s.db.Query(ctx, `
 WITH candidates AS (
   SELECT doc->>'book_id' book_id,(doc->>'chapter_index')::int chapter_index,
          (doc->>'start')::float8 at_sec,doc->>'text' body,ord
   FROM jsonb_array_elements(nullif($4::jsonb,'null')) WITH ORDINALITY v(doc,ord)
 ), hits AS (
   SELECT j.book_id,j.id AS job_id,s.ordinal,s.body,(s.location->>'start')::float8 AS at_sec,0 AS ord
   FROM archive_search_live s JOIN compute_jobs j ON j.id=s.source_id
   WHERE s.source_kind='audiobook' AND lower(s.body) LIKE $6 AND strpos(lower(s.body),$3)>0
   UNION ALL
   SELECT j.book_id,j.id,s.ordinal,s.body,v.at_sec,v.ord
   FROM candidates v JOIN compute_jobs j ON j.book_id=v.book_id AND j.chapter_index=v.chapter_index
   JOIN archive_search_live s ON s.source_id=j.id AND s.source_kind='audiobook'
     AND (s.location->>'start')::float8=v.at_sec AND strpos(s.body,v.body)>0
 ), matches AS (
   SELECT b.id,b.title,t.chapter_index,t.chapter_title,h.body,h.at_sec,h.ordinal,h.ord
   FROM (SELECT DISTINCT book_id FROM hits) ids JOIN books b ON b.id=ids.book_id
   JOIN book_libraries l ON l.id=b.library_id
   CROSS JOIN LATERAL (`+bookTranscriptRows+`) t
   JOIN hits h ON h.job_id=t.job_id
   WHERE `+displayedBook+`
 )
 (SELECT id,title,chapter_index,chapter_title,body,at_sec,ord FROM matches WHERE ord=0
    ORDER BY title,id,chapter_index,ordinal LIMIT $5)
 UNION ALL
 SELECT id,title,chapter_index,chapter_title,body,at_sec,ord FROM matches WHERE ord>0`, u.ID, u.Profile, needle, semantic, limit, catalogLikePattern(needle))
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var hits []object
	for rows.Next() {
		var id, title, chapterTitle, text string
		var chapter, ord int
		var start float64
		if err := rows.Scan(&id, &title, &chapter, &chapterTitle, &text, &start, &ord); err != nil {
			return nil, err
		}
		if ord > 0 {
			semantic[ord-1]["chapter_title"] = chapterTitle
			continue
		}
		hits = append(hits, object{"book_id": id, "book_title": title, "chapter_index": chapter, "chapter_title": chapterTitle, "start": start, "text": text, "match_kind": "exact"})
	}
	return hits, rows.Err()
}

package main

import (
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"maps"
	"net/http"
	"strings"
	"unicode/utf8"
)

const agentSpoilerHint = "已按用户当前进度开启防剧透保护；若用户明确要求查看后文或全书总结，请传 allow_spoilers: true"

type agentReadBook struct {
	library, path, sha   string
	count                int
	spine, chapter       *int
	readDone, listenDone bool
}

// Load the minimum coordinates, without device IDs or other personal state.
// Archive queries share one lookup across all keyword and vector candidates.
func (s *server) agentReadBooks(ctx context.Context, u user, ids []string) (map[string]agentReadBook, error) {
	rows, err := s.db.Query(ctx, `SELECT b.id,b.library_id,b.path,b.sha256,b.spine_count,
        (r.state->>'spine_index')::int,(a.state->>'chapter_index')::int,
        coalesce((r.state->>'completed')::bool,false),coalesce((a.state->>'completed')::bool,false)
        FROM books b JOIN book_libraries l ON b.library_id=l.id
        LEFT JOIN book_reading_progress r ON r.book_id=b.id AND r.user_id=$1
        LEFT JOIN book_listening_progress a ON a.book_id=b.id AND a.user_id=$1
        WHERE `+displayedBook+` AND b.id=ANY($3)`, u.ID, u.Profile, ids)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	books := map[string]agentReadBook{}
	for rows.Next() {
		var b agentReadBook
		var id string
		if err = rows.Scan(&id, &b.library, &b.path, &b.sha, &b.count, &b.spine, &b.chapter, &b.readDone, &b.listenDone); err != nil {
			return nil, err
		}
		books[id] = b
	}
	return books, rows.Err()
}

func (s *server) agentReadableBook(ctx context.Context, u user, id string) (agentReadBook, error) {
	books, err := s.agentReadBooks(ctx, u, []string{id})
	if err != nil {
		return agentReadBook{}, err
	}
	b, ok := books[id]
	if !ok {
		return b, failure(404, "book_not_found")
	}
	return b, nil
}

// A paired recording need not follow the ebook's numbering. With only
// the other carrier in progress there is no safe chapter to infer.
func (b agentReadBook) boundary(audio, allowSpoilers bool) (int, object) {
	if allowSpoilers || (audio && b.listenDone) || (!audio && b.readDone) {
		return 0, nil
	}
	index, other := b.spine, b.chapter
	if audio {
		index, other = b.chapter, b.spine
	}
	if index == nil {
		if other == nil || b.readDone || b.listenDone {
			return 0, nil
		}
		boundary := b.coordinate(!audio, *other)
		return -1, boundary
	}
	return *index, b.coordinate(audio, *index)
}

func (b agentReadBook) coordinate(audio bool, index int) object {
	if audio {
		return object{"chapter_index": index}
	}
	if bookPathFormat(b.path) == "pdf" {
		return object{"page": index}
	}
	return object{"spine_index": index}
}

func protectBookPage(out object, boundary object) {
	if boundary != nil {
		out["spoiler_protected"], out["progress_boundary"], out["hint"] = true, boundary, agentSpoilerHint
	}
}

func (s *server) agentBookText(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var a struct {
		BookID        string `json:"book_id"`
		Kind          string `json:"kind"`
		Index         *int   `json:"index"`
		AllowSpoilers bool   `json:"allow_spoilers"`
		agentReadPage
	}
	if err := decodeScopedArgs(raw, &a); err != nil {
		return nil, err
	}
	if strings.TrimSpace(a.BookID) == "" || utf8.RuneCountInString(a.BookID) > 128 {
		return nil, agentInputIssue{"book_id", "Provide the book id"}
	}
	if a.Index == nil || *a.Index < 0 || *a.Index > 1000000 {
		return nil, agentInputIssue{"index", "Provide a zero-based chapter or page index"}
	}
	if a.Kind != "ebook" && a.Kind != "pdf" && a.Kind != "audiobook" {
		return nil, agentInputIssue{"kind", "Choose ebook, pdf or audiobook"}
	}
	if err := a.validate(a.Kind == "pdf"); err != nil {
		return nil, err
	}
	ctx := r.Context()
	b, err := s.agentReadableBook(ctx, u, a.BookID)
	if err != nil {
		return nil, err
	}
	audio := a.Kind == "audiobook"
	index := *a.Index
	bound, boundary := b.boundary(audio, a.AllowSpoilers)
	var out object
	switch {
	case boundary != nil && index > bound:
		out = a.result([]object{}, 0)
	case audio:
		state, err := readBookTranscript(ctx, s.db, u, a.BookID, index, false, displayedBook)
		if err != nil {
			return nil, err
		}
		total := len(state.Segments)
		items := make([]object, 0, 100)
		for i := a.Offset; i < min(total, a.Offset+a.Limit); i++ {
			segment := state.Segments[i]
			items = append(items, object{"index": i, "start": segment["start"], "end": segment["end"], "text": segment["text"], "speaker": segment["speaker"]})
		}
		out = a.result(items, total)
		out["title"], out["transcript_version"] = state.ChapterTitle, state.Version
	case index >= b.count || (a.Kind == "pdf") != (bookPathFormat(b.path) == "pdf"):
		return nil, failure(404, "book_chapter_not_found")
	case a.Kind == "pdf":
		pages, err := s.archivePDFPages(ctx, b.library, b.path, b.sha)
		if errors.Is(err, fs.ErrNotExist) {
			return nil, failure(404, "pdf_text_not_found")
		}
		if err != nil {
			return nil, err
		}
		if index >= len(pages) {
			return nil, failure(404, "pdf_text_not_found")
		}
		out = a.text(pages[index])
	default:
		out, err = s.agentReadList(ctx, a.agentReadPage, `SELECT jsonb_build_object('block_index',coalesce((block->>'block_index')::int,n-1),'text',coalesce(block->>'text',''))
            FROM books b CROSS JOIN LATERAL jsonb_array_elements(nullif(b.chapters->$4::int->'blocks','null')) WITH ORDINALITY items(block,n)
            WHERE b.id=$3 ORDER BY n`, a.BookID, index)
		if err != nil {
			return nil, err
		}
	}
	out["book_id"], out["kind"], out["index"] = a.BookID, a.Kind, index
	protectBookPage(out, boundary)
	return out, nil
}

func (s *server) agentBookNotes(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var a struct {
		BookID string `json:"book_id"`
		agentReadPage
	}
	if err := decodeScopedArgs(raw, &a); err != nil {
		return nil, err
	}
	if strings.TrimSpace(a.BookID) == "" || utf8.RuneCountInString(a.BookID) > 128 {
		return nil, agentInputIssue{"book_id", "Provide the book id"}
	}
	if err := a.validate(false); err != nil {
		return nil, err
	}
	ctx := r.Context()
	if _, err := s.agentReadableBook(ctx, u, a.BookID); err != nil {
		return nil, err
	}
	return s.agentReadList(ctx, a.agentReadPage, `SELECT doc FROM (
        SELECT p.id,(p.state->>'updated_at')::float8 updated,
            jsonb_strip_nulls(jsonb_build_object('id',p.id,'kind',p.kind,'note',p.state->'note',
            'selected_text',p.state->'selected_text','excerpt',p.state->'excerpt','spine_index',p.state->'spine_index',
            'block_index',coalesce(p.state->'block_index',p.state->'start_block_index'),
            'char_offset',coalesce(p.state->'char_offset',p.state->'start_char_offset'),
            'chapter_index',p.state->'chapter_index','position_ms',p.state->'position_ms')) doc
        FROM book_personal_items p JOIN books b ON b.id=p.book_id
        WHERE p.user_id=$3 AND p.book_id=$4 AND p.kind IN ('bookmarks','annotations')
        AND (p.state->>'kind' IS DISTINCT FROM 'audio' OR EXISTS(
            SELECT FROM (`+bookChapterRows+`) c WHERE NOT c.hidden AND c.chapter_index=(p.state->>'chapter_index')::int))
        UNION ALL
        SELECT 'sticky:'||s.id,NULL,jsonb_build_object('id',s.id,'kind','pdf_sticky','page',s.page,'text',s.text)
        FROM book_pdf_stickies s JOIN books b ON b.id=s.book_id
        WHERE s.user_id=$3 AND s.book_id=$4 AND lower(right(b.path,4))='.pdf' AND lower(b.sha256)=lower(s.sha256) AND s.text<>''
        UNION ALL
        SELECT 'ink:'||n.page,n.updated_at,jsonb_build_object('kind','pdf_ink','page',n.page,'text',coalesce(n.manual_text,n.recognized_text))
        FROM book_pdf_ink_notes n JOIN book_pdf_ink i USING(book_id,user_id,sha256,page)
        JOIN books b ON b.id=n.book_id
        WHERE n.user_id=$3 AND n.book_id=$4 AND lower(right(b.path,4))='.pdf' AND lower(b.sha256)=lower(n.sha256)
          AND i.version=n.ink_version AND i.strokes_json!='[]'
    ) notes ORDER BY updated DESC NULLS LAST,id`, u.ID, a.BookID)
}

func (s *server) protectArchiveBooks(ctx context.Context, u user, hits []map[string]any, result *archiveResult, personal bool) ([]map[string]any, error) {
	ids := []string{}
	for _, hit := range hits {
		if hit["kind"] != "note" {
			ids = append(ids, hit["book_id"].(string))
		}
	}
	if len(ids) == 0 {
		return hits, nil
	}
	books, err := s.agentReadBooks(ctx, u, ids)
	if err != nil {
		return nil, err
	}
	visible := hits[:0]
	for _, hit := range hits {
		if hit["kind"] == "note" {
			visible = append(visible, hit)
			continue
		}
		id := hit["book_id"].(string)
		book, ok := books[id]
		if !ok {
			continue
		}
		audio := hit["kind"] == "audiobook"
		bound, boundary := book.boundary(audio, false)
		if boundary != nil {
			result.SpoilerProtected, result.Hint = true, agentSpoilerHint
			if personal {
				if result.Boundaries == nil {
					result.Boundaries = map[string]object{}
				}
				if result.Boundaries[id] == nil {
					result.Boundaries[id] = object{}
				}
				maps.Copy(result.Boundaries[id], boundary)
			}
			index := jsonIntPtr(hit, "spine_index")
			if audio {
				index = jsonIntPtr(hit, "chapter_index")
			} else if hit["format"] == "pdf" {
				index = jsonIntPtr(hit, "page")
			}
			if index == nil || *index > bound {
				continue
			}
		}
		visible = append(visible, hit)
	}
	return visible, nil
}

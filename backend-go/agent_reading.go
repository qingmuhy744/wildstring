package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func init() {
	id := object{"type": "string", "minLength": 1, "maxLength": 128}
	offset := object{"type": "integer", "minimum": 0, "maximum": 1000000}
	limit := object{"type": "integer", "minimum": 1, "maximum": 4000}
	registerExtendedAgentTool("get_media_text", "library:read", "podcasts 无需 id，episodes 用节目 id，show_notes 用单集 id，lyrics 用曲目 id，目录用书目 id。说明按字符，其他最多 100 项。", true,
		object{"kind": object{"type": "string", "enum": []string{"podcasts", "episodes", "show_notes", "lyrics", "ebook_toc", "audiobook_toc"}}, "id": id, "offset": offset, "limit": limit}, []string{"kind"}, (*server).agentMediaText)
	registerExtendedAgentTool("get_book_text", "books:text", "读电子书块、PDF 文字层或听书逐字稿。index 为零起章节或页码。PDF 按字符，其他按项（最多 100）。仅用户明确要求后文或全书总结时允许剧透。", true,
		object{"book_id": id, "kind": object{"type": "string", "enum": []string{"ebook", "pdf", "audiobook"}}, "index": offset, "offset": offset, "limit": limit, "allow_spoilers": object{"type": "boolean"}}, []string{"book_id", "kind", "index"}, (*server).agentBookText)
	registerExtendedAgentTool("get_book_notes", "notes:read", "分页读本人批注、书签和手写识别文字。", true,
		object{"book_id": id, "offset": offset, "limit": object{"type": "integer", "minimum": 1, "maximum": 100}}, []string{"book_id"}, (*server).agentBookNotes)
}

type agentReadPage struct {
	Limit     int  `json:"-"`
	Requested *int `json:"limit"`
	Offset    int  `json:"offset"`
}

func (p *agentReadPage) validate(text bool) error {
	p.Limit = 30
	maxLimit := 100
	if text {
		maxLimit = 4000
		p.Limit = 3000
	}
	if p.Requested != nil {
		p.Limit = *p.Requested
	}
	if p.Limit < 1 || p.Limit > maxLimit {
		return agentInputIssue{"limit", "Use 1–100 items or 1–4000 characters for show notes and PDF text"}
	}
	if p.Offset < 0 || p.Offset > 1000000 {
		return agentInputIssue{"offset", "Use 0–1000000"}
	}
	return nil
}

func (p agentReadPage) result(items any, total int) object {
	out := page(items, total, p.Limit, p.Offset)
	out["has_more"] = p.Offset+p.Limit < total
	if p.Offset+p.Limit < total {
		out["next_offset"] = p.Offset + p.Limit
	}
	return out
}

func (p agentReadPage) text(body string) object {
	runes := []rune(body)
	out := p.result(nil, len(runes))
	delete(out, "items")
	out["text"] = string(runes[min(p.Offset, len(runes)):min(p.Offset+p.Limit, len(runes))])
	return out
}

// Source queries return one public document per item in stable order.
// Take the requested slice in PostgreSQL, including for offsets past the end.
func (s *server) agentReadList(ctx context.Context, p agentReadPage, source string, values ...any) (object, error) {
	var items []json.RawMessage
	var total int
	err := s.db.QueryRow(ctx, `WITH matched(doc) AS (`+source+`), listed AS
        (SELECT doc FROM matched LIMIT $1 OFFSET $2)
        SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(doc),'[]') FROM listed`,
		append([]any{p.Limit, p.Offset}, values...)...).Scan(&total, &items)
	if err != nil {
		return nil, err
	}
	return p.result(items, total), nil
}

func (s *server) agentMediaText(r *http.Request, u user, raw json.RawMessage) (any, error) {
	var a struct {
		Kind string `json:"kind"`
		ID   string `json:"id"`
		agentReadPage
	}
	if err := decodeScopedArgs(raw, &a); err != nil {
		return nil, err
	}
	if err := a.validate(a.Kind == "show_notes"); err != nil {
		return nil, err
	}
	if (a.Kind == "podcasts") != (strings.TrimSpace(a.ID) == "") || utf8.RuneCountInString(a.ID) > 128 {
		return nil, agentInputIssue{"id", "Provide the target id except for podcasts"}
	}
	ctx := r.Context()
	switch a.Kind {
	case "podcasts":
		return s.agentReadList(ctx, a.agentReadPage, `SELECT jsonb_build_object('podcast_id',p.id,'title',p.title,'author',p.metadata->>'author')
            FROM podcast_displayed_access a JOIN podcast_shows p ON p.id=a.show_id
            WHERE a.user_id=$3 ORDER BY p.title,p.id`, u.ID)
	case "episodes":
		var allowed bool
		if err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM podcast_displayed_access WHERE user_id=$1 AND show_id=$2)`, u.ID, a.ID).Scan(&allowed); err != nil {
			return nil, err
		}
		if !allowed {
			return nil, failure(404, "podcast_not_found")
		}
		return s.agentReadList(ctx, a.agentReadPage, `SELECT jsonb_build_object('episode_id',e.id,'title',e.metadata->>'title','published_at',e.published_at,
            'duration_seconds',e.metadata->'duration_seconds','transcript_ready',coalesce(t.status='ready',false))
            FROM podcast_episodes e LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id
            WHERE e.show_id=$3 ORDER BY e.published_at DESC,e.id`, a.ID)
	case "show_notes":
		var text string
		err := s.db.QueryRow(ctx, `SELECT coalesce(e.metadata->>'description','') FROM podcast_episodes e
            JOIN podcast_displayed_access a ON a.show_id=e.show_id WHERE a.user_id=$1 AND e.id=$2`, u.ID, a.ID).Scan(&text)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, failure(404, "podcast_episode_not_found")
		}
		if err != nil {
			return nil, err
		}
		out := a.text(text)
		out["episode_id"] = a.ID
		return out, nil
	case "lyrics":
		var raw []byte
		err := s.db.QueryRow(ctx, `WITH visible AS (`+displayedTracks+`) SELECT lyrics FROM visible WHERE id=$4 AND metadata->>'status'='available'`, u.ID, u.Profile, "", a.ID).Scan(&raw)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, failure(404, "track_not_found")
		}
		if err != nil {
			return nil, err
		}
		lyrics := lyricValue(raw)
		lines := func(rows []lyricLine) object {
			total := len(rows)
			return a.result(rows[min(a.Offset, total):min(a.Offset+a.Limit, total)], total)
		}
		out := lines(lyrics.Lines)
		out["track_id"], out["kind"], out["offset_ms"] = a.ID, lyrics.Kind, lyrics.Offset
		if len(lyrics.Layers) > 0 {
			layers := object{}
			for name, rows := range lyrics.Layers {
				layers[name] = lines(rows)
			}
			out["layers"] = layers
		}
		return out, nil
	case "ebook_toc", "audiobook_toc":
		if _, err := s.agentReadableBook(ctx, u, a.ID); err != nil {
			return nil, err
		}
		if a.Kind == "ebook_toc" {
			return s.agentReadList(ctx, a.agentReadPage, `SELECT jsonb_build_object('spine_index',n-1,'title',ch->>'title','level',ch->'level')
                FROM books b CROSS JOIN LATERAL jsonb_array_elements(nullif(b.chapters,'null')) WITH ORDINALITY c(ch,n)
                WHERE b.id=$3 ORDER BY n`, a.ID)
		}
		return s.agentReadList(ctx, a.agentReadPage, `SELECT jsonb_build_object('chapter_index',c.chapter_index,'title',c.chapter_title)
            FROM books b CROSS JOIN LATERAL (`+bookChapterRows+`) c
            WHERE b.id=$3 AND NOT c.hidden ORDER BY c.chapter_index`, a.ID)
	default:
		return nil, agentInputIssue{"kind", "Choose a media kind from the schema"}
	}
}

func (s *server) agentProgress(r *http.Request, u user, kind, id string, limit, offset int) (any, error) {
	if limit == 0 {
		limit = 50
	}
	p := agentReadPage{Limit: limit, Offset: offset}
	ctx := r.Context()
	if kind == "podcast_progress" {
		return s.agentReadList(ctx, p, `SELECT jsonb_build_object('episode_id',e.id,'title',e.metadata->>'title','podcast_id',e.show_id,
            'position_seconds',p.position_seconds,'duration_seconds',p.duration_seconds,'completed',p.completed,'updated_at',p.updated_at)
            FROM podcast_progress p JOIN podcast_episodes e ON e.id=p.episode_id
            JOIN podcast_displayed_access a ON a.show_id=e.show_id AND a.user_id=p.user_id
            WHERE p.user_id=$3 AND ($4='' OR e.id=$4) ORDER BY p.updated_at DESC,e.id`, u.ID, id)
	}
	return s.agentReadList(ctx, p, `SELECT jsonb_build_object('book_id',b.id,'title',b.title,
        'reading_progress',r.state-ARRAY['session_id','device_id','sequence','version'],
        'listening_progress',a.state-ARRAY['session_id','device_id','sequence','version'])
        FROM books b JOIN book_library_grants g ON b.library_id=g.library_id AND g.user_id=$3 AND g.displayed
        LEFT JOIN book_reading_progress r ON r.book_id=b.id AND r.user_id=g.user_id
        LEFT JOIN book_listening_progress a ON a.book_id=b.id AND a.user_id=g.user_id
        WHERE b.trashed_at IS NULL AND (r.state IS NOT NULL OR a.state IS NOT NULL) AND ($4='' OR b.id=$4)
        ORDER BY greatest((r.state->>'updated_at')::float8,(a.state->>'updated_at')::float8) DESC NULLS LAST,b.id`, u.ID, id)
}

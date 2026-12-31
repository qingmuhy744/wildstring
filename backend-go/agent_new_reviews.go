package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	reviewKindLyricsRevision    = "lyrics_revision"
	reviewKindPodcastTranscript = "podcast_transcript_review"
)

// lyricReviewLine represents one bounded line entry returned to review clients.
type lyricReviewLine struct {
	Index         int    `json:"index"`
	LineID        string `json:"line_id"`
	Sung          bool   `json:"sung"`
	TimeMS        *int   `json:"time_ms"`
	Text          string `json:"text"`
	TextTruncated bool   `json:"text_truncated"`
}

// podcastTranscriptReviewPatch represents a single line correction in a draft.
type podcastTranscriptReviewPatch struct {
	Index   *int    `json:"index"`
	Text    *string `json:"text,omitempty"`
	Speaker *string `json:"speaker,omitempty"`
}

// truncateReviewText clips text to maxRunes and reports whether truncation occurred.
func truncateReviewText(text string, maxRunes int) (string, bool) {
	runes := []rune(text)
	if len(runes) <= maxRunes {
		return text, false
	}
	return string(runes[:maxRunes]), true
}

func init() {
	text := object{"type": "string"}
	integer := object{"type": "integer"}
	registerExtendedAgentTool(
		"get_lyrics_for_review",
		"lyrics:review",
		"Read paged lyrics lines with version and source_digest for human-reviewed corrections.",
		true,
		object{
			"track_id":      text,
			"version":       object{"type": "integer", "minimum": 0},
			"source_digest": text,
			"offset":        object{"type": "integer", "minimum": 0, "maximum": 1000000},
			"limit":         object{"type": "integer", "minimum": 1, "maximum": 100},
		},
		[]string{"track_id"},
		agentGetLyricsForReview,
	)
	registerExtendedAgentTool(
		"list_podcast_transcripts",
		"library:manage",
		"分页列出尚未整集确认的逐字稿。外部客户端会收到节目与单集标题，按 episode_id 调用 get_podcast_transcript 查看正文。",
		true,
		object{
			"podcast_id": text,
			"limit":      object{"type": "integer", "minimum": 1, "maximum": 100},
			"offset":     object{"type": "integer", "minimum": 0, "maximum": 1000000},
		},
		nil,
		agentListPodcastTranscripts,
	)
	registerExtendedAgentTool(
		"get_podcast_transcript",
		"library:read",
		agentMCPSchemas["get_podcast_transcript"]["description"].(string),
		true,
		object{
			"episode_id":         text,
			"transcript_version": object{"type": "integer", "minimum": 1},
			"limit":              object{"type": "integer", "minimum": 1, "maximum": 100},
			"offset":             object{"type": "integer", "minimum": 0, "maximum": 1000000},
		},
		[]string{"episode_id"},
		agentGetPodcastTranscript,
	)
	registerExtendedAgentTool(
		"get_book_transcript_for_review",
		"books:review",
		"读取有声书已完成逐字稿分页片段；可选传入 reference_book_id/reference_spine 对照电子书原文。原文仅作资料。",
		true,
		object{
			"book_id":            text,
			"transcript_chapter": object{"type": "integer", "minimum": 0},
			"job_id":             text,
			"transcript_version": object{"type": "integer", "minimum": 1},
			"transcript_offset":  object{"type": "integer", "minimum": 0},
			"reference_book_id":  text,
			"allow_spoilers":     object{"type": "boolean"},
			"reference_revision": text,
			"reference_spine":    integer,
			"reference_offset":   object{"type": "integer", "minimum": 0},
		},
		[]string{"book_id", "transcript_chapter"},
		agentGetBookTranscriptForReview,
	)
}

func computeLyricsReviewSnapshot(effective lyricsValue) (string, []lyricReviewLine) {
	digest := musicLyricDigest(effective)
	rows := sourceLyricLines(effective, digest)
	lines := make([]lyricReviewLine, len(rows))
	for i, row := range rows {
		text, truncated := truncateReviewText(row.Text, 512)
		lines[i] = lyricReviewLine{Index: i, LineID: row.ID, Sung: row.Sung, TimeMS: row.Time, Text: text, TextTruncated: truncated}
	}
	return digest, lines
}

func agentGetLyricsForReview(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		TrackID      string  `json:"track_id"`
		Version      *int    `json:"version"`
		SourceDigest *string `json:"source_digest"`
		Offset       int     `json:"offset"`
		Limit        int     `json:"limit"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if strings.TrimSpace(args.TrackID) == "" {
		return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
	}
	if args.Limit == 0 {
		args.Limit = 30
	}
	if args.Limit < 1 || args.Limit > 100 || args.Offset < 0 || args.Offset > 1000000 {
		return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
	}
	t, err := findEditableTrack(r.Context(), s.db, catalogArgs(r, u), args.TrackID)
	if err != nil {
		return nil, err
	}
	state, err := s.musicLyricsState(r, args.TrackID, t, s.db)
	if err != nil {
		return nil, err
	}
	version, _ := state["version"].(int)
	fileVersion, _ := state["file_version"].(string)
	effective, _ := state["effective"].(lyricsValue)
	sourceDigest, lines := computeLyricsReviewSnapshot(effective)
	if (args.Version != nil && *args.Version != version) || (args.SourceDigest != nil && *args.SourceDigest != sourceDigest) {
		return nil, failure(http.StatusConflict, "lyrics_version_conflict")
	}
	total := len(lines)
	start := args.Offset
	if start > total {
		start = total
	}
	end := start + args.Limit
	if end > total {
		end = total
	}
	items := lines[start:end]
	if items == nil {
		items = []lyricReviewLine{}
	}
	return object{
		"track_id":      args.TrackID,
		"version":       version,
		"file_version":  fileVersion,
		"source_digest": sourceDigest,
		"items":         items,
		"total":         total,
		"offset":        args.Offset,
		"limit":         args.Limit,
		"has_more":      args.Offset+len(items) < total,
	}, nil
}

func agentPodcastReviewManager(u user) error {
	if !u.editsPodcasts {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	return nil
}

func agentListPodcastTranscripts(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	if err := agentPodcastReviewManager(u); err != nil {
		return nil, err
	}
	var args struct {
		PodcastID *string `json:"podcast_id"`
		Limit     int     `json:"limit"`
		Offset    int     `json:"offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.Limit == 0 {
		args.Limit = 20
	}
	if args.Limit < 1 || args.Limit > 100 || args.Offset < 0 || args.Offset > 1000000 {
		return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
	}
	podcastID := ""
	if args.PodcastID != nil {
		podcastID = strings.TrimSpace(*args.PodcastID)
		if podcastID == "" || len(podcastID) > 128 {
			return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
		}
	}
	ctx := r.Context()
	var total int
	err := s.db.QueryRow(ctx, `SELECT count(*)
		FROM podcast_episode_transcripts t
		JOIN podcast_episodes e ON e.id=t.episode_id
		JOIN podcast_shows p ON p.id=e.show_id
		WHERE t.status='ready' AND t.review_scope!='complete'
		  AND ($1='' OR e.show_id=$1) AND EXISTS(SELECT FROM podcast_library_shows p JOIN podcast_library_members g USING(library_id) WHERE p.show_id=e.show_id AND g.user_id=$2 AND g.role IN ('editor','manager') AND g.displayed)`, podcastID, u.ID).Scan(&total)
	if err != nil {
		return nil, err
	}
	rows, err := s.db.Query(ctx, `SELECT t.episode_id, t.transcript_version, t.segment_count, CASE WHEN t.review_scope='unreviewed' THEN 'none' ELSE t.review_scope END,
			t.updated_at, e.show_id, p.title, COALESCE(e.metadata->>'title','')
		FROM podcast_episode_transcripts t
		JOIN podcast_episodes e ON e.id=t.episode_id
		JOIN podcast_shows p ON p.id=e.show_id
		WHERE t.status='ready' AND t.review_scope!='complete'
		  AND ($1='' OR e.show_id=$1) AND EXISTS(SELECT FROM podcast_library_shows p JOIN podcast_library_members g USING(library_id) WHERE p.show_id=e.show_id AND g.user_id=$4 AND g.role IN ('editor','manager') AND g.displayed)
		ORDER BY t.updated_at DESC, t.episode_id
		LIMIT $2 OFFSET $3`, podcastID, args.Limit, args.Offset, u.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var epID, reviewScope, showID, pTitle, eTitle string
		var version, segCount int
		var updatedAt time.Time
		if err := rows.Scan(&epID, &version, &segCount, &reviewScope, &updatedAt, &showID, &pTitle, &eTitle); err != nil {
			return nil, err
		}
		pt, _ := truncateReviewText(pTitle, 200)
		et, _ := truncateReviewText(eTitle, 200)
		items = append(items, object{
			"episode_id":         epID,
			"transcript_version": version,
			"segment_count":      segCount,
			"review_scope":       reviewScope,
			"updated_at":         updatedAt.UTC().Format(time.RFC3339),
			"podcast_id":         showID,
			"podcast_title":      pt,
			"episode_title":      et,
		})
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return object{
		"items":    items,
		"total":    total,
		"limit":    args.Limit,
		"offset":   args.Offset,
		"has_more": args.Offset+len(items) < total,
	}, nil
}

func agentGetPodcastTranscript(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		EpisodeID         string `json:"episode_id"`
		TranscriptVersion *int   `json:"transcript_version"`
		Limit             int    `json:"limit"`
		Offset            int    `json:"offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if strings.TrimSpace(args.EpisodeID) == "" || len(args.EpisodeID) > 128 {
		return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
	}
	if args.Limit == 0 {
		args.Limit = 30
	}
	if args.Limit < 1 || args.Limit > 100 || args.Offset < 0 || args.Offset > 1000000 {
		return nil, failure(http.StatusUnprocessableEntity, "agent_invalid_input")
	}
	var epID, showID, reviewScope, pTitle string
	var version int
	var segs []object
	var aliases map[string]string
	var eTitle, pDesc, eDesc string
	err := s.db.QueryRow(r.Context(), `SELECT t.episode_id,e.show_id,t.transcript_version,CASE WHEN t.review_scope='unreviewed' THEN 'none' ELSE t.review_scope END,
			coalesce(nullif(nullif(t.polished_segments_json,'null'),'[]'),t.raw_segments_json),t.speaker_map_json,
			p.title,coalesce(e.metadata->>'title',''),coalesce(p.metadata->>'description',''),coalesce(e.metadata->>'description','')
		FROM podcast_episode_transcripts t
		JOIN podcast_episodes e ON e.id=t.episode_id
		JOIN podcast_shows p ON p.id=e.show_id
		WHERE t.episode_id=$1 AND t.status='ready' AND EXISTS(SELECT FROM podcast_displayed_access a WHERE a.show_id=e.show_id AND a.user_id=$2)`, args.EpisodeID, u.ID).
		Scan(&epID, &showID, &version, &reviewScope, &segs, &aliases, &pTitle, &eTitle, &pDesc, &eDesc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(http.StatusNotFound, "podcast_transcript_not_found")
	}
	if err != nil {
		return nil, err
	}
	if args.TranscriptVersion != nil && *args.TranscriptVersion != version {
		return nil, failure(http.StatusConflict, "podcast_transcript_conflict")
	}
	total := len(segs)
	items := make([]object, 0, 100)
	for idx := args.Offset; idx < min(total, args.Offset+args.Limit); idx++ {
		items = append(items, podcastReviewSegment(idx, segs[idx], aliases))
	}
	pt, ptTrunc := truncateReviewText(pTitle, 200)
	et, etTrunc := truncateReviewText(eTitle, 200)
	pd, pdTrunc := truncateReviewText(pDesc, 2000)
	ed, edTrunc := truncateReviewText(eDesc, 4000)
	return object{
		"episode_id":                    epID,
		"podcast_id":                    showID,
		"transcript_version":            version,
		"review_scope":                  reviewScope,
		"podcast_title":                 pt,
		"podcast_title_truncated":       ptTrunc,
		"episode_title":                 et,
		"episode_title_truncated":       etTrunc,
		"podcast_description":           pd,
		"podcast_description_truncated": pdTrunc,
		"episode_description":           ed,
		"episode_description_truncated": edTrunc,
		"items":                         items,
		"total":                         total,
		"limit":                         args.Limit,
		"offset":                        args.Offset,
		"has_more":                      args.Offset+len(items) < total,
	}, nil
}

type bookTranscriptPage struct {
	AllowSpoilers     bool   `json:"allow_spoilers"`
	BookID            string `json:"book_id"`
	TranscriptChapter *int   `json:"transcript_chapter"`
	JobID             string `json:"job_id"`
	TranscriptVersion *int   `json:"transcript_version"`
	TranscriptOffset  int    `json:"transcript_offset"`
	ReferenceBookID   string `json:"reference_book_id"`
	ReferenceRevision string `json:"reference_revision"`
	ReferenceSpine    *int   `json:"reference_spine"`
	ReferenceOffset   int    `json:"reference_offset"`
}

func agentGetBookTranscriptForReview(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args bookTranscriptPage
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if err := s.agentRequireScope(r, u, "library:read"); err != nil {
		return nil, err
	}
	return args.read(s, r, u)
}

func (args bookTranscriptPage) read(s *server, r *http.Request, u user) (any, error) {
	if strings.TrimSpace(args.BookID) == "" || len(args.BookID) > 128 || args.TranscriptChapter == nil || *args.TranscriptChapter < 0 ||
		args.TranscriptOffset < 0 || args.TranscriptOffset > 1000000 || args.ReferenceOffset < 0 || args.TranscriptVersion != nil && *args.TranscriptVersion < 1 ||
		args.ReferenceOffset > 0 && args.ReferenceSpine == nil || args.ReferenceSpine != nil && (args.ReferenceBookID == "" || *args.ReferenceSpine < 0 || args.ReferenceRevision == "") ||
		(args.TranscriptOffset > 0 || args.ReferenceSpine != nil) && (args.TranscriptVersion == nil || args.JobID == "") {
		return nil, failure(422, "agent_invalid_input")
	}
	book, err := s.agentReadableBook(r.Context(), u, args.BookID)
	if err != nil {
		return nil, err
	}
	bound, boundary := book.boundary(true, args.AllowSpoilers)
	if boundary != nil && *args.TranscriptChapter > bound {
		out := page([]object{}, 0, 30, args.TranscriptOffset)
		out["book_id"], out["has_more"] = args.BookID, false
		protectBookPage(out, boundary)
		return out, nil
	}
	state, err := loadBookTranscript(r.Context(), s.db, u, args.BookID, *args.TranscriptChapter, false)
	if err != nil {
		return nil, err
	}
	if args.JobID != "" && args.JobID != state.Job || args.TranscriptVersion != nil && *args.TranscriptVersion != state.Version {
		return nil, failure(409, "book_transcript_conflict")
	}
	total := len(state.Segments)
	start := min(total, args.TranscriptOffset)
	end := min(start+30, total)
	items := make([]object, 0, 30)
	for i := start; i < end; i++ {
		items = append(items, bookTranscriptExcerpt(i, state.Segments[i]))
	}
	resp := object{"book_id": args.BookID, "chapter_index": *args.TranscriptChapter, "job_id": state.Job, "transcript_version": state.Version,
		"total": total, "offset": args.TranscriptOffset, "items": items, "has_more": end < total}
	protectBookPage(resp, boundary)
	if args.ReferenceBookID != "" {
		reference, err := s.agentReadableBook(r.Context(), u, args.ReferenceBookID)
		if err != nil {
			return nil, err
		}
		bound, boundary := reference.boundary(false, args.AllowSpoilers)
		refChapters, revision, err := loadBookReference(r.Context(), s.db, u, args.ReferenceBookID, args.ReferenceRevision)
		if err != nil {
			return nil, err
		}
		refObj := object{
			"reference_book_id":  args.ReferenceBookID,
			"reference_revision": revision,
			"spine_count":        len(refChapters),
		}
		if boundary != nil {
			protectBookPage(refObj, boundary)
			resp["reference"] = refObj
			if bound < 0 || args.ReferenceSpine != nil && *args.ReferenceSpine > bound {
				return resp, nil
			}
			refChapters = refChapters[:min(len(refChapters), bound+1)]
		}
		if args.ReferenceSpine == nil {
			alignChapters := make([]refChapter, 0, len(refChapters))
			for i, ch := range refChapters {
				rc := refChapter{Spine: i, Blocks: make([]refBlock, 0, len(ch.Blocks))}
				for _, blk := range ch.Blocks {
					rc.Blocks = append(rc.Blocks, refBlock{BlockIndex: blk.BlockIndex, Text: blk.Text})
				}
				alignChapters = append(alignChapters, rc)
			}
			segments := make([]transcriptSegment, len(state.Segments))
			for i, line := range state.Segments {
				segments[i].Text, _ = line["text"].(string)
				segments[i].Start, _ = line["start"].(float64)
				segments[i].End, _ = line["end"].(float64)
			}
			matched := locateTranscriptReference(segments, alignChapters)
			refObj["status"] = matched.Status
			refObj["sampled"] = matched.Sampled
			refObj["hits"] = matched.Hits
			refObj["range"] = matched.Range
			refObj["anchors"] = matched.Anchors
		} else {
			sp := *args.ReferenceSpine
			if sp < 0 || sp >= len(refChapters) {
				return nil, failure(http.StatusNotFound, "book_chapter_not_found")
			}
			var sb strings.Builder
			for i, blk := range refChapters[sp].Blocks {
				if i > 0 {
					sb.WriteByte('\n')
				}
				sb.WriteString(blk.Text)
			}
			runes := []rune(sb.String())
			if args.ReferenceOffset > len(runes) {
				return nil, failure(http.StatusUnprocessableEntity, "reader_invalid_position")
			}
			endOff := args.ReferenceOffset + 3000
			if endOff > len(runes) {
				endOff = len(runes)
			}
			var nextOffset any
			if endOff < len(runes) {
				nextOffset = endOff
			}
			refObj["spine"] = sp
			refObj["offset"] = args.ReferenceOffset
			refObj["text"] = string(runes[args.ReferenceOffset:endOff])
			refObj["total"] = len(runes)
			refObj["next_offset"] = nextOffset
		}
		resp["reference"] = refObj
	}
	return resp, nil
}

package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func (s *server) bookAudioTranscriptAvailable(r *http.Request, libID string) bool {
	var ok bool
	_ = s.db.QueryRow(r.Context(), `SELECT EXISTS(
		SELECT 1 FROM worker_book_libraries g
		JOIN transcription_workers w ON w.id=g.worker_id
		JOIN users actor ON actor.id=w.owner_user_id WHERE actor.enabled AND actor.profile='owner' AND w.protocol_version=1 AND g.library_id=$1 AND w.revoked_at IS NULL
		  AND EXISTS (
			SELECT 1 FROM jsonb_array_elements_text(COALESCE(w.capabilities_json->'job_types','[]'::jsonb)) jt
			WHERE jt='audiobook'
		  )
	)`, libID).Scan(&ok)
	return ok
}

func (s *server) transcribeBookAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "edit"); err != nil {
		return err
	}
	bookID := r.PathValue("book")
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1 AND trashed_at IS NULL`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}
	if !s.bookAudioTranscriptAvailable(r, libID) {
		return failure(http.StatusConflict, "book_worker_unavailable")
	}
	var body struct {
		ContentMode string `json:"content_mode"`
		Force       bool   `json:"force"`
		Chapters    []int  `json:"chapters"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Chapters) == 0 || len(body.Chapters) > 500 {
		return failure(http.StatusUnprocessableEntity, "chapters_required")
	}
	if body.ContentMode == "" {
		body.ContentMode = "audiobook"
	}
	if body.ContentMode != "podcast" && body.ContentMode != "audiobook" && body.ContentMode != "pingshu" {
		return failure(http.StatusUnprocessableEntity, "invalid_content_mode")
	}

	files, err := s.bookAudioFiles(r, bookID)
	if err != nil {
		return err
	}
	audioChapters := bookAudioChapters(files)
	seen := map[int]bool{}
	unique := make([]int, 0, len(body.Chapters))
	for _, index := range body.Chapters {
		if index < 0 {
			return failure(422, "chapters_required")
		}
		if index >= len(audioChapters) || audioChapters[index].Hidden {
			return failure(404, "book_chapter_not_found")
		}
		if !seen[index] {
			seen[index] = true
			unique = append(unique, index)
		}
	}
	ctx := r.Context()
	var backfill []*bookAudioFile
	for _, chIdx := range unique {
		chapter := audioChapters[chIdx]
		f := &files[chapter.FileIndex]
		// Existing Go libraries can predate per-file content hashes.
		if f.SHA == "" {
			var audio *os.File
			var closeAudio func()
			if strings.HasPrefix(f.Path, "gdrive/") {
				audio, closeAudio, err = s.openDriveBookInput(r, bookID, "audio", f.Index, "")
				if err != nil {
					return err
				}
			} else {
				root, release, err := s.bookStorageRoot(ctx, libID)
				if err != nil {
					return err
				}
				audio, err = root.Open(f.Path)
				release()
				if err != nil {
					return failure(409, "book_chapter_changed")
				}
				closeAudio = func() { _ = audio.Close() }
			}
			sha, info, err := musicRebindDigest(audio)
			closeAudio()
			if err != nil || info.Size() != f.Size {
				return failure(409, "book_chapter_changed")
			}
			f.SHA = sha
			backfill = append(backfill, f)
		}
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	for _, f := range backfill {
		if _, err = tx.Exec(ctx, "UPDATE book_audio_files SET source_sha256=$3 WHERE book_id=$1 AND file_index=$2", bookID, f.Index, f.SHA); err != nil {
			return err
		}
	}
	queued := 0
	for _, chIdx := range unique {
		chapter := audioChapters[chIdx]
		f := &files[chapter.FileIndex]
		snap := snapshotChapter(chapter, *f, body.ContentMode)
		tag, err := tx.Exec(ctx, `INSERT INTO compute_jobs(id,book_id,chapter_index,requested_by_user_id,job_type,audio_fetch_mode,extract_voiceprints,extra_options_json,created_at)
 SELECT $1,$2,$3,$4,'transcribe','nas_only',false,$5,clock_timestamp()
 WHERE $6 OR NOT EXISTS(SELECT 1 FROM compute_jobs WHERE book_id=$2 AND chapter_index=$3 AND status='completed' AND extra_options_json @> ($5::jsonb-'content_mode'))
 ON CONFLICT DO NOTHING`, newID("cj_"), bookID, chIdx, u.ID, snap, body.Force)
		if err != nil {
			return err
		}
		queued += int(tag.RowsAffected())
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if queued > 0 {
		s.workerQueue.notify()
	}
	writeJSON(w, http.StatusOK, object{
		"queued":  queued,
		"skipped": len(unique) - queued,
	})
	return nil
}

// Mirror bookAudioChapters for set-based searches. Number embedded chapters
// before filtering hidden parts so the index is the player's chapter index.
const bookChapterRows = `
 SELECT (row_number() OVER (ORDER BY f.file_index,part.n)-1)::int AS chapter_index,
   coalesce(part.doc->>'title',f.chapter_title) AS chapter_title,
   coalesce((part.doc->>'hidden')::boolean,f.hidden) AS hidden,
   jsonb_build_object('sha256',f.source_sha256,'start_file_ms',coalesce((part.doc->>'start_file_ms')::bigint,0),
     'end_file_ms',coalesce((part.doc->>'end_file_ms')::bigint,f.duration_ms)) AS signature
 FROM book_audio_files f LEFT JOIN LATERAL jsonb_array_elements(nullif(f.embedded_chapters,'null')) WITH ORDINALITY part(doc,n) ON true
 WHERE f.book_id=b.id`

// Correlate to the authorized book b, including its current audio and split points.
const bookTranscriptRows = `
 SELECT DISTINCT ON (c.chapter_index) c.chapter_index,c.chapter_title,j.id AS job_id,
   coalesce(nullif(nullif(j.result_json->'polished','null'),'[]'),j.result_json->'raw') AS segments
 FROM (` + bookChapterRows + `) c JOIN compute_jobs j ON j.book_id=b.id AND j.chapter_index=c.chapter_index
 WHERE NOT c.hidden AND j.job_type='transcribe' AND j.status='completed' AND j.extra_options_json @> c.signature
 ORDER BY c.chapter_index,j.created_at DESC,j.id`

func currentBookTranscripts(ctx context.Context, db mediaQuery, bookID string) ([]object, error) {
	rows, err := db.Query(ctx, `SELECT t.chapter_index,t.segments FROM books b CROSS JOIN LATERAL (`+bookTranscriptRows+`) t
 WHERE b.id=$1 ORDER BY t.chapter_index`, bookID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var matches []object
	for rows.Next() {
		var chapter int
		var segments []transcriptSegment
		if err := rows.Scan(&chapter, &segments); err != nil {
			return nil, err
		}
		for _, seg := range segments {
			matches = append(matches, object{"chapter_index": chapter, "start": seg.Start, "end": seg.End, "text": seg.Text})
		}
	}
	return matches, rows.Err()
}

func (s *server) searchBookTranscripts(w http.ResponseWriter, r *http.Request, u user) error {
	term := strings.TrimSpace(r.URL.Query().Get("q"))
	if term == "" || utf8.RuneCountInString(term) > 200 {
		return failure(http.StatusUnprocessableEntity, "invalid_query")
	}
	semantic, available, err := s.bookSearchVectors(r, u, "", "audio", term)
	if err != nil {
		return err
	}
	bookID := r.PathValue("book")
	var visible bool
	err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM books b JOIN book_libraries l ON l.id=b.library_id
		WHERE b.id=$3 AND `+visibleBook+`)`, u.ID, u.Profile, bookID).Scan(&visible)
	if err != nil {
		return err
	}
	if !visible {
		return failure(http.StatusNotFound, "book_not_found")
	}
	segments, err := currentBookTranscripts(r.Context(), s.db, bookID)
	if err != nil {
		return err
	}
	items := []object{}
	needle := strings.ToLower(term)
	for _, seg := range segments {
		if strings.Contains(strings.ToLower(seg["text"].(string)), needle) {
			seg["match_kind"] = "exact"
			items = append(items, seg)
			if len(items) == 50 {
				break
			}
		}
	}
	items = fuseBookMatches(items, semantic, func(hit object) string {
		return fmt.Sprint(hit["chapter_index"], ":", hit["start"])
	})
	writeJSON(w, http.StatusOK, object{"items": items[:min(len(items), 50)], "semantic_available": available})
	return nil
}

func (s *server) completedBookTranscriptSegments(r *http.Request, bookID string, chapter bookAudioChapter, file bookAudioFile) ([]transcriptSegment, error) {
	var resultRaw []byte
	err := s.db.QueryRow(r.Context(), `SELECT result_json FROM compute_jobs
		WHERE book_id=$1 AND chapter_index=$2 AND status='completed' AND extra_options_json @> ($3::jsonb-'content_mode')
		ORDER BY created_at DESC LIMIT 1`, bookID, chapter.Index, snapshotChapter(chapter, file, "")).Scan(&resultRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if len(resultRaw) == 0 {
		return nil, nil
	}
	var parsed struct {
		Polished []transcriptSegment `json:"polished"`
		Raw      []transcriptSegment `json:"raw"`
	}
	if json.Unmarshal(resultRaw, &parsed) != nil {
		return nil, nil
	}
	if len(parsed.Polished) > 0 {
		return parsed.Polished, nil
	}
	if len(parsed.Raw) > 0 {
		return parsed.Raw, nil
	}
	return nil, nil
}

func (s *server) getBookChapterTranscript(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	chapterIdx, err := strconv.Atoi(r.PathValue("chapter_index"))
	if err != nil || chapterIdx < 0 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1 AND trashed_at IS NULL`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}

	configured := s.bookAudioTranscriptAvailable(r, libID)
	var isRemote bool
	_ = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, libID).Scan(&isRemote)

	files, err := s.bookAudioFiles(r, bookID)
	if err != nil {
		return err
	}
	chapters := bookAudioChapters(files)
	if chapterIdx >= len(chapters) || chapters[chapterIdx].Hidden {
		return failure(404, "book_chapter_not_found")
	}
	ch := chapters[chapterIdx]
	snap := snapshotChapter(ch, files[ch.FileIndex], "")
	space, err := s.space(r.Context(), u, "book", libID)
	if err != nil {
		return err
	}
	resp := object{"can_transcribe": space.canEdit(), "configured": configured, "remote": isRemote, "job": nil, "segments": nil}
	var job, segments json.RawMessage
	var mode *string
	err = s.db.QueryRow(r.Context(), `SELECT to_jsonb(j)-'extra_options_json',j.extra_options_json->>'content_mode',
 (SELECT coalesce(nullif(result_json->'polished','null'::jsonb),result_json->'raw') FROM compute_jobs
 WHERE book_id=$1 AND chapter_index=$2 AND status='completed' AND extra_options_json @> ($3::jsonb-'content_mode') ORDER BY created_at DESC LIMIT 1)
 FROM (SELECT id,status,stage,progress_chunk,total_chunks,version,extra_options_json FROM compute_jobs
 WHERE book_id=$1 AND chapter_index=$2 ORDER BY created_at DESC LIMIT 1) j WHERE j.extra_options_json @> ($3::jsonb-'content_mode')`, bookID, chapterIdx, snap).Scan(&job, &mode, &segments)
	if err == nil {
		resp["job"], resp["segments"], resp["content_mode"] = job, segments, mode
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	writeJSON(w, 200, resp)
	return nil
}

func (s *server) getBookChapterTranscriptReference(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	chapterIdx, err := strconv.Atoi(r.PathValue("chapter_index"))
	if err != nil || chapterIdx < 0 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1 AND trashed_at IS NULL`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}

	q := r.URL.Query()
	refBookID := strings.TrimSpace(q.Get("reference_book_id"))
	var refSpine *int
	if raw := strings.TrimSpace(q.Get("reference_spine")); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 0 {
			return failure(http.StatusUnprocessableEntity, "invalid_reference_spine")
		}
		refSpine = &n
	}

	files, err := s.bookAudioFiles(r, bookID)
	if err != nil {
		return err
	}
	audioChapters := bookAudioChapters(files)
	if chapterIdx >= len(audioChapters) || audioChapters[chapterIdx].Hidden {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	current := audioChapters[chapterIdx]
	segments, err := s.completedBookTranscriptSegments(r, bookID, current, files[current.FileIndex])
	if err != nil {
		return err
	}
	if len(segments) == 0 {
		writeJSON(w, http.StatusOK, object{
			"status":            "no_transcript",
			"chapters":          []object{},
			"aligned_spine":     nil,
			"paragraph_anchors": []refParagraphAnchor{},
		})
		return nil
	}

	targetID := bookID
	explicitRef := refBookID != ""
	if explicitRef {
		targetID = refBookID
	}

	var refLibID, refTitle, refPath, refSHA string
	var refChapters []bookChapter
	err = s.db.QueryRow(r.Context(), `SELECT library_id, title, path, sha256, chapters FROM books WHERE id=$1 AND trashed_at IS NULL`, targetID).
		Scan(&refLibID, &refTitle, &refPath, &refSHA, &refChapters)
	if errors.Is(err, pgx.ErrNoRows) {
		if !explicitRef {
			writeJSON(w, http.StatusOK, object{
				"status":            "no_reference",
				"chapters":          []object{},
				"aligned_spine":     nil,
				"paragraph_anchors": []refParagraphAnchor{},
			})
			return nil
		}
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err != nil {
		return err
	}
	if err := s.allowedBookLibrary(r, u, refLibID); err != nil {
		return err
	}
	if refPath == "" || len(refChapters) == 0 {
		if !explicitRef {
			writeJSON(w, http.StatusOK, object{
				"status":            "no_reference",
				"chapters":          []object{},
				"aligned_spine":     nil,
				"paragraph_anchors": []refParagraphAnchor{},
			})
			return nil
		}
		return failure(http.StatusNotFound, "ebook_not_found")
	}

	revSum := sha256.Sum256([]byte(refSHA + ":" + refPath))
	revision := hex.EncodeToString(revSum[:])

	if strings.ToLower(filepath.Ext(refPath)) == ".pdf" {
		writeJSON(w, http.StatusOK, object{
			"reference_book_id":    targetID,
			"reference_book_title": refTitle,
			"reference_revision":   revision,
			"status":               "unsupported",
			"chapters":             []object{},
			"aligned_spine":        nil,
			"paragraph_anchors":    []refParagraphAnchor{},
		})
		return nil
	}

	chaptersMeta := make([]object, 0, len(refChapters))
	alignChapters := make([]refChapter, 0, len(refChapters))
	for i, ch := range refChapters {
		chaptersMeta = append(chaptersMeta, object{"spine_index": i, "title": ch.Title})
		rc := refChapter{Spine: i, Blocks: make([]refBlock, 0, len(ch.Blocks))}
		for _, blk := range ch.Blocks {
			rc.Blocks = append(rc.Blocks, refBlock{BlockIndex: blk.BlockIndex, Text: blk.Text})
		}
		alignChapters = append(alignChapters, rc)
	}

	matched := locateTranscriptReference(segments, alignChapters)
	var targetSpine any
	pAnchors := []refParagraphAnchor{}
	if refSpine != nil {
		if *refSpine >= 0 && *refSpine < len(alignChapters) {
			targetSpine = *refSpine
			pAnchors = alignChapterBlocks(segments, alignChapters[*refSpine].Blocks)
		}
	} else if matched.Range != nil {
		sp := matched.Range[0]
		if sp >= 0 && sp < len(alignChapters) {
			targetSpine = sp
			pAnchors = alignChapterBlocks(segments, alignChapters[sp].Blocks)
		}
	}

	writeJSON(w, http.StatusOK, object{
		"reference_book_id":    targetID,
		"reference_book_title": refTitle,
		"reference_revision":   revision,
		"chapters":             chaptersMeta,
		"aligned_spine":        targetSpine,
		"paragraph_anchors":    pAnchors,
		"status":               matched.Status,
		"sampled":              matched.Sampled,
		"hits":                 matched.Hits,
		"range":                matched.Range,
		"anchors":              matched.Anchors,
	})
	return nil
}

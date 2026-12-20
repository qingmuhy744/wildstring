package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) bookAudioTranscriptAvailable(r *http.Request, libID string) bool {
	var ok bool
	_ = s.db.QueryRow(r.Context(), `SELECT EXISTS(
		SELECT 1 FROM worker_book_libraries g
		JOIN transcription_workers w ON w.id=g.worker_id
		WHERE g.library_id=$1 AND w.revoked_at IS NULL
		  AND EXISTS (
			SELECT 1 FROM jsonb_array_elements_text(COALESCE(w.capabilities_json->'job_types','[]'::jsonb)) jt
			WHERE jt='audiobook'
		  )
	)`, libID).Scan(&ok)
	return ok
}

func (s *server) transcribeBookAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(http.StatusForbidden, "books_write_forbidden")
	}
	bookID := r.PathValue("book")
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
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
	chapterByIdx := map[int]bool{}
	for _, ch := range audioChapters {
		if !ch.Hidden {
			chapterByIdx[ch.Index] = true
		}
	}
	seen := map[int]bool{}
	unique := make([]int, 0, len(body.Chapters))
	for _, chIdx := range body.Chapters {
		if chIdx < 0 {
			return failure(http.StatusUnprocessableEntity, "chapters_required")
		}
		if !seen[chIdx] {
			seen[chIdx] = true
			unique = append(unique, chIdx)
		}
	}
	for _, chIdx := range unique {
		if !chapterByIdx[chIdx] {
			return failure(http.StatusNotFound, "book_chapter_not_found")
		}
	}

	ctx := r.Context()
	queued := 0
	for _, chIdx := range unique {
		if !body.Force {
			var status string
			err := s.db.QueryRow(ctx, `SELECT status FROM compute_jobs
				WHERE book_id=$1 AND chapter_index=$2 AND status IN ('queued','running','completed')
				ORDER BY created_at DESC LIMIT 1`, bookID, chIdx).Scan(&status)
			if err == nil {
				continue
			}
		}
		jobID := newID("cj_")
		extraBytes, _ := json.Marshal(object{"content_mode": body.ContentMode, "force": body.Force})
		tag, err := s.db.Exec(ctx, `INSERT INTO compute_jobs
			(id, book_id, chapter_index, requested_by_user_id, job_type, status, stage, audio_fetch_mode, extract_voiceprints, extra_options_json, created_at, updated_at)
			VALUES ($1,$2,$3,$4,'transcribe','queued','queued','nas_only',false,$5,now(),now())
			ON CONFLICT (book_id, chapter_index) WHERE book_id IS NOT NULL AND status IN ('queued','running') DO NOTHING`,
			jobID, bookID, chIdx, u.ID, extraBytes)
		if err != nil {
			return err
		}
		if tag.RowsAffected() > 0 {
			queued++
		}
	}
	writeJSON(w, http.StatusOK, object{
		"queued":  queued,
		"skipped": len(unique) - queued,
	})
	return nil
}

func (s *server) completedBookTranscriptSegments(r *http.Request, bookID string, chapterIdx int) ([]transcriptSegment, error) {
	var resultRaw []byte
	err := s.db.QueryRow(r.Context(), `SELECT result_json FROM compute_jobs
		WHERE book_id=$1 AND chapter_index=$2 AND status='completed'
		ORDER BY created_at DESC LIMIT 1`, bookID, chapterIdx).Scan(&resultRaw)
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
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
		return failure(http.StatusNotFound, "book_not_found")
	}
	if err := s.allowedBookLibrary(r, u, libID); err != nil {
		return err
	}

	configured := s.bookAudioTranscriptAvailable(r, libID)
	var isRemote bool
	_ = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, libID).Scan(&isRemote)

	var jobID, status, stage string
	var prog, total, version int
	var resultRaw, extraRaw []byte
	err = s.db.QueryRow(r.Context(), `SELECT id, status, stage, progress_chunk, total_chunks, version, result_json, extra_options_json
		FROM compute_jobs WHERE book_id=$1 AND chapter_index=$2 ORDER BY created_at DESC LIMIT 1`,
		bookID, chapterIdx).Scan(&jobID, &status, &stage, &prog, &total, &version, &resultRaw, &extraRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{
			"can_transcribe": u.Profile == "owner" || u.Profile == "librarian" || u.Profile == "editor",
			"configured":     configured && !isRemote,
			"remote":         isRemote,
			"job":            nil,
			"segments":       nil,
		})
		return nil
	}
	if err != nil {
		return err
	}

	var segments any
	if status == "completed" && len(resultRaw) > 0 {
		var res map[string]json.RawMessage
		if json.Unmarshal(resultRaw, &res) == nil {
			if p, ok := res["polished"]; ok && len(p) > 0 && string(p) != "null" {
				segments = p
			} else if raw, ok := res["raw"]; ok && len(raw) > 0 && string(raw) != "null" {
				segments = raw
			}
		}
	}
	resp := object{
		"can_transcribe": u.Profile == "owner" || u.Profile == "librarian" || u.Profile == "editor",
		"configured":     configured && !isRemote,
		"remote":         isRemote,
		"job": object{
			"id":             jobID,
			"status":         status,
			"stage":          stage,
			"progress_chunk": prog,
			"total_chunks":   total,
			"version":        version,
		},
		"segments": segments,
	}
	var extra struct {
		ContentMode string `json:"content_mode"`
	}
	if json.Unmarshal(extraRaw, &extra) == nil && extra.ContentMode != "" {
		resp["content_mode"] = extra.ContentMode
	}
	writeJSON(w, http.StatusOK, resp)
	return nil
}

func (s *server) getBookChapterTranscriptReference(w http.ResponseWriter, r *http.Request, u user) error {
	bookID := r.PathValue("book")
	chapterIdx, err := strconv.Atoi(r.PathValue("chapter_index"))
	if err != nil || chapterIdx < 0 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var libID string
	if err := s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, bookID).Scan(&libID); err != nil {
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
	chapterFound := false
	for _, ch := range audioChapters {
		if ch.Index == chapterIdx && !ch.Hidden {
			chapterFound = true
			break
		}
	}
	if !chapterFound {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}

	segments, err := s.completedBookTranscriptSegments(r, bookID, chapterIdx)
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
	err = s.db.QueryRow(r.Context(), `SELECT library_id, title, path, sha256, chapters FROM books WHERE id=$1`, targetID).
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

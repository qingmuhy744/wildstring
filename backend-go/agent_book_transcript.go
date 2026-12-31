package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const reviewKindBookTranscript = "book_transcript_review"

type bookTranscriptState struct {
	Job, Library, Title, ChapterTitle string
	Version                           int
	Polished                          bool
	Segments                          []object
}

// Match the current audio edition and chapter boundaries used for playback.
func loadBookTranscript(ctx context.Context, db mediaQuery, u user, book string, chapter int, lock bool) (bookTranscriptState, error) {
	return readBookTranscript(ctx, db, u, book, chapter, lock, visibleBook+" AND "+canEditBook)
}
func readBookTranscript(ctx context.Context, db mediaQuery, u user, book string, chapter int, lock bool, access string) (bookTranscriptState, error) {
	var state bookTranscriptState
	err := db.QueryRow(ctx, `SELECT b.library_id,b.title FROM books b JOIN book_libraries l ON b.library_id=l.id WHERE b.id=$3 AND `+access, u.ID, u.Profile, book).Scan(&state.Library, &state.Title)
	if errors.Is(err, pgx.ErrNoRows) {
		return state, failure(404, "book_not_found")
	}
	if err != nil {
		return state, err
	}
	files, err := readBookAudioFiles(ctx, db, book)
	if err != nil {
		return state, err
	}
	chapters := bookAudioChapters(files)
	if chapter < 0 || chapter >= len(chapters) || chapters[chapter].Hidden {
		return state, failure(404, "book_transcript_not_found")
	}
	ch := chapters[chapter]
	state.ChapterTitle = ch.Title
	query := `SELECT id,version,coalesce(result_json->'polished' NOT IN ('null','[]'),false),
 coalesce(nullif(nullif(result_json->'polished','null'),'[]'),result_json->'raw') FROM compute_jobs
 WHERE book_id=$1 AND chapter_index=$2 AND job_type='transcribe' AND status='completed' AND extra_options_json @> ($3::jsonb-'content_mode')
 ORDER BY created_at DESC LIMIT 1`
	if lock {
		query += " FOR UPDATE"
	}
	err = db.QueryRow(ctx, query, book, chapter, snapshotChapter(ch, files[ch.FileIndex], "")).Scan(&state.Job, &state.Version, &state.Polished, &state.Segments)
	if errors.Is(err, pgx.ErrNoRows) || err == nil && len(state.Segments) == 0 {
		return state, failure(404, "book_transcript_not_found")
	}
	return state, err
}

func loadBookReference(ctx context.Context, db queryable, u user, book, expected string) ([]bookChapter, string, error) {
	var chapters []bookChapter
	var path, sha string
	err := db.QueryRow(ctx, `SELECT b.path,b.sha256,b.chapters FROM books b JOIN book_libraries l ON b.library_id=l.id WHERE b.id=$3 AND `+visibleBook, u.ID, u.Profile, book).Scan(&path, &sha, &chapters)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, "", failure(404, "book_not_found")
	}
	if err != nil {
		return nil, "", err
	}
	if path == "" || len(chapters) == 0 || strings.EqualFold(filepath.Ext(path), ".pdf") {
		return nil, "", failure(404, "ebook_not_found")
	}
	revision := tokenHash(sha + ":" + path)
	if expected != "" && expected != revision {
		return nil, "", failure(409, "reader_edition_changed")
	}
	return chapters, revision, nil
}

func bookTranscriptExcerpt(index int, seg object) object {
	text, _ := seg["text"].(string)
	clipped, truncated := truncateReviewText(text, 2000)
	speaker, _ := seg["speaker"].(string)
	speaker, _ = truncateReviewText(speaker, 80)
	return object{"index": index, "start": seg["start"], "end": seg["end"], "speaker": speaker, "text": clipped, "text_truncated": truncated}
}

type bookTranscriptPatch struct {
	Index *int   `json:"index"`
	Text  string `json:"text"`
}
type bookTranscriptReview struct {
	Book      string                `json:"book_id"`
	Chapter   *int                  `json:"chapter_index"`
	Job       string                `json:"job_id"`
	Version   int                   `json:"transcript_version"`
	Reference string                `json:"reference_book_id,omitempty"`
	Revision  string                `json:"reference_revision,omitempty"`
	Patches   []bookTranscriptPatch `json:"patches"`
}

func (change bookTranscriptReview) check(ctx context.Context, tx pgx.Tx, u user, apply bool) (bookTranscriptState, object, error) {
	return change.validateTranscript(ctx, tx, u, apply, visibleBook+" AND "+canEditBook)
}
func (change bookTranscriptReview) validateTranscript(ctx context.Context, tx pgx.Tx, u user, apply bool, access string) (bookTranscriptState, object, error) {
	var state bookTranscriptState
	invalid := failure(422, "agent_invalid_input")
	if change.Book == "" || len(change.Book) > 128 || change.Job == "" || len(change.Job) > 128 || change.Chapter == nil || *change.Chapter < 0 || change.Version < 1 || len(change.Patches) == 0 || len(change.Patches) > 100 ||
		(change.Reference == "") != (change.Revision == "") || len(change.Reference) > 128 || len(change.Revision) > 128 {
		return state, nil, invalid
	}
	if change.Reference != "" {
		if _, _, err := loadBookReference(ctx, tx, u, change.Reference, change.Revision); err != nil {
			return state, nil, err
		}
	}
	state, err := readBookTranscript(ctx, tx, u, change.Book, *change.Chapter, apply, access)
	if err != nil {
		return state, nil, err
	}
	if state.Version != change.Version || state.Job != change.Job {
		return state, nil, failure(409, "book_transcript_conflict")
	}
	total := 0
	seen := map[int]bool{}
	previous := []object{}
	for _, patch := range change.Patches {
		if patch.Index == nil || *patch.Index < 0 || *patch.Index >= len(state.Segments) || seen[*patch.Index] {
			return state, nil, invalid
		}
		index := *patch.Index
		seen[index] = true
		old := bookTranscriptExcerpt(index, state.Segments[index])
		n := utf8.RuneCountInString(patch.Text)
		total += n
		if n > 2000 || total > 20000 || strings.TrimSpace(patch.Text) == "" || patch.Text == old["text"] || old["text_truncated"] == true {
			return state, nil, invalid
		}
		previous = append(previous, old)
	}
	return state, object{"library_id": state.Library, "book_title": state.Title, "chapter_title": state.ChapterTitle, "patches": previous}, nil
}

type bookReviewUndo struct {
	Kind    string                `json:"kind"`
	Job     string                `json:"job_id"`
	Library string                `json:"library_id"`
	Chapter int                   `json:"chapter_index"`
	Version int                   `json:"applied_version"`
	Patches []bookTranscriptPatch `json:"patches"`
}

func saveBookReview(ctx context.Context, tx pgx.Tx, job string, segments []object) error {
	_, err := tx.Exec(ctx, `UPDATE compute_jobs SET version=version+1,updated_at=now(),
 result_json=CASE WHEN nullif($2::jsonb,'null') IS NULL THEN result_json-'polished' ELSE jsonb_set(result_json,'{polished}',$2) END WHERE id=$1`, job, segments)
	return err
}

func (change bookTranscriptReview) apply(s *server, r *http.Request, tx pgx.Tx, u user) ([]byte, error) {
	if err := s.agentRequireScope(r, u, "books:review"); err != nil {
		return nil, err
	}
	if change.Reference != "" {
		if err := s.agentRequireScope(r, u, "books:text"); err != nil {
			return nil, err
		}
	}
	state, _, err := change.check(r.Context(), tx, u, true)
	if err != nil {
		return nil, err
	}
	undo := bookReviewUndo{Kind: reviewKindBookTranscript, Job: change.Job, Library: state.Library, Chapter: *change.Chapter, Version: state.Version + 1}
	for _, patch := range change.Patches {
		seg := state.Segments[*patch.Index]
		if state.Polished {
			text, _ := seg["text"].(string)
			undo.Patches = append(undo.Patches, bookTranscriptPatch{Index: patch.Index, Text: text})
		}
		seg["text"] = patch.Text
	}
	if err = saveBookReview(r.Context(), tx, change.Job, state.Segments); err != nil {
		return nil, err
	}
	return json.Marshal(undo)
}

func restoreBookReview(ctx context.Context, tx *eventTx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	if !agentRoleAllows(u, "books:review") {
		return failure(403, "permission_required")
	}
	var undo bookReviewUndo
	if err := json.Unmarshal(row.Raw, &undo); err != nil {
		return err
	}
	// A same-library pair or split can move the audio and job to a different book.
	var book string
	err := tx.QueryRow(ctx, `SELECT j.book_id FROM compute_jobs j JOIN books b ON b.id=j.book_id WHERE j.id=$1 AND b.library_id=$2`, undo.Job, undo.Library).Scan(&book)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_transcript_not_found")
	}
	if err != nil {
		return err
	}
	state, err := loadBookTranscript(ctx, tx, u, book, undo.Chapter, true)
	if err != nil {
		return err
	}
	key := "book_transcript:" + undo.Job
	logical := state.Version
	if previous, ok := alias[key]; ok && previous.physical == state.Version {
		logical = previous.logical
	}
	if state.Job != undo.Job || logical != undo.Version {
		return agentRevertConflict{ObjectID: undo.Job, Reason: "version_conflict", Expected: undo.Version, Current: &logical}
	}
	if len(undo.Patches) == 0 {
		state.Segments = nil
	}
	for _, patch := range undo.Patches {
		state.Segments[*patch.Index]["text"] = patch.Text
	}
	if err = saveBookReview(ctx, tx, undo.Job, state.Segments); err != nil {
		return err
	}
	alias[key] = agentRevertAlias{logical: undo.Version - 1, physical: state.Version + 1}
	return finishDraftRevert(ctx, tx, u, row, book)
}

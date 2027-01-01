package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type bookAudioPart struct {
	Title   string  `json:"title"`
	Start   int64   `json:"start_file_ms"`
	End     int64   `json:"end_file_ms"`
	Section *string `json:"section_title"`
	Hidden  bool    `json:"hidden"`
}
type bookAudioChapter struct {
	Index, FileIndex, PartIndex         int
	Title                               string
	Section                             *string
	Hidden                              bool
	StartFile, EndFile, Start, Duration int64
}

func bookAudioChapters(files []bookAudioFile) []bookAudioChapter {
	chapters := []bookAudioChapter{}
	for _, f := range files {
		if len(f.Parts) == 0 {
			chapters = append(chapters, bookAudioChapter{Index: len(chapters), FileIndex: f.Index, PartIndex: -1, Title: f.Title, Section: f.Section, Hidden: f.Hidden, StartFile: 0, EndFile: f.Duration, Start: f.Start, Duration: f.Duration})
			continue
		}
		for i, p := range f.Parts {
			chapters = append(chapters, bookAudioChapter{Index: len(chapters), FileIndex: f.Index, PartIndex: i, Title: p.Title, Section: p.Section, Hidden: p.Hidden, StartFile: p.Start, EndFile: p.End, Start: f.Start + p.Start, Duration: p.End - p.Start})
		}
	}
	return chapters
}

type bookAudioFile struct {
	Index                         int
	Path, Name, Codec, Title, SHA string
	Duration, Size, Start         int64
	Section                       *string
	Hidden                        bool
	Parts                         []bookAudioPart
}

type bookAudioQuery interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

func (s *server) bookAudioFiles(r *http.Request, id string) ([]bookAudioFile, error) {
	return readBookAudioFiles(r.Context(), s.db, id)
}
func readBookAudioFiles(ctx context.Context, db bookAudioQuery, id string) ([]bookAudioFile, error) {
	rows, err := db.Query(ctx, `SELECT file_index,managed_path,relative_name,codec,chapter_title,duration_ms,file_size,start_book_ms,section_title,hidden,embedded_chapters,source_sha256 FROM book_audio_files WHERE book_id=$1 ORDER BY file_index`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	files := []bookAudioFile{}
	for rows.Next() {
		var f bookAudioFile
		if err = rows.Scan(&f.Index, &f.Path, &f.Name, &f.Codec, &f.Title, &f.Duration, &f.Size, &f.Start, &f.Section, &f.Hidden, &f.Parts, &f.SHA); err != nil {
			return nil, err
		}
		if f.Index != len(files) {
			return nil, failure(409, "book_chapter_changed")
		}
		files = append(files, f)
	}
	return files, rows.Err()
}
func (s *server) enrichAudioBooks(ctx context.Context, u user, items []object) error {
	if len(items) == 0 {
		return nil
	}
	ids := make([]string, len(items))
	for i, item := range items {
		ids[i] = item["id"].(string)
	}
	// Return the account's progress only once, alongside the first file.
	rows, err := s.db.Query(ctx, `SELECT f.book_id,f.file_index,f.codec,f.chapter_title,f.duration_ms,
		f.start_book_ms,f.embedded_chapters,p.state
		FROM book_audio_files f LEFT JOIN book_listening_progress p
			ON p.book_id=f.book_id AND p.user_id=$2 AND f.file_index=0
		WHERE f.book_id=ANY($1) ORDER BY f.book_id,f.file_index`, ids, u.ID)
	if err != nil {
		return err
	}
	defer rows.Close()
	files := make(map[string][]bookAudioFile)
	progress := make(map[string]object)
	for rows.Next() {
		var id string
		var f bookAudioFile
		var state object
		if err = rows.Scan(&id, &f.Index, &f.Codec, &f.Title, &f.Duration, &f.Start, &f.Parts, &state); err != nil {
			return err
		}
		if f.Index != len(files[id]) {
			return failure(409, "book_chapter_changed")
		}
		files[id] = append(files[id], f)
		if state != nil {
			progress[id] = state
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for i, id := range ids {
		if len(files[id]) != 0 {
			applyBookAudio(items[i], files[id], progress[id])
		}
	}
	return nil
}

func applyBookAudio(item object, files []bookAudioFile, progress object) {
	last := files[len(files)-1]
	duration := last.Start + last.Duration
	codec := files[0].Codec
	for _, f := range files {
		if f.Codec != codec {
			codec = "mixed"
			break
		}
	}
	item["has_audiobook"] = true
	chapters := bookAudioChapters(files)
	item["audiobook_summary"] = object{"total_duration_ms": duration, "chapter_count": len(chapters), "codec_summary": codec}
	if progress == nil {
		return
	}
	index, _ := progress["chapter_index"].(float64)
	n := int(index)
	if n < 0 || n >= len(chapters) {
		return
	}
	pos, _ := progress["book_position_ms"].(float64)
	summary := object{"chapter_index": n, "chapter_title": chapters[n].Title, "chapter_position_ms": progress["chapter_position_ms"], "book_position_ms": pos, "total_duration_ms": duration, "overall_ratio": pos / float64(duration), "playback_rate": progress["playback_rate"], "completed": progress["completed"], "updated_at": progress["updated_at"]}
	item["listening_progress"] = summary
	completed, _ := progress["completed"].(bool)
	currentReading, _ := item["reading_progress"].(object)
	readingActive := currentReading != nil && currentReading["completed"] == false
	if !completed {
		item["progress_status"] = "in_progress"
		resume := "listening"
		if readingActive {
			readingTime, _ := currentReading["updated_at"].(float64)
			audioTime, _ := progress["updated_at"].(float64)
			if readingTime >= audioTime {
				resume = "reading"
			}
		}
		item["resume_kind"] = resume
	} else if !readingActive {
		item["progress_status"] = "finished"
		item["resume_kind"] = nil
	}
}

func (s *server) audioManifest(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, book.ID)
	if err != nil {
		return err
	}
	if len(files) == 0 {
		return failure(404, "audiobook_not_found")
	}
	chapters := []object{}
	tracks := []object{}
	for _, c := range bookAudioChapters(files) {
		chapters = append(chapters, object{"chapter_index": c.Index, "file_index": c.FileIndex, "title": c.Title, "duration_ms": c.Duration, "start_file_ms": c.StartFile, "end_file_ms": c.EndFile, "start_book_ms": c.Start, "section_title": c.Section, "hidden": c.Hidden})
	}
	for _, f := range files {
		tracks = append(tracks, object{"file_index": f.Index, "relative_name": f.Name, "duration_ms": f.Duration, "codec": f.Codec, "file_size": f.Size, "start_book_ms": f.Start})
	}
	last := files[len(files)-1]
	writeJSON(w, 200, object{"book_id": book.ID, "total_duration_ms": last.Start + last.Duration, "chapters": chapters, "files": tracks})
	return nil
}
func (s *server) audioStream(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	index, err := strconv.Atoi(r.PathValue("file"))
	if err != nil || index < 0 {
		return failure(404, "audio_not_found")
	}
	files, err := s.bookAudioFiles(r, book.ID)
	if err != nil {
		return err
	}
	if index >= len(files) {
		return failure(404, "audio_not_found")
	}
	audio := files[index]
	format := strings.TrimPrefix(strings.ToLower(filepath.Ext(audio.Path)), ".")
	if kind := mediaTypes[format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	} else if format == "m4b" {
		w.Header().Set("Content-Type", "audio/mp4")
	}
	if handled, err := s.streamDriveBook(w, r, book.ID, "audio", index, &audio); handled {
		return err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), book.LibraryID)
	if err != nil {
		return err
	}
	defer closeStorage()
	file, err := storage.Open(audio.Path)
	if err != nil {
		return failure(404, "audio_not_found")
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || info.Size() != audio.Size {
		return failure(409, "track_changed")
	}
	if r.URL.Query().Get("format") == "aac" {
		request := r.Clone(r.Context())
		q := request.URL.Query()
		if q.Get("bitrate_kbps") == "" {
			q.Set("bitrate_kbps", "192")
		}
		request.URL.RawQuery = q.Encode()
		metadata, _ := json.Marshal(object{"codec": audio.Codec})
		plan, err := playbackPlan(request, trackRecord{Format: format, Duration: audio.Duration, Metadata: metadata}, file)
		if err != nil {
			return err
		}
		if plan["mode"] == "transcode" {
			return transcodeStream(w, request, file, plan)
		}
	}
	if kind := mediaTypes[format]; kind.media != "" {
		w.Header().Set("Content-Type", kind.media)
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), file)
	return nil
}
func (s *server) listeningProgress(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, book.ID)
	if err != nil {
		return err
	}
	if len(files) == 0 {
		return failure(404, "audiobook_not_found")
	}
	var state object
	err = s.db.QueryRow(r.Context(), `SELECT state FROM book_listening_progress WHERE book_id=$1 AND user_id=$2`, book.ID, u.ID).Scan(&state)
	if errors.Is(err, pgx.ErrNoRows) {
		state = object{"book_id": book.ID, "version": 0, "sequence": 0, "completed": false, "chapter_index": 0, "chapter_position_ms": 0, "book_position_ms": 0, "playback_rate": 1}
	} else if err != nil {
		return err
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) saveListeningProgress(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	id := book.ID
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	if len(files) == 0 {
		return failure(404, "audiobook_not_found")
	}
	chapters := bookAudioChapters(files)
	var b struct {
		SessionID       string   `json:"session_id"`
		DeviceID        string   `json:"device_id"`
		BaseVersion     int      `json:"base_version"`
		Sequence        int      `json:"sequence"`
		Intent          string   `json:"intent"`
		Completed       bool     `json:"completed"`
		ChapterIndex    int      `json:"chapter_index"`
		ChapterPosition int64    `json:"chapter_position_ms"`
		PlaybackRate    *float64 `json:"playback_rate"`
	}
	if err = readJSON(w, r, &b); err != nil {
		return err
	}
	rate := 1.0
	if b.PlaybackRate != nil {
		rate = *b.PlaybackRate
	}
	if len(b.SessionID) < 16 || len(b.SessionID) > 128 || len(b.DeviceID) < 1 || len(b.DeviceID) > 128 || b.BaseVersion < 0 || b.Sequence < 1 || (b.Intent != "" && b.Intent != "resume" && b.Intent != "restart") || b.ChapterIndex < 0 || b.ChapterIndex >= len(chapters) || b.ChapterPosition < 0 || rate < 0.75 || rate > 2.5 {
		return failure(422, "invalid_request")
	}
	chapter := chapters[b.ChapterIndex]
	position := min(b.ChapterPosition, chapter.Duration)
	absolute := chapter.Start + position
	last := files[len(files)-1]
	duration := last.Start + last.Duration
	tail := min(int64(120000), max(int64(2000), duration/20))
	atEnd := duration-absolute <= tail
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `SELECT id FROM books WHERE id=$1 FOR UPDATE`, id); err != nil {
		return err
	}
	var old object
	var version, sequence int
	var session, device string
	err = tx.QueryRow(r.Context(), `SELECT state,version,sequence,session_id,device_id FROM book_listening_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID).Scan(&old, &version, &sequence, &session, &device)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	same := session == b.SessionID && device == b.DeviceID
	if same && b.Sequence <= sequence {
		writeJSON(w, 200, old)
		return nil
	}
	if !same && b.BaseVersion != version {
		if old == nil {
			old = object{"book_id": id, "version": 0, "sequence": 0, "completed": false, "chapter_index": 0, "chapter_position_ms": 0, "book_position_ms": 0, "playback_rate": 1}
		}
		writeJSON(w, 409, object{"detail": object{"code": "book_progress_conflict", "current": old}})
		return nil
	}
	completed := b.Completed && atEnd
	if v, ok := old["completed"].(bool); ok && v && (same || b.Intent != "restart") {
		completed = true
	}
	state := object{"book_id": id, "chapter_index": b.ChapterIndex, "chapter_position_ms": position, "book_position_ms": absolute, "playback_rate": rate, "completed": completed, "version": version + 1, "session_id": b.SessionID, "device_id": b.DeviceID, "sequence": b.Sequence, "updated_at": float64(time.Now().UnixMilli()) / 1000}
	_, err = tx.Exec(r.Context(), `INSERT INTO book_listening_progress(book_id,user_id,state,version,session_id,device_id,sequence) VALUES($1,$2,$3,$4,$5,$6,$7) ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,session_id=excluded.session_id,device_id=excluded.device_id,sequence=excluded.sequence`, id, u.ID, state, version+1, b.SessionID, b.DeviceID, b.Sequence)
	if err != nil {
		return err
	}
	file := files[chapter.FileIndex]
	if _, err = tx.Exec(r.Context(), `INSERT INTO book_listening_history(book_id,user_id,sha256,relative_name,start_file_ms,end_file_ms,position_ms,completed)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(book_id,user_id,sha256,relative_name,start_file_ms,end_file_ms)
 DO UPDATE SET position_ms=excluded.position_ms,completed=book_listening_history.completed OR excluded.completed`,
		id, u.ID, file.SHA, file.Name, chapter.StartFile, chapter.EndFile, position, position == chapter.Duration && position > 0); err != nil {
		return err
	}
	event := r.Header.Get("X-Wildstring-Handoff")
	if completed || event == "pause" {
		event = ""
	}
	changed, err := recordLongPause(r.Context(), tx, u.ID, "audiobook", id, b.DeviceID, b.SessionID, int64(version+1), event, "")
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	if changed {
		s.getCastHub().publish(u.ID, "handoff.updated", object{"kind": "audiobook", "version": version + 1})
	}
	writeJSON(w, 200, state)
	return nil
}

func moveBookAudioState(ctx context.Context, tx pgx.Tx, from, to string) error {
	for _, query := range []string{
		`UPDATE book_audio_files SET book_id=$2 WHERE book_id=$1`,
		`UPDATE book_audio_groups SET book_id=$2 WHERE book_id=$1`,
		`UPDATE book_listening_progress SET book_id=$2,state=jsonb_set(state,'{book_id}',to_jsonb($2::text)) WHERE book_id=$1`,
		`UPDATE compute_jobs SET book_id=$2 WHERE book_id=$1`,
	} {
		if _, err := tx.Exec(ctx, query, from, to); err != nil {
			return err
		}
	}
	return nil
}

func moveBookReadingState(ctx context.Context, tx pgx.Tx, from, to, filename string) error {
	_, err := tx.Exec(ctx, `UPDATE book_reading_progress SET book_id=$2,state=jsonb_set(state,'{book_id}',to_jsonb($2::text)) WHERE book_id=$1`, from, to)
	if err != nil || bookPathFormat(filename) != "pdf" {
		return err
	}
	_, err = tx.Exec(ctx, `WITH ink AS (
		UPDATE book_pdf_ink SET book_id=$2 WHERE book_id=$1
	), notes AS (
		UPDATE book_pdf_ink_notes SET book_id=$2 WHERE book_id=$1
	)
	UPDATE book_pdf_stickies SET book_id=$2 WHERE book_id=$1`, from, to)
	return err
}

func (s *server) pairBooks(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "manage"); err != nil {
		return err
	}
	target, _, _, targetPath, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var body struct {
		OtherBookID string `json:"other_book_id"`
	}
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	if body.OtherBookID == target {
		return failure(409, "book_pair_invalid")
	}
	otherRequest := r.Clone(r.Context())
	otherRequest.SetPathValue("book", body.OtherBookID)
	other, _, _, otherPath, _, _, err := s.bookRecord(otherRequest, u)
	if err != nil {
		return err
	}
	var sameLibrary bool
	if err = s.db.QueryRow(r.Context(), `SELECT a.library_id=b.library_id FROM books a,books b WHERE a.id=$1 AND b.id=$2`, target, other).Scan(&sameLibrary); err != nil {
		return err
	}
	if !sameLibrary || (targetPath == "") == (otherPath == "") {
		return failure(409, "book_pair_invalid")
	}
	targetAudio, err := s.bookAudioFiles(r, target)
	if err != nil {
		return err
	}
	otherAudio, err := s.bookAudioFiles(r, other)
	if err != nil {
		return err
	}
	if (len(targetAudio) > 0) == (len(otherAudio) > 0) {
		return failure(409, "book_pair_invalid")
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if targetPath == "" {
		_, err = tx.Exec(r.Context(), `UPDATE books t SET path=o.path,sha256=o.sha256,reader_revision=o.reader_revision,chapters=o.chapters,total_chars=o.total_chars FROM books o WHERE t.id=$1 AND o.id=$2`, target, other)
		if err == nil {
			err = moveBookReadingState(r.Context(), tx, other, target, otherPath)
		}
	} else {
		_, err = tx.Exec(r.Context(), `UPDATE books t SET audio_order_custom=o.audio_order_custom FROM books o WHERE t.id=$1 AND o.id=$2`, target, other)
		if err == nil {
			err = moveBookAudioState(r.Context(), tx, other, target)
		}
	}
	if err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE book_ebook_assets SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
		return err
	}
	if targetPath == "" {
		if _, err = tx.Exec(r.Context(), `UPDATE book_tts_preferences p SET book_id=$1 WHERE book_id=$2 AND NOT EXISTS (SELECT 1 FROM book_tts_preferences t WHERE t.book_id=$1 AND t.user_id=p.user_id)`, target, other); err != nil {
			return err
		}
		if _, err = tx.Exec(r.Context(), `UPDATE book_paragraph_tts SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
			return err
		}
		if _, err = tx.Exec(r.Context(), `UPDATE book_paragraph_translations SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
			return err
		}
	}
	if _, err = tx.Exec(r.Context(), `UPDATE drive_book_items SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE drive_book_groups SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE book_ebook_sources SET book_id=$1 WHERE book_id=$2`, target, other); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE book_personal_items SET book_id=$1,state=jsonb_set(state,'{book_id}',to_jsonb($1::text)) WHERE book_id=$2`, target, other); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE books t SET cover_path=COALESCE(t.cover_path,o.cover_path),
        added_by=CASE WHEN t.added_by=o.added_by THEN t.added_by END,used_by_other=t.used_by_other OR o.used_by_other
        FROM books o WHERE t.id=$1 AND o.id=$2`, target, other); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `UPDATE books SET metadata_version=metadata_version+1 WHERE id=$1`, target); err != nil {
		return err
	}
	if err = moveReaderConversations(r.Context(), tx, other, target); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `DELETE FROM books WHERE id=$1`, other); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": target})
	return nil
}
func (s *server) splitBook(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "manage"); err != nil {
		return err
	}
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Carrier string `json:"carrier"`
	}
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Carrier != "ebook" && body.Carrier != "audiobook" {
		return failure(422, "invalid_request")
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	if filename == "" || len(files) == 0 {
		return failure(409, "book_split_invalid")
	}
	newID := importID("book-split", id, time.Now().UTC().Format(time.RFC3339Nano))
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,extra_metadata,metadata_version,cover_path,audio_order_custom,added_by,used_by_other) SELECT $2,library_id,title,authors,'','','[]',0,extra_metadata,1,cover_path,audio_order_custom,added_by,used_by_other FROM books WHERE id=$1`, id, newID); err != nil {
		return err
	}
	if body.Carrier == "ebook" {
		_, err = tx.Exec(r.Context(), `UPDATE books n SET path=o.path,sha256=o.sha256,reader_revision=o.reader_revision,chapters=o.chapters,total_chars=o.total_chars FROM books o WHERE n.id=$1 AND o.id=$2`, newID, id)
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE books SET path='',sha256='',chapters='[]',total_chars=0,metadata_version=metadata_version+1 WHERE id=$1`, id)
		}
		if err == nil {
			err = moveReaderConversations(r.Context(), tx, id, newID)
		}
		if err == nil {
			err = moveBookReadingState(r.Context(), tx, id, newID, filename)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_ebook_assets SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_tts_preferences SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_paragraph_tts SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_paragraph_translations SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE drive_book_items SET book_id=$2 WHERE book_id=$1 AND kind='ebook'`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_ebook_sources SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_personal_items SET book_id=$2,state=jsonb_set(state,'{book_id}',to_jsonb($2::text)) WHERE book_id=$1 AND (kind='annotations' OR (kind='bookmarks' AND state->>'kind'='ebook'))`, id, newID)
		}
	} else {
		err = moveBookAudioState(r.Context(), tx, id, newID)
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE drive_book_items SET book_id=$2 WHERE book_id=$1 AND kind='audio'`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE drive_book_groups SET book_id=$2 WHERE book_id=$1`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE book_personal_items SET book_id=$2,state=jsonb_set(state,'{book_id}',to_jsonb($2::text)) WHERE book_id=$1 AND kind='bookmarks' AND state->>'kind'='audio'`, id, newID)
		}
		if err == nil {
			_, err = tx.Exec(r.Context(), `UPDATE books SET metadata_version=metadata_version+1 WHERE id=$1`, id)
		}
	}
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 201, object{"id": newID, "original_id": id})
	return nil
}

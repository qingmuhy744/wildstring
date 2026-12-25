package main

import (
	"encoding/json"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
)

type audioChapterEdit struct {
	index      int
	title      *string
	section    *string
	hasSection bool
	hidden     *bool
}

func parseAudioChapterEdit(index int, values map[string]json.RawMessage) (audioChapterEdit, error) {
	edit := audioChapterEdit{index: index}
	if index < 0 || len(values) == 0 {
		return edit, failure(422, "invalid_request")
	}
	for key, raw := range values {
		switch key {
		case "title":
			var value string
			if json.Unmarshal(raw, &value) != nil {
				return edit, failure(422, "invalid_request")
			}
			value = strings.TrimSpace(value)
			if value == "" || len([]rune(value)) > 4096 {
				return edit, failure(422, "invalid_request")
			}
			edit.title = &value
		case "section_title":
			edit.hasSection = true
			if string(raw) != "null" {
				var value string
				if json.Unmarshal(raw, &value) != nil || len([]rune(value)) > 4096 {
					return edit, failure(422, "invalid_request")
				}
				value = strings.TrimSpace(value)
				if value != "" {
					edit.section = &value
				}
			}
		case "hidden":
			var value bool
			if string(raw) == "null" || json.Unmarshal(raw, &value) != nil {
				return edit, failure(422, "invalid_request")
			}
			edit.hidden = &value
		default:
			return edit, failure(422, "invalid_request")
		}
	}
	return edit, nil
}
func (s *server) applyAudioChapterEdits(r *http.Request, u user, edits []audioChapterEdit) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(403, "permission_denied")
	}
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	chapters := bookAudioChapters(files)
	seen := map[int]bool{}
	changed := map[int]bool{}
	for _, edit := range edits {
		if seen[edit.index] {
			return failure(422, "invalid_request")
		}
		seen[edit.index] = true
		if edit.index >= len(chapters) {
			return failure(404, "book_chapter_not_found")
		}
		chapter := chapters[edit.index]
		if chapter.PartIndex < 0 {
			result, e := tx.Exec(r.Context(), `UPDATE book_audio_files SET chapter_title=COALESCE($3,chapter_title),section_title=CASE WHEN $4 THEN $5 ELSE section_title END,hidden=COALESCE($6,hidden) WHERE book_id=$1 AND file_index=$2`, id, chapter.FileIndex, edit.title, edit.hasSection, edit.section, edit.hidden)
			if e != nil {
				return e
			}
			if result.RowsAffected() != 1 {
				return failure(404, "book_chapter_not_found")
			}
			continue
		}
		part := &files[chapter.FileIndex].Parts[chapter.PartIndex]
		if edit.title != nil {
			part.Title = *edit.title
		}
		if edit.hasSection {
			part.Section = edit.section
		}
		if edit.hidden != nil {
			part.Hidden = *edit.hidden
		}
		changed[chapter.FileIndex] = true
	}
	for index := range changed {
		if _, err = tx.Exec(r.Context(), `UPDATE book_audio_files SET embedded_chapters=$3 WHERE book_id=$1 AND file_index=$2`, id, index, files[index].Parts); err != nil {
			return err
		}
	}

	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.exportChangedBook(r, id)
	return nil
}
func (s *server) patchAudioChapter(w http.ResponseWriter, r *http.Request, u user) error {
	index, err := strconv.Atoi(r.PathValue("chapter"))
	if err != nil {
		return failure(422, "invalid_request")
	}
	var values map[string]json.RawMessage
	if err = readJSON(w, r, &values); err != nil {
		return err
	}
	edit, err := parseAudioChapterEdit(index, values)
	if err != nil {
		return err
	}
	if err = s.applyAudioChapterEdits(r, u, []audioChapterEdit{edit}); err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, r.PathValue("book"))
	if err != nil {
		return err
	}
	chapters := bookAudioChapters(files)
	f := chapters[index]
	writeJSON(w, 200, object{"chapter_index": index, "title": f.Title, "section_title": f.Section, "hidden": f.Hidden})
	return nil
}
func (s *server) patchAudioChapterBatch(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Items []map[string]json.RawMessage `json:"items"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Items) < 1 || len(body.Items) > 5000 {
		return failure(422, "invalid_request")
	}
	edits := make([]audioChapterEdit, 0, len(body.Items))
	for _, item := range body.Items {
		raw, ok := item["chapter_index"]
		if !ok {
			return failure(422, "invalid_request")
		}
		var index int
		if json.Unmarshal(raw, &index) != nil {
			return failure(422, "invalid_request")
		}
		delete(item, "chapter_index")
		edit, err := parseAudioChapterEdit(index, item)
		if err != nil {
			return err
		}
		edits = append(edits, edit)
	}
	if err := s.applyAudioChapterEdits(r, u, edits); err != nil {
		return err
	}
	return s.audioManifest(w, r, u)
}
func (s *server) resetAudioChapters(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	if len(files) == 0 {
		return failure(404, "audiobook_not_found")
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	old := make([]audioStored, len(files))
	plan := make([]audioStored, len(files))
	for i, file := range files {
		old[i] = audioStored{source: bookScanFile{name: strconv.Itoa(i)}, title: file.Title, section: file.Section, hidden: file.Hidden, duration: file.Duration, start: file.Start, parts: file.Parts}
		plan[i] = old[i]
		plan[i].parts = nil
		plan[i].title = strings.TrimSuffix(file.Name, filepath.Ext(file.Name))
		plan[i].section = nil
		plan[i].hidden = false
	}
	if err = remapBookAudio(r, tx, id, old, plan, map[string]bool{}); err != nil {
		return err
	}
	for _, file := range files {
		title := strings.TrimSuffix(file.Name, filepath.Ext(file.Name))
		if _, err = tx.Exec(r.Context(), `UPDATE book_audio_files SET chapter_title=$3,section_title=NULL,hidden=false,embedded_chapters='[]' WHERE book_id=$1 AND file_index=$2`, id, file.Index, title); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.exportChangedBook(r, id)
	return s.audioManifest(w, r, u)
}
func (s *server) reorderAudioFiles(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var remote bool
	if err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_items WHERE book_id=$1 AND kind='audio')`, id).Scan(&remote); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	var body struct {
		Indices []int `json:"file_indices"`
	}
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT source_key,source_size,source_mtime_ns,managed_path,relative_name,chapter_title,codec,duration_ms,file_size,start_book_ms,section_title,hidden,embedded_chapters,source_sha256 FROM book_audio_files WHERE book_id=$1 ORDER BY file_index`, id)
	if err != nil {
		return err
	}
	old := []audioStored{}
	for rows.Next() {
		var v audioStored
		if err = rows.Scan(&v.source.name, &v.source.size, &v.source.mtime, &v.path, &v.name, &v.title, &v.codec, &v.duration, &v.size, &v.start, &v.section, &v.hidden, &v.parts, &v.sha); err != nil {
			rows.Close()
			return err
		}
		old = append(old, v)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	if len(old) == 0 {
		return failure(404, "audiobook_not_found")
	}
	if len(body.Indices) != len(old) {
		return failure(422, "invalid_request")
	}
	seen := map[int]bool{}
	plan := make([]audioStored, 0, len(old))
	var start int64
	for _, index := range body.Indices {
		if index < 0 || index >= len(old) || seen[index] {
			return failure(422, "invalid_request")
		}
		seen[index] = true
		v := old[index]
		v.start = start
		start += v.duration
		plan = append(plan, v)
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `SELECT id FROM books WHERE id=$1 FOR UPDATE`, id); err != nil {
		return err
	}
	if err = remapBookAudio(r, tx, id, old, plan, map[string]bool{}); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `DELETE FROM book_audio_files WHERE book_id=$1`, id); err != nil {
		return err
	}
	for i, v := range plan {
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,section_title,hidden,embedded_chapters,source_sha256) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16)`, id, i, v.source.name, v.source.size, v.source.mtime, v.path, v.name, v.duration, v.codec, v.size, v.start, v.title, v.section, v.hidden, v.parts, v.sha); err != nil {
			return err
		}
	}
	if _, err = tx.Exec(r.Context(), `UPDATE books SET audio_order_custom=true WHERE id=$1`, id); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.exportChangedBook(r, id)
	return s.audioManifest(w, r, u)
}

package main

import (
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) updateBookLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	id := r.PathValue("library")
	var b struct {
		Name                 string   `json:"name"`
		SourceRoots          []string `json:"source_roots"`
		PausedSourceRoots    []string `json:"paused_source_roots"`
		ManagedRoot          *string  `json:"managed_root"`
		StorageMode          *string  `json:"storage_mode"`
		AutoPair             *bool    `json:"auto_pair"`
		ExternalMetadataMode *string  `json:"external_metadata_mode"`
		IgnorePatterns       []string `json:"ignore_patterns"`
		Version              int      `json:"version"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	b.Name = strings.TrimSpace(b.Name)
	if b.Name == "" || len([]rune(b.Name)) > 100 || b.Version < 1 {
		return failure(422, "invalid_request")
	}
	var currentRoot string
	if err := s.db.QueryRow(r.Context(), `SELECT managed_root FROM book_libraries WHERE id=$1`, id).Scan(&currentRoot); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "book_library_not_found")
		}
		return err
	}
	displayRoot := filepath.Join(s.media.Name(), "books", id)
	if currentRoot != "" {
		displayRoot = currentRoot
	}
	if b.ManagedRoot != nil && *b.ManagedRoot != "" && filepath.Clean(*b.ManagedRoot) != displayRoot {
		return failure(409, "library_migration_required")
	}

	if b.ExternalMetadataMode != nil && *b.ExternalMetadataMode != "sanitized" && *b.ExternalMetadataMode != "off" {
		return failure(422, "invalid_request")
	}
	var patterns []string
	if b.IgnorePatterns != nil {
		var err error
		patterns, err = canonicalBookPatterns(b.IgnorePatterns)
		if err != nil {
			return err
		}
	}
	existing, err := s.bookSources(r, id)
	if err != nil {
		return err
	}
	if b.SourceRoots == nil {
		for _, source := range existing {
			b.SourceRoots = append(b.SourceRoots, source.Root)
		}
	}
	sources, err := s.validateBookSources(r, b.SourceRoots, b.PausedSourceRoots, id)
	if err != nil {
		return err
	}
	byRoot := map[string]bookSource{}
	for _, v := range existing {
		byRoot[v.Root] = v
	}
	for i := range sources {
		if found, ok := byRoot[sources[i].Root]; ok {
			sources[i].ID = found.ID
			if b.PausedSourceRoots == nil {
				sources[i].Watch = found.Watch
			}
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	var mode, metadataMode string
	var auto bool
	var version int
	var currentPatterns []string
	if err = tx.QueryRow(r.Context(), `SELECT auto_pair,version,storage_mode,external_metadata_mode,ignore_patterns FROM book_libraries WHERE id=$1 FOR UPDATE`, id).Scan(&auto, &version, &mode, &metadataMode, &currentPatterns); err != nil {
		return err
	}
	if version != b.Version {
		return failure(409, "library_version_conflict")
	}
	if b.StorageMode != nil && *b.StorageMode != mode {
		return failure(409, "library_migration_required")
	}
	if mode == "hardlink" {
		storagePath := s.media.Name()
		if currentRoot != "" {
			storagePath = currentRoot
		}
		if err = preflightBookHardlink(storagePath, sources); err != nil {
			return err
		}
	}
	if b.ExternalMetadataMode != nil {
		metadataMode = *b.ExternalMetadataMode
	}
	if b.IgnorePatterns == nil {
		patterns = currentPatterns
	}
	if b.AutoPair != nil {
		auto = *b.AutoPair
	}
	if _, err = tx.Exec(r.Context(), `UPDATE book_libraries SET name=$2,auto_pair=$3,version=version+1,external_metadata_mode=$4,ignore_patterns=$5 WHERE id=$1`, id, b.Name, auto, metadataMode, patterns); err != nil {
		return err
	}
	ids := make([]string, 0, len(sources))
	for _, source := range sources {
		ids = append(ids, source.ID)
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_sources(id,library_id,root,watch_enabled) VALUES($1,$2,$3,$4) ON CONFLICT(id) DO UPDATE SET watch_enabled=excluded.watch_enabled`, source.ID, id, source.Root, source.Watch); err != nil {
			return err
		}
	}
	if _, err = tx.Exec(r.Context(), `DELETE FROM book_sources WHERE library_id=$1 AND NOT(id=ANY($2::text[]))`, id, ids); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	if err = s.ignoreMatchingBookPending(r.Context(), id, patterns); err != nil {
		return err
	}
	return s.writeBookLibrary(w, r, u, id, 200)
}
func (s *server) deleteBookLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	id := r.PathValue("library")
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), id)
	if err != nil {
		return err
	}
	defer closeStorage()
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, id).Scan(&remote); err != nil {
		return err
	}
	if remote {
		driveCacheMu.Lock()
		d := &driveService{s: s}
		err := d.trimCache(r, "books", id, 0)
		driveCacheMu.Unlock()
		if err != nil {
			return err
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	ttsFiles, err := collectAndDeleteBookTTS(r.Context(), tx, `book_id IN (SELECT id FROM books WHERE library_id=$1)`, id)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(r.Context(), `WITH removed AS (DELETE FROM book_libraries WHERE id=$1 RETURNING id) DELETE FROM media_submissions WHERE kind='book' AND library_id IN (SELECT id FROM removed)`, id); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.removeEbookTTSFiles(ttsFiles)
	if err := storage.RemoveAll("books/" + id); err != nil {
		return err
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) deleteBook(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "delete"); err != nil {
		return err
	}
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	var cover *string
	var library string
	var remote bool
	if err = s.db.QueryRow(r.Context(), `SELECT b.cover_path,b.library_id,d.library_id IS NOT NULL FROM books b LEFT JOIN drive_book_libraries d ON d.library_id=b.library_id WHERE b.id=$1`, id).Scan(&cover, &library, &remote); err != nil {
		return err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer closeStorage()
	if remote {
		if err = s.evictDriveBook(r, library, id, ""); err != nil {
			return err
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	ttsFiles, err := collectAndDeleteBookTTS(r.Context(), tx, `book_id=$1`, id)
	if err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `DELETE FROM books WHERE id=$1`, id); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.removeEbookTTSFiles(ttsFiles)
	if !remote {
		if filename != "" {
			if err = storage.Remove(filename); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
		for _, file := range files {
			if err = storage.Remove(file.Path); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		}
	}
	if cover != nil {
		s.removeUnusedBookCover(r, library, *cover)
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) clearBookProgress(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	kind := r.URL.Query().Get("kind")
	if kind != "" && kind != "reading" && kind != "listening" {
		return failure(422, "invalid_request")
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if kind != "listening" {
		if _, err = tx.Exec(r.Context(), `DELETE FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID); err != nil {
			return err
		}
	}
	if kind != "reading" {
		if _, err = tx.Exec(r.Context(), `DELETE FROM book_listening_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) completeBookProgress(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, filename, chapters, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `SELECT id FROM books WHERE id=$1 FOR UPDATE`, id); err != nil {
		return err
	}
	now := float64(time.Now().UnixMilli()) / 1000
	if filename != "" && len(chapters) > 0 {
		spine := lastReadableBookChapter(filename, chapters)
		chapter := chapters[spine]
		block, offset := 0, 0
		if len(chapter.Blocks) > 0 {
			block = len(chapter.Blocks) - 1
			offset = chapter.Blocks[block].CharLen
		}
		var version int
		err = tx.QueryRow(r.Context(), `SELECT version FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID).Scan(&version)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		state := object{"book_id": id, "spine_index": spine, "block_index": block, "char_offset": offset, "chapter_title": chapter.Title, "overall_ratio": 1, "reading_mode": "scroll", "completed": true, "version": version + 1, "session_id": "", "device_id": "", "sequence": 0, "updated_at": now}
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_reading_progress(book_id,user_id,state,version,session_id,device_id,sequence) VALUES($1,$2,$3,$4,'','',0) ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,session_id='',device_id='',sequence=0`, id, u.ID, state, version+1); err != nil {
			return err
		}
	}
	if len(files) > 0 {
		allChapters := bookAudioChapters(files)
		last := allChapters[len(allChapters)-1]
		var version int
		err = tx.QueryRow(r.Context(), `SELECT version FROM book_listening_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID).Scan(&version)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		state := object{"book_id": id, "chapter_index": last.Index, "chapter_position_ms": last.Duration, "book_position_ms": last.Start + last.Duration, "playback_rate": 1.0, "completed": true, "version": version + 1, "session_id": "", "device_id": "", "sequence": 0, "updated_at": now}
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_listening_progress(book_id,user_id,state,version,session_id,device_id,sequence) VALUES($1,$2,$3,$4,'','',0) ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,session_id='',device_id='',sequence=0`, id, u.ID, state, version+1); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) removeBookCarrier(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "delete"); err != nil {
		return err
	}
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	carrier := r.PathValue("carrier")
	if carrier != "ebook" && carrier != "audiobook" {
		return failure(422, "invalid_request")
	}
	files, err := s.bookAudioFiles(r, id)
	if err != nil {
		return err
	}
	if filename == "" || len(files) == 0 {
		return failure(409, "book_carrier_removal_invalid")
	}
	var library string
	var remote bool
	if err = s.db.QueryRow(r.Context(), `SELECT b.library_id,d.library_id IS NOT NULL FROM books b LEFT JOIN drive_book_libraries d ON d.library_id=b.library_id WHERE b.id=$1`, id).Scan(&library, &remote); err != nil {
		return err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer closeStorage()
	if remote {
		kind := carrier
		if carrier == "audiobook" {
			kind = "audio"
		}
		if err = s.evictDriveBook(r, library, id, kind); err != nil {
			return err
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `SELECT id FROM books WHERE id=$1 FOR UPDATE`, id); err != nil {
		return err
	}
	requeued := false
	var ttsFiles []ebookTTSFile
	if carrier == "ebook" {
		requeued, err = requeueBookText(r.Context(), tx, library, id)
		if err != nil {
			return err
		}
		ttsFiles, err = collectAndDeleteBookTTS(r.Context(), tx, `book_id=$1`, id)
		if err != nil {
			return err
		}
		for _, query := range []string{
			`DELETE FROM go_agent_conversations WHERE scope='book' AND book_id=$1`,
			`DELETE FROM book_ebook_assets WHERE book_id=$1`,
			`DELETE FROM book_ebook_sources WHERE book_id=$1`,
			`DELETE FROM book_tts_preferences WHERE book_id=$1`,
			`DELETE FROM book_paragraph_translations WHERE book_id=$1`,
			`DELETE FROM book_reading_progress WHERE book_id=$1`,
			`DELETE FROM book_pdf_ink_notes WHERE book_id=$1`,
			`DELETE FROM book_pdf_ink WHERE book_id=$1`,
			`DELETE FROM book_pdf_stickies WHERE book_id=$1`,
			`DELETE FROM book_personal_items WHERE book_id=$1 AND (kind='annotations' OR (kind='bookmarks' AND state->>'kind'='ebook'))`,
			`DELETE FROM drive_book_items WHERE book_id=$1 AND kind='ebook'`,
			`UPDATE books SET path='',sha256='',chapters='[]',total_chars=0,metadata_version=metadata_version+1 WHERE id=$1`,
		} {
			if _, err = tx.Exec(r.Context(), query, id); err != nil {
				return err
			}
		}
	} else {
		for _, query := range []string{`DELETE FROM book_audio_files WHERE book_id=$1`, `DELETE FROM book_audio_groups WHERE book_id=$1`, `DELETE FROM book_listening_progress WHERE book_id=$1`, `DELETE FROM book_personal_items WHERE book_id=$1 AND kind='bookmarks' AND state->>'kind'='audio'`, `DELETE FROM drive_book_items WHERE book_id=$1 AND kind='audio'`, `DELETE FROM drive_book_groups WHERE book_id=$1`, `UPDATE books SET metadata_version=metadata_version+1 WHERE id=$1`} {
			if _, err = tx.Exec(r.Context(), query, id); err != nil {
				return err
			}
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.removeEbookTTSFiles(ttsFiles)
	if !remote {
		if carrier == "ebook" {
			if err = storage.Remove(filename); err != nil && !errors.Is(err, fs.ErrNotExist) {
				return err
			}
		} else {
			for _, file := range files {
				if err = storage.Remove(file.Path); err != nil && !errors.Is(err, fs.ErrNotExist) {
					return err
				}
			}
		}
		s.exportChangedBook(r, id)
	}
	writeJSON(w, 200, object{"id": id, "removed_carrier": carrier, "requeued_skipped": requeued})
	return nil
}
func (s *server) rescanBook(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "manage"); err != nil {
		return err
	}
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var library string
	var remote bool
	if err = s.db.QueryRow(r.Context(), `SELECT b.library_id,EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=b.library_id) FROM books b WHERE b.id=$1`, id).Scan(&library, &remote); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	if filename != "" {
		if err = s.validateBookRepairSource(r, id); err != nil {
			return err
		}
	}
	var ebookSource, audioSource bool
	if err = s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM book_ebook_sources WHERE book_id=$1),EXISTS(SELECT 1 FROM book_audio_groups WHERE book_id=$1)`, id).Scan(&ebookSource, &audioSource); err != nil {
		return err
	}
	if !ebookSource && !audioSource {
		if filename == "" {
			return failure(409, "book_repair_source_changed")
		}
		storage, closeStorage, e := s.bookStorageRoot(r.Context(), library)
		if e != nil {
			return e
		}
		defer closeStorage()
		if e = s.repairBookContent(r, storage, filename, id); e != nil {
			return e
		}
		writeJSON(w, 200, object{"id": id})
		return nil
	}
	request := r.Clone(r.Context())
	query := request.URL.Query()
	query.Set("book_id", id)
	query.Set("repair", "true")
	request.URL.RawQuery = query.Encode()
	request.SetPathValue("library", library)
	response := httptest.NewRecorder()
	if err = s.scanBookLibrary(response, request, u); err != nil {
		return err
	}
	var result struct {
		Errors  int `json:"errors"`
		Scanned int `json:"scanned_files"`
	}
	if err = json.Unmarshal(response.Body.Bytes(), &result); err != nil {
		return err
	}
	if result.Errors > 0 {
		return failure(422, "book_scan_file_unavailable")
	}
	if !ebookSource && filename != "" {
		storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
		if err != nil {
			return err
		}
		defer closeStorage()
		if err = s.repairBookContent(r, storage, filename, id); err != nil {
			return err
		}
	}
	writeJSON(w, 200, object{"id": id})
	return nil
}

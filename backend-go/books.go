package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"image"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

type bookChapter struct {
	Title  string      `json:"title"`
	Level  int         `json:"level"`
	Blocks []bookBlock `json:"blocks"`
}
type bookBlock struct {
	BlockIndex int      `json:"block_index"`
	Tag        string   `json:"tag"`
	Runs       []object `json:"runs"`
	Text       string   `json:"text"`
	CharLen    int      `json:"char_len"`
	ImageKey   *string  `json:"image_key,omitempty"`
}

func (s *server) registerBooks(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/books/metadata/sources", s.protected(s.bookMetadataSources))
	mux.HandleFunc("PUT /api/v1/books/metadata/sources", s.protected(s.updateBookMetadataSources))
	mux.HandleFunc("GET /api/v1/books/{book}/metadata/search", s.protected(s.searchBookMetadata))
	mux.HandleFunc("GET /api/v1/book-libraries", s.protected(s.bookLibraries))
	mux.HandleFunc("POST /api/v1/book-libraries", s.protected(s.createBookLibrary))
	mux.HandleFunc("PUT /api/v1/book-libraries/{library}", s.protected(s.updateBookLibrary))
	mux.HandleFunc("DELETE /api/v1/book-libraries/{library}", s.protected(s.deleteBookLibrary))
	mux.HandleFunc("DELETE /api/v1/books/{book}", s.protected(s.deleteBook))
	mux.HandleFunc("DELETE /api/v1/books/{book}/carriers/{carrier}", s.protected(s.removeBookCarrier))
	mux.HandleFunc("POST /api/v1/books/batch", s.protected(s.batchBooks))
	mux.HandleFunc("POST /api/v1/books/{book}/rescan", s.protected(s.rescanBook))
	mux.HandleFunc("DELETE /api/v1/books/{book}/progress", s.protected(s.clearBookProgress))
	mux.HandleFunc("POST /api/v1/books/{book}/progress/complete", s.protected(s.completeBookProgress))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/scan", s.protected(s.scanBookLibrary))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/repair", s.protected(s.scanBookLibrary))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/export-sidecars", s.protected(s.exportBookSidecars))
	mux.HandleFunc("GET /api/v1/book-libraries/{library}/migrations", s.protected(s.bookMigrations))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/migrations", s.protected(s.submitBookMigration))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/migrations/{job}/retry", s.protected(s.retryBookMigration))
	mux.HandleFunc("GET /api/v1/book-libraries/{library}/skipped-files", s.protected(s.bookSkippedFiles))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/skipped-files/{item}/resolve", s.protected(s.resolveBookSkipped))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/skipped-files/batch-resolve", s.protected(s.batchResolveBookSkipped))
	mux.HandleFunc("GET /api/v1/book-libraries/{library}/scans", s.protected(s.bookScans))
	mux.HandleFunc("GET /api/v1/books/{book}/audiobook", s.protected(s.audioManifest))
	mux.HandleFunc("PATCH /api/v1/books/{book}/audiobook/chapters/{chapter}", s.protected(s.patchAudioChapter))
	mux.HandleFunc("PATCH /api/v1/books/{book}/audiobook/chapters/batch", s.protected(s.patchAudioChapterBatch))
	mux.HandleFunc("POST /api/v1/books/{book}/audiobook/chapters/reset-from-tracks", s.protected(s.resetAudioChapters))
	mux.HandleFunc("POST /api/v1/books/{book}/audiobook/files/reorder", s.protected(s.reorderAudioFiles))
	mux.HandleFunc("GET /api/v1/books/{book}/audiobook/files/{file}/stream", s.protected(s.audioStream))
	mux.HandleFunc("GET /api/v1/books/{book}/listening-progress", s.protected(s.listeningProgress))
	mux.HandleFunc("PUT /api/v1/books/{book}/listening-progress", s.protected(s.saveListeningProgress))
	mux.HandleFunc("POST /api/v1/books/{book}/pair", s.protected(s.pairBooks))

	mux.HandleFunc("GET /api/v1/book-libraries/{library}/access", s.protected(s.bookGrants))
	mux.HandleFunc("GET /api/v1/book-libraries/{library}/rules", s.protected(s.getBookRules))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/rules/preview", s.protected(s.previewBookRules))
	mux.HandleFunc("PUT /api/v1/book-libraries/{library}/rules", s.protected(s.saveBookRules))
	mux.HandleFunc("PUT /api/v1/book-libraries/{library}/access/{user}", s.protected(s.setBookGrant))
	mux.HandleFunc("GET /api/v1/books", s.protected(s.books))
	mux.HandleFunc("GET /api/v1/books/series", s.protected(s.bookSeries))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/audiobooks", s.protected(s.uploadDriveAudiobook))
	mux.HandleFunc("POST /api/v1/books/upload", s.protected(s.uploadBook))
	mux.HandleFunc("POST /api/v1/books/{book}/ebook", s.protected(s.uploadBook))
	mux.HandleFunc("POST /api/v1/books/{book}/split", s.protected(s.splitBook))
	mux.HandleFunc("GET /api/v1/books/{book}", s.protected(s.bookDetail))
	mux.HandleFunc("GET /api/v1/books/{book}/metadata", s.protected(s.getBookMetadata))
	mux.HandleFunc("PATCH /api/v1/books/{book}/metadata", s.protected(s.updateBookMetadata))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/manifest", s.protected(s.bookManifest))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/chapters/{spine}", s.protected(s.bookChapter))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/download", s.protected(s.bookDownload))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/search", s.protected(s.searchBookText))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/assets/{asset}", s.protected(s.bookEbookAsset))
	mux.HandleFunc("GET /api/v1/books/{book}/cover", s.protected(s.bookCover))
	mux.HandleFunc("POST /api/v1/books/{book}/cover", s.protected(s.uploadBookCover))
	mux.HandleFunc("GET /api/v1/books/{book}/reading-progress", s.protected(s.readingProgress))
	mux.HandleFunc("PUT /api/v1/books/{book}/reading-progress", s.protected(s.saveReadingProgress))
	for _, kind := range []string{"bookmarks", "annotations"} {
		k := kind
		mux.HandleFunc("GET /api/v1/books/{book}/"+k, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error { return s.bookItems(w, r, u, k) }))
		mux.HandleFunc("POST /api/v1/books/{book}/"+k, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error { return s.saveBookItem(w, r, u, k) }))
		mux.HandleFunc("PUT /api/v1/books/{book}/"+k+"/{item}", s.protected(func(w http.ResponseWriter, r *http.Request, u user) error { return s.saveBookItem(w, r, u, k) }))
		mux.HandleFunc("DELETE /api/v1/books/{book}/"+k+"/{item}", s.protected(func(w http.ResponseWriter, r *http.Request, u user) error { return s.deleteBookItem(w, r, u, k) }))
	}

}

const visibleBookLibrary = `(l.default_access='all' OR $2='owner' OR EXISTS (SELECT 1 FROM book_library_grants g WHERE g.library_id=l.id AND g.user_id=$1))`

func bookLibraryJSON(id, name, access string, auto bool, version int, owner bool, root string) object {
	o := object{"id": id, "name": name, "storage_mode": "copy", "storage_backend": "local", "default_access": access, "auto_pair": auto, "version": version, "external_metadata_mode": "sanitized", "ignore_patterns": []string{}}
	if owner {
		o["book_rules"] = object{}
		o["managed_root"] = filepath.Join(root, "books", id)
		o["sources"] = []any{}
		o["pending_skipped_count"] = 0
	}
	return o
}

// Only a named local copy library can accept a member's new ebook.
// Read access, attachments and metadata editing are separate capabilities.
const memberCanAddBook = `(l.storage_mode='copy'
    AND NOT EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=l.id)
    AND EXISTS(SELECT 1 FROM book_library_grants g WHERE g.library_id=l.id AND g.user_id=$1 AND g.can_add))`

func (s *server) bookLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT l.id,l.name,l.default_access,l.auto_pair,l.version,`+memberCanAddBook+` FROM book_libraries l WHERE `+visibleBookLibrary+` ORDER BY l.name,l.id`, u.ID, u.Profile)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, name, access string
		var auto, canAdd bool
		var version int
		if err = rows.Scan(&id, &name, &access, &auto, &version, &canAdd); err != nil {
			return err
		}
		item := bookLibraryJSON(id, name, access, auto, version, u.Profile == "owner", s.media.Name())
		item["can_add_ebook"] = canAdd
		if u.Profile == "librarian" {
			item["book_rules"] = object{}
			item["source_count"] = 0
			item["pending_skipped_count"] = 0
		}
		items = append(items, item)
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	rows.Close()
	for _, item := range items {
		var patterns []string
		var mode, metadataMode, managedRoot string
		var pending int
		if err = s.db.QueryRow(r.Context(), `SELECT ignore_patterns,storage_mode,external_metadata_mode,managed_root,(SELECT COUNT(*) FROM book_skipped_files WHERE library_id=$1 AND status='pending') FROM book_libraries WHERE id=$1`, item["id"]).Scan(&patterns, &mode, &metadataMode, &managedRoot, &pending); err != nil {
			return err
		}
		item["ignore_patterns"] = patterns
		item["storage_mode"] = mode
		item["external_metadata_mode"] = metadataMode
		if u.Profile == "owner" && managedRoot != "" {
			item["managed_root"] = managedRoot
		}
		if u.Profile == "owner" || u.Profile == "librarian" {
			item["pending_skipped_count"] = pending
		}
		if err := s.enrichDriveBookLibrary(r, u, item); err != nil {
			return err
		}
		item["can_manage_adders"] = u.Profile == "owner" && mode == "copy" && item["storage_backend"] != "gdrive"
	}
	if u.Profile == "owner" || u.Profile == "librarian" {
		for _, item := range items {
			sources, err := s.bookSources(r, item["id"].(string))
			if err != nil {
				return err
			}
			if u.Profile == "owner" {
				var rules object
				if err = s.db.QueryRow(r.Context(), `SELECT book_rules FROM book_libraries WHERE id=$1`, item["id"]).Scan(&rules); err != nil {
					return err
				}
				item["book_rules"] = rules
				item["sources"] = sources
			} else {
				var rules object
				if err = s.db.QueryRow(r.Context(), `SELECT book_rules FROM book_libraries WHERE id=$1`, item["id"]).Scan(&rules); err != nil {
					return err
				}
				item["book_rules"] = rules
				item["source_count"] = len(sources)
			}
		}
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) createBookLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	var b struct {
		Name                 string   `json:"name"`
		SourceRoots          []string `json:"source_roots"`
		PausedSourceRoots    []string `json:"paused_source_roots"`
		ManagedRoot          string   `json:"managed_root"`
		StorageMode          string   `json:"storage_mode"`
		DefaultAccess        string   `json:"default_access"`
		AutoPair             *bool    `json:"auto_pair"`
		ExternalMetadataMode string   `json:"external_metadata_mode"`
		IgnorePatterns       []string `json:"ignore_patterns"`
	}
	if err := readJSON(w, r, &b); err != nil {
		return err
	}
	b.Name = strings.TrimSpace(b.Name)
	if b.Name == "" || utf8.RuneCountInString(b.Name) > 100 {
		return failure(422, "invalid_library_name")
	}

	if b.StorageMode == "" {
		b.StorageMode = "copy"
	}
	if b.StorageMode != "copy" && b.StorageMode != "hardlink" {
		return failure(422, "invalid_request")
	}
	if b.ExternalMetadataMode == "" {
		b.ExternalMetadataMode = "sanitized"
	}
	if b.ExternalMetadataMode != "sanitized" && b.ExternalMetadataMode != "off" {
		return failure(422, "invalid_request")
	}
	patterns, err := canonicalBookPatterns(b.IgnorePatterns)
	if err != nil {
		return err
	}
	if b.DefaultAccess == "" {
		b.DefaultAccess = "restricted"
	}
	if b.DefaultAccess != "all" && b.DefaultAccess != "restricted" {
		return failure(422, "invalid_request")
	}
	sources, err := s.validateBookSources(r, b.SourceRoots, b.PausedSourceRoots, "")
	if err != nil {
		return err
	}
	managedRoot := ""
	if b.ManagedRoot != "" {
		managedRoot, err = s.validateBookDestination(r, b.ManagedRoot, sources, "")
		if err != nil {
			return err
		}
	}
	storagePath := s.media.Name()
	if managedRoot != "" {
		storagePath = managedRoot
	}
	if b.StorageMode == "hardlink" {
		if err = preflightBookHardlink(storagePath, sources); err != nil {
			return err
		}
	}
	auto := b.AutoPair == nil || *b.AutoPair
	id := importID(b.Name, time.Now().UTC().Format(time.RFC3339Nano))
	storage := s.media
	closeStorage := func() {}
	if managedRoot != "" {
		storage, err = os.OpenRoot(managedRoot)
		if err != nil {
			return err
		}
		closeStorage = func() { storage.Close() }
	}
	defer closeStorage()
	if err = storage.MkdirAll("books/"+id, 0700); err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `INSERT INTO book_libraries(id,name,default_access,auto_pair,storage_mode,external_metadata_mode,ignore_patterns,managed_root) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, b.Name, b.DefaultAccess, auto, b.StorageMode, b.ExternalMetadataMode, patterns, managedRoot); err != nil {
		return err
	}
	for _, source := range sources {
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_sources(id,library_id,root,watch_enabled) VALUES($1,$2,$3,$4)`, source.ID, id, source.Root, source.Watch); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	result := bookLibraryJSON(id, b.Name, b.DefaultAccess, auto, 1, true, s.media.Name())
	result["sources"] = sources
	if managedRoot != "" {
		result["managed_root"] = managedRoot
	}
	result["storage_mode"] = b.StorageMode
	result["external_metadata_mode"] = b.ExternalMetadataMode
	result["ignore_patterns"] = patterns
	writeJSON(w, 201, result)
	return nil
}
func (s *server) allowedBookLibrary(r *http.Request, u user, id string) error {
	var ok bool
	err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM book_libraries l WHERE l.id=$3 AND `+visibleBookLibrary+`)`, u.ID, u.Profile, id).Scan(&ok)
	if err != nil {
		return err
	}
	if !ok {
		return failure(404, "book_library_not_found")
	}
	return nil
}
func (s *server) bookRecord(r *http.Request, u user) (string, string, string, string, []bookChapter, int, error) {
	var id, title, sha, filename string
	var chapters []bookChapter
	var total int
	err := s.db.QueryRow(r.Context(), `SELECT b.id,b.title,b.sha256,b.path,b.chapters,b.total_chars FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBookLibrary, u.ID, u.Profile, r.PathValue("book")).Scan(&id, &title, &sha, &filename, &chapters, &total)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "book_not_found")
	}
	return id, title, sha, filename, chapters, total, err
}
func bookDocument(id, library, title, filename string, authors []string, chapters []bookChapter, total int, progress object) object {
	status := "unread"
	var summary any
	var resume any
	if progress != nil {
		completed, _ := progress["completed"].(bool)
		if completed {
			status = "finished"
		} else {
			status = "in_progress"
			resume = "reading"
		}
		summary = object{"spine_index": progress["spine_index"], "chapter_title": progress["chapter_title"], "overall_ratio": progress["overall_ratio"], "completed": completed, "updated_at": progress["updated_at"]}
	}
	chapterCount := 0
	for _, c := range chapters {
		if c.Level > 0 {
			chapterCount++
		}
	}
	if chapterCount == 0 {
		chapterCount = len(chapters)
	}
	item := object{"id": id, "library_id": library, "title": title, "subtitle": nil, "authors": authors, "narrators": []string{}, "series_name": nil, "series_index": nil, "description": nil, "metadata_version": 1, "has_cover": false, "has_ebook": true, "has_audiobook": false, "ebook_summary": object{"format": strings.TrimPrefix(filepath.Ext(filename), "."), "spine_count": len(chapters), "chapter_count": chapterCount, "total_chars": total}, "audiobook_summary": nil, "reading_progress": summary, "listening_progress": nil, "progress_status": status, "resume_kind": resume, "publisher": nil, "published_year": nil, "language": nil, "isbn10": nil, "isbn13": nil, "tags": []string{}, "locked_fields": []string{}, "overrides": object{}}
	if filename == "" {
		item["has_ebook"] = false
		item["ebook_summary"] = nil
	}
	return item
}
func (s *server) books(w http.ResponseWriter, r *http.Request, u user) error {
	q := r.URL.Query()
	library := q.Get("library_id")
	if library != "" {
		if err := s.allowedBookLibrary(r, u, library); err != nil {
			return err
		}
	}

	format := q.Get("format")
	if format != "" && format != "ebook" && format != "audio" && format != "audiobook" {
		return failure(422, "invalid_request")
	}
	status := q.Get("progress_status")
	if status != "" && status != "unread" && status != "in_progress" && status != "finished" {
		return failure(422, "invalid_request")
	}
	limit := 50
	offset := 0
	var err error
	if q.Has("limit") {
		limit, err = strconv.Atoi(q.Get("limit"))
		if err != nil || limit < 1 || limit > 100 {
			return failure(422, "invalid_request")
		}
	}
	if q.Has("offset") {
		offset, err = strconv.Atoi(q.Get("offset"))
		if err != nil || offset < 0 {
			return failure(422, "invalid_request")
		}
	}
	rows, err := s.db.Query(r.Context(), `SELECT b.id,b.library_id,b.title,b.path,b.authors,b.chapters,b.total_chars,p.state FROM books b JOIN book_libraries l ON l.id=b.library_id LEFT JOIN book_reading_progress p ON p.book_id=b.id AND p.user_id=$1 WHERE `+visibleBookLibrary+` AND ($3='' OR b.library_id=$3) AND ($4='' OR position(lower($4) in lower(b.title || ' ' || b.authors::text || ' ' || b.extra_metadata::text))>0) ORDER BY COALESCE((p.state->>'updated_at')::float,0) DESC,lower(b.title),b.id`, u.ID, u.Profile, library, strings.TrimSpace(q.Get("q")))
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, lib, title, filename string
		var authors []string
		var chapters []bookChapter
		var total int
		var progress object
		if err := rows.Scan(&id, &lib, &title, &filename, &authors, &chapters, &total, &progress); err != nil {
			return err
		}
		v := bookDocument(id, lib, title, filename, authors, chapters, total, progress)
		if err := s.enrichBookMetadata(r, id, v); err != nil {
			return err
		}
		if err := s.enrichAudioBook(r, u, id, v); err != nil {
			return err
		}
		if series := q.Get("series_name"); series != "" {
			name, _ := v["series_name"].(string)
			if normalize(name) != normalize(series) {
				continue
			}
		}
		if ((format == "audio" || format == "audiobook") && v["has_audiobook"] != true) || (format == "ebook" && v["has_ebook"] != true) || (status != "" && v["progress_status"] != status) {
			continue
		}
		items = append(items, v)
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	sortBookItems(items, q.Get("series_name") != "")
	if strings.HasSuffix(r.URL.Path, "/books/series") {
		items = groupBookSeries(items, true)
	} else if q.Get("group_by_series") == "true" && q.Get("series_name") == "" {
		items = groupBookSeries(items, false)
	}
	count := len(items)
	if offset > count {
		offset = count
	}
	end := offset + limit
	if end > count {
		end = count
	}
	page := items[offset:end]
	writeJSON(w, 200, object{"items": page, "total": count, "has_more": end < count})
	return nil
}
func (s *server) bookSeries(w http.ResponseWriter, r *http.Request, u user) error {
	return s.books(w, r, u)
}
func (s *server) bookDetail(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var lib, title, filename string
	var authors []string
	var chapters []bookChapter
	var total int
	var progress object
	err = s.db.QueryRow(r.Context(), `SELECT b.library_id,b.title,b.path,b.authors,b.chapters,b.total_chars,p.state FROM books b LEFT JOIN book_reading_progress p ON p.book_id=b.id AND p.user_id=$1 WHERE b.id=$2`, u.ID, id).Scan(&lib, &title, &filename, &authors, &chapters, &total, &progress)
	if err != nil {
		return err
	}
	item := bookDocument(id, lib, title, filename, authors, chapters, total, progress)
	if err := s.enrichBookMetadata(r, id, item); err != nil {
		return err
	}
	if err := s.enrichAudioBook(r, u, id, item); err != nil {
		return err
	}
	writeJSON(w, 200, item)
	return nil
}

// parseBookEPUBFull returns sanitized semantic blocks and normalized embedded images.
func parseBookEPUBFull(data []byte) (string, []string, []bookChapter, map[string][]byte, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	if len(zr.File) > 5000 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	files := map[string]*zip.File{}
	var unpacked uint64
	for _, f := range zr.File {
		n := path.Clean(f.Name)
		if strings.HasPrefix(n, "../") || strings.HasPrefix(n, "/") || (n != f.Name && !(f.FileInfo().IsDir() && n+"/" == f.Name)) {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		if f.FileInfo().IsDir() {
			continue
		}
		unpacked += f.UncompressedSize64
		if unpacked > 512<<20 {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		ext := strings.ToLower(path.Ext(n))
		switch ext {
		case ".mp3", ".m4a", ".m4b", ".wav", ".ogg", ".opus", ".flac", ".mp4", ".webm", ".aac":
			return "", nil, nil, nil, failure(422, "audio_upload_forbidden")
		}
		if _, exists := files[n]; exists {
			return "", nil, nil, nil, failure(422, "invalid_epub")
		}
		files[n] = f
	}
	read := func(name string) ([]byte, error) {
		f := files[name]
		if f == nil || f.UncompressedSize64 > 16<<20 {
			return nil, failure(422, "invalid_epub")
		}
		h, e := f.Open()
		if e != nil {
			return nil, failure(422, "invalid_epub")
		}
		defer h.Close()
		b, e := io.ReadAll(io.LimitReader(h, 16<<20+1))
		if e != nil || len(b) > 16<<20 {
			return nil, failure(422, "invalid_epub")
		}
		return b, nil
	}
	container, err := read("META-INF/container.xml")
	if err != nil {
		return "", nil, nil, nil, err
	}
	var c struct {
		Rootfiles []struct {
			FullPath string `xml:"full-path,attr"`
		} `xml:"rootfiles>rootfile"`
	}
	if xml.Unmarshal(container, &c) != nil || len(c.Rootfiles) == 0 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	opfPath := c.Rootfiles[0].FullPath
	opf, err := read(opfPath)
	if err != nil {
		return "", nil, nil, nil, err
	}
	var p struct {
		Metadata struct {
			Title    string   `xml:"title"`
			Creators []string `xml:"creator"`
		} `xml:"metadata"`
		Manifest []struct {
			ID        string `xml:"id,attr"`
			Href      string `xml:"href,attr"`
			MediaType string `xml:"media-type,attr"`
		} `xml:"manifest>item"`
		Spine []struct {
			IDRef string `xml:"idref,attr"`
		} `xml:"spine>itemref"`
	}
	if xml.Unmarshal(opf, &p) != nil || len(p.Spine) == 0 || len(p.Spine) > 1000 {
		return "", nil, nil, nil, failure(422, "invalid_epub")
	}
	entries := map[string]string{}
	for _, v := range p.Manifest {
		if strings.HasPrefix(v.MediaType, "audio/") || strings.HasPrefix(v.MediaType, "video/") {
			return "", nil, nil, nil, failure(422, "audio_upload_forbidden")
		}
		if v.MediaType == "application/xhtml+xml" || v.MediaType == "text/html" {
			reference, err := url.Parse(v.Href)
			if err != nil || reference.IsAbs() || reference.Host != "" {
				return "", nil, nil, nil, failure(422, "invalid_epub")
			}
			entries[v.ID] = path.Join(path.Dir(opfPath), reference.Path)
		}
	}
	chapters := []bookChapter{}
	assets := map[string][]byte{}
	assetKeys := map[string]string{}
	parsedDocs := map[string]bool{}
	totalBlocks := 0
	for _, ref := range p.Spine {
		docPath := entries[ref.IDRef]
		if docPath == "" || parsedDocs[docPath] {
			continue
		}
		parsedDocs[docPath] = true
		doc, err := read(docPath)
		if err != nil {
			return "", nil, nil, nil, err
		}
		resolver := func(raw string) (*string, error) {
			reference, e := url.Parse(raw)
			if e != nil || reference.IsAbs() || reference.Host != "" || reference.RawQuery != "" || strings.HasPrefix(reference.Path, "/") || strings.Contains(reference.Path, "\\") {
				return nil, nil
			}
			name := path.Clean(path.Join(path.Dir(docPath), reference.Path))
			if name == ".." || strings.HasPrefix(name, "../") {
				return nil, nil
			}
			if key, ok := assetKeys[name]; ok {
				return &key, nil
			}
			if files[name] == nil {
				return nil, nil
			}
			imageBytes, e := read(name)
			if e != nil || len(imageBytes) > 8<<20 {
				return nil, failure(422, "book_image_invalid")
			}
			cfg, kind, e := image.DecodeConfig(bytes.NewReader(imageBytes))
			if e != nil || cfg.Width < 1 || cfg.Height < 1 || int64(cfg.Width)*int64(cfg.Height) > 24_000_000 || (kind != "jpeg" && kind != "png" && kind != "webp") {
				return nil, failure(422, "book_image_invalid")
			}
			normalized, e := normalizeBookImage(imageBytes, 24_000_000)
			if e != nil {
				return nil, failure(422, "book_image_invalid")
			}
			key := fmt.Sprintf("%d.jpg", len(assets))
			assets[key] = normalized
			assetKeys[name] = key
			return &key, nil
		}
		chapter, err := parseBookXHTMLWithAssets(doc, resolver)
		if err != nil {
			return "", nil, nil, nil, err
		}
		totalBlocks += len(chapter.Blocks)
		if totalBlocks > maxBookBlocksPerChapter {
			return "", nil, nil, nil, failure(422, "epub_too_large")
		}
		if chapter.Title == "" {
			chapter.Title = fmt.Sprintf("第 %d 段", len(chapters)+1)
		}
		chapters = append(chapters, chapter)
	}
	authors := []string{}
	for _, a := range p.Metadata.Creators {
		if a = strings.TrimSpace(a); a != "" {
			authors = append(authors, a)
		}
	}
	return strings.TrimSpace(p.Metadata.Title), authors, chapters, assets, nil
}
func parseBookEPUB(data []byte) (string, []string, []bookChapter, error) {
	title, authors, chapters, _, err := parseBookEPUBFull(data)
	return title, authors, chapters, err
}
func (s *server) uploadBook(w http.ResponseWriter, r *http.Request, u user) error {
	attachID := r.PathValue("book")
	manager := u.Profile == "owner" || u.Profile == "librarian"
	if !manager && (attachID != "" || !strings.HasPrefix(r.Header.Get("Content-Type"), "multipart/form-data")) {
		return failure(403, "permission_denied")
	}
	r.Body = http.MaxBytesReader(w, r.Body, 256<<20)
	if err := r.ParseMultipartForm(8 << 20); err != nil {
		return failure(422, "invalid_request")
	}
	if r.MultipartForm != nil {
		defer r.MultipartForm.RemoveAll()
	}
	lib := strings.TrimSpace(r.PostFormValue("library_id"))
	if !manager {
		var allowed bool
		if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM book_libraries l WHERE l.id=$2 AND `+memberCanAddBook+`)`, u.ID, lib).Scan(&allowed); err != nil {
			return err
		}
		if !allowed {
			return failure(403, "permission_denied")
		}
	}
	f, header, err := r.FormFile("file")
	if err != nil {
		return failure(422, "invalid_request")
	}
	defer f.Close()
	extension := strings.ToLower(filepath.Ext(header.Filename))
	contentType, _, _ := mime.ParseMediaType(header.Header.Get("Content-Type"))
	if strings.HasPrefix(contentType, "audio/") || strings.HasPrefix(contentType, "video/") {
		return failure(422, "audio_upload_forbidden")
	}
	if isBookAudioSuffix(extension) {
		return failure(422, "audio_upload_forbidden")
	}
	if extension != ".epub" && extension != ".txt" && extension != ".pdf" {
		return failure(422, "unsupported_ebook_format")
	}
	data, err := io.ReadAll(f)
	if err != nil {
		return failure(422, "invalid_request")
	}
	if bookAudioHeader(data) {
		return failure(422, "audio_upload_forbidden")
	}
	var title string
	authors := []string{}
	var chapters []bookChapter
	assets := map[string][]byte{}
	if extension == ".epub" {
		title, authors, chapters, assets, err = parseBookEPUBFull(data)
	} else if extension == ".pdf" {
		chapters, err = parseBookPDF(r.Context(), data)
	} else {
		chapters, err = parseBookTXT(data)
	}
	if err != nil {
		return err
	}
	if title == "" {
		title = strings.TrimSuffix(filepath.Base(header.Filename), filepath.Ext(header.Filename))
	}
	if title == "" {
		return failure(422, "invalid_epub")
	}
	if attachID != "" {
		id, _, _, existing, _, _, err := s.bookRecord(r, u)
		if err != nil {
			return err
		}
		if existing != "" {
			return failure(409, "book_ebook_already_attached")
		}
		if err = s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, id).Scan(&lib); err != nil {
			return err
		}
	}
	if lib != "" {
		if err := s.allowedBookLibrary(r, u, lib); err != nil {
			return err
		}
	} else {
		err = s.db.QueryRow(r.Context(), `SELECT l.id FROM book_libraries l WHERE `+visibleBookLibrary+` AND l.storage_mode='copy' AND NOT EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=l.id) ORDER BY l.name,l.id LIMIT 1`, u.ID, u.Profile).Scan(&lib)
		if errors.Is(err, pgx.ErrNoRows) {
			if u.Profile != "owner" {
				return failure(403, "book_upload_library_required")
			}
			lib = importID("default-book-library", time.Now().UTC().Format(time.RFC3339Nano))
			_, err = s.db.Exec(r.Context(), `INSERT INTO book_libraries(id,name) VALUES($1,'默认书库')`, lib)
		}
		if err != nil {
			return err
		}
	}
	var targetMode string
	if err = s.db.QueryRow(r.Context(), `SELECT storage_mode FROM book_libraries WHERE id=$1`, lib).Scan(&targetMode); err != nil {
		return err
	}
	if targetMode != "copy" {
		return failure(409, "book_upload_library_required")
	}
	storedID := importID(lib, header.Filename, time.Now().UTC().Format(time.RFC3339Nano))
	id := storedID
	if attachID != "" {
		id = attachID
	}
	filename := "books/" + lib + "/" + id + "/" + storedID + extension
	digest := sha256.Sum256(data)
	total := 0
	for _, c := range chapters {
		for _, b := range c.Blocks {
			total += b.CharLen
		}
	}
	drive := &driveService{s: s, client: driveHTTPClient}
	upload, err := drive.beginBookUpload(r, u, lib, filepath.Base(header.Filename), bookContentType(extension), data)
	if err != nil {
		return err
	}
	var rollback func()
	if upload != nil {
		filename = "gdrive/" + upload.id + extension
		rollback = func() { drive.discardUploadedBook(r, upload) }
	} else {
		storage, closeStorage, err := s.bookStorageRoot(r.Context(), lib)
		if err != nil {
			return err
		}
		defer closeStorage()
		if err = storage.MkdirAll(filepath.Dir(filename), 0700); err != nil {
			return err
		}
		file, err := storage.OpenFile(filename, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return err
		}
		_, writeErr := file.Write(data)
		if err = errors.Join(writeErr, file.Close()); err != nil {
			_ = storage.Remove(filename)
			return err
		}
		rollback = func() { _ = storage.Remove(filename) }
	}
	committed := false
	defer func() {
		if !committed {
			rollback()
		}
	}()
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if attachID != "" {
		var result pgconn.CommandTag
		result, err = tx.Exec(r.Context(), `UPDATE books SET path=$2,sha256=$3,chapters=$4,total_chars=$5,
 reader_revision=CASE WHEN sha256<>$3 OR chapters<>$4 THEN gen_random_uuid()::text ELSE reader_revision END,metadata_version=metadata_version+1 WHERE id=$1 AND path=''`, id, filename, hex.EncodeToString(digest[:]), chapters, total)
		if err == nil && result.RowsAffected() != 1 {
			err = failure(409, "book_ebook_already_attached")
		}
	} else {
		_, err = tx.Exec(r.Context(), `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`, id, lib, title, authors, filename, hex.EncodeToString(digest[:]), chapters, total)
	}
	if err == nil {
		err = storeBookAssets(r, tx, id, assets)
	}
	if err == nil && upload != nil {
		_, err = tx.Exec(r.Context(), `INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_size) VALUES($1,$2,$3,$4,'ebook',$5)`, lib, upload.id, upload.version, id, len(data))
	}
	if err == nil {
		err = tx.Commit(r.Context())
	}
	if err != nil {
		return err
	}
	committed = true
	writeJSON(w, 201, object{"id": id})
	return nil
}
func (chapter bookChapter) headingOnly(ext string) bool {
	switch ext {
	case ".txt":
		return len(chapter.Blocks) == 1 && (chapter.Level == 1 || chapter.Level == 2)
	case ".epub":
		for _, b := range chapter.Blocks {
			if len(b.Tag) != 2 || b.Tag[0] != 'h' || b.Tag[1] < '1' || b.Tag[1] > '6' {
				return false
			}
		}
		return len(chapter.Blocks) > 0
	}
	return false
}

func lastReadableBookChapter(filename string, chapters []bookChapter) int {
	ext := strings.ToLower(filepath.Ext(filename))
	for i := len(chapters) - 1; i >= 0; i-- {
		if len(chapters[i].Blocks) > 0 && !chapters[i].headingOnly(ext) {
			return i
		}
	}
	return len(chapters) - 1
}

func (s *server) bookManifest(w http.ResponseWriter, r *http.Request, u user) error {
	var id, sha, filename, revision string
	var chapters []bookChapter
	var total int
	err := s.db.QueryRow(r.Context(), `SELECT b.id,b.sha256,b.path,b.chapters,b.total_chars,b.reader_revision
 FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBookLibrary, u.ID, u.Profile, r.PathValue("book")).Scan(&id, &sha, &filename, &chapters, &total, &revision)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	items := []object{}
	start := 0
	for i, c := range chapters {
		chars := 0
		for _, b := range c.Blocks {
			chars += b.CharLen
		}
		items = append(items, object{"spine_index": i, "title": c.Title, "level": c.Level, "block_count": len(c.Blocks), "char_count": chars, "start_global_char": start})
		start += chars
	}
	ext := strings.ToLower(filepath.Ext(filename))
	var target, last *int
	for i := len(chapters) - 1; i >= 0; i-- {
		group := chapters[i].headingOnly(ext)
		items[i]["is_group"] = group && target != nil
		items[i]["target_spine_index"] = nil
		if group {
			items[i]["target_spine_index"] = target
		} else if len(chapters[i].Blocks) > 0 {
			target = &i
			if last == nil {
				last = target
			}
		}
	}
	writeJSON(w, 200, object{"book_id": id, "format": strings.TrimPrefix(ext, "."), "sha256": sha, "content_revision": revision, "total_chars": total, "chapters": items, "last_readable_spine_index": last})
	return nil
}
func (s *server) bookChapter(w http.ResponseWriter, r *http.Request, u user) error {
	_, _, _, filename, chapters, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	n, err := strconv.Atoi(r.PathValue("spine"))
	if err != nil || n < 0 || n >= len(chapters) {
		return failure(404, "book_chapter_not_found")
	}
	writeJSON(w, 200, object{"spine_index": n, "title": chapters[n].Title, "blocks": chapters[n].Blocks})
	return nil
}
func bookContentType(extension string) string {
	switch extension {
	case ".pdf":
		return "application/pdf"
	case ".txt":
		return "text/plain"
	default:
		return "application/epub+zip"
	}
}
func (s *server) bookDownload(w http.ResponseWriter, r *http.Request, u user) error {
	_, title, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	extension := strings.ToLower(filepath.Ext(filename))
	contentType := bookContentType(extension)
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": title + extension}))
	if handled, err := s.streamDriveBook(w, r, r.PathValue("book"), "ebook", 0, nil); handled {
		return err
	}
	var library string
	if err = s.db.QueryRow(r.Context(), `SELECT library_id FROM books WHERE id=$1`, r.PathValue("book")).Scan(&library); err != nil {
		return err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), library)
	if err != nil {
		return err
	}
	defer closeStorage()
	f, err := storage.Open(filename)
	if err != nil {
		return failure(404, "ebook_not_found")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
	return nil
}
func (s *server) readingProgress(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, filename, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	var state object
	err = s.db.QueryRow(r.Context(), `SELECT state FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID).Scan(&state)
	if errors.Is(err, pgx.ErrNoRows) {
		state = object{"book_id": id, "version": 0, "sequence": 0, "completed": false, "spine_index": 0, "block_index": 0, "char_offset": 0, "reading_mode": "scroll"}
	} else if err != nil {
		return err
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) saveReadingProgress(w http.ResponseWriter, r *http.Request, u user) error {
	id, _, _, filename, chapters, total, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	var b struct {
		SessionID   string `json:"session_id"`
		DeviceID    string `json:"device_id"`
		BaseVersion int    `json:"base_version"`
		Sequence    int    `json:"sequence"`
		Intent      string `json:"intent"`
		Completed   bool   `json:"completed"`
		SpineIndex  int    `json:"spine_index"`
		BlockIndex  int    `json:"block_index"`
		CharOffset  int    `json:"char_offset"`
		ReadingMode string `json:"reading_mode"`
	}
	if err = readJSON(w, r, &b); err != nil {
		return err
	}
	if len(b.SessionID) < 16 || len(b.SessionID) > 128 || len(b.DeviceID) < 1 || len(b.DeviceID) > 128 || b.BaseVersion < 0 || b.Sequence < 1 || (b.Intent != "" && b.Intent != "resume" && b.Intent != "restart") || (b.ReadingMode != "" && b.ReadingMode != "scroll" && b.ReadingMode != "paginated") || b.SpineIndex < 0 || b.SpineIndex >= len(chapters) || b.BlockIndex < 0 || b.CharOffset < 0 {
		return failure(422, "invalid_request")
	}
	if b.ReadingMode == "" {
		b.ReadingMode = "scroll"
	}
	chapter := chapters[b.SpineIndex]
	if (len(chapter.Blocks) == 0 && (b.BlockIndex != 0 || b.CharOffset != 0)) || (len(chapter.Blocks) > 0 && (b.BlockIndex >= len(chapter.Blocks) || b.CharOffset > chapter.Blocks[b.BlockIndex].CharLen)) {
		return failure(422, "book_anchor_invalid")
	}
	before, inChapter, length := 0, b.CharOffset, 0
	for _, c := range chapters[:b.SpineIndex] {
		for _, block := range c.Blocks {
			before += block.CharLen
		}
	}
	for j, block := range chapter.Blocks {
		length += block.CharLen
		if j < b.BlockIndex {
			inChapter += block.CharLen
		}
	}
	fraction := float64(inChapter) / float64(max(1, length))
	ratio := float64(before+inChapter) / float64(max(1, total))
	if strings.EqualFold(filepath.Ext(filename), ".pdf") {
		ratio = float64(b.SpineIndex+1) / float64(len(chapters))
	}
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
	err = tx.QueryRow(r.Context(), `SELECT state,version,sequence,session_id,device_id FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, id, u.ID).Scan(&old, &version, &sequence, &session, &device)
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
			old = object{"book_id": id, "version": 0, "sequence": 0, "completed": false, "spine_index": 0, "block_index": 0, "char_offset": 0, "reading_mode": "scroll"}
		}
		writeJSON(w, 409, object{"detail": object{"code": "book_progress_conflict", "current": old}})
		return nil
	}
	atEnd := b.SpineIndex == lastReadableBookChapter(filename, chapters) && (len(chapter.Blocks) == 0 || b.BlockIndex == len(chapter.Blocks)-1)
	completed := b.Completed && atEnd
	if v, ok := old["completed"].(bool); ok && v && (same || b.Intent != "restart") {
		completed = true
	}
	state := object{"book_id": id, "spine_index": b.SpineIndex, "block_index": b.BlockIndex, "char_offset": b.CharOffset, "chapter_title": chapter.Title, "overall_ratio": ratio, "reading_mode": b.ReadingMode, "completed": completed, "version": version + 1, "session_id": b.SessionID, "device_id": b.DeviceID, "sequence": b.Sequence, "updated_at": float64(time.Now().UnixMilli()) / 1000}
	_, err = tx.Exec(r.Context(), `INSERT INTO book_reading_progress(book_id,user_id,state,version,session_id,device_id,sequence) VALUES($1,$2,$3,$4,$5,$6,$7) ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,session_id=excluded.session_id,device_id=excluded.device_id,sequence=excluded.sequence`, id, u.ID, state, version+1, b.SessionID, b.DeviceID, b.Sequence)
	if err != nil {
		return err
	}
	finished := (b.Completed && atEnd) || (length > 0 && b.BlockIndex == len(chapter.Blocks)-1 && inChapter >= length)
	if _, err = tx.Exec(r.Context(), `INSERT INTO book_reading_history(book_id,user_id,spine_index,reader_revision,block_index,char_offset,fraction,completed)
 SELECT id,$2,$3,reader_revision,$4,$5,$6,$7 FROM books WHERE id=$1
 ON CONFLICT(book_id,user_id,spine_index) DO UPDATE SET reader_revision=excluded.reader_revision,block_index=excluded.block_index,
 char_offset=excluded.char_offset,fraction=excluded.fraction,completed=excluded.completed OR
 (book_reading_history.reader_revision=excluded.reader_revision AND book_reading_history.completed)`,
		id, u.ID, b.SpineIndex, b.BlockIndex, b.CharOffset, fraction, finished); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) bookItems(w http.ResponseWriter, r *http.Request, u user, kind string) error {
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT state FROM book_personal_items WHERE user_id=$1 AND book_id=$2 AND kind=$3 ORDER BY created_at,id`, u.ID, id, kind)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var state object
		if err = rows.Scan(&state); err != nil {
			return err
		}
		items = append(items, state)
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}
func (s *server) saveBookItem(w http.ResponseWriter, r *http.Request, u user, kind string) error {
	id, _, _, _, chapters, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var body struct {
		Kind            string  `json:"kind"`
		SpineIndex      *int    `json:"spine_index"`
		BlockIndex      *int    `json:"block_index"`
		CharOffset      *int    `json:"char_offset"`
		ChapterIndex    *int    `json:"chapter_index"`
		PositionMS      *int    `json:"position_ms"`
		Excerpt         *string `json:"excerpt"`
		Note            *string `json:"note"`
		StartBlockIndex *int    `json:"start_block_index"`
		StartCharOffset *int    `json:"start_char_offset"`
		EndBlockIndex   *int    `json:"end_block_index"`
		EndCharOffset   *int    `json:"end_char_offset"`
		SelectedText    string  `json:"selected_text"`
		Color           string  `json:"color"`
	}
	if err = readJSON(w, r, &body); err != nil {
		return err
	}
	anchor := func(spine, block, offset *int) bool {
		return spine != nil && block != nil && offset != nil && *spine >= 0 && *spine < len(chapters) && *block >= 0 && *block < len(chapters[*spine].Blocks) && *offset >= 0 && *offset <= chapters[*spine].Blocks[*block].CharLen
	}
	if body.Note != nil && len([]rune(*body.Note)) > 4096 {
		return failure(422, "invalid_request")
	}
	if kind == "bookmarks" {
		if body.Excerpt != nil && len([]rune(*body.Excerpt)) > 2048 {
			return failure(422, "book_anchor_invalid")
		}
		if body.Kind == "ebook" {
			if !anchor(body.SpineIndex, body.BlockIndex, body.CharOffset) || body.ChapterIndex != nil || body.PositionMS != nil {
				return failure(422, "book_anchor_invalid")
			}
		} else if body.Kind == "audio" {
			files, err := s.bookAudioFiles(r, id)
			if err != nil {
				return err
			}
			chapters := bookAudioChapters(files)
			if body.ChapterIndex == nil || body.PositionMS == nil || *body.ChapterIndex < 0 || *body.ChapterIndex >= len(chapters) || *body.PositionMS < 0 || int64(*body.PositionMS) > chapters[*body.ChapterIndex].Duration || body.SpineIndex != nil || body.BlockIndex != nil || body.CharOffset != nil {
				return failure(422, "book_anchor_invalid")
			}
		} else {
			return failure(422, "book_anchor_invalid")
		}
	} else {
		body.Color = strings.ToLower(body.Color)
		colorOK := body.Color == "amber" || body.Color == "terracotta" || body.Color == "sage" || body.Color == "stone"
		if len(body.Color) == 7 && body.Color[0] == '#' {
			_, e := hex.DecodeString(body.Color[1:])
			colorOK = e == nil
		}
		if !anchor(body.SpineIndex, body.StartBlockIndex, body.StartCharOffset) || !anchor(body.SpineIndex, body.EndBlockIndex, body.EndCharOffset) || *body.StartBlockIndex > *body.EndBlockIndex || (*body.StartBlockIndex == *body.EndBlockIndex && *body.StartCharOffset >= *body.EndCharOffset) || len([]rune(body.SelectedText)) < 1 || len([]rune(body.SelectedText)) > 8192 || !colorOK {
			return failure(422, "invalid_request")
		}
	}
	var state object
	if kind == "bookmarks" {
		state = object{"kind": body.Kind, "spine_index": body.SpineIndex, "block_index": body.BlockIndex, "char_offset": body.CharOffset, "chapter_index": body.ChapterIndex, "position_ms": body.PositionMS, "excerpt": body.Excerpt, "note": body.Note}
	} else {
		state = object{"spine_index": body.SpineIndex, "start_block_index": body.StartBlockIndex, "start_char_offset": body.StartCharOffset, "end_block_index": body.EndBlockIndex, "end_char_offset": body.EndCharOffset, "selected_text": body.SelectedText, "note": body.Note, "color": body.Color}
	}
	identity := r.PathValue("item")
	now := float64(time.Now().UnixMilli()) / 1000
	status := 201
	if identity == "" {
		identity = importID(id, u.ID, kind, time.Now().UTC().Format(time.RFC3339Nano))
		state["created_at"] = now
	} else {
		var old []byte
		err = s.db.QueryRow(r.Context(), `SELECT state FROM book_personal_items WHERE id=$1 AND book_id=$2 AND user_id=$3 AND kind=$4`, identity, id, u.ID, kind).Scan(&old)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "book_item_not_found")
		}
		if err != nil {
			return err
		}
		var saved object
		if err = json.Unmarshal(old, &saved); err != nil {
			return err
		}
		state["created_at"] = saved["created_at"]
		status = 200
	}
	state["id"] = identity
	state["book_id"] = id
	state["updated_at"] = now
	_, err = s.db.Exec(r.Context(), `INSERT INTO book_personal_items(id,user_id,book_id,kind,state) VALUES($1,$2,$3,$4,$5) ON CONFLICT(id) DO UPDATE SET state=excluded.state`, identity, u.ID, id, kind, state)
	if err != nil {
		return err
	}
	writeJSON(w, status, state)
	return nil
}
func (s *server) deleteBookItem(w http.ResponseWriter, r *http.Request, u user, kind string) error {
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	result, err := s.db.Exec(r.Context(), `DELETE FROM book_personal_items WHERE id=$1 AND user_id=$2 AND book_id=$3 AND kind=$4`, r.PathValue("item"), u.ID, id, kind)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "book_item_not_found")
	}
	w.WriteHeader(204)
	return nil
}
func (s *server) bookGrants(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	library := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, library); err != nil {
		return err
	}
	var access string
	if err := s.db.QueryRow(r.Context(), `SELECT default_access FROM book_libraries WHERE id=$1`, library).Scan(&access); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT g.user_id, u.username, u.profile, g.can_add FROM book_library_grants g
        JOIN users u ON u.id=g.user_id WHERE g.library_id=$1 ORDER BY g.user_id`, library)
	if err != nil {
		return err
	}
	defer rows.Close()
	ids, members := []string{}, []object{}
	for rows.Next() {
		var id, username, profile string
		var add bool
		if err = rows.Scan(&id, &username, &profile, &add); err != nil {
			return err
		}
		ids = append(ids, id)
		if profile != "owner" && profile != "librarian" {
			members = append(members, object{"id": id, "username": username, "can_add": add})
		}
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"library_id": library, "default_access": access, "user_ids": ids, "members": members})
	return nil
}
func (s *server) setBookGrant(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	library := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, library); err != nil {
		return err
	}
	var body struct {
		Granted *bool `json:"granted"`
		Add     *bool `json:"can_add"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if (body.Granted == nil) == (body.Add == nil) {
		return failure(422, "invalid_request")
	}
	if body.Add != nil {
		result, err := s.db.Exec(r.Context(), `UPDATE book_library_grants g SET can_add=$3 FROM book_libraries l
            WHERE g.library_id=$1 AND g.user_id=$2 AND l.id=g.library_id
            AND EXISTS(SELECT 1 FROM users u WHERE u.id=$2 AND u.profile IN ('listener','editor'))
            AND (NOT $3 OR (l.storage_mode='copy' AND NOT EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=l.id)))`, library, r.PathValue("user"), *body.Add)
		if err != nil {
			return err
		}
		if result.RowsAffected() != 1 {
			return failure(403, "permission_denied")
		}
		writeJSON(w, 200, object{"can_add": *body.Add})
		return nil
	}
	var exists bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM users WHERE id=$1)`, r.PathValue("user")).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(404, "user_not_found")
	}
	var err error
	if *body.Granted {
		_, err = s.db.Exec(r.Context(), `INSERT INTO book_library_grants(library_id,user_id) VALUES($1,$2) ON CONFLICT DO NOTHING`, library, r.PathValue("user"))
	} else {
		_, err = s.db.Exec(r.Context(), `DELETE FROM book_library_grants WHERE library_id=$1 AND user_id=$2`, library, r.PathValue("user"))
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"granted": *body.Granted})
	return nil
}

package main

import (
	"archive/zip"
	"bytes"
	"cmp"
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
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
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
	for _, action := range []string{"withdraw", "trash", "restore"} {
		mux.HandleFunc("POST /api/v1/books/{book}/"+action, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
			r.SetPathValue("action", action)
			return s.changeBookAvailability(w, r, u)
		}))
	}
	mux.HandleFunc("GET /api/v1/books/trash", s.protected(s.bookTrash))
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

	mux.HandleFunc("GET /api/v1/book-libraries/{library}/rules", s.protected(s.getBookRules))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/rules/preview", s.protected(s.previewBookRules))
	mux.HandleFunc("PUT /api/v1/book-libraries/{library}/rules", s.protected(s.saveBookRules))
	mux.HandleFunc("GET /api/v1/books", s.protected(s.books))
	mux.HandleFunc("GET /api/v1/books/index", s.protected(s.books))
	mux.HandleFunc("GET /api/v1/books/series", s.protected(s.bookSeries))
	mux.HandleFunc("POST /api/v1/book-libraries/{library}/audiobooks", s.protected(s.uploadDriveAudiobook))
	mux.HandleFunc("POST /api/v1/books", s.mediaUpload(s.uploadBook))
	mux.HandleFunc("POST /api/v1/books/{book}/ebook", s.mediaUpload(s.uploadBook))
	mux.HandleFunc("POST /api/v1/books/{book}/split", s.protected(s.splitBook))
	mux.HandleFunc("GET /api/v1/books/{book}", s.protected(s.bookDetail))
	mux.HandleFunc("GET /api/v1/books/{book}/metadata", s.protected(s.getBookMetadata))
	mux.HandleFunc("PATCH /api/v1/books/{book}/metadata", s.protected(s.updateBookMetadata))
	mux.HandleFunc("GET /api/v1/books/{book}/tts-preferences", s.protected(s.ebookPreferences))
	mux.HandleFunc("PUT /api/v1/books/{book}/tts-preferences", s.protected(s.ebookPreferences))
	mux.HandleFunc("POST /api/v1/books/{book}/ebook/tts", s.protected(s.ebookTTS))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/tts/audio/{cache_key}", s.protected(s.ebookTTSAudio))
	mux.HandleFunc("POST /api/v1/books/{book}/ebook/translate", s.protected(s.ebookTranslate))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/manifest", s.protected(s.bookManifest))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/chapters/{spine}", s.protected(s.bookChapter))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/download", s.protected(s.bookDownload))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/search", s.protected(s.searchBookText))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/recall", s.agentOrSession("books:text", s.recallBookText))
	mux.HandleFunc("GET /api/v1/books/{book}/audiobook/transcripts/search", s.protected(s.searchBookTranscripts))
	mux.HandleFunc("GET /api/v1/books/{book}/ebook/assets/{asset}", s.protected(s.bookEbookAsset))
	mux.HandleFunc("GET /api/v1/books/{book}/cover", s.mediaUpload(s.bookCover))
	mux.HandleFunc("POST /api/v1/books/{book}/cover", s.mediaUpload(s.uploadMediaCover))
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

// A hidden library remains accessible by ID (e.g. to resume a book). Lists
// and searches additionally honor the member's display preference.
const bookMembership = `SELECT FROM book_library_grants g JOIN users member ON member.id=g.user_id
 WHERE g.library_id=l.id AND g.user_id=$1 AND member.profile=$2 AND member.enabled`
const visibleBookLibrary = `EXISTS (` + bookMembership + `)`
const visibleBook = visibleBookLibrary + ` AND b.trashed_at IS NULL`
const displayedBookLibrary = `EXISTS (` + bookMembership + ` AND g.displayed)`
const displayedBook = displayedBookLibrary + ` AND b.trashed_at IS NULL`
const canManageBook = `EXISTS (` + bookMembership + ` AND g.role='manager')`
const canEditBook = `EXISTS (` + bookMembership + ` AND g.role IN ('editor','manager'))`

func (s *server) bookLibraryItems(r *http.Request, u user, id string) ([]object, error) {
	owner := u.Profile == "owner"
	all := owner && (id != "" || r.URL.Query().Get("include_disabled") == "true")
	rows, err := s.db.Query(r.Context(), `SELECT l.id,l.name,l.auto_pair,l.version,l.ignore_patterns,
		l.storage_mode,l.external_metadata_mode,l.managed_root,l.book_rules,
		(SELECT count(*) FROM book_skipped_files WHERE library_id=l.id AND status='pending'),
		coalesce(g.role,''),coalesce(g.displayed,false),l.require_confirmation
		FROM book_libraries l LEFT JOIN book_library_grants g ON g.library_id=l.id AND g.user_id=$1
		WHERE ($2 OR g.user_id IS NOT NULL) AND ($3='' OR l.id=$3) ORDER BY l.name,l.id`, u.ID, all, id)
	if err != nil {
		return nil, err
	}
	items, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) {
		var id, name, storage, metadata, root, role string
		var auto, displayed, confirmation bool
		var version, pending int
		var patterns []string
		var rules object
		if err := row.Scan(&id, &name, &auto, &version, &patterns, &storage, &metadata, &root, &rules, &pending, &role, &displayed, &confirmation); err != nil {
			return nil, err
		}
		item := object{"id": id, "name": name, "kind": "book", "role": role, "displayed": displayed, "require_confirmation": confirmation,
			"storage_mode": storage, "storage_backend": "local", "auto_pair": auto, "version": version,
			"external_metadata_mode": metadata, "ignore_patterns": patterns}
		if role == "manager" {
			item["pending_skipped_count"], item["book_rules"] = pending, rules
		}
		if owner {
			if root == "" {
				root = filepath.Join(s.media.Name(), "books", id)
			}
			item["managed_root"] = root
		}
		return item, nil
	})
	if err != nil {
		return nil, err
	}
	for _, item := range items {
		if err := s.enrichDriveBookLibrary(r, u, item); err != nil {
			return nil, err
		}
		if owner || item["role"] == "manager" {
			sources, err := s.bookSources(r, item["id"].(string))
			if err != nil {
				return nil, err
			}
			if owner {
				item["sources"] = sources
			} else {
				item["source_count"] = len(sources)
			}
		}
	}
	return items, nil
}

func (s *server) bookLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	items, err := s.bookLibraryItems(r, u, "")
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) writeBookLibrary(w http.ResponseWriter, r *http.Request, u user, id string, status int) error {
	items, err := s.bookLibraryItems(r, u, id)
	if err != nil {
		return err
	}
	if len(items) == 0 {
		return failure(404, "book_library_not_found")
	}
	writeJSON(w, status, items[0])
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
		InitialMemberID      string   `json:"initial_member_id"`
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
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), `INSERT INTO book_libraries(id,name,auto_pair,storage_mode,external_metadata_mode,ignore_patterns,managed_root) VALUES($1,$2,$3,$4,$5,$6,$7)`, id, b.Name, auto, b.StorageMode, b.ExternalMetadataMode, patterns, managedRoot); err != nil {
		return err
	}
	if err = grantInitialManager(r.Context(), tx, "book", id, b.InitialMemberID, u); err != nil {
		return err
	}
	for _, source := range sources {
		if _, err = tx.Exec(r.Context(), `INSERT INTO book_sources(id,library_id,root,watch_enabled) VALUES($1,$2,$3,$4)`, source.ID, id, source.Root, source.Watch); err != nil {
			return err
		}
	}
	if err = storage.MkdirAll("books/"+id, 0700); err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	return s.writeBookLibrary(w, r, u, id, 201)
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

const visibleBookByID = ` FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND ` + visibleBook

type bookHeader struct {
	ID, LibraryID, Title, Path string
	SpineCount, TotalChars     int
}

func (s *server) bookHeader(r *http.Request, u user) (bookHeader, error) {
	var b bookHeader
	err := s.db.QueryRow(r.Context(), `SELECT b.id,b.library_id,b.title,b.path,b.spine_count,b.total_chars`+visibleBookByID,
		u.ID, u.Profile, r.PathValue("book")).Scan(&b.ID, &b.LibraryID, &b.Title, &b.Path, &b.SpineCount, &b.TotalChars)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "book_not_found")
	}
	return b, err
}

func (s *server) bookRecord(r *http.Request, u user) (string, string, string, string, []bookChapter, int, error) {
	var id, title, sha, filename string
	var chapters []bookChapter
	var total int
	err := s.db.QueryRow(r.Context(), `SELECT b.id,b.title,b.sha256,b.path,b.chapters,b.total_chars`+visibleBookByID, u.ID, u.Profile, r.PathValue("book")).Scan(&id, &title, &sha, &filename, &chapters, &total)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "book_not_found")
	}
	return id, title, sha, filename, chapters, total, err
}

const bookSummarySelect = `SELECT b.id,b.library_id,b.title,b.path,b.authors,b.spine_count,b.heading_count,
    b.total_chars,p.state,b.extra_metadata,b.metadata_version,b.cover_path IS NOT NULL,
    coalesce(b.added_by=$1 AND NOT b.used_by_other,false),g.role,$2='owner'
 FROM books b JOIN book_library_grants g ON g.library_id=b.library_id AND g.user_id=$1
 LEFT JOIN book_reading_progress p ON p.book_id=b.id AND p.user_id=$1`

const bookSummaryQuery = bookSummarySelect + ` WHERE b.trashed_at IS NULL`

func scanBookSummary(row pgx.Row) (object, error) {
	var id, library, title, filename string
	var authors []string
	var spineCount, chapterCount, total, version int
	var progress, extra object
	var hasCover, withdraw, owner bool
	var membership mediaSpace
	if err := row.Scan(&id, &library, &title, &filename, &authors, &spineCount, &chapterCount, &total, &progress, &extra, &version, &hasCover, &withdraw, &membership.Role, &owner); err != nil {
		return nil, err
	}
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
	if chapterCount == 0 {
		chapterCount = spineCount
	}
	item := object{"id": id, "library_id": library, "title": title, "subtitle": nil, "authors": authors, "narrators": []string{}, "series_name": nil, "series_index": nil, "description": nil, "has_ebook": true, "has_audiobook": false, "ebook_summary": object{"format": strings.TrimPrefix(filepath.Ext(filename), "."), "spine_count": spineCount, "chapter_count": chapterCount, "total_chars": total}, "audiobook_summary": nil, "reading_progress": summary, "listening_progress": nil, "progress_status": status, "resume_kind": resume, "publisher": nil, "published_year": nil, "language": nil, "isbn10": nil, "isbn13": nil, "tags": []string{}, "locked_fields": []string{}, "overrides": object{}}
	if filename == "" {
		item["has_ebook"] = false
		item["ebook_summary"] = nil
	}
	applyBookMetadata(item, extra, version, hasCover)
	item["role"] = membership.Role
	item["can_withdraw"] = withdraw
	item["can_edit"] = membership.canEdit()
	item["can_manage"] = membership.Role == "manager"
	item["can_delete"] = owner && membership.Role == "manager"
	return item, nil
}

func (s *server) bookSummary(r *http.Request, u user, id string) (object, error) {
	item, err := scanBookSummary(s.db.QueryRow(r.Context(), bookSummaryQuery+` AND b.id=$3`, u.ID, u.Profile, id))
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "book_not_found")
	}
	if err != nil {
		return nil, err
	}
	if err = s.enrichAudioBooks(r.Context(), u, []object{item}); err != nil {
		return nil, err
	}
	return item, nil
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
	series := q.Get("series_name")
	onlySeries := strings.HasSuffix(r.URL.Path, "/books/series")
	index := strings.HasSuffix(r.URL.Path, "/books/index")
	byTitle := index || (!onlySeries && q.Get("sort") == "title")
	group := onlySeries || (q.Get("group_by_series") == "true" && series == "")
	// Keep the same Unicode case folding for titles and series as the series
	// summaries. Only fetch sort keys until the page (including grouped series)
	// is known. Stale listening positions outside the current chapters don't count.
	rows, err := s.db.Query(r.Context(), `WITH listening AS (
		SELECT p.book_id,p.state FROM book_listening_progress p JOIN book_audio_files f ON f.book_id=p.book_id
		WHERE p.user_id=$1 GROUP BY p.book_id,p.user_id
		HAVING coalesce((p.state->>'chapter_index')::int,0) BETWEEN 0 AND
			sum(greatest(1,jsonb_array_length(nullif(f.embedded_chapters,'null'::jsonb))))-1
	)
	SELECT b.id,b.title,coalesce(b.extra_metadata->>'series_name',''),(b.extra_metadata->>'series_index')::float,
		greatest(0,(p.state->>'updated_at')::float,(a.state->>'updated_at')::float)
	FROM books b JOIN book_library_grants g ON g.library_id=b.library_id AND g.user_id=$1
	LEFT JOIN book_reading_progress p ON p.book_id=b.id AND p.user_id=$1
	LEFT JOIN listening a ON a.book_id=b.id
	WHERE b.trashed_at IS NULL AND g.displayed AND ($2='' OR b.library_id=$2)
		AND ($3='' OR position(lower($3) in lower(b.title || ' ' || b.authors::text || ' ' || b.extra_metadata::text))>0)
		AND ($4='' OR CASE WHEN $4='ebook' THEN b.path<>'' ELSE EXISTS (SELECT FROM book_audio_files WHERE book_id=b.id) END)
		AND ($5='' OR $5=CASE
			WHEN (p.state IS NOT NULL AND NOT coalesce((p.state->>'completed')::boolean,false))
				OR (a.state IS NOT NULL AND NOT coalesce((a.state->>'completed')::boolean,false)) THEN 'in_progress'
			WHEN p.state IS NOT NULL OR a.state IS NOT NULL THEN 'finished'
			ELSE 'unread' END)`, u.ID, library, strings.TrimSpace(q.Get("q")), format, status)
	if err != nil {
		return err
	}
	type bookKey struct {
		id, title, series string
		bucket            int
		volume            *float64
		stamp             float64
	}
	defer rows.Close()
	keys := []bookKey{}
	seriesKey := normalize(series)
	seriesSizes := map[string]int{}
	for rows.Next() {
		var key bookKey
		if err := rows.Scan(&key.id, &key.title, &key.series, &key.volume, &key.stamp); err != nil {
			return err
		}
		key.series = normalize(key.series)
		if (series != "" && key.series != seriesKey) || (onlySeries && key.series == "") {
			continue
		}
		if byTitle && group && key.series != "" {
			seriesSizes[key.series]++
		}
		key.title = normalize(key.title)
		keys = append(keys, key)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	if byTitle {
		for i := range keys {
			key := &keys[i]
			title := key.title
			if seriesSizes[key.series] > 1 {
				title = key.series
			}
			key.bucket, key.title = bookTitleOrder(title)
		}
	}
	slices.SortFunc(keys, func(a, b bookKey) int {
		if byTitle {
			return cmp.Or(cmp.Compare(a.bucket, b.bucket), cmp.Compare(a.title, b.title), cmp.Compare(a.id, b.id))
		}
		if series != "" {
			if a.volume == nil && b.volume != nil {
				return -1
			}
			if a.volume != nil && b.volume == nil {
				return 1
			}
			if a.volume != nil && *a.volume != *b.volume {
				return cmp.Compare(*a.volume, *b.volume)
			}
		} else if a.stamp != b.stamp {
			return cmp.Compare(b.stamp, a.stamp)
		} else if onlySeries && a.series != b.series {
			return cmp.Compare(a.series, b.series)
		}
		return cmp.Or(cmp.Compare(a.title, b.title), cmp.Compare(a.id, b.id))
	})
	var groups []browseGroup
	if index {
		for _, letter := range browseKeys[1:] {
			groups = append(groups, browseGroup{Key: letter})
		}
	}
	positions := map[string]int{}
	count := 0
	var ids []string
	for _, key := range keys {
		pos := count
		if group && key.series != "" {
			if first, ok := positions[key.series]; ok {
				pos = first
			} else {
				positions[key.series] = pos
			}
		}
		if pos == count {
			if index {
				groups[key.bucket].add(pos)
			}
			count++
		}
		if !index && pos >= offset && pos-offset < limit {
			ids = append(ids, key.id)
		}
	}
	if index {
		writeJSON(w, 200, object{"kind": "books", "total": count, "groups": groups})
		return nil
	}
	var resume object
	items := []object{}
	if len(ids) > 0 {
		rows, err := s.db.Query(r.Context(), bookSummarySelect+`
			JOIN unnest($3::text[]) WITH ORDINALITY page(id,pos) ON page.id=b.id
			WHERE b.trashed_at IS NULL AND g.displayed ORDER BY page.pos`, u.ID, u.Profile, ids)
		if err != nil {
			return err
		}
		items, err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) { return scanBookSummary(row) })
		if err != nil {
			return err
		}
		if err := s.enrichAudioBooks(r.Context(), u, items); err != nil {
			return err
		}
		if group {
			items, resume = groupBookSeries(items, onlySeries)
		}
	}
	page := object{"items": items, "total": count, "has_more": count-offset > limit}
	if resume != nil {
		page["resume_book"] = resume
	}
	writeJSON(w, 200, page)
	return nil
}

func (s *server) bookSeries(w http.ResponseWriter, r *http.Request, u user) error {
	return s.books(w, r, u)
}
func (s *server) bookDetail(w http.ResponseWriter, r *http.Request, u user) error {
	item, err := s.bookSummary(r, u, r.PathValue("book"))
	if err != nil {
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
func (s *server) uploadBook(w http.ResponseWriter, r *http.Request, u user) error {
	attachID := r.PathValue("book")
	if attachID != "" {
		if err := s.requireBookAccess(r, u, "edit"); err != nil {
			return err
		}
	}
	r.Body = http.MaxBytesReader(w, r.Body, 256<<20)
	if err := r.ParseMultipartForm(8 << 20); err != nil {
		return failure(422, "invalid_request")
	}
	if r.MultipartForm != nil {
		defer r.MultipartForm.RemoveAll()
	}
	lib := strings.TrimSpace(r.FormValue("library_id"))
	if attachID != "" {
		var target, existing string
		if err := s.db.QueryRow(r.Context(), `SELECT library_id,path FROM books WHERE id=$1`, attachID).Scan(&target, &existing); err != nil {
			return err
		}
		if lib != "" && lib != target {
			if r.Header.Get("Authorization") != "" {
				return failure(404, "book_not_found")
			}
			return failure(422, "library_mismatch")
		}
		lib = target
		if existing != "" {
			return failure(409, "book_ebook_already_attached")
		}
	} else if lib == "" {
		return failure(422, "library_selection_required")
	}
	space, err := s.space(r.Context(), u, "book", lib)
	if err != nil {
		return err
	}
	if !space.canAdd() || (r.Header.Get("Authorization") != "" && !space.canEdit()) {
		return failure(403, "permission_denied")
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
	if !ebookExtension(extension) {
		return failure(422, "unsupported_ebook_format")
	}
	limit := int64(256 << 20)
	if extension == ".mobi" || extension == ".azw3" {
		limit = maxMOBIBytes
	}
	data, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return failure(422, "invalid_request")
	}
	if int64(len(data)) > limit {
		return failure(413, "ebook_too_large")
	}
	if bookAudioHeader(data) {
		return failure(422, "audio_upload_forbidden")
	}
	parsed, err := parseUploadedBook(r.Context(), extension, data)
	if err != nil {
		return err
	}
	name := filepath.Base(header.Filename)
	if parsed.title == "" {
		parsed.title = strings.TrimSuffix(name, filepath.Ext(name))
	}
	if parsed.title == "" {
		return failure(422, "invalid_epub")
	}
	sub := mediaSubmission{Kind: "book", LibraryID: lib, SubmitterID: u.ID, Title: parsed.title, Author: strings.Join(parsed.authors, ", "),
		FileName: name, ContentType: bookContentType(extension), Data: object{"authors": parsed.authors, "metadata": parsed.extra}}
	return s.submitBook(w, r, u, sub, parsed, data, attachID, space)
}

func (chapter bookChapter) headingOnly(ext string) bool {
	switch ext {
	case ".txt":
		return len(chapter.Blocks) == 1 && (chapter.Level == 1 || chapter.Level == 2)
	case ".epub", ".mobi", ".azw3":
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
	err := s.db.QueryRow(r.Context(), `SELECT b.id,b.sha256,b.path,b.chapters,b.total_chars,b.reader_revision`+visibleBookByID, u.ID, u.Profile, r.PathValue("book")).Scan(&id, &sha, &filename, &chapters, &total, &revision)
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
	// PostgreSQL accepts negative subscripts from the end of the array.
	// A NULL subscript preserves book and carrier errors for invalid requests.
	var spine *int64
	if n, err := strconv.ParseInt(r.PathValue("spine"), 10, 32); err == nil && n >= 0 {
		spine = &n
	}
	var filename string
	var chapter *bookChapter
	err := s.db.QueryRow(r.Context(), `SELECT b.path,b.chapters -> $4::int`+visibleBookByID,
		u.ID, u.Profile, r.PathValue("book"), spine).Scan(&filename, &chapter)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if filename == "" {
		return failure(404, "ebook_not_found")
	}
	if chapter == nil {
		return failure(404, "book_chapter_not_found")
	}
	writeJSON(w, 200, object{"spine_index": spine, "title": chapter.Title, "blocks": chapter.Blocks})
	return nil
}
func bookContentType(extension string) string {
	switch extension {
	case ".pdf":
		return "application/pdf"
	case ".txt":
		return "text/plain"
	case ".mobi":
		return "application/x-mobipocket-ebook"
	case ".azw3":
		return "application/vnd.amazon.ebook"
	default:
		return "application/epub+zip"
	}
}
func (s *server) bookDownload(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	if book.Path == "" {
		return failure(404, "ebook_not_found")
	}
	extension := strings.ToLower(filepath.Ext(book.Path))
	contentType := bookContentType(extension)
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": book.Title + extension}))
	if handled, err := s.streamDriveBook(w, r, book.ID, "ebook", 0, nil); handled {
		return err
	}
	storage, closeStorage, err := s.bookStorageRoot(r.Context(), book.LibraryID)
	if err != nil {
		return err
	}
	defer closeStorage()
	f, err := storage.Open(book.Path)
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
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	if book.Path == "" {
		return failure(404, "ebook_not_found")
	}
	var state object
	err = s.db.QueryRow(r.Context(), `SELECT state FROM book_reading_progress WHERE book_id=$1 AND user_id=$2`, book.ID, u.ID).Scan(&state)
	if errors.Is(err, pgx.ErrNoRows) {
		state = object{"book_id": book.ID, "version": 0, "sequence": 0, "completed": false, "spine_index": 0, "block_index": 0, "char_offset": 0, "reading_mode": "scroll"}
	} else if err != nil {
		return err
	}
	writeJSON(w, 200, state)
	return nil
}
func (s *server) saveReadingProgress(w http.ResponseWriter, r *http.Request, u user) error {
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	if book.Path == "" {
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
	if len(b.SessionID) < 16 || len(b.SessionID) > 128 || len(b.DeviceID) < 1 || len(b.DeviceID) > 128 || b.BaseVersion < 0 || b.Sequence < 1 || (b.Intent != "" && b.Intent != "resume" && b.Intent != "restart") || (b.ReadingMode != "" && b.ReadingMode != "scroll" && b.ReadingMode != "paginated") || b.SpineIndex < 0 || b.SpineIndex >= book.SpineCount || b.BlockIndex < 0 || b.CharOffset < 0 {
		return failure(422, "invalid_request")
	}
	if b.ReadingMode == "" {
		b.ReadingMode = "scroll"
	}
	id := book.ID
	pdf := strings.EqualFold(filepath.Ext(book.Path), ".pdf")
	var title string
	var lengths []int
	var before int
	var headings []bookChapter
	// Only completion needs the chapter structure. Ordinary updates need the
	// current block lengths and a prefix sum, and PDF progress counts pages.
	err = s.db.QueryRow(r.Context(), `WITH target AS MATERIALIZED (
		SELECT chapters -> $2::int AS chapter,
			CASE WHEN $3 THEN (SELECT coalesce(sum(n::int),0) FROM jsonb_path_query(
				chapters,'$[0 to $last].blocks[*].char_len',jsonb_build_object('last',$2::int-1)) n)
				ELSE 0 END AS prior_chars,
			CASE WHEN $4 THEN (SELECT json_agg(json_build_object('level',c->'level','blocks',
				(SELECT json_agg(json_build_object('tag',block->'tag'))
				 FROM jsonb_array_elements(nullif(c->'blocks','null')) block)))
				FROM jsonb_array_elements(chapters) c) END AS headings
		FROM books WHERE id=$1)
		SELECT coalesce(chapter->>'title',''), ARRAY(SELECT coalesce((block->>'char_len')::int,0)
			FROM jsonb_array_elements(nullif(chapter->'blocks','null')) block), prior_chars, headings FROM target`,
		id, b.SpineIndex, !pdf && b.SpineIndex > 0, b.Completed).Scan(&title, &lengths, &before, &headings)
	if err != nil {
		return err
	}
	if (len(lengths) == 0 && (b.BlockIndex != 0 || b.CharOffset != 0)) || (len(lengths) > 0 && (b.BlockIndex >= len(lengths) || b.CharOffset > lengths[b.BlockIndex])) {
		return failure(422, "book_anchor_invalid")
	}
	inChapter, length := b.CharOffset, 0
	for j, chars := range lengths {
		length += chars
		if j < b.BlockIndex {
			inChapter += chars
		}
	}
	fraction := float64(inChapter) / float64(max(1, length))
	ratio := float64(before+inChapter) / float64(max(1, book.TotalChars))
	if pdf {
		ratio = float64(b.SpineIndex+1) / float64(book.SpineCount)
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
	atEnd := b.Completed && b.SpineIndex == lastReadableBookChapter(book.Path, headings) && (len(lengths) == 0 || b.BlockIndex == len(lengths)-1)
	completed := atEnd
	if v, ok := old["completed"].(bool); ok && v && (same || b.Intent != "restart") {
		completed = true
	}
	state := object{"book_id": id, "spine_index": b.SpineIndex, "block_index": b.BlockIndex, "char_offset": b.CharOffset, "chapter_title": title, "overall_ratio": ratio, "reading_mode": b.ReadingMode, "completed": completed, "version": version + 1, "session_id": b.SessionID, "device_id": b.DeviceID, "sequence": b.Sequence, "updated_at": float64(time.Now().UnixMilli()) / 1000}
	_, err = tx.Exec(r.Context(), `INSERT INTO book_reading_progress(book_id,user_id,state,version,session_id,device_id,sequence) VALUES($1,$2,$3,$4,$5,$6,$7) ON CONFLICT(book_id,user_id) DO UPDATE SET state=excluded.state,version=excluded.version,session_id=excluded.session_id,device_id=excluded.device_id,sequence=excluded.sequence`, id, u.ID, state, version+1, b.SessionID, b.DeviceID, b.Sequence)
	if err != nil {
		return err
	}
	finished := atEnd || (length > 0 && b.BlockIndex == len(lengths)-1 && inChapter >= length)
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
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT state FROM book_personal_items WHERE user_id=$1 AND book_id=$2 AND kind=$3 ORDER BY created_at,id`, u.ID, book.ID, kind)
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
	book, err := s.bookHeader(r, u)
	if err != nil {
		return err
	}
	result, err := s.db.Exec(r.Context(), `DELETE FROM book_personal_items WHERE id=$1 AND user_id=$2 AND book_id=$3 AND kind=$4`, r.PathValue("item"), u.ID, book.ID, kind)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "book_item_not_found")
	}
	w.WriteHeader(204)
	return nil
}

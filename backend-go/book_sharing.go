package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) requireBookAccess(r *http.Request, u user, action string) error {
	var edit, manage, personal bool
	err := s.db.QueryRow(r.Context(), `SELECT `+canEditBook+`,`+canManageBook+`,l.personal_owner IS NOT NULL
    FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBook, u.ID, u.Profile, r.PathValue("book")).Scan(&edit, &manage, &personal)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if action == "edit" && edit || action == "manage" && manage || action == "delete" && (personal || u.Profile == "owner") {
		return nil
	}
	return failure(403, "permission_denied")
}

// Source configuration and membership changes never apply to a personal shelf.
func (s *server) requireBookLibraryManager(r *http.Request, u user, library string) error {
	space, err := s.space(r.Context(), u, "book", library)
	if err != nil {
		return err
	}
	if space.Personal {
		return failure(404, "book_library_not_found")
	}
	if !space.CanManage {
		return failure(403, "permission_denied")
	}
	return nil
}

func (s *server) requireBookImport(r *http.Request, u user, library string) error {
	space, err := s.space(r.Context(), u, "book", library)
	if err != nil {
		return err
	}
	if space.Personal || !space.CanManage {
		return failure(403, "permission_denied")
	}
	if space.Mode == "collaboration" {
		return failure(409, "review_required")
	}
	return nil
}

type parsedUploadBook struct {
	title    string
	authors  []string
	chapters []bookChapter
	assets   map[string][]byte
	total    int
	digest   string
}

func parseUploadedBook(ctx context.Context, ext string, data []byte) (parsedUploadBook, error) {
	p := parsedUploadBook{authors: []string{}}
	var err error
	switch ext {
	case ".epub":
		p.title, p.authors, p.chapters, p.assets, err = parseBookEPUBFull(data)
	case ".pdf":
		p.chapters, err = parseBookPDF(ctx, data)
	case ".txt":
		p.chapters, err = parseBookTXT(data)
	default:
		return p, failure(422, "unsupported_ebook_format")
	}
	if err != nil {
		return p, err
	}
	for _, c := range p.chapters {
		for _, b := range c.Blocks {
			p.total += b.CharLen
		}
	}
	hash := sha256.Sum256(data)
	p.digest = hex.EncodeToString(hash[:])
	return p, nil
}

func (s *server) shareBook(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Library string   `json:"library_id"`
		Fields  []string `json:"fields"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Library == "" {
		return failure(422, "invalid_request")
	}
	var title, path, sha string
	var authors []string
	var extra object
	err := s.db.QueryRow(r.Context(), `SELECT b.title,b.path,b.sha256,b.authors,b.extra_metadata FROM books b
        JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$1 AND l.personal_owner=$2 AND b.trashed_at IS NULL AND b.path<>''`,
		r.PathValue("book"), u.ID).Scan(&title, &path, &sha, &authors, &extra)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	selected := object{}
	selectedAuthors := []string{}
	for _, field := range body.Fields {
		switch field {
		case "authors":
			selectedAuthors = authors
		case "tags", "description", "publisher", "language", "series_name", "published_year":
			if val, ok := extra[field]; ok {
				selected[field] = val
			}
		default:
			return failure(422, "invalid_request")
		}
	}
	ext := filepath.Ext(path)
	// Personal uploads always use local, server-managed storage.
	data, err := s.media.ReadFile(path)
	if err != nil {
		return failure(409, "book_file_unavailable")
	}
	parsed, err := parseUploadedBook(r.Context(), ext, data)
	if err != nil {
		return err
	}
	if parsed.digest != sha {
		return failure(409, "book_repair_source_changed")
	}
	description, _ := selected["description"].(string)
	sub := mediaSubmission{Kind: "book", LibraryID: body.Library, SubmitterID: u.ID, Title: title, Author: strings.Join(selectedAuthors, ", "), Description: description,
		FileName: "book" + ext, ContentType: bookContentType(ext), Data: object{"authors": selectedAuthors, "metadata": selected}}
	return s.submitBook(w, r, u, sub, parsed, data, "", true)
}

func (s *server) submitBook(w http.ResponseWriter, r *http.Request, u user, sub mediaSubmission, parsed parsedUploadBook, data []byte, attachID string, sharing bool) error {
	ctx := r.Context()
	space, err := s.space(ctx, u, "book", sub.LibraryID)
	if err != nil {
		return err
	}
	var storageMode string
	var drive bool
	if err = s.db.QueryRow(ctx, `SELECT storage_mode, EXISTS(SELECT FROM drive_book_libraries WHERE library_id=$1)
    FROM book_libraries WHERE id=$1`, sub.LibraryID).Scan(&storageMode, &drive); err != nil {
		return err
	}
	if storageMode != "copy" || sharing && (space.Personal || drive) {
		return failure(409, "book_upload_library_required")
	}
	if drive && u.Profile != "owner" || !drive && !space.CanAdd && !space.Personal {
		return failure(403, "permission_denied")
	}
	if space.Mode == "collaboration" && (attachID != "" || drive) {
		return failure(409, "review_required")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	ext := strings.ToLower(filepath.Ext(sub.FileName))
	dir := id
	if attachID != "" {
		dir = attachID
	}
	sub.Path = filepath.Join("books", sub.LibraryID, dir, id+ext)
	sub.Data["sha256"] = parsed.digest
	var remote *driveUploadedBook
	var rollback func()
	if drive {
		service := &driveService{s: s, client: driveHTTPClient}
		remote, err = service.beginBookUpload(r, u, sub.LibraryID, sub.FileName, sub.ContentType, data)
		if err != nil {
			return err
		}
		sub.Path = "gdrive/" + remote.id + ext
		rollback = func() { service.discardUploadedBook(r, remote) }
	} else {
		root, closeRoot, err := s.bookStorageRoot(ctx, sub.LibraryID)
		if err != nil {
			return err
		}
		defer closeRoot()
		if err = root.MkdirAll(filepath.Dir(sub.Path), 0700); err != nil {
			return err
		}
		f, err := root.OpenFile(sub.Path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return err
		}
		rollback = func() { _ = root.Remove(sub.Path) }
		_, writeErr := f.Write(data)
		if err = errors.Join(writeErr, f.Close()); err != nil {
			rollback()
			return err
		}
	}
	committed := false
	defer func() {
		if !committed {
			rollback()
		}
	}()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	pending := space.Mode == "collaboration"
	if pending {
		id, err = s.enqueueSubmission(ctx, tx, sub)
	} else if attachID != "" {
		id = attachID
		result, e := tx.Exec(ctx, `UPDATE books SET path=$2,sha256=$3,chapters=$4,total_chars=$5,
        reader_revision=gen_random_uuid()::text,metadata_version=metadata_version+1 WHERE id=$1 AND path='' AND trashed_at IS NULL`, id, sub.Path, parsed.digest, parsed.chapters, parsed.total)
		if e != nil {
			return e
		}
		if result.RowsAffected() != 1 {
			return failure(409, "book_ebook_already_attached")
		}
		err = storeBookAssets(ctx, tx, id, parsed.assets)
	} else {
		err = insertUploadedBook(ctx, tx, id, sub, parsed)
	}
	if err != nil {
		return err
	}
	if remote != nil {
		if _, err = tx.Exec(ctx, `INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_size)
        VALUES($1,$2,$3,$4,'ebook',$5)`, sub.LibraryID, remote.id, remote.version, id, len(data)); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	committed = true
	if pending {
		writeJSON(w, 202, object{"status": "pending", "submission_id": id})
	} else {
		writeJSON(w, 201, object{"id": id})
	}
	return nil
}

// Only the public metadata snapshot and independent file survive submission.
// The personal book can be edited or deleted while waiting for approval.
func (s *server) publishSharedBook(ctx context.Context, tx pgx.Tx, sub mediaSubmission) (string, error) {
	root, closeRoot, err := s.bookStorageRoot(ctx, sub.LibraryID)
	if err != nil {
		return "", err
	}
	defer closeRoot()
	data, err := root.ReadFile(sub.Path)
	if err != nil {
		return "", failure(409, "book_file_unavailable")
	}
	ext := filepath.Ext(sub.Path)
	parsed, err := parseUploadedBook(ctx, ext, data)
	if err != nil {
		return "", err
	}
	if sub.Data["sha256"] != parsed.digest {
		return "", failure(409, "book_repair_source_changed")
	}
	id := strings.TrimSuffix(filepath.Base(sub.Path), ext)
	return id, insertUploadedBook(ctx, tx, id, sub, parsed)
}

func insertUploadedBook(ctx context.Context, tx pgx.Tx, id string, sub mediaSubmission, parsed parsedUploadBook) error {
	_, err := tx.Exec(ctx, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,extra_metadata,added_by)
        VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)`, id, sub.LibraryID, sub.Title, sub.Data["authors"], sub.Path, parsed.digest, parsed.chapters, parsed.total, sub.Data["metadata"], sub.SubmitterID)
	if err != nil {
		return err
	}
	return storeBookAssets(ctx, tx, id, parsed.assets)
}

func (s *server) bookTrash(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',b.id,'title',b.title,'library_id',b.library_id)
        FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE b.trashed_at IS NOT NULL AND `+visibleBookLibrary+` AND `+canManageBook+` ORDER BY b.trashed_at DESC,b.id`, u.ID, u.Profile)
	if err != nil {
		return err
	}
	items, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) changeBookAvailability(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	action := r.PathValue("action")
	id := r.PathValue("book")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var lib string
	var manage, mine, used, personal bool
	err = tx.QueryRow(ctx, `SELECT b.library_id,`+canManageBook+`,coalesce(b.added_by=$1,false),b.used_by_other,l.personal_owner IS NOT NULL
        FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE b.id=$3 AND (b.trashed_at IS NOT NULL)=$4 AND `+visibleBookLibrary+` FOR UPDATE OF b`, u.ID, u.Profile, id, action == "restore").Scan(&lib, &manage, &mine, &used, &personal)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if action == "withdraw" {
		if !mine || personal {
			return failure(403, "permission_denied")
		}
		if used {
			return failure(409, "book_already_used")
		}
	} else if !manage {
		return failure(403, "permission_denied")
	}
	if _, err = tx.Exec(ctx, `UPDATE books SET trashed_at=CASE WHEN $2 THEN NULL ELSE now() END WHERE id=$1`, id, action == "restore"); err != nil {
		return err
	}
	if !personal {
		if err = auditSharing(ctx, tx, u, "book", lib, action, id, nil); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

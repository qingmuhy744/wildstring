package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) requireBookAccess(r *http.Request, u user, action string) error {
	var membership mediaSpace
	err := s.db.QueryRow(r.Context(), `SELECT g.role FROM books b
		JOIN book_library_grants g ON g.library_id=b.library_id AND g.user_id=$1
		WHERE b.id=$2 AND b.trashed_at IS NULL`, u.ID, r.PathValue("book")).Scan(&membership.Role)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if action == "edit" && membership.canEdit() || membership.Role == "manager" && (action == "manage" || action == "delete" && u.Profile == "owner") {
		return nil
	}
	return failure(403, "permission_denied")
}

func (s *server) requireBookLibraryManager(r *http.Request, u user, library string) error {
	space, err := s.space(r.Context(), u, "book", library)
	if err != nil {
		return err
	}
	if space.Role != "manager" {
		return failure(403, "permission_denied")
	}
	return nil
}

func ebookExtension(ext string) bool {
	switch ext {
	case ".epub", ".txt", ".pdf", ".mobi", ".azw3":
		return true
	}
	return false
}

type parsedEbook struct {
	extra    object
	cover    []byte
	size     int64
	title    string
	authors  []string
	chapters []bookChapter
	assets   map[string][]byte
	total    int
	digest   string
}

func ebookLimit(ext string) int64 {
	if ext == ".mobi" || ext == ".azw3" {
		return maxMOBIBytes
	}
	return 256 << 20
}

type ebookReader struct {
	ctx context.Context
	io.Reader
}

func (r ebookReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.Reader.Read(p)
}

// Hash the exact bytes staged for parsing. For an existing snapshot dst is nil.
func copyEbook(ctx context.Context, ext string, dst io.Writer, src io.Reader) (int64, string, error) {
	h := sha256.New()
	var out io.Writer = h
	if dst != nil {
		out = io.MultiWriter(dst, h)
	}
	limit := ebookLimit(ext)
	n, err := io.Copy(out, io.LimitReader(ebookReader{ctx, src}, limit+1))
	if err != nil {
		return 0, "", err
	}
	if n > limit {
		return 0, "", failure(413, "ebook_too_large")
	}
	return n, hex.EncodeToString(h.Sum(nil)), nil
}

func parseEbookContent(ctx context.Context, ext string, input io.ReaderAt, size int64) (parsedEbook, error) {
	p := parsedEbook{size: size, authors: []string{}}
	var err error
	switch ext {
	case ".epub":
		p.title, p.authors, p.chapters, p.assets, err = parseBookEPUBReader(input, size)
	case ".mobi", ".azw3":
		err = parseBookMOBIReader(input, size, &p)
	case ".pdf":
		p.chapters, err = parseBookPDF(ctx, io.NewSectionReader(input, 0, size))
	case ".txt":
		p.chapters, err = parseBookTXTReader(input, size)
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
	return p, nil
}

func (s *server) submitBook(w http.ResponseWriter, r *http.Request, u user, sub mediaSubmission, parsed parsedEbook, input io.ReaderAt, attachID string, space mediaSpace) error {
	ctx := r.Context()
	if space.StorageMode != "copy" {
		return failure(409, "book_upload_library_required")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	ext := strings.ToLower(filepath.Ext(sub.FileName))
	dir := id
	if attachID != "" {
		dir = attachID
		sub.Data["attach_id"] = attachID
	}
	sub.Path = filepath.Join("books", sub.LibraryID, dir, id+ext)
	src := io.NewSectionReader(input, 0, parsed.size)
	var remote *driveUploadedBook
	var rollback func()
	if space.StorageBackend == "gdrive" {
		_, parsed.digest, err = copyEbook(ctx, ext, nil, src)
		if err != nil {
			return err
		}
		service := s.drive()
		remote, err = service.beginBookUpload(r, u, sub.LibraryID, sub.FileName, sub.ContentType, input, parsed.size)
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
		var writeErr error
		_, parsed.digest, writeErr = copyEbook(ctx, ext, f, src)
		if err = errors.Join(writeErr, f.Close()); err != nil {
			rollback()
			return err
		}
	}
	sub.Data["sha256"] = parsed.digest
	committed := false
	defer func() {
		if !committed {
			rollback()
		}
	}()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	pending := space.pending()
	if pending {
		id, err = s.enqueueSubmission(ctx, tx, sub)
	} else {
		id, err = s.storeUploadedBook(ctx, tx, id, sub, parsed)
	}
	if err != nil {
		return err
	}
	if remote != nil {
		if _, err = tx.Exec(ctx, `INSERT INTO drive_book_items(library_id,remote_file_id,remote_version,book_id,kind,file_size)
        VALUES($1,$2,$3,$4,'ebook',$5)`, sub.LibraryID, remote.id, remote.version, id, parsed.size); err != nil {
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

func (s *server) publishSharedBook(ctx context.Context, tx pgx.Tx, sub mediaSubmission) (string, error) {
	root, closeRoot, err := s.bookStorageRootWith(ctx, tx, sub.LibraryID)
	if err != nil {
		return "", err
	}
	defer closeRoot()
	file, err := root.Open(sub.Path)
	if err != nil {
		return "", failure(409, "book_file_unavailable")
	}
	defer file.Close()
	ext := filepath.Ext(sub.Path)
	size, digest, err := copyEbook(ctx, ext, nil, file)
	if err != nil {
		return "", err
	}
	if sub.Data["sha256"] != digest {
		return "", failure(409, "book_repair_source_changed")
	}
	parsed, err := parseEbookContent(ctx, ext, file, size)
	if err != nil {
		return "", err
	}
	parsed.digest = digest
	id := strings.TrimSuffix(filepath.Base(sub.Path), ext)
	return s.storeUploadedBook(ctx, tx, id, sub, parsed)
}

func (s *server) storeUploadedBook(ctx context.Context, tx pgx.Tx, id string, sub mediaSubmission, parsed parsedEbook) (string, error) {
	if attachID, ok := sub.Data["attach_id"].(string); ok {
		id = attachID
		result, err := tx.Exec(ctx, `UPDATE books b SET path=$2,ebook_bytes=$7,sha256=$3,chapters=$4,total_chars=$5,
			reader_revision=gen_random_uuid()::text,metadata_version=metadata_version+1
			WHERE id=$1 AND library_id=$6 AND path='' AND trashed_at IS NULL`,
			id, sub.Path, parsed.digest, parsed.chapters, parsed.total, sub.LibraryID, parsed.size)
		if err != nil {
			return "", err
		}
		if result.RowsAffected() != 1 {
			return "", failure(409, "book_ebook_already_attached")
		}
	} else {
		if _, err := tx.Exec(ctx, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars,added_by,ebook_bytes)
			VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)`, id, sub.LibraryID, sub.Title, sub.Data["authors"], sub.Path, parsed.digest, parsed.chapters, parsed.total, sub.SubmitterID, parsed.size); err != nil {
			return "", err
		}
	}
	return id, s.storeEbookResources(ctx, tx, id, sub.LibraryID, parsed)
}

func (s *server) bookTrash(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',b.id,'title',b.title,'library_id',b.library_id)
        FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE b.trashed_at IS NOT NULL AND `+canManageBook+` AND ($3='' OR b.library_id=$3)
		ORDER BY b.trashed_at DESC,b.id`, u.ID, u.Profile, r.URL.Query().Get("library_id"))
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
	var manage, mine, used bool
	err = tx.QueryRow(ctx, `SELECT b.library_id,`+canManageBook+`,coalesce(b.added_by=$1,false),b.used_by_other
        FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE b.id=$3 AND (b.trashed_at IS NOT NULL)=$4 AND `+visibleBookLibrary+` FOR UPDATE OF b`, u.ID, u.Profile, id, action == "restore").Scan(&lib, &manage, &mine, &used)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	if action == "withdraw" {
		if !mine {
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
	if err = auditSharing(ctx, tx, u, "book", lib, action, id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

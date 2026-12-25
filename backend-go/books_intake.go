package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

func canonicalBookPatterns(input []string) ([]string, error) {
	if len(input) > 64 {
		return nil, failure(422, "book_ignore_pattern_limit")
	}
	patterns := []string{}
	seen := map[string]bool{}
	for _, raw := range input {
		value := strings.TrimSpace(raw)
		if value == "" || len([]rune(value)) > 200 {
			return nil, failure(422, "book_ignore_pattern_invalid")
		}
		key := strings.ToLower(value)
		if !seen[key] {
			seen[key] = true
			patterns = append(patterns, value)
		}
	}
	return patterns, nil
}
func bookPatternMatches(name string, patterns []string) bool {
	for _, pattern := range patterns {
		if matched, _ := path.Match(strings.ToLower(pattern), strings.ToLower(filepath.ToSlash(name))); matched {
			return true
		}
		if matched, _ := path.Match(strings.ToLower(pattern), strings.ToLower(filepath.Base(name))); matched {
			return true
		}
		expression := regexp.QuoteMeta(strings.ToLower(pattern))
		expression = strings.ReplaceAll(expression, `\*`, ".*")
		expression = strings.ReplaceAll(expression, `\?`, ".")
		compiled, err := regexp.Compile("^" + expression + "$")
		if err == nil && (compiled.MatchString(strings.ToLower(filepath.ToSlash(name))) || compiled.MatchString(strings.ToLower(filepath.Base(name)))) {
			return true
		}
	}
	return false
}
func (s *server) queueShortBookText(r *http.Request, library string, source bookSource, group string, item bookScanFile, chapters []bookChapter) error {
	var associated *string
	var bookID string
	err := s.db.QueryRow(r.Context(), `SELECT book_id FROM book_audio_groups WHERE library_id=$1 AND source_id=$2 AND source_group=$3`, library, source.ID, group).Scan(&bookID)
	if err == nil {
		associated = &bookID
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	var text strings.Builder
	for _, chapter := range chapters {
		for _, block := range chapter.Blocks {
			if text.Len() > 0 {
				text.WriteByte('\n')
			}
			text.WriteString(block.Text)
			if len([]rune(text.String())) >= 800 {
				break
			}
		}
		if len([]rune(text.String())) >= 800 {
			break
		}
	}
	preview := string([]rune(text.String())[:min(800, len([]rune(text.String())))])
	clean := regexp.MustCompile(`(?i)\[/?[a-z][^\]]{0,100}\]`).ReplaceAllString(preview, "")
	id := importID("book-skipped", source.ID, item.name)
	_, err = s.db.Exec(r.Context(), `INSERT INTO book_skipped_files(id,library_id,source_id,relative_path,book_id,source_size,source_mtime_ns,reason,preview_text,cleaned_preview) VALUES($1,$2,$3,$4,$5,$6,$7,'short_txt', $8,$9) ON CONFLICT(source_id,relative_path) DO UPDATE SET book_id=excluded.book_id,status=CASE WHEN book_skipped_files.source_size<>excluded.source_size OR book_skipped_files.source_mtime_ns<>excluded.source_mtime_ns THEN 'pending' ELSE book_skipped_files.status END,updated_at=CASE WHEN book_skipped_files.source_size<>excluded.source_size OR book_skipped_files.source_mtime_ns<>excluded.source_mtime_ns THEN extract(epoch from now()) ELSE book_skipped_files.updated_at END,source_size=excluded.source_size,source_mtime_ns=excluded.source_mtime_ns,preview_text=excluded.preview_text,cleaned_preview=excluded.cleaned_preview`, id, library, source.ID, item.name, associated, item.size, item.mtime, preview, clean)
	return err
}
func (s *server) bookSkippedFiles(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireClient(r); err != nil {
		return err
	}
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	library := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, library); err != nil {
		return err
	}
	status := r.URL.Query().Get("status")
	if status == "" {
		status = "pending"
	}
	switch status {
	case "pending", "ignored", "absorbed_description", "imported_ebook", "all":
	default:
		return failure(422, "invalid_request")
	}
	limit, offset := 25, 0
	var err error
	if value := r.URL.Query().Get("limit"); value != "" {
		limit, err = strconv.Atoi(value)
		if err != nil || limit < 1 || limit > 100 {
			return failure(422, "invalid_request")
		}
	}
	if value := r.URL.Query().Get("offset"); value != "" {
		offset, err = strconv.Atoi(value)
		if err != nil || offset < 0 {
			return failure(422, "invalid_request")
		}
	}
	book := r.URL.Query().Get("book_id")
	var total, pending int
	if err = s.db.QueryRow(r.Context(), `SELECT COUNT(*) FILTER(WHERE ($3='all' OR status=$3)),COUNT(*) FILTER(WHERE status='pending') FROM book_skipped_files WHERE library_id=$1 AND ($2='' OR book_id=$2)`, library, book, status).Scan(&total, &pending); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,book_id,relative_path,status,reason,source_size,preview_text,cleaned_preview,updated_at FROM book_skipped_files WHERE library_id=$1 AND ($2='' OR book_id=$2) AND ($3='all' OR status=$3) ORDER BY updated_at DESC,id LIMIT $4 OFFSET $5`, library, book, status, limit, offset)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, relative, state, reason, preview, clean string
		var bid *string
		var size int64
		var stamp float64
		if err = rows.Scan(&id, &bid, &relative, &state, &reason, &size, &preview, &clean, &stamp); err != nil {
			return err
		}
		items = append(items, object{"id": id, "book_id": bid, "relative_path": filepath.ToSlash(relative), "status": state, "reason": reason, "file_size": size, "preview_text": preview, "cleaned_preview": clean, "updated_at": stamp})
	}
	if rows.Err() != nil {
		return rows.Err()
	}
	writeJSON(w, 200, object{"items": items, "total": total, "pending_count": pending})
	return nil
}

type bookSkippedResolution struct {
	Action      string  `json:"action"`
	BookID      *string `json:"book_id"`
	Description *string `json:"description"`
	AddPattern  *string `json:"add_pattern"`
}

func (s *server) resolveBookSkippedItem(r *http.Request, u user, library, id string, body bookSkippedResolution) (object, error) {
	var source bookSource
	var relative, status, preview, clean string
	var size, mtime int64
	var associated *string
	err := s.db.QueryRow(r.Context(), `SELECT s.id,s.root,s.watch_enabled,k.relative_path,k.status,k.preview_text,k.cleaned_preview,k.source_size,k.source_mtime_ns,k.book_id FROM book_skipped_files k JOIN book_sources s ON s.id=k.source_id WHERE k.id=$1 AND k.library_id=$2`, id, library).Scan(&source.ID, &source.Root, &source.Watch, &relative, &status, &preview, &clean, &size, &mtime, &associated)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, failure(404, "book_skipped_file_not_found")
	}
	if err != nil {
		return nil, err
	}
	if status != "pending" {
		return nil, failure(409, "book_skipped_file_resolved")
	}
	if body.Action != "ignore" && body.Action != "absorb_description" && body.Action != "import_ebook" {
		return nil, failure(422, "invalid_request")
	}
	target := ""
	if body.BookID != nil {
		target = *body.BookID
	}
	if body.Action == "absorb_description" && target == "" && associated != nil {
		target = *associated
	}
	if target != "" {
		request := r.Clone(r.Context())
		request.SetPathValue("book", target)
		_, _, _, _, _, _, err = s.bookRecord(request, u)
		if err != nil {
			return nil, err
		}
		var same bool
		if err = s.db.QueryRow(r.Context(), `SELECT library_id=$2 FROM books WHERE id=$1`, target, library).Scan(&same); err != nil {
			return nil, err
		}
		if !same {
			return nil, failure(404, "book_not_found")
		}
	}
	switch body.Action {
	case "ignore":
		if body.AddPattern != nil {
			newPatterns, err := canonicalBookPatterns([]string{*body.AddPattern})
			if err != nil || !bookPatternMatches(relative, newPatterns) {
				return nil, failure(422, "book_ignore_pattern_invalid")
			}
			var old []string
			if err = s.db.QueryRow(r.Context(), `SELECT ignore_patterns FROM book_libraries WHERE id=$1`, library).Scan(&old); err != nil {
				return nil, err
			}
			combined, err := canonicalBookPatterns(append(old, newPatterns...))
			if err != nil {
				return nil, err
			}
			if _, err = s.db.Exec(r.Context(), `UPDATE book_libraries SET ignore_patterns=$2,version=version+1 WHERE id=$1`, library, combined); err != nil {
				return nil, err
			}
			if err = s.ignoreMatchingBookPending(r.Context(), library, combined); err != nil {
				return nil, err
			}
		}
		status = "ignored"
	case "absorb_description":
		if target == "" {
			return nil, failure(422, "book_skipped_file_book_required")
		}
		description := clean
		if description == "" {
			description = preview
		}
		if body.Description != nil {
			description = *body.Description
		}
		if strings.TrimSpace(description) == "" || len([]rune(description)) > 4096 {
			return nil, failure(422, "book_skipped_file_description_invalid")
		}
		payload, _ := json.Marshal(object{"description": description})
		request := r.Clone(r.Context())
		request.SetPathValue("book", target)
		request.Body = io.NopCloser(bytes.NewReader(payload))
		recorder := httptest.NewRecorder()
		if err = s.updateBookMetadata(recorder, request, u); err != nil {
			return nil, err
		}
		status = "absorbed_description"
	case "import_ebook":
		root, err := os.OpenRoot(source.Root)
		if err != nil {
			return nil, failure(409, "book_skipped_file_source_changed")
		}
		defer root.Close()
		info, err := fs.Stat(root.FS(), relative)
		if err != nil || !info.Mode().IsRegular() || info.Size() != size || info.ModTime().UnixNano() != mtime {
			return nil, failure(409, "book_skipped_file_source_changed")
		}
		group := filepath.Dir(relative)
		if group == "." {
			group = "./" + strings.TrimSuffix(filepath.Base(relative), filepath.Ext(relative))
		}
		_, _, err = s.scanBookEbook(r, library, source, root, group, bookScanFile{relative, size, mtime}, false, false, true, target)
		if err != nil {
			return nil, err
		}
		if err = s.db.QueryRow(r.Context(), `SELECT book_id FROM book_ebook_sources WHERE source_id=$1 AND source_path=$2`, source.ID, relative).Scan(&target); err != nil {
			return nil, err
		}
		status = "imported_ebook"
	}
	var book any
	if target != "" {
		book = target
	} else if associated != nil {
		book = *associated
	}
	_, err = s.db.Exec(r.Context(), `UPDATE book_skipped_files SET status=$2,book_id=$3,updated_at=extract(epoch from now()) WHERE id=$1`, id, status, book)
	if err != nil {
		return nil, err
	}
	return object{"id": id, "status": status, "book_id": book}, nil
}
func (s *server) resolveBookSkipped(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	library := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, library); err != nil {
		return err
	}
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, library).Scan(&remote); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	var body bookSkippedResolution
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	result, err := s.resolveBookSkippedItem(r, u, library, r.PathValue("item"), body)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}
func (s *server) ignoreMatchingBookPending(ctx context.Context, library string, patterns []string) error {
	rows, err := s.db.Query(ctx, `SELECT id,relative_path FROM book_skipped_files WHERE library_id=$1 AND status='pending'`, library)
	if err != nil {
		return err
	}
	ids := []string{}
	for rows.Next() {
		var id, name string
		if err = rows.Scan(&id, &name); err != nil {
			rows.Close()
			return err
		}
		if bookPatternMatches(name, patterns) {
			ids = append(ids, id)
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	if len(ids) > 0 {
		_, err = s.db.Exec(ctx, `UPDATE book_skipped_files SET status='ignored',updated_at=extract(epoch from now()) WHERE id=ANY($1)`, ids)
	}
	return err
}
func (s *server) batchResolveBookSkipped(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" {
		return failure(403, "permission_denied")
	}
	library := r.PathValue("library")
	if err := s.allowedBookLibrary(r, u, library); err != nil {
		return err
	}
	var remote bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM drive_book_libraries WHERE library_id=$1)`, library).Scan(&remote); err != nil {
		return err
	}
	if remote {
		return failure(409, "remote_storage_local_operation")
	}
	var body struct {
		IDs    []string `json:"item_ids"`
		Action string   `json:"action"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) < 1 || len(body.IDs) > 100 || (body.Action != "ignore" && body.Action != "absorb_description" && body.Action != "import_ebook") {
		return failure(422, "invalid_request")
	}
	seen := map[string]bool{}
	succeeded := []string{}
	skipped := []object{}
	failed := []object{}
	for _, id := range body.IDs {
		if id == "" || len(id) > 100 {
			return failure(422, "invalid_request")
		}
		if seen[id] {
			continue
		}
		seen[id] = true
		_, err := s.resolveBookSkippedItem(r, u, library, id, bookSkippedResolution{Action: body.Action})
		if err == nil {
			succeeded = append(succeeded, id)
			continue
		}
		reason := "batch_item_failed"
		var problem apiError
		if errors.As(err, &problem) {
			reason = problem.code
		}
		switch reason {
		case "book_skipped_file_resolved":
			skipped = append(skipped, object{"item_id": id, "reason": "already_resolved"})
		case "book_skipped_file_book_required":
			skipped = append(skipped, object{"item_id": id, "reason": "book_required"})
		case "book_skipped_file_description_invalid":
			skipped = append(skipped, object{"item_id": id, "reason": "description_invalid"})
		default:
			failed = append(failed, object{"item_id": id, "reason": reason})
		}
	}
	writeJSON(w, 200, object{"action": body.Action, "total": len(seen), "succeeded": succeeded, "skipped": skipped, "failed": failed})
	return nil
}

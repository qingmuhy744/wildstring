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
	"github.com/jackc/pgx/v5/pgconn"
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

var (
	bookBBImage    = regexp.MustCompile(`(?is)\[img(?:=[^\]]*)?\].*?(?:\[/img\]|$)`)
	bookBBTag      = regexp.MustCompile(`(?i)\[/?(?:b|i|u|s|color|size|font|align|center|url|quote)(?:=[^\]\n]*)?\]`)
	bookDisclaimer = regexp.MustCompile(`(?i)^(?:warning:?)$|仅(?:供|用于).{0,20}(?:试听|试读|学习交流|学习和交流)|(?:24|二十四)\s*(?:个\s*)?小时.{0,24}删除|版权(?:归|声明)|如有侵权.{0,20}(?:联系|删除)|原抓作品.{0,12}严禁转载|for (?:preview|evaluation|listening) (?:use |test )?only|only used for listening test|commercial purposes are strictly prohibited|delete .{0,16}within 24 hours|all (?:rights reserved|copyrights belong)`)
)

func cleanBookPreview(preview string) string {
	stripped := bookBBTag.ReplaceAllString(bookBBImage.ReplaceAllString(preview, ""), "")
	var lines []string
	for _, line := range strings.Split(stripped, "\n") {
		if !bookDisclaimer.MatchString(strings.TrimSpace(line)) {
			lines = append(lines, line)
		}
	}
	return strings.TrimSpace(strings.Join(lines, "\n"))
}

// A small TXT alongside audio or subdirectories needs a semantic chapter
// heading to enter the automatic pairing candidates.
func skippedBookText(root *os.Root, item bookScanFile, hasAudio bool) string {
	if item.size >= 16<<10 || !strings.EqualFold(filepath.Ext(item.name), ".txt") {
		return ""
	}
	if !hasAudio {
		entries, _ := fs.ReadDir(root.FS(), filepath.Dir(item.name))
		for _, entry := range entries {
			if entry.IsDir() && !strings.HasPrefix(entry.Name(), ".") {
				hasAudio = true
				break
			}
		}
		if !hasAudio {
			return ""
		}
	}
	data, err := readPortableAsset(root, item.name, 16<<10)
	if err != nil {
		return ""
	}
	text, err := decodeBookTXT(data)
	if err != nil {
		return ""
	}
	text = strings.ReplaceAll(text, "\r\n", "\n")
	for _, line := range strings.Split(text, "\n") {
		if bookTXTLevel(strings.TrimSpace(line)) > 0 {
			return ""
		}
	}
	runes := []rune(strings.TrimSpace(text))
	return string(runes[:min(len(runes), 800)])
}

type bookIntakeDB interface {
	Exec(context.Context, string, ...any) (pgconn.CommandTag, error)
}

func queueShortBookText(ctx context.Context, db bookIntakeDB, library string, source bookSource, group string, item bookScanFile, preview string, requeue bool) error {
	clean := cleanBookPreview(preview)
	id := importID("book-skipped", source.ID, item.name)
	_, err := db.Exec(ctx, `INSERT INTO book_skipped_files(id,library_id,source_id,relative_path,book_id,source_size,source_mtime_ns,reason,preview_text,cleaned_preview) VALUES($1,$2,$3,$4,(SELECT book_id FROM book_audio_groups WHERE library_id=$2 AND source_id=$3 AND source_group=$5),$6,$7,'short_txt', $8,$9) ON CONFLICT(source_id,relative_path) DO UPDATE SET book_id=excluded.book_id,status=CASE WHEN $10 OR book_skipped_files.source_size<>excluded.source_size OR book_skipped_files.source_mtime_ns<>excluded.source_mtime_ns THEN 'pending' ELSE book_skipped_files.status END,updated_at=CASE WHEN $10 OR book_skipped_files.source_size<>excluded.source_size OR book_skipped_files.source_mtime_ns<>excluded.source_mtime_ns THEN extract(epoch from now()) ELSE book_skipped_files.updated_at END,source_size=excluded.source_size,source_mtime_ns=excluded.source_mtime_ns,preview_text=excluded.preview_text,cleaned_preview=excluded.cleaned_preview`, id, library, source.ID, item.name, group, item.size, item.mtime, preview, clean, requeue)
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

func requeueBookText(ctx context.Context, tx pgx.Tx, library, book string) (bool, error) {
	var source bookSource
	var relative string
	var patterns []string
	err := tx.QueryRow(ctx, `SELECT s.id,s.root,e.source_path,l.ignore_patterns FROM book_ebook_sources e JOIN book_sources s ON s.id=e.source_id JOIN book_libraries l ON l.id=s.library_id WHERE e.book_id=$1 AND l.id=$2`, book, library).Scan(&source.ID, &source.Root, &relative, &patterns)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if !strings.EqualFold(filepath.Ext(relative), ".txt") || bookPatternMatches(relative, patterns) {
		return false, nil
	}
	name := strings.ToLower(filepath.Base(relative))
	if name == "desc.txt" || name == "reader.txt" {
		return false, nil
	}
	root, err := os.OpenRoot(source.Root)
	if err != nil {
		return false, nil
	}
	defer root.Close()
	info, err := root.Lstat(relative)
	if err != nil || !info.Mode().IsRegular() {
		return false, nil
	}
	item := bookScanFile{relative, info.Size(), info.ModTime().UnixNano()}
	group := bookAudioSourceGroup(filepath.Dir(relative))
	var hasAudio bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM book_audio_groups WHERE source_id=$1 AND source_group=$2)`, source.ID, group).Scan(&hasAudio); err != nil {
		return false, err
	}
	preview := skippedBookText(root, item, hasAudio)
	if preview == "" {
		return false, nil
	}
	return true, queueShortBookText(ctx, tx, library, source, group, item, preview, true)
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
		_, _, err = s.scanBookEbook(r, library, source, root, group, bookScanFile{relative, size, mtime}, false, true, target)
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

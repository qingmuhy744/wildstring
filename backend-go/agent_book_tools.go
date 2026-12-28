package main

import (
	"encoding/json"
	"net/http"
	"strings"
)

func init() {
	text := object{"type": "string"}
	integer := object{"type": "integer"}
	page := object{"book_library_id": text, "limit": integer, "offset": integer}
	registerExtendedAgentTool("list_book_libraries", "library:read", "List visible book libraries.", true, nil, nil, agentListBookLibraries)
	registerExtendedAgentTool("list_books", "library:read", "Search visible books.", true, object{"book_library_id": text, "limit": integer, "offset": integer, "q": text, "format": object{"type": "string", "enum": []string{"all", "ebook", "audiobook", "both"}}}, nil, agentListBooks)
	book := agentMCPSchemas["get_book_detail"]
	schema := book["inputSchema"].(map[string]any)
	registerExtendedAgentTool("get_book_detail", "library:read", book["description"].(string), true, object(schema["properties"].(map[string]any)), []string{"book_id"}, agentGetBookDetail)
	registerExtendedAgentTool("list_book_skipped_files", "library:manage", "List pending book intake decisions.", true, object{"book_library_id": page["book_library_id"], "book_id": text, "status": text, "limit": integer, "offset": integer}, nil, agentListBookSkipped)
}
func agentBookManage(s *server, r *http.Request, u user) bool {
	return (u.Profile == "owner" || u.Profile == "librarian") && s.agentRequireScope(r, u, "library:manage") == nil
}
func agentListBookLibraries(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct{}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT l.id,l.name,l.auto_pair,l.external_metadata_mode,(SELECT count(*) FROM books b WHERE b.library_id=l.id),EXISTS(SELECT 1 FROM drive_book_libraries d WHERE d.library_id=l.id),(SELECT count(*) FROM book_skipped_files f WHERE f.library_id=l.id AND f.status='pending') FROM book_libraries l WHERE `+visibleBookLibrary+` ORDER BY l.name,l.id`, u.ID, u.Profile)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, name, mode string
		var auto, remote bool
		var count, pending int
		if err = rows.Scan(&id, &name, &auto, &mode, &count, &remote, &pending); err != nil {
			return nil, err
		}
		backend := "local"
		if remote {
			backend = "gdrive"
		}
		item := object{"id": id, "name": name, "storage_backend": backend, "auto_pair": auto, "external_metadata_mode": mode, "book_count": count}
		if agentBookManage(s, r, u) {
			item["pending_skipped_count"] = pending
		}
		items = append(items, item)
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	return object{"items": items, "total": len(items)}, nil
}
func agentBookPage(limit, offset int) (int, int, error) {
	if limit == 0 {
		limit = 50
	}
	if limit < 1 || limit > 100 || offset < 0 || offset > 1000000 {
		return 0, 0, failure(422, "agent_invalid_input")
	}
	return limit, offset, nil
}
func agentBookPublic(s *server, r *http.Request, u user, id string) (object, error) {
	var library, title, path string
	var authors []string
	var chapters []bookChapter
	var total int
	if err := s.db.QueryRow(r.Context(), `SELECT library_id,title,path,authors,chapters,total_chars FROM books WHERE id=$1`, id).Scan(&library, &title, &path, &authors, &chapters, &total); err != nil {
		return nil, err
	}
	item := bookDocument(id, library, title, path, authors, chapters, total, nil)
	if err := s.enrichBookMetadata(r, id, item); err != nil {
		return nil, err
	}
	if err := s.enrichAudioBook(r, u, id, item); err != nil {
		return nil, err
	}
	delete(item, "reading_progress")
	delete(item, "listening_progress")
	delete(item, "progress_status")
	delete(item, "resume_kind")
	delete(item, "overrides")
	delete(item, "locked_fields")
	delete(item, "metadata_version")
	return item, nil
}
func agentListBooks(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		Library string `json:"book_library_id"`
		Limit   int    `json:"limit"`
		Offset  int    `json:"offset"`
		Query   string `json:"q"`
		Format  string `json:"format"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	limit, offset, err := agentBookPage(args.Limit, args.Offset)
	if err != nil {
		return nil, err
	}
	if len([]rune(args.Query)) > 200 {
		return nil, failure(422, "agent_invalid_input")
	}
	if args.Format == "" {
		args.Format = "all"
	}
	switch args.Format {
	case "all", "ebook", "audiobook", "both":
	default:
		return nil, failure(422, "agent_invalid_input")
	}
	if args.Library != "" {
		if err = s.allowedBookLibrary(r, u, args.Library); err != nil {
			return nil, err
		}
	}
	predicate := ` FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE ` + visibleBookLibrary + ` AND ($3='' OR l.id=$3) AND ($4='' OR position(lower($4) in lower(b.title || ' ' || b.authors::text || ' ' || b.extra_metadata::text))>0) AND ($5 NOT IN ('ebook','both') OR b.path<>'') AND ($5 NOT IN ('audiobook','both') OR EXISTS(SELECT 1 FROM book_audio_files f WHERE f.book_id=b.id))`
	query := strings.TrimSpace(args.Query)
	var total int
	if err = s.db.QueryRow(r.Context(), `SELECT count(*)`+predicate, u.ID, u.Profile, args.Library, query, args.Format).Scan(&total); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT b.id`+predicate+` ORDER BY lower(b.title),b.id LIMIT $6 OFFSET $7`, u.ID, u.Profile, args.Library, query, args.Format, limit, offset)
	if err != nil {
		return nil, err
	}
	ids := []string{}
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			rows.Close()
			return nil, err
		}
		ids = append(ids, id)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	items := []object{}
	for _, id := range ids {
		item, e := agentBookPublic(s, r, u, id)
		if e != nil {
			return nil, e
		}
		if agentBookManage(s, r, u) {
			var count int
			if e = s.db.QueryRow(r.Context(), `SELECT count(*) FROM book_skipped_files WHERE book_id=$1 AND status='pending'`, id).Scan(&count); e != nil {
				return nil, e
			}
			item["pending_skipped_count"] = count
		}
		items = append(items, item)
	}
	return object{"items": items, "total": total, "limit": limit, "offset": offset}, nil
}
func agentGetBookDetail(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	var args struct {
		bookTranscriptPage
		Limit  int `json:"chapter_limit"`
		Offset int `json:"chapter_offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	if args.TranscriptChapter != nil {
		if err := s.agentRequireScope(r, u, "books:review"); err != nil {
			return nil, err
		}
		return args.bookTranscriptPage.read(s, r, u)
	}
	if args.JobID != "" || args.TranscriptOffset != 0 || args.TranscriptVersion != nil || args.ReferenceBookID != "" || args.ReferenceRevision != "" || args.ReferenceSpine != nil || args.ReferenceOffset != 0 {
		return nil, failure(422, "agent_invalid_input")
	}
	if args.Limit == 0 {
		args.Limit = 100
	}
	if args.BookID == "" || args.Limit < 1 || args.Limit > 200 || args.Offset < 0 || args.Offset > 1000000 {
		return nil, failure(422, "agent_invalid_input")
	}
	state, digest, err := s.agentBookState(r, u, args.BookID)
	if err != nil {
		return nil, err
	}
	book, err := agentBookPublic(s, r, u, args.BookID)
	if err != nil {
		return nil, err
	}
	chapters := state["chapters"].([]object)
	total := len(chapters)
	start := min(args.Offset, total)
	end := min(start+args.Limit, total)
	manage := agentBookManage(s, r, u)
	skipped := []object{}
	if manage {
		raw, _ := json.Marshal(object{"book_id": args.BookID, "limit": 100})
		v, e := agentListBookSkipped(s, r, u, raw)
		if e != nil {
			return nil, e
		}
		skipped = v.(object)["items"].([]object)
	}
	return object{"book": book, "state_digest": digest, "chapters": chapters[start:end], "chapters_total": total, "chapter_offset": args.Offset, "chapter_limit": args.Limit, "has_more_chapters": end < total, "skipped_files": skipped, "can_manage_skipped": manage}, nil
}
func agentListBookSkipped(s *server, r *http.Request, u user, raw json.RawMessage) (any, error) {
	if !agentBookManage(s, r, u) {
		return nil, failure(403, "permission_denied")
	}
	var args struct {
		Library string `json:"book_library_id"`
		Book    string `json:"book_id"`
		Status  string `json:"status"`
		Limit   int    `json:"limit"`
		Offset  int    `json:"offset"`
	}
	if err := decodeScopedArgs(raw, &args); err != nil {
		return nil, err
	}
	limit, offset, err := agentBookPage(args.Limit, args.Offset)
	if err != nil {
		return nil, err
	}
	if args.Status == "" {
		args.Status = "pending"
	}
	switch args.Status {
	case "pending", "ignored", "absorbed_description", "imported_ebook", "all":
	default:
		return nil, failure(422, "agent_invalid_input")
	}
	if args.Library != "" {
		if err = s.allowedBookLibrary(r, u, args.Library); err != nil {
			return nil, err
		}
	}
	if args.Book != "" {
		state, _, e := s.agentBookState(r, u, args.Book)
		if e != nil {
			return nil, e
		}
		library := state["library_id"].(string)
		if args.Library != "" && args.Library != library {
			return nil, failure(404, "book_not_found")
		}
		args.Library = library
	}
	predicate := ` FROM book_skipped_files f JOIN book_libraries l ON l.id=f.library_id WHERE ` + visibleBookLibrary + ` AND ($3='' OR f.library_id=$3) AND ($4='' OR f.book_id=$4) AND ($5='all' OR f.status=$5)`
	var total int
	if err = s.db.QueryRow(r.Context(), `SELECT count(*)`+predicate, u.ID, u.Profile, args.Library, args.Book, args.Status).Scan(&total); err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT f.id,f.library_id,f.book_id,f.relative_path,f.status,f.reason,f.source_size,f.preview_text,f.cleaned_preview,f.updated_at`+predicate+` ORDER BY f.updated_at DESC,f.id LIMIT $6 OFFSET $7`, u.ID, u.Profile, args.Library, args.Book, args.Status, limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var id, library, path, status, reason, preview, clean string
		var book *string
		var size int64
		var updated float64
		if err = rows.Scan(&id, &library, &book, &path, &status, &reason, &size, &preview, &clean, &updated); err != nil {
			return nil, err
		}
		items = append(items, object{"id": id, "library_id": library, "book_id": book, "relative_path": path, "status": status, "reason": reason, "file_size": size, "preview_text": preview, "cleaned_preview": clean, "updated_at": updated})
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	return object{"items": items, "total": total, "limit": limit, "offset": offset}, nil
}

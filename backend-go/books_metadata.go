package main

import (
	"encoding/json"
	"net/http"
	"sort"
	"strings"
)

var bookMetadataFields = map[string]string{"title": "text", "subtitle": "nullable", "authors": "list", "narrators": "list", "series_name": "nullable", "series_index": "number", "publisher": "nullable", "published_year": "year", "language": "nullable", "isbn10": "nullable", "isbn13": "nullable", "description": "nullable", "tags": "list"}

func (s *server) enrichBookMetadata(r *http.Request, id string, item object) error {
	var extra object
	var version int
	var cover *string
	if err := s.db.QueryRow(r.Context(), `SELECT extra_metadata,metadata_version,cover_path FROM books WHERE id=$1`, id).Scan(&extra, &version, &cover); err != nil {
		return err
	}
	item["metadata_version"] = version
	item["has_cover"] = cover != nil
	for key, value := range extra {
		if key == "series_origin" {
			continue
		}
		item[key] = value
	}
	if _, ok := item["locked_fields"]; !ok {
		item["locked_fields"] = []string{}
	}
	if _, ok := item["overrides"]; !ok {
		item["overrides"] = object{}
	}
	return nil
}
func (s *server) getBookMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	id, title, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var authors []string
	if err = s.db.QueryRow(r.Context(), `SELECT authors FROM books WHERE id=$1`, id).Scan(&authors); err != nil {
		return err
	}
	item := object{"title": title, "authors": authors, "narrators": []string{}, "subtitle": nil, "series_name": nil, "series_index": nil, "publisher": nil, "published_year": nil, "language": nil, "isbn10": nil, "isbn13": nil, "description": nil, "tags": []string{}, "locked_fields": []string{}, "overrides": object{}}
	if err = s.enrichBookMetadata(r, id, item); err != nil {
		return err
	}
	writeJSON(w, 200, item)
	return nil
}
func (s *server) updateBookMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" && u.Profile != "librarian" && u.Profile != "editor" {
		return failure(403, "permission_denied")
	}
	id, _, _, _, _, _, err := s.bookRecord(r, u)
	if err != nil {
		return err
	}
	var values map[string]json.RawMessage
	if err = readJSON(w, r, &values); err != nil {
		return err
	}
	var expected *int
	changes := object{}
	var requestedLocks []string
	hasLocks := false
	for key, raw := range values {
		if key == "metadata_version" {
			var version int
			if string(raw) == "null" || json.Unmarshal(raw, &version) != nil || version < 1 {
				return failure(422, "invalid_request")
			}
			expected = &version
			continue
		}
		if key == "locked_fields" {
			hasLocks = true
			if string(raw) == "null" {
				requestedLocks = nil
				continue
			}
			if json.Unmarshal(raw, &requestedLocks) != nil || len(requestedLocks) > 32 {
				return failure(422, "invalid_request")
			}
			for _, field := range requestedLocks {
				if _, ok := bookMetadataFields[field]; !ok {
					return failure(422, "invalid_request")
				}
			}
			continue
		}
		kind, ok := bookMetadataFields[key]
		if !ok {
			return failure(422, "invalid_request")
		}
		if string(raw) == "null" {
			if key == "title" {
				continue
			}
			if kind == "list" {
				changes[key] = []string{}
			} else {
				changes[key] = nil
			}
			continue
		}
		switch kind {
		case "text", "nullable":
			var v string
			if json.Unmarshal(raw, &v) != nil || len([]rune(v)) > 4096 {
				return failure(422, "invalid_request")
			}
			v = strings.TrimSpace(v)
			if key == "title" && v == "" {
				return failure(422, "invalid_request")
			}
			changes[key] = v
		case "list":
			var v []string
			if json.Unmarshal(raw, &v) != nil || len(v) > 64 {
				return failure(422, "invalid_request")
			}
			for i := range v {
				v[i] = strings.TrimSpace(v[i])
				if len([]rune(v[i])) > 4096 {
					return failure(422, "invalid_request")
				}
			}
			changes[key] = v
		case "number", "year":
			var v float64
			if json.Unmarshal(raw, &v) != nil || v < 0 || v > 9999 || (kind == "year" && v != float64(int(v))) {
				return failure(422, "invalid_request")
			}
			changes[key] = v
		}
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	var version int
	var extra object
	if err = tx.QueryRow(r.Context(), `SELECT metadata_version,extra_metadata FROM books WHERE id=$1 FOR UPDATE`, id).Scan(&version, &extra); err != nil {
		return err
	}
	if expected != nil && *expected != version {
		return failure(409, "book_metadata_version_conflict")
	}
	if len(changes) == 0 && !hasLocks {
		if err = tx.Commit(r.Context()); err != nil {
			return err
		}
		return s.getBookMetadata(w, r, u)
	}
	locks := map[string]bool{}
	if prior, ok := extra["locked_fields"].([]any); ok {
		for _, item := range prior {
			if key, ok := item.(string); ok {
				locks[key] = true
			}
		}
	}
	if hasLocks {
		locks = map[string]bool{}
		for _, field := range requestedLocks {
			locks[field] = true
		}
	}
	overrides := object{}
	if prior, ok := extra["overrides"].(map[string]any); ok {
		for k, v := range prior {
			overrides[k] = v
		}
	}
	for key, value := range changes {
		locks[key] = true
		overrides[key] = value
		if key != "title" && key != "authors" {
			extra[key] = value
		}
	}
	fields := make([]string, 0, len(locks))
	for field := range locks {
		fields = append(fields, field)
	}
	sort.Strings(fields)
	extra["locked_fields"] = fields
	extra["overrides"] = overrides
	var title any
	var authors any
	if value, ok := changes["title"]; ok {
		title = value
	}
	if value, ok := changes["authors"]; ok {
		authors = value
	}
	_, err = tx.Exec(r.Context(), `UPDATE books SET title=COALESCE($2,title),authors=COALESCE($3,authors),extra_metadata=$4,metadata_version=metadata_version+1 WHERE id=$1`, id, title, authors, extra)
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.exportChangedBook(r, id)
	return s.getBookMetadata(w, r, u)
}

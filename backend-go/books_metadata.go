package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

var bookMetadataFields = map[string]string{"title": "text", "subtitle": "nullable", "authors": "list", "narrators": "list", "series_name": "nullable", "series_index": "number", "publisher": "nullable", "published_year": "year", "language": "nullable", "isbn10": "nullable", "isbn13": "nullable", "description": "nullable", "tags": "list"}

func applyBookMetadata(item, extra object, version int, hasCover bool) {
	item["metadata_version"] = version
	item["has_cover"] = hasCover
	for key, value := range extra {
		if key == "series_origin" {
			continue
		}
		item[key] = value
	}
}

func (s *server) getBookMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	var title string
	var authors []string
	var extra object
	var version int
	var hasCover bool
	err := s.db.QueryRow(r.Context(), `SELECT b.title,b.authors,b.extra_metadata,b.metadata_version,b.cover_path IS NOT NULL
        FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$3 AND `+visibleBook,
		u.ID, u.Profile, r.PathValue("book")).Scan(&title, &authors, &extra, &version, &hasCover)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "book_not_found")
	}
	if err != nil {
		return err
	}
	item := object{"title": title, "authors": authors, "narrators": []string{}, "subtitle": nil, "series_name": nil, "series_index": nil, "publisher": nil, "published_year": nil, "language": nil, "isbn10": nil, "isbn13": nil, "description": nil, "tags": []string{}, "locked_fields": []string{}, "overrides": object{}}
	applyBookMetadata(item, extra, version, hasCover)
	writeJSON(w, 200, item)
	return nil
}
func (s *server) updateBookMetadata(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requireBookAccess(r, u, "edit"); err != nil {
		return err
	}
	id := r.PathValue("book")
	var values map[string]json.RawMessage
	if err := readJSON(w, r, &values); err != nil {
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
	var previousTitle, library string
	var previousAuthors []string
	var personal bool
	if err = tx.QueryRow(r.Context(), `SELECT b.metadata_version,b.extra_metadata,b.title,b.authors,b.library_id,l.personal_owner IS NOT NULL
        FROM books b JOIN book_libraries l ON l.id=b.library_id WHERE b.id=$1 FOR UPDATE OF b`, id).Scan(&version, &extra, &previousTitle, &previousAuthors, &library, &personal); err != nil {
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
	before := object{"locked_fields": extra["locked_fields"]}
	for key := range changes {
		switch key {
		case "authors":
			before[key] = previousAuthors
		case "title":
			before[key] = previousTitle
		default:
			before[key] = extra[key]
		}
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
	if !personal {
		changes["locked_fields"] = fields
		if err = auditSharing(r.Context(), tx, u, "book", library, "metadata", id, object{"before": before, "after": changes}); err != nil {
			return err
		}
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.exportChangedBook(r, id)
	return s.getBookMetadata(w, r, u)
}

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"

	"github.com/jackc/pgx/v5"
)

func (s *server) batchBooks(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		BookIDs  []string         `json:"book_ids"`
		Action   string           `json:"action"`
		Metadata *json.RawMessage `json:"metadata"`
		Carrier  *string          `json:"carrier"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.BookIDs) < 1 || len(body.BookIDs) > 100 {
		return failure(422, "invalid_request")
	}
	seen := map[string]bool{}
	ids := []string{}
	for _, id := range body.BookIDs {
		if id == "" || len(id) > 100 {
			return failure(422, "invalid_request")
		}
		if !seen[id] {
			seen[id] = true
			ids = append(ids, id)
		}
	}
	var metadata map[string]json.RawMessage
	tagMode := "replace"
	switch body.Action {
	case "metadata":
		if body.Metadata == nil || body.Carrier != nil || json.Unmarshal(*body.Metadata, &metadata) != nil {
			return failure(422, "invalid_request")
		}
		for key := range metadata {
			switch key {
			case "authors", "narrators", "series_name", "publisher", "language", "tags":
			case "tags_mode":
				if json.Unmarshal(metadata[key], &tagMode) != nil || (tagMode != "replace" && tagMode != "add" && tagMode != "remove") {
					return failure(422, "invalid_request")
				}
				delete(metadata, key)
			default:
				return failure(422, "invalid_request")
			}
		}
		if len(metadata) == 0 || (tagMode != "replace" && metadata["tags"] == nil) {
			return failure(422, "invalid_request")
		}
	case "delete", "rescan", "remove_carrier":
		if body.Metadata != nil {
			return failure(422, "invalid_request")
		}
		if body.Action == "remove_carrier" {
			if body.Carrier == nil || (*body.Carrier != "ebook" && *body.Carrier != "audiobook") {
				return failure(422, "invalid_request")
			}
		} else if body.Carrier != nil {
			return failure(422, "invalid_request")
		}
	case "mark_complete", "clear_progress":
		if body.Metadata != nil || body.Carrier != nil {
			return failure(422, "invalid_request")
		}
	default:
		return failure(422, "invalid_request")
	}
	if body.Action != "mark_complete" && body.Action != "clear_progress" {
		var found, libraries int
		if err := s.db.QueryRow(r.Context(), `SELECT count(*),count(DISTINCT b.library_id)
			FROM books b JOIN book_libraries l ON l.id=b.library_id
			WHERE `+visibleBook+` AND b.id=ANY($3)`, u.ID, u.Profile, ids).Scan(&found, &libraries); err != nil {
			return err
		}
		if found != len(ids) {
			return failure(404, "book_not_found")
		}
		if libraries != 1 {
			return failure(422, "library_required")
		}
	}
	requeued := 0
	succeeded := []string{}
	skipped := []object{}
	failed := []object{}
	for _, id := range ids {
		request := r.Clone(r.Context())
		request.SetPathValue("book", id)
		var handler actorHandler
		switch body.Action {
		case "delete":
			handler = s.deleteBook
		case "rescan":
			handler = s.rescanBook
		case "remove_carrier":
			request.SetPathValue("carrier", *body.Carrier)
			handler = s.removeBookCarrier
		case "mark_complete":
			handler = s.completeBookProgress
		case "clear_progress":
			handler = s.clearBookProgress
		case "metadata":
			changes := map[string]json.RawMessage{}
			for k, v := range metadata {
				changes[k] = v
			}
			if tagMode != "replace" {
				var current []string
				err := s.db.QueryRow(r.Context(), `SELECT COALESCE(extra_metadata->'tags','[]'::jsonb) FROM books WHERE id=$1`, id).Scan(&current)
				if err != nil && !errors.Is(err, pgx.ErrNoRows) {
					failed = append(failed, object{"book_id": id, "reason": "batch_item_failed"})
					continue
				}
				var wanted []string
				if json.Unmarshal(changes["tags"], &wanted) != nil {
					failed = append(failed, object{"book_id": id, "reason": "invalid_request"})
					continue
				}
				set := map[string]bool{}
				for _, v := range wanted {
					set[v] = true
				}
				next := []string{}
				if tagMode == "add" {
					set = map[string]bool{}
					for _, v := range append(current, wanted...) {
						if !set[v] {
							set[v] = true
							next = append(next, v)
						}
					}
				} else {
					for _, v := range current {
						if !set[v] {
							next = append(next, v)
						}
					}
				}
				changes["tags"], _ = json.Marshal(next)
			}
			data, _ := json.Marshal(changes)
			request.Body = io.NopCloser(bytes.NewReader(data))
			handler = s.updateBookMetadata
		}
		recorder := httptest.NewRecorder()
		err := handler(recorder, request, u)
		if err == nil && recorder.Code < 400 {
			if body.Action == "remove_carrier" {
				var result struct {
					Requeued bool `json:"requeued_skipped"`
				}
				if err := json.Unmarshal(recorder.Body.Bytes(), &result); err != nil {
					return err
				}
				if result.Requeued {
					requeued++
				}
			}
			succeeded = append(succeeded, id)
			continue
		}
		reason := "batch_item_failed"
		var problem apiError
		if errors.As(err, &problem) {
			reason = problem.code
		}
		if body.Action == "rescan" && reason == "remote_storage_local_operation" {
			skipped = append(skipped, object{"book_id": id, "reason": "remote_library"})
		} else if body.Action == "remove_carrier" && reason == "book_carrier_removal_invalid" {
			skipped = append(skipped, object{"book_id": id, "reason": "single_carrier"})
		} else {
			failed = append(failed, object{"book_id": id, "reason": reason})
		}
	}
	writeJSON(w, 200, object{"action": body.Action, "total": len(ids), "succeeded": succeeded, "skipped": skipped, "failed": failed, "requeued_skipped_count": requeued})
	return nil
}

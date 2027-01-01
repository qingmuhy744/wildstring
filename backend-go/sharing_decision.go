package main

import (
	"net/http"
	"path/filepath"
	"strings"
)

func (s *server) submissionDecision(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int    `json:"version"`
		Title   string `json:"title"`
		Reason  string `json:"reason"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	body.Title = strings.TrimSpace(body.Title)
	body.Reason = strings.TrimSpace(body.Reason)
	if len([]rune(body.Title)) > 500 || len([]rune(body.Reason)) > 1000 {
		return failure(422, "invalid_submission")
	}
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	v, doc, err := s.reviewAccess(r, u, tx, true)
	if err != nil {
		return err
	}
	if body.Version != v.Version {
		return failure(409, "submission_version_conflict")
	}
	action := r.PathValue("action")
	var published string
	previousTitle := v.Title
	switch action {
	case "withdraw":
		if doc["can_withdraw"] != true {
			return failure(403, "permission_denied")
		}
		v.Status = "withdrawn"
	case "resolve", "edit", "resubmit":
		if doc["can_"+action] != true {
			return failure(403, "permission_denied")
		}
		if body.Title == "" {
			return failure(422, "invalid_submission")
		}
		v.Title, v.Status, v.Reason = body.Title, "pending", ""
		if action == "resolve" {
			v.Data["resolved"] = true
		}
	case "approve", "return":
		if doc["can_review"] != true {
			return failure(403, "permission_denied")
		}
		if action == "return" {
			if body.Reason == "" {
				return failure(422, "return_reason_required")
			}
			v.Status, v.Reason = "returned", body.Reason
		} else {
			v.Status = "published"
		}
	default:
		return failure(404, "route_not_found")
	}
	if v.Status == "published" || action == "resolve" {
		var role string
		t := sharingTables[v.Kind]
		e := tx.QueryRow(ctx, "SELECT g.role FROM "+t.grants+" g JOIN users u ON u.id=g.user_id WHERE u.enabled AND g.user_id=$1 AND g.library_id=$2", v.SubmitterID, v.LibraryID).Scan(&role)
		if e != nil || role == "viewer" || (v.Kind == "book" && v.Data["attach_id"] != nil && role == "contributor") {
			return failure(409, "submission_access_changed")
		}
		if action == "approve" || role == "manager" || v.Data["review_required"] == false {
			switch v.Kind {
			case "music":
				published, err = s.publishMusic(ctx, tx, v.mediaSubmission)
			case "book":
				published, err = s.publishSharedBook(ctx, tx, v.mediaSubmission)
			case "podcast":
				published, err = s.publishPodcast(ctx, tx, v.mediaSubmission)
			}
			if err != nil {
				return err
			}
			v.Status = "published"
		}
	}
	v.Version++
	_, err = tx.Exec(ctx, `UPDATE media_submissions SET status=$2,reason=$3,title=$4,version=$5,data=$6,updated_at=now() WHERE id=$1`, v.ID, v.Status, v.Reason, v.Title, v.Version, v.Data)
	if err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, v.Kind, v.LibraryID, action, v.ID, object{"version": v.Version, "previous_title": previousTitle, "title": v.Title, "reason": v.Reason, "published_id": published}); err != nil {
		return err
	}
	if err = notifySubmission(ctx, tx, v.mediaSubmission); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if v.Status == "published" {
		if v.Kind == "podcast" {
			s.schedulePodcastArtwork(published)
		} else if v.Kind == "music" {
			s.providerWake.notify()
		}
		s.invalidateCatalogCache()
	}
	if v.Kind == "music" && (v.Status == "published" || v.Status == "withdrawn") {
		_ = s.media.RemoveAll(filepath.Join("submissions", v.ID))
	}
	if v.Kind == "book" && v.Status == "withdrawn" {
		if root, closeRoot, e := s.bookStorageRoot(ctx, v.LibraryID); e == nil {
			defer closeRoot()
			_ = root.Remove(v.Path)
			_ = root.Remove(filepath.Dir(v.Path))
		}
	}
	writeJSON(w, 200, object{"ok": true, "published_id": published})
	return nil
}

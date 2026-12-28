package main

import (
	"net/http"
	"path/filepath"
	"slices"
	"strings"
)

func (s *server) submissionDecision(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version int    `json:"version"`
		Token   string `json:"preview_token"`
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
	tx, err := s.db.Begin(ctx)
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
		if !slices.Contains(v.Editors, u.ID) {
			v.Editors = append(v.Editors, u.ID)
		}
	case "approve", "return":
		if v.SubmitterID == u.ID || slices.Contains(v.Editors, u.ID) {
			return failure(403, "self_review_forbidden")
		}
		if doc["can_review"] != true {
			return failure(403, "permission_denied")
		}
		var previewed bool
		if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM media_submission_previews WHERE submission_id=$1 AND user_id=$2 AND version=$3 AND token=$4 AND opened)`, v.ID, u.ID, v.Version, body.Token).Scan(&previewed); err != nil {
			return err
		}
		if !previewed {
			return failure(409, "preview_required")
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
		var author user
		author.ID = v.SubmitterID
		if err = tx.QueryRow(ctx, "SELECT profile,enabled FROM users WHERE id=$1", author.ID).Scan(&author.Profile, &author.Enabled); err != nil {
			return err
		}
		a, e := readSpace(tx.QueryRow(ctx, spaceQuery(sharingTables[v.Kind])+` AND l.id=$3`, author.ID, author.Profile, v.LibraryID), v.Kind, author)
		if e != nil || !author.Enabled || !a.CanAdd {
			return failure(409, "submission_access_changed")
		}
		if action == "approve" || a.Mode == "family" && v.Data["review_required"] == false {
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
	_, err = tx.Exec(ctx, `UPDATE media_submissions SET status=$2,reason=$3,title=$4,version=$5,editors=$6,data=$7,updated_at=now() WHERE id=$1`, v.ID, v.Status, v.Reason, v.Title, v.Version, v.Editors, v.Data)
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
		s.invalidateCatalogCache()
	}
	if v.Kind == "music" && (v.Status == "published" || v.Status == "withdrawn") {
		_ = s.media.Remove(v.Path)
		_ = s.media.Remove(filepath.Dir(v.Path))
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

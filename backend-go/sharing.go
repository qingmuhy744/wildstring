package main

import (
	"context"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

type mediaSpace struct {
	Kind         string `json:"kind"`
	ID           string `json:"id"`
	Name         string `json:"name"`
	Mode         string `json:"mode"`
	CanAdd       bool   `json:"can_add"`
	CanEdit      bool   `json:"can_edit"`
	CanManage    bool   `json:"can_manage"`
	CanReview    bool   `json:"can_review"`
	CanConfigure bool   `json:"can_configure"`
	Personal     bool   `json:"personal"`
}

type mediaSubmission struct {
	ID, Kind, LibraryID, SubmitterID string
	Title, Author, Description       string
	FileName, Path, ContentType      string
	Status, Reason                   string
	Version                          int
	Editors                          []string
	Data                             object
}

// These are the only identifiers interpolated in the membership queries.
type spaceTables struct{ libraries, grants, visible, personal string }

var sharingTables = map[string]spaceTables{
	"music":   {"libraries", "user_library_access", allowedLibrary, "false"},
	"book":    {"book_libraries", "book_library_grants", visibleBookLibrary, "l.personal_owner IS NOT NULL"},
	"podcast": {"podcast_directories", "podcast_directory_members", `($2='owner' OR g.user_id IS NOT NULL)`, "false"},
}

func (s *server) registerSharing(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/sharing", s.protected(s.sharingHome))
	mux.HandleFunc("GET /api/v1/sharing/{kind}/{library}/members", s.protected(s.sharingMembers))
	mux.HandleFunc("PUT /api/v1/sharing/{kind}/{library}/members/{member}", s.protected(s.changeSharingMember))
	mux.HandleFunc("PUT /api/v1/sharing/{kind}/{library}/mode", s.protected(s.changeSharingMode))
	mux.HandleFunc("GET /api/v1/sharing/submissions/{submission}", s.protected(s.submissionDetail))
	mux.HandleFunc("GET /api/v1/sharing/submissions/{submission}/preview", s.protected(s.submissionPreview))
	mux.HandleFunc("POST /api/v1/sharing/submissions/{submission}/{action}", s.protected(s.submissionDecision))
	mux.HandleFunc("POST /api/v1/podcasts/{show}/share", s.protected(s.sharePodcast))
	mux.HandleFunc("DELETE /api/v1/sharing/podcasts/{show}", s.protected(s.unsharePodcast))
}

func auditSharing(ctx context.Context, tx pgx.Tx, u user, kind, library, action, target string, detail object) error {
	if detail == nil {
		detail = object{}
	}
	_, err := tx.Exec(ctx, `INSERT INTO media_sharing_history(kind,library_id,actor_id,action,target_id,detail) VALUES($1,$2,$3,$4,$5,$6)`, kind, library, u.ID, action, target, detail)
	return err
}

func spaceQuery(t spaceTables) string {
	return `SELECT l.id,l.name,l.mode,` + t.personal + `,coalesce(g.can_add,false),coalesce(g.can_edit,false),coalesce(g.can_manage,false),coalesce(g.can_review,false)
 FROM ` + t.libraries + ` l LEFT JOIN ` + t.grants + ` g ON g.library_id=l.id AND g.user_id=$1 WHERE ` + t.visible
}

func readSpace(row pgx.Row, kind string, u user) (mediaSpace, error) {
	a := mediaSpace{Kind: kind}
	err := row.Scan(&a.ID, &a.Name, &a.Mode, &a.Personal, &a.CanAdd, &a.CanEdit, &a.CanManage, &a.CanReview)
	if errors.Is(err, pgx.ErrNoRows) {
		return a, failure(404, "library_not_found")
	}
	if err != nil {
		return a, err
	}
	a.CanConfigure = u.Profile == "owner" && !a.Personal
	a.CanManage = a.CanConfigure || a.Personal || a.CanManage
	a.CanEdit = a.CanManage || a.CanEdit
	a.CanAdd = a.CanManage || a.CanAdd
	a.CanReview = a.CanConfigure || a.CanReview
	return a, nil
}

func (s *server) space(ctx context.Context, u user, kind, id string) (mediaSpace, error) {
	t, ok := sharingTables[kind]
	if !ok {
		return mediaSpace{}, failure(404, "library_not_found")
	}
	return readSpace(s.db.QueryRow(ctx, spaceQuery(t)+` AND l.id=$3`, u.ID, u.Profile, id), kind, u)
}

func (s *server) managedSpace(r *http.Request, u user) (mediaSpace, error) {
	a, err := s.space(r.Context(), u, r.PathValue("kind"), r.PathValue("library"))
	if err != nil {
		return a, err
	}
	if !a.CanManage || a.Personal {
		return a, failure(403, "permission_denied")
	}
	return a, nil
}

func (s *server) changeSharingMode(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	a, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	var in struct {
		Mode string `json:"mode"`
	}
	if err = readJSON(w, r, &in); err != nil {
		return err
	}
	if in.Mode != "family" && in.Mode != "collaboration" {
		return failure(422, "invalid_sharing_mode")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if in.Mode == "collaboration" && a.Kind != "podcast" {
		var compatible bool
		query := `SELECT NOT EXISTS(SELECT FROM drive_music_libraries WHERE library_id=$1) AND NOT EXISTS(SELECT FROM music_library_storage WHERE library_id=$1 AND mode<>'copy')`
		if a.Kind == "book" {
			query = `SELECT storage_mode='copy' AND NOT EXISTS(SELECT FROM drive_book_libraries WHERE library_id=$1) FROM book_libraries WHERE id=$1`
		}
		if err = tx.QueryRow(ctx, query, a.ID).Scan(&compatible); err != nil {
			return err
		}
		if !compatible {
			return failure(409, "local_copy_required")
		}
	}
	if _, err = tx.Exec(ctx, `UPDATE `+sharingTables[a.Kind].libraries+` SET mode=$2 WHERE id=$1`, a.ID, in.Mode); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, a.Kind, a.ID, "mode", a.ID, object{"before": a.Mode, "after": in.Mode}); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) sharingMembers(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',u.id,'username',u.username,'member',g.user_id IS NOT NULL,
  'can_add',coalesce(g.can_add,false),'can_edit',coalesce(g.can_edit,false),'can_manage',coalesce(g.can_manage,false),'can_review',coalesce(g.can_review,false))
  FROM users u LEFT JOIN `+sharingTables[a.Kind].grants+` g ON g.user_id=u.id AND g.library_id=$1
  WHERE u.profile<>'owner' AND u.enabled AND ($2 OR g.user_id IS NOT NULL) ORDER BY lower(u.username),u.id`, a.ID, a.CanConfigure)
	if err != nil {
		return err
	}
	members, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"members": members})
	return nil
}

func (s *server) changeSharingMember(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	var in struct {
		Member *bool `json:"member"`
		Add    *bool `json:"can_add"`
		Edit   *bool `json:"can_edit"`
		Manage *bool `json:"can_manage"`
		Review *bool `json:"can_review"`
	}
	if err = readJSON(w, r, &in); err != nil {
		return err
	}
	if in.Add == nil {
		return failure(422, "invalid_library_access")
	}
	full := in.Member != nil || in.Edit != nil || in.Manage != nil || in.Review != nil
	if full && !a.CanConfigure {
		return failure(403, "owner_required")
	}
	if full && (in.Member == nil || in.Edit == nil || in.Manage == nil || in.Review == nil) {
		return failure(422, "invalid_library_access")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	member := r.PathValue("member")
	var eligible bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM users WHERE id=$1 AND profile<>'owner' AND enabled)`, member).Scan(&eligible); err != nil {
		return err
	}
	if !eligible {
		return failure(404, "user_not_found")
	}
	table := sharingTables[a.Kind].grants
	detail := object{"can_add": *in.Add}
	if !full {
		tag, e := tx.Exec(ctx, `UPDATE `+table+` SET can_add=$3 WHERE library_id=$1 AND user_id=$2`, a.ID, member, *in.Add)
		if e != nil {
			return e
		}
		if tag.RowsAffected() == 0 {
			return failure(403, "library_access_required")
		}
	} else {
		detail = object{"member": *in.Member, "can_add": *in.Add, "can_edit": *in.Edit, "can_manage": *in.Manage, "can_review": *in.Review}
		if !*in.Member {
			_, err = tx.Exec(ctx, `DELETE FROM `+table+` WHERE library_id=$1 AND user_id=$2`, a.ID, member)
		} else {
			_, err = tx.Exec(ctx, `INSERT INTO `+table+`(library_id,user_id,can_add,can_edit,can_manage,can_review) VALUES($1,$2,$3,$4,$5,$6)
    ON CONFLICT(library_id,user_id) DO UPDATE SET can_add=excluded.can_add,can_edit=excluded.can_edit,can_manage=excluded.can_manage,can_review=excluded.can_review`, a.ID, member, *in.Add, *in.Edit, *in.Manage, *in.Review)
		}
		if err != nil {
			return err
		}
		if a.Kind == "music" {
			if _, err = tx.Exec(ctx, `INSERT INTO library_access_versions(user_id,version) VALUES($1,2) ON CONFLICT(user_id) DO UPDATE SET version=library_access_versions.version+1`, member); err != nil {
				return err
			}
		}
	}
	if err = auditSharing(ctx, tx, u, a.Kind, a.ID, "membership", member, detail); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.invalidateCatalogCache()
	writeJSON(w, 200, object{"ok": true})
	return nil
}

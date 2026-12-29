package main

import (
	"context"
	"errors"
	"net/http"

	"github.com/jackc/pgx/v5"
)

type mediaSpace struct {
	Kind                string `json:"kind"`
	ID                  string `json:"id"`
	Name                string `json:"name"`
	Role                string `json:"role"`
	Displayed           bool   `json:"displayed"`
	RequireConfirmation bool   `json:"require_confirmation"`
	StorageBackend      string `json:"storage_backend"`
	StorageMode         string `json:"storage_mode"`
	CoverURL            string `json:"cover_url,omitempty"`
}

func (a mediaSpace) canAdd() bool  { return a.Role == "contributor" || a.canEdit() }
func (a mediaSpace) canEdit() bool { return a.Role == "editor" || a.Role == "manager" }
func (a mediaSpace) pending() bool { return a.RequireConfirmation && a.Role != "manager" }

type mediaSubmission struct {
	ID, Kind, LibraryID, SubmitterID string
	Title, Author, Description       string
	FileName, Path, ContentType      string
	Status, Reason                   string
	Version                          int
	Data                             object
}

// These are the only identifiers interpolated in the membership queries.
type spaceTables struct{ libraries, grants, condition, cover, backend, mode string }

var sharingTables = map[string]spaceTables{
	"music":   {"libraries", "user_library_access", "l.enabled", `coalesce((SELECT '/api/v1/tracks/'||t.id||'/cover' FROM tracks t WHERE t.library_id=l.id AND NOT t.trashed AND t.cover_path IS NOT NULL AND t.metadata->>'status'='available' LIMIT 1),'')`, `CASE WHEN EXISTS(SELECT FROM drive_music_libraries d WHERE d.library_id=l.id) THEN 'gdrive' ELSE 'local' END`, `coalesce((SELECT mode FROM music_library_storage WHERE library_id=l.id),'copy')`},
	"book":    {"book_libraries", "book_library_grants", "true", `coalesce((SELECT '/api/v1/books/'||b.id||'/cover' FROM books b WHERE b.library_id=l.id AND b.cover_path<>'' AND b.trashed_at IS NULL LIMIT 1),'')`, `CASE WHEN EXISTS(SELECT FROM drive_book_libraries d WHERE d.library_id=l.id) THEN 'gdrive' ELSE 'local' END`, `l.storage_mode`},
	"podcast": {"podcast_directories", "podcast_directory_members", "true", "''", "'local'", "'copy'"},
}

func (s *server) registerSharing(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/sharing/storage", s.protected(s.spaceStorage))
	mux.HandleFunc("POST /api/v1/sharing/{kind}/{library}/storage/check", s.protected(s.checkLibraryStorage))
	mux.HandleFunc("DELETE /api/v1/sharing/{kind}/{library}/members/{member}", s.protected(s.changeSharingMember))
	mux.HandleFunc("PUT /api/v1/sharing/{kind}/{library}/display", s.protected(s.setSpaceDisplay))
	mux.HandleFunc("GET /api/v1/sharing", s.protected(s.sharingHome))
	mux.HandleFunc("GET /api/v1/sharing/{kind}/{library}/members", s.protected(s.sharingMembers))
	mux.HandleFunc("PUT /api/v1/sharing/{kind}/{library}/members/{member}", s.protected(s.changeSharingMember))
	mux.HandleFunc("PUT /api/v1/sharing/{kind}/{library}/settings", s.protected(s.changeSpaceSettings))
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

func spaceQuery(t spaceTables, cover bool) string {
	art := "''"
	if cover {
		art = t.cover
	}
	return `SELECT l.id,l.name,l.require_confirmation,g.role,g.displayed,` + t.backend + "," + t.mode + "," + art + ` FROM ` + t.libraries + ` l JOIN ` + t.grants + ` g ON g.library_id=l.id WHERE g.user_id=$1 AND ` + t.condition
}

func readSpace(row pgx.Row, kind string) (mediaSpace, error) {
	a := mediaSpace{Kind: kind}
	err := row.Scan(&a.ID, &a.Name, &a.RequireConfirmation, &a.Role, &a.Displayed, &a.StorageBackend, &a.StorageMode, &a.CoverURL)
	if errors.Is(err, pgx.ErrNoRows) {
		return a, failure(404, "library_not_found")
	}
	return a, err
}

func (s *server) space(ctx context.Context, u user, kind, id string) (mediaSpace, error) {
	return readSpace(s.db.QueryRow(ctx, spaceQuery(sharingTables[kind], false)+` AND l.id=$2`, u.ID, id), kind)
}

func (s *server) managedSpace(r *http.Request, u user) (spaceTables, error) {
	t, ok := sharingTables[r.PathValue("kind")]
	if !ok {
		return t, failure(404, "library_not_found")
	}
	var manager bool
	err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM `+t.grants+` WHERE library_id=l.id AND user_id=$1 AND role='manager') FROM `+t.libraries+` l WHERE l.id=$2`, u.ID, r.PathValue("library")).Scan(&manager)
	if errors.Is(err, pgx.ErrNoRows) {
		return t, failure(404, "library_not_found")
	}
	if err == nil && !manager && u.Profile != "owner" {
		return t, failure(403, "permission_denied")
	}
	return t, err
}

func grantInitialManager(ctx context.Context, tx pgx.Tx, kind, id, member string, u user) error {
	if member == "" {
		member = u.ID
	}
	tag, err := tx.Exec(ctx, "INSERT INTO "+sharingTables[kind].grants+"(library_id,user_id,role) SELECT $1,id,'manager' FROM users WHERE id=$2 AND enabled", id, member)
	if err == nil && tag.RowsAffected() == 0 {
		return failure(404, "user_not_found")
	}
	return err
}

func (s *server) changeSpaceSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	t, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	var in struct {
		Required *bool `json:"require_confirmation"`
	}
	if err = readJSON(w, r, &in); err != nil {
		return err
	}
	if in.Required == nil {
		return failure(422, "invalid_request")
	}
	ctx, kind, id := r.Context(), r.PathValue("kind"), r.PathValue("library")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if *in.Required && kind != "podcast" {
		query := `SELECT NOT EXISTS(SELECT FROM drive_music_libraries WHERE library_id=$1) AND NOT EXISTS(SELECT FROM music_library_storage WHERE library_id=$1 AND mode<>'copy')`
		if kind == "book" {
			query = `SELECT storage_mode='copy' AND NOT EXISTS(SELECT FROM drive_book_libraries WHERE library_id=$1) FROM book_libraries WHERE id=$1`
		}
		var compatible bool
		if err = tx.QueryRow(ctx, query, id).Scan(&compatible); err != nil {
			return err
		}
		if !compatible {
			return failure(409, "local_copy_required")
		}
	}
	if _, err = tx.Exec(ctx, "UPDATE "+t.libraries+" SET require_confirmation=$2 WHERE id=$1", id, *in.Required); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, kind, id, "confirmation", id, object{"required": *in.Required}); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) sharingMembers(w http.ResponseWriter, r *http.Request, u user) error {
	t, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',u.id,'username',u.username,'role',coalesce(g.role,''))
	FROM users u LEFT JOIN `+t.grants+` g ON g.user_id=u.id AND g.library_id=$1
	WHERE u.enabled AND ($2 OR g.user_id IS NOT NULL) ORDER BY lower(u.username),u.id`, r.PathValue("library"), u.Profile == "owner")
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
	t, err := s.managedSpace(r, u)
	if err != nil {
		return err
	}
	ctx, id, member, kind := r.Context(), r.PathValue("library"), r.PathValue("member"), r.PathValue("kind")
	var in struct {
		Role string `json:"role"`
	}
	if r.Method == http.MethodDelete {
		if err = userOwner(u); err != nil {
			return err
		}
	} else {
		if err = readJSON(w, r, &in); err != nil {
			return err
		}
		switch in.Role {
		case "viewer", "contributor":
		case "editor", "manager":
			if err = userOwner(u); err != nil {
				return err
			}
		default:
			return failure(422, "invalid_library_access")
		}
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var query string
	args := []any{id, member, in.Role}
	switch {
	case r.Method == http.MethodDelete:
		query = `DELETE FROM ` + t.grants + ` WHERE library_id=$1 AND user_id=$2`
		args = args[:2]
	case u.Profile == "owner":
		query = `INSERT INTO ` + t.grants + `(library_id,user_id,role) SELECT $1,id,$3 FROM users WHERE id=$2 AND enabled
		ON CONFLICT(library_id,user_id) DO UPDATE SET role=excluded.role`
	default:
		query = `UPDATE ` + t.grants + ` SET role=$3 WHERE library_id=$1 AND user_id=$2 AND role IN ('viewer','contributor')`
	}
	tag, err := tx.Exec(ctx, query, args...)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(403, "library_access_required")
	}
	if err = auditSharing(ctx, tx, u, kind, id, "membership", member, object{"role": in.Role}); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.invalidateCatalogCache()
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) setSpaceDisplay(w http.ResponseWriter, r *http.Request, u user) error {
	t, ok := sharingTables[r.PathValue("kind")]
	if !ok {
		return failure(404, "library_not_found")
	}
	var in struct {
		Displayed *bool `json:"displayed"`
	}
	if err := readJSON(w, r, &in); err != nil {
		return err
	}
	if in.Displayed == nil {
		return failure(422, "invalid_request")
	}
	tag, err := s.db.Exec(r.Context(), "UPDATE "+t.grants+" SET displayed=$3 WHERE library_id=$1 AND user_id=$2", r.PathValue("library"), u.ID, *in.Displayed)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(404, "library_not_found")
	}
	s.invalidateCatalogCache()
	writeJSON(w, 200, object{"ok": true})
	return nil
}

type storedSpace struct {
	mediaSpace
	Members     []string `json:"members"`
	MemberCount int      `json:"member_count"`
	Size        int64    `json:"size_bytes"`
}

func (s *server) spaceStorage(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	ctx := r.Context()
	spaces := []storedSpace{}
	for _, kind := range []string{"music", "book", "podcast"} {
		t := sharingTables[kind]
		rows, err := s.db.Query(ctx, `SELECT l.id,l.name,l.require_confirmation,coalesce(g.role,''),coalesce(g.displayed,false),`+t.backend+","+t.mode+`,
   ARRAY(SELECT u.username FROM `+t.grants+` m JOIN users u ON u.id=m.user_id WHERE m.library_id=l.id ORDER BY u.username)
   FROM `+t.libraries+` l LEFT JOIN `+t.grants+` g ON g.library_id=l.id AND g.user_id=$1 ORDER BY lower(l.name),l.id`, u.ID)
		if err != nil {
			return err
		}
		group, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (storedSpace, error) {
			var a storedSpace
			a.Kind = kind
			err := row.Scan(&a.ID, &a.Name, &a.RequireConfirmation, &a.Role, &a.Displayed, &a.StorageBackend, &a.StorageMode, &a.Members)
			a.MemberCount = len(a.Members)
			return a, err
		})
		if err != nil {
			return err
		}
		spaces = append(spaces, group...)
	}
	for i := range spaces {
		a := &spaces[i]
		var paths []string
		root := s.media
		closeRoot := func() {}
		var err error
		switch {
		case a.StorageBackend == "gdrive":
			err = s.db.QueryRow(ctx, `SELECT coalesce(sum(size_bytes),0) FROM drive_media_cache WHERE collection=$1 AND library_id=$2`, map[string]string{"music": "music", "book": "books"}[a.Kind], a.ID).Scan(&a.Size)
		case a.Kind == "music":
			err = s.db.QueryRow(ctx, `SELECT coalesce(sum(size_bytes),0) FROM tracks WHERE library_id=$1`, a.ID).Scan(&a.Size)
		case a.Kind == "book":
			err = s.db.QueryRow(ctx, `SELECT coalesce(sum(f.file_size),0),ARRAY(SELECT DISTINCT path FROM books WHERE library_id=$1 AND path<>'')
     FROM book_audio_files f JOIN books b ON b.id=f.book_id WHERE b.library_id=$1`, a.ID).Scan(&a.Size, &paths)
			if err == nil && len(paths) > 0 {
				root, closeRoot, err = s.bookStorageRoot(ctx, a.ID)
				if err != nil {
					continue
				}
			}
		case a.Kind == "podcast":
			err = s.db.QueryRow(ctx, `SELECT ARRAY(SELECT DISTINCT e.relative_path FROM podcast_episodes e JOIN podcast_publications p ON p.show_id=e.show_id WHERE p.library_id=$1 AND e.relative_path<>'')`, a.ID).Scan(&paths)
		}
		if err != nil {
			return err
		}
		for _, path := range paths {
			if f, err := root.Stat(path); err == nil && f.Mode().IsRegular() {
				a.Size += f.Size()
			}
		}
		closeRoot()
	}
	writeJSON(w, 200, object{"spaces": spaces})
	return nil
}

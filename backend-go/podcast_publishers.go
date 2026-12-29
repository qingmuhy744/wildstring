package main

import (
	"errors"
	"net/http"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastPublishers(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/podcasts/publishers", s.protected(s.listPodcastPublishers))
	mux.HandleFunc("GET /api/v1/podcasts/publishers/{publisher}", s.protected(s.podcastPublisher))
	mux.HandleFunc("PUT /api/v1/podcasts/{show}/publisher", s.protected(s.assignPodcastPublisher))
}

func (s *server) listPodcastPublishers(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object('id',p.id,'name',p.name,'podcast_count',count(s.id))
		FROM podcast_publishers p JOIN podcast_shows s ON s.publisher_id=p.id
		WHERE EXISTS(SELECT 1 FROM podcast_displayed_access a WHERE a.show_id=s.id AND a.user_id=$1)
		GROUP BY p.id ORDER BY lower(p.name),p.id`, u.ID)
	if err != nil {
		return err
	}
	result, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) podcastPublisher(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("publisher")
	rows, err := s.db.Query(ctx, showDocuments+` WHERE s.publisher_id=$2 AND EXISTS(
		SELECT 1 FROM podcast_displayed_access a WHERE a.show_id=s.id AND a.user_id=$1)
		GROUP BY s.id,f.user_id ORDER BY s.title,s.id`, u.ID, id)
	if err != nil {
		return err
	}
	shows, err := collectJSON(rows)
	if err != nil {
		return err
	}
	if len(shows) == 0 {
		return failure(404, "podcast_publisher_not_found")
	}
	var name string
	err = s.db.QueryRow(ctx, "SELECT name FROM podcast_publishers WHERE id=$1", id).Scan(&name)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_publisher_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"publisher": object{"id": id, "name": name, "podcast_count": len(shows)}, "podcasts": shows})
	return nil
}

func (s *server) assignPodcastPublisher(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastRole(r, u, r.PathValue("show"), false); err != nil {
		return err
	}
	var body struct {
		Version   int     `json:"version"`
		Name      *string `json:"name"`
		Publisher *string `json:"publisher_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || (body.Name != nil && body.Publisher != nil) ||
		(body.Publisher != nil && (*body.Publisher == "" || len(*body.Publisher) > 64)) {
		return failure(422, "invalid_publisher")
	}
	if body.Name != nil {
		title := strings.Join(strings.Fields(*body.Name), " ")
		if title == "" || utf8.RuneCountInString(title) > 120 || strings.IndexFunc(title, unicode.IsControl) >= 0 {
			return failure(422, "invalid_publisher")
		}
		body.Name = &title
	}
	ctx := r.Context()
	show := r.PathValue("show")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var version int
	var previous *string
	err = tx.QueryRow(ctx, `SELECT publisher_version,publisher_id FROM podcast_shows s WHERE id=$1 AND EXISTS(
		SELECT 1 FROM podcast_visible_access a WHERE a.show_id=s.id AND a.user_id=$2) FOR UPDATE`,
		show, u.ID).Scan(&version, &previous)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	if version != body.Version {
		return failure(409, "podcast_publisher_conflict")
	}
	identity := body.Publisher
	if identity != nil {
		var found bool
		err = tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM podcast_shows s JOIN podcast_visible_access a ON a.show_id=s.id WHERE s.publisher_id=$1 AND a.user_id=$2)", *identity, u.ID).Scan(&found)
		if err != nil {
			return err
		}
		if !found {
			return failure(404, "podcast_publisher_not_found")
		}
	}
	if body.Name != nil {
		key := normalize(*body.Name)
		id := importID("podcast-publisher", key)
		err = tx.QueryRow(ctx, `INSERT INTO podcast_publishers(id,name,normalized) VALUES($1,$2,$3)
			ON CONFLICT(normalized) DO UPDATE SET normalized=excluded.normalized RETURNING id`, id, *body.Name, key).Scan(&id)
		if err != nil {
			return err
		}
		identity = &id
	}
	if _, err := tx.Exec(ctx, "UPDATE podcast_shows SET publisher_id=$2,publisher_version=publisher_version+1 WHERE id=$1", show, identity); err != nil {
		return err
	}
	var library string
	if err = tx.QueryRow(ctx, `SELECT g.library_id FROM podcast_library_members g JOIN podcast_library_shows p USING(library_id)
 WHERE p.show_id=$1 AND g.user_id=$2 AND g.role IN ('manager','editor') AND ($3='' OR g.library_id=$3) ORDER BY library_id LIMIT 1`, show, u.ID, r.URL.Query().Get("library_id")).Scan(&library); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, "podcast", library, "publisher", show, object{"before": previous, "after": identity}); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	return s.podcast(w, r, u)
}

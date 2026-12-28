package main

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) directoryShows(ctx context.Context, u user) ([]object, error) {
	rows, err := s.db.Query(ctx, `SELECT s.id,p.title,coalesce(s.metadata->>'author',''),f.user_id IS NOT NULL,CASE WHEN coalesce(s.metadata->>'upstream_cover','')<>'' OR EXISTS(SELECT FROM podcast_show_artwork a WHERE a.show_id=s.id) THEN '/api/v1/podcasts/'||s.id||'/cover' ELSE '' END
 FROM podcast_publications p JOIN podcast_shows s ON s.id=p.show_id LEFT JOIN podcast_follows f ON f.show_id=s.id AND f.user_id=$1
 WHERE $2='owner' OR EXISTS(SELECT FROM podcast_directory_members d WHERE d.library_id=p.library_id AND d.user_id=$1)
 ORDER BY lower(p.title),s.id`, u.ID, u.Profile)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (object, error) {
		var id, title, author, cover string
		var followed bool
		if err := row.Scan(&id, &title, &author, &followed, &cover); err != nil {
			return nil, err
		}
		return object{"id": id, "title": title, "author": author, "cover_url": cover, "followed": followed}, nil
	})
}

func (s *server) sharePodcast(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("show")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	a, err := readSpace(tx.QueryRow(ctx, spaceQuery(sharingTables["podcast"])+` AND l.id='family' FOR SHARE OF l`, u.ID, u.Profile), "podcast", u)
	if err != nil {
		return err
	}
	if !a.CanAdd {
		return failure(403, "permission_denied")
	}
	var address string
	var exists bool
	v := mediaSubmission{Kind: "podcast", LibraryID: a.ID, SubmitterID: u.ID, ContentType: "audio/mpeg"}
	err = tx.QueryRow(ctx, `SELECT s.title,s.feed_url,coalesce(s.metadata->>'author',''),
  coalesce((SELECT e.id FROM podcast_episodes e WHERE e.show_id=s.id AND (e.upstream_audio<>'' OR e.relative_path<>'') ORDER BY published_at DESC,id LIMIT 1),''),
  EXISTS(SELECT FROM podcast_publications WHERE show_id=s.id) OR EXISTS(SELECT FROM media_submissions m WHERE m.kind='podcast' AND m.data->>'show_id'=s.id AND m.status='pending')
  FROM podcast_shows s JOIN podcast_catalog_access c ON c.show_id=s.id AND c.user_id=$1 WHERE s.id=$2 FOR UPDATE OF s`, u.ID, id).Scan(&v.Title, &address, &v.Author, &v.Path, &exists)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	if exists {
		return failure(409, "already_shared")
	}
	feed, err := feedURL(address)
	if err != nil || feed.RawQuery != "" || strings.Contains(address, "#") {
		return failure(422, "public_feed_required")
	}
	v.Data = object{"show_id": id, "feed_url": address}
	v.FileName = v.Title + ".mp3"
	if a.Mode == "collaboration" {
		if v.Path == "" {
			return failure(409, "preview_unavailable")
		}
		sid, e := s.enqueueSubmission(ctx, tx, v)
		if e != nil {
			return e
		}
		if e = tx.Commit(ctx); e != nil {
			return e
		}
		writeJSON(w, 202, object{"submission_id": sid, "status": "pending"})
		return nil
	}
	if _, err = s.publishPodcast(ctx, tx, v); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, a.Kind, a.ID, "share", id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 201, object{"id": id})
	return nil
}

func (s *server) publishPodcast(ctx context.Context, tx pgx.Tx, v mediaSubmission) (string, error) {
	id := stringField(v.Data, "show_id")
	result, err := tx.Exec(ctx, `INSERT INTO podcast_publications(show_id,library_id,title)
 SELECT s.id,$2,$3 FROM podcast_shows s JOIN podcast_catalog_access c ON c.show_id=s.id AND c.user_id=$4
 WHERE s.id=$1 AND s.feed_url=$5 ON CONFLICT DO NOTHING`, id, v.LibraryID, v.Title, v.SubmitterID, v.Data["feed_url"])
	if err != nil {
		return "", err
	}
	if result.RowsAffected() != 1 {
		return "", failure(409, "submission_version_conflict")
	}
	return id, nil
}
func (s *server) unsharePodcast(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	a, err := s.space(ctx, u, "podcast", "family")
	if err != nil {
		return err
	}
	if !a.CanManage {
		return failure(403, "permission_denied")
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("show")
	tag, err := tx.Exec(ctx, "DELETE FROM podcast_publications WHERE library_id=$1 AND show_id=$2", a.ID, id)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(404, "podcast_not_found")
	}
	if err = auditSharing(ctx, tx, u, a.Kind, a.ID, "unshare", id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) reviewEpisode(w http.ResponseWriter, r *http.Request, v mediaSubmission) error {
	var available bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM podcast_episodes e JOIN podcast_shows s ON s.id=e.show_id
 WHERE e.id=$1 AND s.id=$2 AND s.feed_url=$3)`, v.Path, v.Data["show_id"], v.Data["feed_url"]).Scan(&available); err != nil {
		return err
	}
	if !available {
		return failure(404, "preview_unavailable")
	}
	// An authorized reviewer may stream this one sample without gaining a subscription or caching it.
	sample := r.Clone(r.Context())
	sample.URL.RawQuery = ""
	sample.SetPathValue("episode", v.Path)
	return s.episodeStream(w, sample, user{ID: v.SubmitterID})
}

func (s *server) podcastRole(r *http.Request, u user, show string, manage bool) error {
	if managesPodcasts(u) {
		return nil
	}
	var allowed bool
	err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM podcast_publications p JOIN podcast_directory_members g ON g.library_id=p.library_id
 WHERE p.show_id=$1 AND g.user_id=$2 AND (g.can_manage OR (NOT $3 AND g.can_edit))) OR
 (NOT $3 AND $4='editor' AND NOT EXISTS(SELECT FROM podcast_publications p WHERE p.show_id=$1))`, show, u.ID, manage, u.Profile).Scan(&allowed)
	if err != nil {
		return err
	}
	if !allowed {
		if manage {
			return failure(403, "podcast_catalog_management_required")
		}
		return failure(403, "scope_required")
	}
	return nil
}

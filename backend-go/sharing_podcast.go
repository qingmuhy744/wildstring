package main

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (s *server) createPodcastLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var in struct {
		Name      string `json:"name"`
		ManagerID string `json:"initial_member_id"`
	}
	if err := readJSON(w, r, &in); err != nil {
		return err
	}
	name := strings.TrimSpace(in.Name)
	if name == "" || len([]rune(name)) > 200 {
		return failure(422, "invalid_request")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, "INSERT INTO podcast_libraries(id,name) VALUES($1,$2)", id, name); err != nil {
		return err
	}
	if err = grantInitialManager(ctx, tx, "podcast", id, in.ManagerID, u); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, "podcast", id, "create", id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 201, object{"id": id, "name": name})
	return nil
}

func (s *server) deletePodcastLibrary(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	ctx, id := r.Context(), r.PathValue("library")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	tag, err := tx.Exec(ctx, "DELETE FROM podcast_libraries WHERE id=$1", id)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(404, "library_not_found")
	}
	if _, err = tx.Exec(ctx, "DELETE FROM media_submissions WHERE kind='podcast' AND library_id=$1", id); err != nil {
		return err
	}
	if err = auditSharing(ctx, tx, u, "podcast", id, "delete", id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}

func (s *server) publishPodcast(ctx context.Context, tx *eventTx, v mediaSubmission) (string, error) {
	if err := lockPodcastResources(ctx, tx); err != nil {
		return "", err
	}
	id := stringField(v.Data, "show_id")
	result, err := tx.Exec(ctx, `INSERT INTO podcast_library_shows(library_id,show_id)
 SELECT $2,id FROM podcast_shows WHERE id=$1 AND feed_url=$3 ON CONFLICT DO NOTHING`, id, v.LibraryID, v.Data["feed_url"])
	if err != nil {
		return "", err
	}
	if result.RowsAffected() != 1 {
		return "", failure(409, "submission_version_conflict")
	}
	if err = addPodcastSubscription(ctx, tx, v.SubmitterID, id); err != nil {
		return "", err
	}
	return id, reconcilePodcastDownloads(ctx, tx, id, v.SubmitterID)
}

func (s *server) deletePodcast(w http.ResponseWriter, r *http.Request, u user) error {
	ctx, id, library := r.Context(), r.PathValue("show"), r.URL.Query().Get("library_id")
	if err := s.podcastWriteTarget(r, u, true); err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	tag, err := tx.Exec(ctx, "DELETE FROM podcast_library_shows WHERE show_id=$1 AND library_id=$2", id, library)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(404, "podcast_not_found")
	}
	if err = auditSharing(ctx, tx, u, "podcast", library, "remove", id, nil); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": id, "status": "removed"})
	return nil
}

func (s *server) reviewEpisode(w http.ResponseWriter, r *http.Request, v mediaSubmission) error {
	var upstream string
	if err := s.db.QueryRow(r.Context(), `SELECT e.upstream_audio FROM podcast_episodes e JOIN podcast_shows s ON s.id=e.show_id
 WHERE e.id=$1 AND s.id=$2 AND s.feed_url=$3`, v.Path, v.Data["show_id"], v.Data["feed_url"]).Scan(&upstream); errors.Is(err, pgx.ErrNoRows) || (err == nil && upstream == "") {
		return failure(404, "preview_unavailable")
	} else if err != nil {
		return err
	}
	// The review grant covers only this RSS enclosure, without a playback cache grant.
	return s.serveRemoteEpisode(w, r, upstream, v.Title)
}

func (s *server) podcastWriteTarget(r *http.Request, u user, manage bool) error {
	if r.URL.Query().Get("library_id") == "" {
		return failure(422, "library_required")
	}
	return s.podcastRole(r, u, r.PathValue("show"), manage)
}

func (s *server) podcastRole(r *http.Request, u user, show string, manage bool) error {
	library := r.URL.Query().Get("library_id")
	var allowed bool
	err := s.db.QueryRow(r.Context(), `SELECT bool_or(g.role='manager' OR (NOT $3 AND g.role='editor'))
 FROM podcast_library_shows p JOIN podcast_library_members g USING(library_id)
 WHERE p.show_id=$1 AND g.user_id=$2 AND ($4='' OR g.library_id=$4)
 GROUP BY p.show_id`, show, u.ID, manage, library).Scan(&allowed)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	}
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

// The caller may have personal access but no authority over this show.
func podcastEpisodeRole(ctx context.Context, db queryable, u user, id string, manage bool) (bool, error) {
	var editable bool
	err := db.QueryRow(ctx, `SELECT EXISTS(SELECT FROM podcast_edit_access g WHERE g.show_id=e.show_id AND g.user_id=$2 AND (NOT $3 OR g.role='manager'))
		FROM podcast_episodes e WHERE e.id=$1 AND EXISTS(
		SELECT FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$2)`, id, u.ID, manage).Scan(&editable)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, failure(404, "podcast_episode_not_found")
	}
	return editable, err
}

func requirePodcastEpisodeEditor(ctx context.Context, db queryable, u user, id string) error {
	return requirePodcastEpisodeRole(ctx, db, u, id, false)
}

func requirePodcastEpisodeRole(ctx context.Context, db queryable, u user, id string, manage bool) error {
	editable, err := podcastEpisodeRole(ctx, db, u, id, manage)
	if err != nil {
		return err
	}
	if !editable {
		return failure(403, "transcription_forbidden")
	}
	return nil
}

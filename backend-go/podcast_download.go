package main

import (
	"context"
	"errors"
	"io"
	"mime"
	"net/http"
	"os"
	"path"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const podcastDownloadLimit = 512 << 20

func (s *server) registerPodcastDownloads(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/podcasts/episodes/{episode}/download", s.protected(s.savePodcastEpisode))
	mux.HandleFunc("DELETE /api/v1/podcasts/episodes/{episode}/download", s.protected(s.releasePodcastEpisode))
	mux.HandleFunc("GET /api/v1/podcasts/downloads/mine", s.protected(s.listPodcastDownloads))
	mux.HandleFunc("GET /api/v1/podcasts/downloads/queue", s.protected(s.listPodcastDownloads))
}

func (s *server) savePodcastEpisode(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("episode")
	ctx := r.Context()
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if err := requireEpisode(r, tx, u, id); err != nil {
		return err
	}
	reused, err := s.retainEpisode(ctx, tx, u, id)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	status := "queued"
	if reused {
		status = "reused"
	}
	writeJSON(w, 200, object{"id": id, "saved": true, "reused": reused, "status": status})
	return nil
}

func (s *server) retainEpisode(ctx context.Context, tx *eventTx, u user, id string) (bool, error) {
	var local, upstream string
	if err := tx.QueryRow(ctx, "SELECT relative_path,upstream_audio FROM podcast_episodes WHERE id=$1 FOR UPDATE", id).Scan(&local, &upstream); err != nil {
		return false, err
	}
	if local == "" && upstream == "" {
		return false, failure(404, "episode_unavailable")
	}
	if _, err := tx.Exec(ctx, "INSERT INTO podcast_saved_episodes VALUES($1,$2) ON CONFLICT DO NOTHING", u.ID, id); err != nil {
		return false, err
	}
	reused := strings.HasPrefix(local, "gdrive/")
	if local != "" && !reused {
		if file, err := s.media.Stat(local); err == nil && file.Mode().IsRegular() {
			reused = true
		}
	}
	if !reused {
		if upstream == "" {
			return false, failure(404, "episode_unavailable")
		}
		queued, err := tx.Exec(ctx, `INSERT INTO podcast_download_jobs(episode_id,status) VALUES($1,'queued')
			ON CONFLICT(episode_id) DO UPDATE SET status='queued',queued_at=now(),error=NULL WHERE podcast_download_jobs.status='failed'`, id)
		if err != nil {
			return false, err
		}
		if queued.RowsAffected() > 0 {
			tx.downloadEpisodes = append(tx.downloadEpisodes, id)
		}
	}
	if err := syncPodcastResourceState(ctx, tx, id, ""); err != nil {
		return false, err
	}
	return reused, nil
}

func (s *server) releasePodcastEpisode(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("episode")
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if err := requireEpisode(r, tx, u, id); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_saved_episodes WHERE user_id=$1 AND episode_id=$2", u.ID, id); err != nil {
		return err
	}
	if err := syncPodcastResourceState(ctx, tx, id, ""); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": id, "saved": false})
	return nil
}

func (s *server) listPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	all := strings.HasSuffix(r.URL.Path, "/queue")
	show := r.URL.Query().Get("podcast_id")
	var libraries []string
	if all {
		var err error
		libraries, err = s.podcastTaskLibraries(r, u)
		if err != nil {
			return err
		}
		if show != "" && u.Profile != "owner" {
			if err = s.podcastRole(r, u, show, true); err != nil {
				return err
			}
		}
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object(
		'episode_id',e.id,'podcast_id',s.id,'episode_title',e.metadata->>'title',
		'podcast_title',s.title,'pub_date',e.metadata->>'pub_date',
		'duration_seconds',(e.metadata->>'duration_seconds')::integer,
		'status',coalesce(j.status,'downloaded'),'error',j.error,'completed_at',h.completed_at),coalesce(j.status,'downloaded')
		FROM podcast_episodes e JOIN podcast_shows s ON s.id=e.show_id
		LEFT JOIN podcast_download_jobs j ON j.episode_id=e.id
		LEFT JOIN podcast_download_history h ON h.episode_id=e.id
		WHERE (j.episode_id IS NOT NULL OR h.episode_id IS NOT NULL) AND ($3='' OR e.show_id=$3)
		AND CASE WHEN $2 THEN EXISTS(SELECT FROM podcast_library_shows p WHERE p.show_id=e.show_id AND p.library_id=ANY($4))
 ELSE EXISTS(SELECT 1 FROM podcast_visible_access a WHERE a.show_id=e.show_id AND a.user_id=$1) END
 AND ($2 OR EXISTS (
		SELECT 1 FROM podcast_saved_episodes a WHERE a.episode_id=e.id AND a.user_id=$1
		UNION ALL SELECT 1 FROM podcast_automatic_saves a WHERE a.episode_id=e.id AND a.user_id=$1
		UNION ALL SELECT 1 FROM podcast_playback_cache a WHERE a.episode_id=e.id AND a.user_id=$1))
		ORDER BY coalesce(j.queued_at,e.published_at) DESC,e.id`, u.ID, all, show, libraries)
	if err != nil {
		return err
	}
	defer rows.Close()
	type queueList struct {
		Downloading     []object `json:"downloading"`
		Queued          []object `json:"queued"`
		RecentCompleted []object `json:"recent_completed"`
		Failed          []object `json:"failed"`
		ActiveCount     int      `json:"active_count"`
		QueuedCount     int      `json:"queued_count"`
		FailedCount     int      `json:"failed_count"`
		TotalPending    int      `json:"total_pending"`
	}
	result := queueList{Downloading: []object{}, Queued: []object{}, RecentCompleted: []object{}, Failed: []object{}}
	for rows.Next() {
		var item object
		var status string
		if err := rows.Scan(&item, &status); err != nil {
			return err
		}
		switch status {
		case "queued":
			result.Queued = append(result.Queued, item)
		case "downloading":
			result.Downloading = append(result.Downloading, item)
		case "failed":
			result.Failed = append(result.Failed, item)
		default:
			result.RecentCompleted = append(result.RecentCompleted, item)
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	result.QueuedCount = len(result.Queued)
	result.ActiveCount = len(result.Downloading)
	result.FailedCount = len(result.Failed)
	result.TotalPending = result.QueuedCount + result.ActiveCount
	writeJSON(w, 200, result)
	return nil
}

func podcastMediaType(upstreamType string) string {
	mediaType, _, err := mime.ParseMediaType(upstreamType)
	if err != nil || (!strings.HasPrefix(mediaType, "audio/") && mediaType != "video/mp4") {
		return "application/octet-stream"
	}
	return mediaType
}

func podcastMediaExtension(mediaType, raw string) string {
	switch mediaType {
	case "audio/mpeg", "audio/mp3":
		return ".mp3"
	case "audio/mp4", "audio/x-m4a", "video/mp4":
		return ".m4a"
	case "audio/ogg", "audio/vorbis":
		return ".ogg"
	case "audio/opus":
		return ".opus"
	case "audio/wav", "audio/x-wav":
		return ".wav"
	case "audio/aac":
		return ".aac"
	case "audio/flac":
		return ".flac"
	}
	if u, err := feedURL(raw); err == nil {
		extension := strings.ToLower(path.Ext(u.Path))
		switch extension {
		case ".mp3", ".m4a", ".ogg", ".opus", ".wav", ".aac", ".flac":
			return extension
		}
	}
	return ".audio"
}

func (s *server) openRemoteAudio(ctx context.Context, method, raw, byteRange string) (*http.Response, error) {
	u, err := feedURL(raw)
	if err != nil {
		return nil, failure(422, "invalid_podcast_audio_url")
	}
	req, err := http.NewRequestWithContext(ctx, method, u.String(), nil)
	if err != nil {
		return nil, failure(422, "invalid_podcast_audio_url")
	}
	req.Header.Set("Accept-Encoding", "identity")
	if byteRange != "" {
		req.Header.Set("Range", byteRange)
	}
	res, err := s.podcastHTTP.Do(req)
	if errors.Is(err, invalidPodcastURL) {
		return nil, failure(422, "invalid_podcast_audio_url")
	}
	if err != nil {
		return nil, failure(502, "podcast_audio_upstream_failed")
	}
	return res, nil
}

func (s *server) serveRemoteEpisode(w http.ResponseWriter, r *http.Request, raw, title string) error {
	res, err := s.openRemoteAudio(r.Context(), r.Method, raw, r.Header.Get("Range"))
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusRequestedRangeNotSatisfiable {
		if value := res.Header.Get("Content-Range"); value != "" {
			w.Header().Set("Content-Range", value)
		}
		return failure(416, "podcast_audio_range_not_satisfiable")
	}
	if res.StatusCode != http.StatusOK && res.StatusCode != http.StatusPartialContent {
		return failure(502, "podcast_audio_upstream_failed")
	}
	for _, name := range []string{"Accept-Ranges", "Content-Length", "Content-Range", "ETag", "Last-Modified"} {
		if value := res.Header.Get(name); value != "" {
			w.Header().Set(name, value)
		}
	}
	mediaType := podcastMediaType(res.Header.Get("Content-Type"))
	w.Header().Set("Content-Type", mediaType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.URL.Query().Get("download") == "1" {
		w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{
			"filename": title + podcastMediaExtension(mediaType, raw),
		}))
	}
	w.WriteHeader(res.StatusCode)
	if r.Method != http.MethodHead {
		_, _ = io.Copy(w, res.Body)
	}
	return nil
}

func (s *server) processPodcastDownload(ctx context.Context) error {
	var id string
	err := s.db.QueryRow(ctx, `UPDATE podcast_download_jobs SET status='downloading' WHERE episode_id=(
		SELECT episode_id FROM podcast_download_jobs WHERE status='queued'
		ORDER BY queued_at,episode_id FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING episode_id`).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	s.publishDownloads(ctx, "", []string{id})
	err = s.downloadEpisode(ctx, id)
	if err == nil || ctx.Err() != nil {
		return err
	}
	var problem apiError
	code := "podcast_download_failed"
	if errors.As(err, &problem) {
		code = problem.code
	}
	_, updateErr := s.updatePodcastDownloads(ctx, "UPDATE podcast_download_jobs SET status='failed',error=$2 WHERE episode_id=$1", id, code)
	return updateErr
}

func (s *server) downloadEpisode(ctx context.Context, id string) error {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Minute)
	defer cancel()
	var raw string
	if err := s.db.QueryRow(ctx, "SELECT upstream_audio FROM podcast_episodes WHERE id=$1", id).Scan(&raw); err != nil {
		return err
	}
	res, err := s.openRemoteAudio(ctx, http.MethodGet, raw, "")
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return failure(502, "podcast_audio_upstream_failed")
	}
	if res.ContentLength > podcastDownloadLimit {
		return failure(413, "podcast_download_too_large")
	}
	kind := podcastMediaType(res.Header.Get("Content-Type"))
	extension := podcastMediaExtension(kind, raw)
	if extension == ".audio" && !strings.HasPrefix(kind, "audio/") {
		return failure(422, "invalid_podcast_audio_url")
	}
	if err := s.media.MkdirAll("podcasts", 0700); err != nil {
		return err
	}
	target := "podcasts/" + id + extension
	temp := target + ".partial"
	file, err := s.media.OpenFile(temp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer s.media.Remove(temp)
	size, copyErr := io.Copy(file, io.LimitReader(res.Body, podcastDownloadLimit+1))
	syncErr := file.Sync()
	closeErr := file.Close()
	if err := errors.Join(copyErr, syncErr, closeErr); err != nil {
		return err
	}
	if size > podcastDownloadLimit {
		return failure(413, "podcast_download_too_large")
	}
	if size == 0 {
		return failure(502, "podcast_audio_upstream_failed")
	}
	uploaded, err := s.uploadPodcast(ctx, temp, path.Base(target), kind, size)
	if err != nil {
		return err
	}
	if uploaded != nil {
		target = "gdrive/" + id + extension
	} else if err := s.media.Rename(temp, target); err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if uploaded != nil {
		if _, err = tx.Exec(ctx, `INSERT INTO drive_podcast_files(episode_id,account_id,remote_file_id,remote_version,file_size,media_type,file_extension)
  VALUES($1,$2,$3,$4,$5,$6,$7)`, id, uploaded.account.ID, uploaded.id, uploaded.version, size, kind, extension); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(ctx, "UPDATE podcast_episodes SET relative_path=$2,file_size=$3 WHERE id=$1", id, target, size); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_download_jobs WHERE episode_id=$1", id); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_download_history(episode_id) VALUES($1)
		ON CONFLICT(episode_id) DO UPDATE SET completed_at=now()`, id); err != nil {
		return err
	}

	if err := syncPodcastResourceState(ctx, tx, id, ""); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.publishDownloads(ctx, "", []string{id})
	return nil
}

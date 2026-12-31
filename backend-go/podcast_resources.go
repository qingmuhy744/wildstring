package main

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastResources(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/podcasts/resources", s.protected(s.listPodcastResources))
	mux.HandleFunc("GET /api/v1/podcasts/resources/settings", s.protected(s.getPodcastResourceSettings))
	mux.HandleFunc("PUT /api/v1/podcasts/resources/settings", s.protected(s.putPodcastResourceSettings))
	mux.HandleFunc("PUT /api/v1/podcasts/resources/{resource}/protection", s.protected(s.protectPodcastResource))
	mux.HandleFunc("POST /api/v1/podcasts/resources/cleanup", s.protected(s.cleanupPodcastResources))
	mux.HandleFunc("POST /api/v1/podcasts/{show}/clean-downloads", s.protected(s.cleanPodcastDownloads))
}

type podcastResourceSettings struct {
	Enabled   bool `json:"enabled"`
	Retention int  `json:"retention_days"`
	Version   int  `json:"version"`
}

func readPodcastResourceSettings(ctx context.Context, db queryable) (podcastResourceSettings, error) {
	var value podcastResourceSettings
	err := db.QueryRow(ctx, "SELECT enabled,retention_days,version FROM podcast_resource_settings").
		Scan(&value.Enabled, &value.Retention, &value.Version)
	return value, err
}

func (s *server) getPodcastResourceSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	value, err := readPodcastResourceSettings(r.Context(), s.db)
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) putPodcastResourceSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Enabled   *bool `json:"enabled"`
		Retention *int  `json:"retention_days"`
		Version   int   `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Enabled == nil || body.Retention == nil || *body.Retention < 0 || *body.Retention > 3650 || body.Version < 1 {
		return failure(422, "invalid_podcast_resource_settings")
	}
	var out podcastResourceSettings
	err := s.db.QueryRow(r.Context(), `UPDATE podcast_resource_settings SET enabled=$1,retention_days=$2,version=version+1
		WHERE version=$3 RETURNING enabled,retention_days,version`, *body.Enabled, *body.Retention, body.Version).
		Scan(&out.Enabled, &out.Retention, &out.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "podcast_resource_version_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, out)
	return nil
}

// PostgreSQL reserves this transaction lock for podcast resource references,
// lease acquisition, and unlink. Audio transfer runs after releasing it.
func lockPodcastResources(ctx context.Context, tx pgx.Tx) error {
	_, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(192790173,1)")
	return err
}

const podcastReferenceCount = `(SELECT count(*) FROM (
	SELECT r.user_id FROM podcast_saved_episodes r WHERE r.episode_id=e.id
	UNION SELECT a.user_id FROM podcast_automatic_saves a WHERE a.episode_id=e.id
) reference_users JOIN podcast_visible_access v USING(user_id) WHERE v.show_id=e.show_id)`
const podcastFavoriteCount = `(SELECT count(*) FROM podcast_favorites f JOIN podcast_visible_access v USING(user_id)
	WHERE f.episode_id=e.id AND v.show_id=e.show_id)`
const podcastResourceActive = `(EXISTS(SELECT 1 FROM podcast_resource_leases l WHERE l.episode_id=e.id AND l.expires_at>now())
	OR EXISTS(SELECT 1 FROM podcast_download_jobs j WHERE j.episode_id=e.id AND j.status IN ('queued','downloading')))`

func syncPodcastResourceState(ctx context.Context, tx pgx.Tx, id, show string) error {
	_, err := tx.Exec(ctx, `INSERT INTO podcast_resource_state(episode_id,zero_since)
		SELECT e.id,CASE WHEN `+podcastReferenceCount+`=0 AND `+podcastFavoriteCount+`=0 THEN now() END
		FROM podcast_episodes e WHERE e.relative_path<>'' AND ($1='' OR e.id=$1) AND ($2='' OR e.show_id=$2)
		ON CONFLICT(episode_id) DO UPDATE SET zero_since=CASE WHEN excluded.zero_since IS NULL THEN NULL
		ELSE coalesce(podcast_resource_state.zero_since,excluded.zero_since) END`, id, show)
	return err
}

type podcastResource struct {
	ID         string     `json:"id"`
	ShowID     string     `json:"podcast_id"`
	Title      string     `json:"title"`
	ShowTitle  string     `json:"podcast_title"`
	Path       string     `json:"-"`
	Protected  bool       `json:"protected"`
	ZeroSince  *time.Time `json:"zero_since"`
	Version    int        `json:"version"`
	References int64      `json:"reference_count"`
	Favorites  int64      `json:"favorite_count"`
	Active     bool       `json:"active"`
	Size       int64      `json:"size_bytes"`
	Status     string     `json:"download_status"`
}

const podcastResourceSelect = `SELECT e.id,e.show_id,coalesce(e.metadata->>'title',''),p.title,e.relative_path,
	coalesce(rs.protected,false),rs.zero_since,coalesce(rs.version,1),` + podcastReferenceCount + `,` + podcastFavoriteCount + `,` + podcastResourceActive + `
	FROM podcast_episodes e JOIN podcast_shows p ON p.id=e.show_id LEFT JOIN podcast_resource_state rs ON rs.episode_id=e.id
	WHERE e.relative_path<>''`

type podcastResourceQuerier interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

func listPodcastResourceRows(ctx context.Context, db podcastResourceQuerier, condition string, args ...any) ([]podcastResource, error) {
	rows, err := db.Query(ctx, podcastResourceSelect+condition+" ORDER BY e.id", args...)
	if err != nil {
		return nil, err
	}
	values, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (podcastResource, error) {
		value := podcastResource{Status: "downloaded"}
		err := row.Scan(&value.ID, &value.ShowID, &value.Title, &value.ShowTitle, &value.Path,
			&value.Protected, &value.ZeroSince, &value.Version, &value.References, &value.Favorites, &value.Active)
		return value, err
	})
	return values, err
}

func (s *server) podcastResourceSize(path string) (int64, error) {
	st, err := s.media.Stat(path)
	if errors.Is(err, fs.ErrNotExist) {
		return 0, nil
	}
	if err != nil {
		return 0, err
	}
	if !st.Mode().IsRegular() {
		return 0, failure(409, "podcast_resource_unavailable")
	}
	return st.Size(), nil
}

// One media file can be referenced by multiple episodes. Keep the episode
// count, but charge its bytes only once. Drive imports already store a size.
const podcastFilesByPath = `SELECT e.relative_path,count(*) AS episodes,
 max(coalesce(e.file_size,d.file_size,0)) AS bytes
 FROM podcast_episodes e LEFT JOIN drive_podcast_files d ON d.episode_id=e.id
 WHERE e.relative_path<>''`

func (s *server) listPodcastResources(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 200)
	if err != nil {
		return err
	}
	if !r.URL.Query().Has("limit") {
		limit = 100
	}
	// Restrict per-user counts and activity to the page. Compute totals in
	// the same statement so empty and out-of-range pages still have counts.
	var values []podcastResource
	var total, bytes int64
	err = s.db.QueryRow(r.Context(), `WITH files AS ( `+podcastFilesByPath+` GROUP BY e.relative_path ),
 selected AS (
   SELECT id,show_id,relative_path,metadata->>'title' AS title FROM podcast_episodes
   WHERE relative_path<>'' ORDER BY id LIMIT $1 OFFSET $2
 ), refs AS (
   SELECT episode_id,count(*) AS n FROM (
     SELECT episode_id,user_id FROM podcast_saved_episodes JOIN selected ON id=episode_id
     UNION SELECT episode_id,user_id FROM podcast_automatic_saves JOIN selected ON id=episode_id
   ) users JOIN selected sel ON sel.id=users.episode_id
   JOIN podcast_visible_access v ON v.user_id=users.user_id AND v.show_id=sel.show_id
   GROUP BY episode_id
 ), favorites AS (
   SELECT episode_id,count(*) AS n FROM podcast_favorites f JOIN selected sel ON sel.id=f.episode_id
   JOIN podcast_visible_access v ON v.user_id=f.user_id AND v.show_id=sel.show_id GROUP BY episode_id
 ), active AS (
   SELECT episode_id FROM podcast_resource_leases l JOIN selected s ON s.id=l.episode_id WHERE expires_at>now()
   UNION SELECT episode_id FROM podcast_download_jobs j JOIN selected s ON s.id=j.episode_id WHERE status IN ('queued','downloading')
 ), items AS (
   SELECT s.id,s.show_id AS podcast_id,coalesce(s.title,'') AS title,p.title AS podcast_title,
     coalesce(rs.protected,false) AS protected,rs.zero_since,coalesce(rs.version,1) AS version,
     coalesce(r.n,0) AS reference_count,coalesce(f.n,0) AS favorite_count,a.episode_id IS NOT NULL AS active,
     files.bytes AS size_bytes,'downloaded' AS download_status
   FROM selected s JOIN podcast_shows p ON p.id=s.show_id JOIN files USING(relative_path)
   LEFT JOIN podcast_resource_state rs ON rs.episode_id=s.id LEFT JOIN refs r ON r.episode_id=s.id
   LEFT JOIN favorites f ON f.episode_id=s.id LEFT JOIN active a ON a.episode_id=s.id
 )
 SELECT coalesce(sum(episodes),0)::bigint,coalesce(sum(bytes),0)::bigint,
   coalesce((SELECT jsonb_agg(items ORDER BY id) FROM items),'[]') FROM files`, limit, offset).Scan(&total, &bytes, &values)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": values, "total": total, "offset": offset, "limit": limit, "total_bytes": bytes})
	return nil
}

func (s *server) protectPodcastResource(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Version   int   `json:"version"`
		Protected *bool `json:"protected"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Protected == nil {
		return failure(422, "invalid_podcast_resource_settings")
	}
	id := r.PathValue("resource")
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if err := syncPodcastResourceState(ctx, tx, id, ""); err != nil {
		return err
	}
	var version int
	err = tx.QueryRow(ctx, `UPDATE podcast_resource_state SET protected=$1,version=version+1
		WHERE episode_id=$2 AND version=$3 RETURNING version`, *body.Protected, id, body.Version).Scan(&version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "podcast_resource_version_conflict")
	}
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"id": id, "protected": *body.Protected, "version": version})
	return nil
}

type podcastCleanupResult struct {
	DryRun         bool     `json:"dry_run"`
	CandidateCount int      `json:"candidate_count"`
	CandidateBytes int64    `json:"candidate_bytes"`
	DeletedCount   int      `json:"deleted_count"`
	FreedBytes     int64    `json:"freed_bytes"`
	FailedCount    int      `json:"failed_count"`
	Candidates     []object `json:"candidates"`
}

func (s *server) episodeCleanup(ctx context.Context, dry, automatic bool, show string) (podcastCleanupResult, error) {
	result := podcastCleanupResult{DryRun: dry, Candidates: []object{}}
	cfg, err := readPodcastResourceSettings(ctx, s.db)
	if err != nil || (automatic && !cfg.Enabled) {
		return result, err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return result, err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return result, err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_resource_leases WHERE expires_at<=now()"); err != nil {
		return result, err
	}
	if err := syncPodcastResourceState(ctx, tx, "", show); err != nil {
		return result, err
	}
	rows, err := tx.Query(ctx, `SELECT DISTINCT relative_path FROM podcast_episodes WHERE relative_path LIKE 'podcasts/%'
		AND ($1='' OR show_id=$1) ORDER BY relative_path`, show)
	if err != nil {
		return result, err
	}
	paths, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return result, err
	}
	if err := tx.Commit(ctx); err != nil {
		return result, err
	}
	deadline := time.Now().AddDate(0, 0, -cfg.Retention)
	for _, path := range paths {
		if err := s.cleanupPodcastFile(ctx, &result, path, show, automatic, deadline); err != nil {
			return result, err
		}
	}
	return result, nil
}

func (s *server) cleanupPodcastFile(ctx context.Context, result *podcastCleanupResult, path, show string, automatic bool, deadline time.Time) error {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if automatic {
		latest, err := readPodcastResourceSettings(ctx, tx)
		if err != nil || !latest.Enabled {
			return err
		}
		deadline = time.Now().AddDate(0, 0, -latest.Retention)
	}
	values, err := listPodcastResourceRows(ctx, tx, " AND e.relative_path=$1", path)
	if err != nil || len(values) == 0 {
		return err
	}
	for _, row := range values {
		if row.Protected || row.Active || row.References > 0 || row.Favorites > 0 ||
			(show != "" && row.ShowID != show) || (automatic && (row.ZeroSince == nil || row.ZeroSince.After(deadline))) {
			return nil
		}
	}
	size, err := s.podcastResourceSize(path)
	if err != nil {
		result.FailedCount++
		return nil
	}
	head := values[0]
	result.CandidateCount++
	result.CandidateBytes += size
	result.Candidates = append(result.Candidates, object{"id": head.ID, "podcast_id": head.ShowID, "podcast_title": head.ShowTitle, "title": head.Title,
		"local_path": path, "size_bytes": size})
	if result.DryRun {
		return nil
	}
	ids := make([]string, 0, len(values))
	for _, value := range values {
		ids = append(ids, value.ID)
	}
	if _, err := tx.Exec(ctx, "UPDATE podcast_episodes SET relative_path='',file_size=NULL WHERE id=ANY($1)", ids); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_playback_cache WHERE episode_id=ANY($1)", ids); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_resource_state WHERE episode_id=ANY($1)", ids); err != nil {
		return err
	}
	if err := s.media.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		result.FailedCount++
		return nil
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	result.DeletedCount++
	result.FreedBytes += size
	return nil
}

func (s *server) cleanupPodcastResources(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Dry  *bool  `json:"dry_run"`
		Show string `json:"podcast_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.Show) > 128 {
		return failure(422, "invalid_request")
	}
	if err := userOwner(u); err != nil {
		return err
	}
	dry := body.Dry == nil || *body.Dry
	result, err := s.episodeCleanup(r.Context(), dry, false, body.Show)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) cleanPodcastDownloads(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	result, err := s.episodeCleanup(r.Context(), false, false, r.PathValue("show"))
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) podcastStorage(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastRole(r, u, r.PathValue("show"), true); err != nil {
		return err
	}
	ctx := r.Context()
	id := r.PathValue("show")
	var title string
	var episodes, downloaded, sizes int64
	err := s.db.QueryRow(ctx, `WITH files AS ( `+podcastFilesByPath+` AND e.show_id=$1 GROUP BY e.relative_path )
 SELECT p.title,(SELECT count(*) FROM podcast_episodes e WHERE e.show_id=p.id),
 (SELECT coalesce(sum(episodes),0)::bigint FROM files),(SELECT coalesce(sum(bytes),0)::bigint FROM files)
 FROM podcast_shows p WHERE p.id=$1`, id).Scan(&title, &episodes, &downloaded, &sizes)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"podcast_id": id, "podcast_title": title, "storage_path": "podcasts", "relative_path": "podcasts",
		"total_episodes": episodes, "downloaded_episodes": downloaded, "disk_usage_bytes": sizes,
		"disk_usage_human": fmt.Sprintf("%.1f MB", float64(sizes)/(1<<20))})
	return nil
}

func (s *server) acquirePodcastMedia(ctx context.Context, r *http.Request, u user, id string) (*os.File, func(), podcastOrigin, string, error) {
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return nil, nil, podcastOrigin{}, "", err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return nil, nil, podcastOrigin{}, "", err
	}
	if err := requireEpisode(r, tx, u, id); err != nil {
		return nil, nil, podcastOrigin{}, "", err
	}
	if r.Method != http.MethodHead && r.URL.Query().Get("cache") == "1" && r.URL.Query().Get("download") != "1" {
		if err := queuePodcastPlaybackCache(ctx, tx, id, u.ID, r.URL.Query().Get("network")); err != nil {
			return nil, nil, podcastOrigin{}, "", err
		}
	}
	var relative, upstream, title string
	err = tx.QueryRow(ctx, `SELECT relative_path,upstream_audio,coalesce(metadata->>'title','episode')
		FROM podcast_episodes WHERE id=$1`, id).Scan(&relative, &upstream, &title)
	if err != nil {
		return nil, nil, podcastOrigin{upstream: upstream}, title, err
	}
	if relative == "" {
		return nil, nil, podcastOrigin{upstream: upstream}, title, tx.Commit(ctx)
	}
	if strings.HasPrefix(relative, "gdrive/") {
		var origin podcastOrigin
		var account string
		err := tx.QueryRow(ctx, `SELECT account_id,remote_file_id,remote_version,file_size,media_type,file_extension FROM drive_podcast_files WHERE episode_id=$1`, id).Scan(&account, &origin.id, &origin.version, &origin.size, &origin.contentType, &origin.extension)
		if err != nil {
			return nil, nil, origin, title, err
		}
		if err = tx.Commit(ctx); err != nil {
			return nil, nil, origin, title, err
		}
		origin.drive = s.drive()
		origin.account, err = origin.drive.account(r, account)
		return nil, nil, origin, title, err
	}
	file, err := s.media.Open(relative)
	if err != nil {
		return nil, nil, podcastOrigin{upstream: upstream}, title, tx.Commit(ctx)
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		file.Close()
		return nil, nil, podcastOrigin{upstream: upstream}, title, tx.Commit(ctx)
	}
	token, err := agentID()
	if err != nil {
		file.Close()
		return nil, nil, podcastOrigin{}, "", err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_resource_leases VALUES($1,$2,now()+interval '1 day')`, token, id); err != nil {
		file.Close()
		return nil, nil, podcastOrigin{}, "", err
	}
	if err := tx.Commit(ctx); err != nil {
		file.Close()
		return nil, nil, podcastOrigin{}, "", err
	}
	release := func() {
		file.Close()
		releaseContext, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_, _ = s.db.Exec(releaseContext, "DELETE FROM podcast_resource_leases WHERE id=$1", token)
	}
	return file, release, podcastOrigin{}, title, nil
}

func (s *server) processPodcastCleanup(ctx context.Context) {
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			_, _ = s.episodeCleanup(ctx, false, true, "")
		}
	}
}

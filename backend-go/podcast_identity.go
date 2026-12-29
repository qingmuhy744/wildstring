package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerPodcastIdentity(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/podcasts/identity/backfill", s.protected(s.podcastBackfillStatus))
	mux.HandleFunc("POST /api/v1/podcasts/identity/backfill", s.protected(s.startPodcastBackfill))
	mux.HandleFunc("GET /api/v1/podcasts/identity/duplicates", s.protected(s.podcastDuplicates))
	mux.HandleFunc("POST /api/v1/podcasts/identity/merge", s.protected(s.podcastMerge))
}

type podcastIdentity struct {
	ID         string  `json:"id"`
	Title      string  `json:"title"`
	Author     string  `json:"author"`
	Feed       string  `json:"feed_url"`
	Itunes     *string `json:"itunes_id"`
	Follows    int64   `json:"followers"`
	Episodes   int64   `json:"episodes"`
	Downloaded int64   `json:"downloaded"`
	Redirects  bool    `json:"redirects"`
	created    string
}

const identitySelect = `SELECT s.id,s.title,coalesce(s.metadata->>'author',''),s.feed_url,s.itunes_id,
	(SELECT count(*) FROM podcast_active_follows f WHERE f.show_id=s.id),
	(SELECT count(*) FROM podcast_episodes e WHERE e.show_id=s.id),
	(SELECT count(*) FROM podcast_episodes e WHERE e.show_id=s.id AND e.relative_path<>''),
	coalesce(s.metadata->>'created_at',''),coalesce((s.metadata->>'redirects')::boolean,false)
	FROM podcast_shows s`

func podcastIdentities(ctx context.Context, db podcastResourceQuerier, clause string, args ...any) ([]podcastIdentity, error) {
	rows, err := db.Query(ctx, identitySelect+clause, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (podcastIdentity, error) {
		var p podcastIdentity
		err := row.Scan(&p.ID, &p.Title, &p.Author, &p.Feed, &p.Itunes, &p.Follows, &p.Episodes, &p.Downloaded, &p.created, &p.Redirects)
		return p, err
	})
}

type podcastDuplicate struct {
	Confidence string             `json:"confidence"`
	Reasons    []string           `json:"reasons"`
	Itunes     *string            `json:"itunes_id"`
	Keep       string             `json:"suggested_keep_id"`
	Shows      [2]podcastIdentity `json:"podcasts"`
}

func podcastPreferred(a, b podcastIdentity) bool {
	switch {
	case a.Redirects != b.Redirects:
		return !a.Redirects
	case a.Follows != b.Follows:
		return a.Follows > b.Follows
	case a.Downloaded != b.Downloaded:
		return a.Downloaded > b.Downloaded
	case a.created != b.created:
		return a.created < b.created
	default:
		return a.ID < b.ID
	}
}

func (s *server) duplicatePodcasts(ctx context.Context) ([]podcastDuplicate, int, int, error) {
	values, err := podcastIdentities(ctx, s.db, " WHERE EXISTS(SELECT FROM podcast_library_shows p WHERE p.show_id=s.id) ORDER BY s.id")
	if err != nil {
		return nil, 0, 0, err
	}
	type pair [2]int
	reasons := map[pair][]string{}
	groups := map[string][]int{}
	for index, show := range values {
		if show.Itunes != nil {
			groups["itunes_id:"+*show.Itunes] = append(groups["itunes_id:"+*show.Itunes], index)
		}
		if key := feedIdentityOf(show.Feed); key != "" {
			groups["feed:"+key] = append(groups["feed:"+key], index)
		}
		if title := normalize(show.Title); title != "" {
			groups["title:"+title] = append(groups["title:"+title], index)
		}
	}
	for key, indices := range groups {
		reason, _, _ := strings.Cut(key, ":")
		for i, x := range indices {
			for _, y := range indices[i+1:] {
				a, b := values[x], values[y]
				if reason == "title" && a.Author != "" && b.Author != "" && normalize(a.Author) != normalize(b.Author) {
					continue
				}
				entry := pair{x, y}
				reasons[entry] = append(reasons[entry], reason)
			}
		}
	}
	duplicates := []podcastDuplicate{}
	verified, possible := 0, 0
	for indices, entries := range reasons {
		a, b := values[indices[0]], values[indices[1]]
		exact := a.Itunes != nil && b.Itunes != nil && *a.Itunes == *b.Itunes
		keep := a.ID
		if podcastPreferred(b, a) {
			keep = b.ID
		}
		sort.Strings(entries)
		value := podcastDuplicate{Confidence: "possible", Reasons: entries, Keep: keep, Shows: [2]podcastIdentity{a, b}}
		if exact {
			value.Confidence = "verified"
			value.Itunes = a.Itunes
			verified++
		} else {
			possible++
		}
		duplicates = append(duplicates, value)
	}
	sort.Slice(duplicates, func(i, j int) bool {
		a, b := duplicates[i], duplicates[j]
		if a.Confidence != b.Confidence {
			return a.Confidence == "verified"
		}
		if a.Shows[0].ID != b.Shows[0].ID {
			return a.Shows[0].ID < b.Shows[0].ID
		}
		return a.Shows[1].ID < b.Shows[1].ID
	})
	return duplicates, verified, possible, nil
}

func (s *server) podcastDuplicates(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	duplicates, verified, possible, err := s.duplicatePodcasts(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"duplicates": duplicates, "verified": verified, "possible": possible})
	return nil
}

func (s *server) podcastMerge(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		IDs []string `json:"podcast_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) != 2 || body.IDs[0] == "" || body.IDs[1] == "" {
		return failure(422, "invalid_request")
	}
	if body.IDs[0] == body.IDs[1] {
		return failure(422, "podcast_merge_same")
	}
	for _, id := range body.IDs {
		if err := s.podcastRole(r, u, id, true); err != nil {
			return err
		}
	}
	ctx := r.Context()
	result, err := s.mergePodcasts(ctx, body.IDs)
	if err != nil {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) mergePodcasts(ctx context.Context, ids []string) (object, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return nil, err
	}
	merged, err := podcastIdentities(ctx, tx, " WHERE s.id=ANY($1) FOR UPDATE", ids)
	if err != nil {
		return nil, err
	}
	if len(merged) != 2 {
		return nil, failure(404, "podcast_not_found")
	}
	a, b := merged[0], merged[1]
	if a.Itunes == nil || b.Itunes == nil || *a.Itunes != *b.Itunes {
		return nil, failure(409, "podcast_merge_unverified")
	}
	if podcastPreferred(b, a) {
		a, b = b, a
	}
	var active bool
	err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM podcast_episodes e WHERE e.show_id=ANY($1) AND `+podcastResourceActive+`)`, ids).Scan(&active)
	if err != nil {
		return nil, err
	}
	if active {
		return nil, failure(409, "podcast_merge_busy")
	}
	type episode struct{ id, guid, audio, path string }
	readEpisodes := func(show string) ([]episode, error) {
		rows, err := tx.Query(ctx, `SELECT id,coalesce(metadata->>'guid',''),upstream_audio,relative_path
			FROM podcast_episodes WHERE show_id=$1 ORDER BY id`, show)
		if err != nil {
			return nil, err
		}
		return pgx.CollectRows(rows, func(row pgx.CollectableRow) (episode, error) {
			var e episode
			err := row.Scan(&e.id, &e.guid, &e.audio, &e.path)
			return e, err
		})
	}
	kept, err := readEpisodes(a.ID)
	if err != nil {
		return nil, err
	}
	other, err := readEpisodes(b.ID)
	if err != nil {
		return nil, err
	}
	guid, audio := map[string]episode{}, map[string]episode{}
	for _, e := range kept {
		if e.guid != "" {
			guid[e.guid] = e
		}
		if e.audio != "" {
			audio[e.audio] = e
		}
	}
	res := object{"kept_id": a.ID, "merged_id": b.ID, "episodes_moved": 0, "episodes_matched": 0, "progress_moved": 0, "progress_replaced": 0, "downloads_moved": 0, "follows_moved": 0}
	mapping := map[string]string{}
	moved := []string{}
	var obsoleteFiles []string
	for _, e := range other {
		target := guid[e.guid]
		if target.id == "" {
			target = audio[e.audio]
		}
		if target.id == "" {
			moved = append(moved, e.id)
			res["episodes_moved"] = res["episodes_moved"].(int) + 1
			continue
		}
		mapping[e.id] = target.id
		res["episodes_matched"] = res["episodes_matched"].(int) + 1
		var fresh, replaced int
		err = tx.QueryRow(ctx, `SELECT count(*) FILTER(WHERE dst.user_id IS NULL),
			count(*) FILTER(WHERE dst.user_id IS NOT NULL AND src.updated_at>dst.updated_at)
			FROM podcast_progress src LEFT JOIN podcast_progress dst ON dst.user_id=src.user_id AND dst.episode_id=$1
			WHERE src.episode_id=$2`, target.id, e.id).Scan(&fresh, &replaced)
		if err != nil {
			return nil, err
		}
		res["progress_moved"] = res["progress_moved"].(int) + fresh
		res["progress_replaced"] = res["progress_replaced"].(int) + replaced
		statements := []string{
			`INSERT INTO podcast_progress(user_id,episode_id,version,session_id,device_id,sequence,position_seconds,duration_seconds,completed,updated_at)
			SELECT user_id,$1,version+1,session_id,device_id,sequence,position_seconds,duration_seconds,completed,updated_at
			FROM podcast_progress WHERE episode_id=$2 ON CONFLICT(user_id,episode_id) DO UPDATE
			SET version=greatest(podcast_progress.version+1,excluded.version),session_id=excluded.session_id,device_id=excluded.device_id,
			sequence=excluded.sequence,position_seconds=excluded.position_seconds,duration_seconds=excluded.duration_seconds,
			completed=excluded.completed,updated_at=excluded.updated_at WHERE excluded.updated_at>podcast_progress.updated_at`,
			`INSERT INTO podcast_saved_episodes SELECT user_id,$1 FROM podcast_saved_episodes WHERE episode_id=$2 ON CONFLICT DO NOTHING`,
			`INSERT INTO podcast_automatic_saves SELECT user_id,$1 FROM podcast_automatic_saves WHERE episode_id=$2 ON CONFLICT DO NOTHING`,
			`INSERT INTO podcast_playback_cache SELECT user_id,$1 FROM podcast_playback_cache WHERE episode_id=$2 ON CONFLICT DO NOTHING`,
			`INSERT INTO podcast_favorites SELECT user_id,$1,created_at FROM podcast_favorites WHERE episode_id=$2 ON CONFLICT DO NOTHING`,
			`INSERT INTO podcast_resource_state(episode_id,protected,zero_since,version) SELECT $1,protected,zero_since,version
				FROM podcast_resource_state WHERE episode_id=$2 ON CONFLICT(episode_id) DO UPDATE SET
				protected=podcast_resource_state.protected OR excluded.protected,zero_since=least(podcast_resource_state.zero_since,excluded.zero_since),
				version=greatest(podcast_resource_state.version,excluded.version)+1`,
			`INSERT INTO podcast_download_history SELECT $1,completed_at FROM podcast_download_history WHERE episode_id=$2 ON CONFLICT DO NOTHING`,
		}
		for _, statement := range statements {
			if _, err := tx.Exec(ctx, statement, target.id, e.id); err != nil {
				return nil, err
			}
		}
		if target.path == "" && e.path != "" {
			if _, err := tx.Exec(ctx, "UPDATE podcast_episodes SET relative_path=$2,media_bytes=(SELECT media_bytes FROM podcast_episodes WHERE id=$3) WHERE id=$1", target.id, e.path, e.id); err != nil {
				return nil, err
			}
			res["downloads_moved"] = res["downloads_moved"].(int) + 1
		} else if e.path != "" && e.path != target.path {
			obsoleteFiles = append(obsoleteFiles, e.path)
		}
	}
	if err := rewritePodcastQueue(ctx, tx, b.ID, mapping); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, "UPDATE podcast_episodes SET show_id=$1 WHERE id=ANY($2)", a.ID, moved); err != nil {
		return nil, err
	}
	follows, err := tx.Exec(ctx, `INSERT INTO podcast_follows SELECT user_id,$1 FROM podcast_follows WHERE show_id=$2
		ON CONFLICT DO NOTHING`, a.ID, b.ID)
	if err != nil {
		return nil, err
	}
	res["follows_moved"] = follows.RowsAffected()
	for _, statement := range []string{
		`INSERT INTO podcast_library_shows(library_id,show_id) SELECT library_id,$1 FROM podcast_library_shows WHERE show_id=$2 ON CONFLICT DO NOTHING`,
		`INSERT INTO podcast_download_preferences SELECT user_id,$1,version,download_policy,retention_policy FROM podcast_download_preferences WHERE show_id=$2 ON CONFLICT DO NOTHING`,
		`UPDATE podcast_queue_prefs SET preferences=jsonb_set(preferences,'{shows}',
			CASE WHEN preferences->'shows' ? $1 THEN (preferences->'shows')-$2
			ELSE (preferences->'shows')-$2||jsonb_build_object($1,preferences->'shows'->$2) END)
			WHERE preferences->'shows' ? $2`,
		`UPDATE podcast_feed_keys SET show_id=$1 WHERE show_id=$2`,
		`UPDATE podcast_shows a SET publisher_id=b.publisher_id,publisher_version=a.publisher_version+1
			FROM podcast_shows b WHERE a.id=$1 AND b.id=$2 AND a.publisher_id IS NULL AND b.publisher_id IS NOT NULL`,
	} {
		if _, err := tx.Exec(ctx, statement, a.ID, b.ID); err != nil {
			return nil, err
		}
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_shows WHERE id=$1", b.ID); err != nil {
		return nil, err
	}
	if err := syncPodcastResourceState(ctx, tx, "", a.ID); err != nil {
		return nil, err
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, err
	}
	for _, path := range obsoleteFiles {
		var referenced bool
		if strings.HasPrefix(path, "podcasts/") && s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM podcast_episodes WHERE relative_path=$1)", path).Scan(&referenced) == nil && !referenced {
			_ = s.media.Remove(path)
		}
	}
	return res, nil
}

func (s *server) podcastBackfillState(ctx context.Context) (object, error) {
	var active bool
	var paused *time.Time
	var run object
	var last json.RawMessage
	err := s.db.QueryRow(ctx, "SELECT running OR pending,paused_until,state,last_run FROM podcast_identity_runs").
		Scan(&active, &paused, &run, &last)
	if err != nil {
		return nil, err
	}
	run["running"] = active
	run["paused_until"] = nil
	if paused != nil {
		run["paused_until"] = paused.Unix()
	}
	run["last_run"] = last
	var total, matched, unchecked int
	var counts json.RawMessage
	err = s.db.QueryRow(ctx, `SELECT count(*),count(itunes_id),count(*) FILTER(WHERE itunes_check_status IS NULL),
		coalesce((SELECT jsonb_object_agg(status,n) FROM (
			SELECT coalesce(itunes_check_status,'unchecked') status,count(*) n FROM podcast_shows GROUP BY status
		) grouped),'{}'::jsonb) FROM podcast_shows`).Scan(&total, &matched, &unchecked, &counts)
	if err != nil {
		return nil, err
	}
	run["total"], run["with_itunes_id"], run["unchecked"], run["counts"] = total, matched, unchecked, counts
	return run, nil
}

func (s *server) podcastBackfillStatus(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(403, "podcast_catalog_management_required")
	}
	value, err := s.podcastBackfillState(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) startPodcastBackfill(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(403, "podcast_catalog_management_required")
	}
	var body struct {
		Limit int  `json:"limit"`
		Retry bool `json:"retry_unmatched"`
	}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
	}
	if body.Limit == 0 {
		body.Limit = 100
	}
	if body.Limit < 1 || body.Limit > 1000 {
		return failure(422, "invalid_request")
	}
	if err := s.enqueuePodcastBackfill(r.Context(), body.Limit, body.Retry, "manual"); err != nil {
		return err
	}
	value, err := s.podcastBackfillState(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 202, value)
	return nil
}

func (s *server) enqueuePodcastBackfill(ctx context.Context, limit int, retry bool, trigger string) error {
	run := object{"processed": 0, "matched": 0, "no_match": 0, "failed": 0, "ambiguous": 0, "trigger": trigger}
	tag, err := s.db.Exec(ctx, `UPDATE podcast_identity_runs SET pending=true,maximum=$1,retry_unmatched=$2,
		state=$3,paused_until=NULL WHERE NOT running AND NOT pending`, limit, retry, run)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "podcast_identity_backfill_running")
	}
	return nil
}

type podcastDirectoryBudgetKey struct{}

func (s *server) runPodcastBackfill(ctx context.Context) {
	if _, err := s.db.Exec(ctx, "UPDATE podcast_identity_runs SET pending=true,running=false,paused_until=NULL WHERE running"); err != nil {
		return
	}
	defaultEnabled := "true"
	if os.Getenv("WILDSTRING_ENVIRONMENT") == "test" {
		defaultEnabled = "false"
	}
	enabled := environment("WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL", defaultEnabled) != "false"
	delay, _ := strconv.Atoi(environment("WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL_DELAY_SECONDS", "180"))
	auto := time.NewTimer(time.Duration(max(0, delay)) * time.Second)
	tick := time.NewTicker(time.Second)
	defer auto.Stop()
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-auto.C:
			if enabled {
				_ = s.enqueuePodcastBackfill(ctx, 1000, false, "auto")
			}
		case <-tick.C:
			_ = s.processPodcastBackfill(ctx)
		}
	}
}

func (s *server) processPodcastBackfill(ctx context.Context) error {
	var limit int
	var retry bool
	var run object
	err := s.db.QueryRow(ctx, `UPDATE podcast_identity_runs SET running=true,pending=false WHERE pending AND NOT running
		RETURNING maximum,retry_unmatched,state`).Scan(&limit, &retry, &run)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	defer func() {
		finish, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		run["finished_at"] = time.Now().UTC()
		if _, v, p, err := s.duplicatePodcasts(finish); err == nil {
			run["duplicates"] = object{"verified": v, "possible": p}
		}
		if ctx.Err() != nil {
			run["stopped_reason"] = "interrupted"
		}
		_, _ = s.db.Exec(finish, "UPDATE podcast_identity_runs SET running=false,paused_until=NULL,state=$1,last_run=$1", run)
	}()
	values, err := podcastIdentities(ctx, s.db, ` WHERE s.feed_url<>'' AND s.itunes_id IS NULL AND (
		s.itunes_check_status IS NULL OR s.itunes_check_status='failed' OR
		(s.itunes_check_status='no_match' AND ($1 OR s.itunes_checked_at<now()-interval '7 days')))
		ORDER BY coalesce(s.metadata->>'created_at',''),s.id LIMIT $2`, retry, limit)
	if err != nil {
		return err
	}
	budgetCtx := context.WithValue(ctx, podcastDirectoryBudgetKey{}, 13)
	for pos, value := range values {
		if pos > 0 && !waitPodcastBackfill(ctx, 2*time.Second) {
			return ctx.Err()
		}
		id, status, ambiguous, err := s.checkPodcastIdentity(budgetCtx, value)
		var problem apiError
		if errors.As(err, &problem) && problem.status == 429 {
			deadline := time.Now().Add(5 * time.Minute)
			for errors.As(err, &problem) && problem.status == 429 && time.Now().Before(deadline) {
				resume := time.Now().Add(time.Minute)
				_, _ = s.db.Exec(ctx, "UPDATE podcast_identity_runs SET paused_until=$1", resume)
				if !waitPodcastBackfill(ctx, time.Minute) {
					return ctx.Err()
				}
				id, status, ambiguous, err = s.checkPodcastIdentity(budgetCtx, value)
			}
			_, _ = s.db.Exec(ctx, "UPDATE podcast_identity_runs SET paused_until=NULL")
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if err != nil {
			status = "failed"
		}
		if _, err := s.db.Exec(ctx, `UPDATE podcast_shows SET itunes_id=nullif($2,''),itunes_checked_at=now(),
			itunes_check_status=$3 WHERE id=$1 AND itunes_id IS NULL`, value.ID, id, status); err != nil {
			return err
		}
		add := func(key string) {
			if count, ok := run[key].(float64); ok {
				run[key] = count + 1
			} else {
				run[key] = float64(1)
			}
		}
		add("processed")
		add(status)
		if ambiguous {
			add("ambiguous")
		}
		if _, err := s.db.Exec(ctx, "UPDATE podcast_identity_runs SET state=$1", run); err != nil {
			return err
		}
	}
	return nil
}

func waitPodcastBackfill(ctx context.Context, duration time.Duration) bool {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func (s *server) checkPodcastIdentity(ctx context.Context, p podcastIdentity) (string, string, bool, error) {
	address, err := feedURL(p.Feed)
	if err != nil {
		return "", "failed", false, err
	}
	targets := map[string]bool{podcastFeedIdentity(address): true}
	resolved, feedErr := s.loadRSS(ctx, address)
	if feedErr == nil {
		targets[feedIdentityOf(resolved.url)] = true
	}
	value, err := s.directorySettings(ctx, user{})
	if err != nil {
		return "", "failed", false, err
	}
	ids := map[int64]bool{}
	for _, term := range []string{p.Title, strings.TrimSpace(p.Title + " " + p.Author)} {
		if term == "" {
			continue
		}
		for _, region := range value.Regions {
			params := url.Values{"term": {term}, "country": {region}, "media": {"podcast"}, "entity": {"podcast"}, "limit": {"25"}}
			var response struct {
				Results []itunesListing `json:"results"`
			}
			_, err := s.fetchDirectory(ctx, "search:"+region+":"+normalize(term)+":25",
				directorySearchURL+"?"+params.Encode(), 10*time.Minute, &response)
			if err != nil {
				return "", "failed", false, err
			}
			for _, listing := range response.Results {
				item, ok := directoryResult(listing)
				if number, err := strconv.ParseInt(item.iTunes, 10, 64); ok && err == nil && targets[item.feedKey] {
					ids[number] = true
				}
			}
		}
		if len(ids) > 0 || p.Author == "" {
			break
		}
	}
	var first int64
	for id := range ids {
		if first == 0 || id < first {
			first = id
		}
	}
	if first > 0 {
		return strconv.FormatInt(first, 10), "matched", len(ids) > 1, nil
	}
	if feedErr != nil {
		return "", "failed", false, feedErr
	}
	return "", "no_match", false, nil
}

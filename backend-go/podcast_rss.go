package main

import (
	"context"
	"encoding/xml"
	"errors"
	"io"
	"log"
	"net/http"
	"net/url"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const feedLimit = 8 << 20

type rssImage struct {
	URL  string `xml:"url"`
	Href string `xml:"href,attr"`
}

type rssItem struct {
	GUID        string `xml:"guid"`
	Title       string `xml:"title"`
	Description string `xml:"description"`
	Published   string `xml:"pubDate"`
	Duration    string `xml:"duration"`
	Episode     string `xml:"episode"`
	Season      string `xml:"season"`
	Enclosure   struct {
		URL string `xml:"url,attr"`
	} `xml:"enclosure"`
}

type rssFeed struct {
	XMLName xml.Name `xml:"rss"`
	Channel struct {
		Title       string     `xml:"title"`
		Description string     `xml:"description"`
		Author      string     `xml:"author"`
		Image       []rssImage `xml:"image"`
		Type        string     `xml:"type"`
		Items       []rssItem  `xml:"item"`
	} `xml:"channel"`
}

type feedEpisode struct {
	guid, audio string
	published   time.Time
	metadata    object
}

type loadedFeed struct {
	url, input, verifiedID, title, author, description, cover string
	serial                                                    bool
	episodes                                                  []feedEpisode
}

func trimText(value string, limit int) string {
	characters := []rune(strings.TrimSpace(value))
	if len(characters) > limit {
		characters = characters[:limit]
	}
	return string(characters)
}

func episodeDuration(value string) int {
	total := 0
	for _, part := range strings.Split(strings.TrimSpace(value), ":") {
		seconds, err := strconv.Atoi(part)
		if err != nil || seconds < 0 || seconds > 31_536_000 || total > 31_536_000/60 {
			return 0
		}
		total = total*60 + seconds
	}
	if total > 31_536_000 {
		return 0
	}
	return total
}

func optionalPositive(value string) any {
	number, err := strconv.Atoi(strings.TrimSpace(value))
	if err != nil || number < 0 {
		return nil
	}
	return number
}

func rssDate(value string) time.Time {
	for _, layout := range []string{time.RFC1123Z, time.RFC1123, time.RFC822Z, time.RFC822, time.RFC3339, "Mon, 2 Jan 2006 15:04:05 MST", "2 Jan 2006 15:04:05 -0700", "2 Jan 2006 15:04:05 MST"} {
		if result, err := time.Parse(layout, strings.TrimSpace(value)); err == nil {
			return result.UTC()
		}
	}
	return time.Time{}
}

func resolveFeedAsset(base *url.URL, value string) string {
	if strings.TrimSpace(value) == "" {
		return ""
	}
	relative, err := url.Parse(strings.TrimSpace(value))
	if err != nil {
		return ""
	}
	u := base.ResolveReference(relative)
	if err := validatePodcastURL(u); err != nil {
		return ""
	}
	u.Fragment = ""
	return u.String()
}

func (s *server) loadRSS(ctx context.Context, u *url.URL) (loadedFeed, error) {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	// Preserve the parsed address from feedURL. The podcast transport also checks
	// each redirect and connects only to the resolved public addresses.
	req := (&http.Request{Method: http.MethodGet, URL: u, Header: make(http.Header)}).WithContext(ctx)
	req.Header.Set("Accept", "application/rss+xml, application/xml, text/xml;q=0.9")
	req.Header.Set("User-Agent", "WildString RSS")
	response, err := s.podcastHTTP.Do(req)
	if errors.Is(err, invalidPodcastURL) {
		return loadedFeed{}, failure(422, "podcast_feed_invalid")
	}
	if err != nil {
		return loadedFeed{}, failure(502, "podcast_feed_fetch_failed")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return loadedFeed{}, failure(502, "podcast_feed_fetch_failed")
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, feedLimit+1))
	if err != nil {
		return loadedFeed{}, failure(502, "podcast_feed_fetch_failed")
	}
	var feed rssFeed
	if len(payload) > feedLimit || xml.Unmarshal(payload, &feed) != nil || trimText(feed.Channel.Title, 256) == "" {
		return loadedFeed{}, failure(422, "podcast_feed_parse_failed")
	}
	c := feed.Channel
	feedAddr, err := feedURL(response.Request.URL.String())
	if err != nil {
		return loadedFeed{}, failure(422, "podcast_feed_invalid")
	}
	result := loadedFeed{url: feedAddr.String(), input: u.String(), title: trimText(c.Title, 256), author: trimText(c.Author, 256),
		description: trimText(c.Description, 4000), serial: strings.EqualFold(c.Type, "serial")}
	for _, image := range c.Image {
		candidate := image.Href
		if candidate == "" {
			candidate = image.URL
		}
		if result.cover = resolveFeedAsset(feedAddr, candidate); result.cover != "" {
			break
		}
	}
	seen := map[string]bool{}
	for _, item := range c.Items {
		audio := resolveFeedAsset(feedAddr, item.Enclosure.URL)
		if audio == "" {
			continue
		}
		guid := strings.TrimSpace(item.GUID)
		if guid == "" {
			guid = audio
		}
		if seen[guid] {
			continue
		}
		seen[guid] = true
		published := rssDate(item.Published)
		result.episodes = append(result.episodes, feedEpisode{guid: guid, audio: audio, published: published, metadata: object{
			"guid": guid, "title": trimText(item.Title, 512), "description": trimText(item.Description, 20000),
			"pub_date": trimText(item.Published, 128), "duration_seconds": episodeDuration(item.Duration),
			"episode_number": optionalPositive(item.Episode), "season_number": optionalPositive(item.Season),
		}})
		if len(result.episodes) >= 5000 {
			break
		}
	}
	sort.SliceStable(result.episodes, func(i, j int) bool { return result.episodes[i].published.After(result.episodes[j].published) })
	return result, nil
}

type feedInput struct {
	FeedURL         string  `json:"feed_url"`
	ItunesID        *string `json:"itunes_id"`
	AutoUpdate      *bool   `json:"auto_update"`
	Interval        *int    `json:"update_interval_minutes"`
	DownloadPolicy  *string `json:"download_policy"`
	RetentionPolicy *string `json:"retention_policy"`
	SlowDownload    *bool   `json:"slow_download"`
	MaxRetries      *int    `json:"max_retries"`
	RetryBackoff    *int    `json:"retry_backoff_base"`
}

func (value feedInput) advanced() bool {
	return value.AutoUpdate != nil || value.Interval != nil || value.DownloadPolicy != nil ||
		value.RetentionPolicy != nil || value.SlowDownload != nil || value.MaxRetries != nil || value.RetryBackoff != nil
}

func (value feedInput) valid() bool {
	if value.Interval != nil && (*value.Interval < 5 || *value.Interval > 1440) ||
		value.MaxRetries != nil && (*value.MaxRetries < 0 || *value.MaxRetries > 10) ||
		value.RetryBackoff != nil && (*value.RetryBackoff < 1 || *value.RetryBackoff > 60) {
		return false
	}
	if value.DownloadPolicy != nil {
		switch *value.DownloadPolicy {
		case "latest_3", "latest_5", "latest_10", "unplayed", "all", "none":
		default:
			return false
		}
	}
	return value.RetentionPolicy == nil || *value.RetentionPolicy == "keep" || *value.RetentionPolicy == "delete_after_played"
}

func (s *server) registerRSS(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/v1/podcasts/preview", s.protected(s.previewRSS))
	mux.HandleFunc("POST /api/v1/podcasts", s.protected(s.subscribeRSS))
	mux.HandleFunc("POST /api/v1/podcasts/{show}/refresh", s.protected(s.refreshRSS))
	mux.HandleFunc("POST /api/v1/podcasts/refresh-all", s.protected(s.refreshAllRSS))
	mux.HandleFunc("PUT /api/v1/podcasts/{show}/settings", s.protected(s.updateRSSSettings))
	mux.HandleFunc("GET /api/v1/podcasts/catalog-settings", s.protected(s.catalogSettings))
	mux.HandleFunc("PUT /api/v1/podcasts/catalog-settings", s.protected(s.saveCatalogSettings))
}

func managesPodcasts(u user) bool { return u.Profile == "owner" }

func (s *server) previewRSS(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		FeedURL  string  `json:"feed_url"`
		ItunesID *string `json:"itunes_id"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.ItunesID != nil && !itunesIDPattern.MatchString(*body.ItunesID) {
		return failure(422, "podcast_feed_invalid")
	}
	input, err := feedURL(body.FeedURL)
	if err != nil {
		return failure(422, "podcast_feed_invalid")
	}
	if err := s.reservePodcastDirectory(r.Context(), "preview:"+u.ID, 12, "podcast_search_rate_limited"); err != nil {
		return directoryResponseError(w, err)
	}
	feed, err := s.loadRSS(r.Context(), input)
	if err != nil {
		return err
	}
	var id *string
	var followed bool
	err = s.db.QueryRow(r.Context(), `SELECT s.id,EXISTS(SELECT 1 FROM podcast_follows WHERE show_id=s.id AND user_id=$1)
		FROM podcast_shows s WHERE (s.feed_url=ANY($2) OR EXISTS(SELECT 1 FROM podcast_feed_keys k
		WHERE k.show_id=s.id AND k.key=ANY($3))) AND EXISTS(
		SELECT 1 FROM podcast_displayed_access a WHERE a.show_id=s.id AND a.user_id=$1) LIMIT 1`,
		u.ID, []string{input.String(), feed.url}, []string{podcastFeedIdentity(input), feedIdentityOf(feed.url)}).Scan(&id, &followed)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	latest := []object{}
	for _, episode := range feed.episodes[:min(5, len(feed.episodes))] {
		latest = append(latest, object{"title": episode.metadata["title"], "pub_date": episode.metadata["pub_date"],
			"duration_seconds": episode.metadata["duration_seconds"]})
	}
	cover := ""
	if feed.cover != "" {
		key, err := s.registerPodcastArtwork(r.Context(), feed.cover)
		if err != nil {
			return err
		}
		cover = "/api/v1/podcasts/directory-cover/" + key
	}
	writeJSON(w, 200, object{"feed_url": input.String(), "resolved_feed_url": feed.url, "title": feed.title,
		"author": feed.author, "description": feed.description, "cover_url": cover, "episode_count": len(feed.episodes),
		"latest_episodes": latest, "in_catalog": id != nil, "catalog_podcast_id": id, "followed": followed})
	return nil
}

func (s *server) subscribeRSS(w http.ResponseWriter, r *http.Request, u user) error {
	var body feedInput
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !body.valid() || (body.ItunesID != nil && !itunesIDPattern.MatchString(*body.ItunesID)) {
		return failure(422, "invalid_podcast_settings")
	}
	if err := s.canSubscribeRSS(r.Context(), u, body); err != nil {
		return err
	}
	id, _, _, err := s.subscribeRSSAddress(r.Context(), u, body)
	if err != nil {
		return err
	}
	r.SetPathValue("show", id)
	return s.podcast(w, r, u)
}

func (s *server) canSubscribeRSS(ctx context.Context, u user, body feedInput) error {
	if managesPodcasts(u) {
		return nil
	}
	var allowed bool
	if err := s.db.QueryRow(ctx, "SELECT allow_user_subscriptions AND NOT ($1=ANY(blocked_user_ids)) FROM podcast_catalog_settings", u.ID).Scan(&allowed); err != nil {
		return err
	}
	if !allowed {
		return failure(403, "podcast_subscriptions_disabled")
	}
	if body.advanced() {
		return failure(403, "podcast_catalog_management_required")
	}
	return nil
}

func (s *server) subscribeRSSAddress(ctx context.Context, u user, body feedInput) (id, title, status string, err error) {
	input, err := feedURL(body.FeedURL)
	if err != nil {
		return "", "", "", failure(422, "podcast_feed_invalid")
	}
	id, title, followed, err := findSubscribedFeed(ctx, s.db, input.String(), "", u.ID)
	if err != nil {
		return "", "", "", err
	}
	var feed loadedFeed
	if id == "" {
		feed, err = s.loadRSS(ctx, input)
		if err != nil {
			return "", "", "", err
		}
		feed.verifiedID = s.verifiedDirectoryID(ctx, body.ItunesID, input.String(), feed.url)
		id, title, followed, err = findSubscribedFeed(ctx, s.db, feed.url, feed.verifiedID, u.ID)
		if err != nil {
			return "", "", "", err
		}
	}
	if id != "" {
		if feed.verifiedID != "" {
			if _, err = s.db.Exec(ctx, `UPDATE podcast_shows SET itunes_id=$2 WHERE id=$1 AND itunes_id IS NULL AND NOT EXISTS(
				SELECT 1 FROM podcast_shows WHERE itunes_id=$2)`, id, feed.verifiedID); err != nil {
				return "", "", "", err
			}
		}
		if followed {
			return id, title, "already_followed", nil
		}
		return id, title, "followed", s.followRSS(ctx, u.ID, id)
	}
	id, err = s.storeRSS(ctx, feed, "", u.ID, body)
	return id, feed.title, "added", err
}

func addPodcastSubscription(ctx context.Context, tx pgx.Tx, actor, show string) error {
	if _, err := tx.Exec(ctx, "INSERT INTO podcast_catalog_access VALUES($1,$2) ON CONFLICT DO NOTHING", actor, show); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "INSERT INTO podcast_follows VALUES($1,$2) ON CONFLICT DO NOTHING", actor, show); err != nil {
		return err
	}
	// Serial is an initial choice. Refreshes use the saved preferences, even
	// if the publisher later changes the feed type.
	prefs := defaultQueuePreferences()
	prefs.Shows[show] = showPreference{Action: "ignore", AutoLimit: new(3), Order: "asc", SkipCompleted: new(true), AutoContinue: new(true)}
	_, err := tx.Exec(ctx, `INSERT INTO podcast_queue_prefs AS p(user_id,preferences)
		SELECT $1,$3 FROM podcast_shows WHERE id=$2 AND metadata->>'serial'='true'
		ON CONFLICT(user_id) DO UPDATE SET preferences=jsonb_set(p.preferences,ARRAY['shows',$2],excluded.preferences->'shows'->$2)
		WHERE NOT (p.preferences->'shows' ? $2)`, actor, show, prefs)
	return err
}

func (s *server) followRSS(ctx context.Context, actor, show string) error {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if err := addPodcastSubscription(ctx, tx, actor, show); err != nil {
		return err
	}
	if err := reconcilePodcastDownloads(ctx, tx, show, actor); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func settingsDocument(body feedInput) object {
	result := object{}
	if body.AutoUpdate != nil {
		result["auto_update"] = *body.AutoUpdate
	}
	if body.Interval != nil {
		result["update_interval_minutes"] = *body.Interval
	}
	if body.DownloadPolicy != nil {
		result["download_policy"] = *body.DownloadPolicy
	}
	if body.RetentionPolicy != nil {
		result["retention_policy"] = *body.RetentionPolicy
	}
	if body.SlowDownload != nil {
		result["slow_download"] = *body.SlowDownload
	}
	if body.MaxRetries != nil {
		result["max_retries"] = *body.MaxRetries
	}
	if body.RetryBackoff != nil {
		result["retry_backoff_base"] = *body.RetryBackoff
	}
	return result
}

func (s *server) storeRSS(ctx context.Context, feed loadedFeed, id, subscriber string, body feedInput) (string, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback(ctx)
	if err := lockPodcastResources(ctx, tx); err != nil {
		return "", err
	}
	now := time.Now().UTC()
	initial := false
	if id == "" {
		existing, _, _, err := findSubscribedFeed(ctx, tx, feed.url, feed.verifiedID, subscriber)
		if err != nil {
			return "", err
		}
		if existing != "" {
			id = existing
		}
	}
	if id == "" {
		id = importID("podcast-feed", feedIdentityOf(feed.url))
		settings := object{"author": feed.author, "description": feed.description, "upstream_cover": feed.cover,
			"cover_url": "", "feed_url": feed.url, "auto_update": true, "update_interval_minutes": 60, "download_policy": "none",
			"retention_policy": "keep", "last_updated_at": now, "created_at": now, "storage_path": "", "serial": feed.serial,
			"slow_download": false, "max_retries": 3, "retry_backoff_base": 5, "redirects": feed.input != feed.url}
		for key, value := range settingsDocument(body) {
			settings[key] = value
		}
		result, err := tx.Exec(ctx, `INSERT INTO podcast_shows(id,title,metadata,feed_url,refresh_at,itunes_id)
			VALUES($1,$2,$3,$4,CASE WHEN ($3::jsonb->>'auto_update')::boolean
			THEN now()+make_interval(mins=>($3::jsonb->>'update_interval_minutes')::int) END,nullif($5,''))
			ON CONFLICT(id) DO NOTHING`, id, feed.title, settings, feed.url, feed.verifiedID)
		if err != nil {
			return "", err
		}
		initial = result.RowsAffected() == 1
	}
	for _, key := range []string{feedIdentityOf(feed.url), feedIdentityOf(feed.input)} {
		if key == "" {
			continue
		}
		if _, err := tx.Exec(ctx, "INSERT INTO podcast_feed_keys VALUES($1,$2) ON CONFLICT DO NOTHING", key, id); err != nil {
			return "", err
		}
	}
	// Serializing each show's refresh means only genuinely new GUIDs are
	// delivered, even when the worker and a manual refresh overlap.
	var name string
	if err := tx.QueryRow(ctx, "SELECT title FROM podcast_shows WHERE id=$1 FOR UPDATE", id).Scan(&name); err != nil {
		return "", err
	}
	fresh := []string{}
	for _, episode := range feed.episodes {
		episode.metadata["created_at"] = now
		episodeID := importID(id, episode.guid)
		var movedID string
		err := tx.QueryRow(ctx, `SELECT id FROM podcast_episodes WHERE show_id=$1 AND metadata->>'guid'=$2 ORDER BY id LIMIT 1`,
			id, episode.guid).Scan(&movedID)
		if err == nil {
			episodeID = movedID
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return "", err
		}
		var inserted bool
		err = tx.QueryRow(ctx, `WITH inserted AS (
			INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata,upstream_audio)
			VALUES($1,$2,'',$3,$4,$5) ON CONFLICT(id) DO NOTHING RETURNING id
		) SELECT EXISTS(SELECT 1 FROM inserted)`, episodeID, id, episode.published, episode.metadata, episode.audio).Scan(&inserted)
		if err != nil {
			return "", err
		}
		if inserted {
			fresh = append(fresh, episodeID)
			continue
		}
		if _, err := tx.Exec(ctx, `UPDATE podcast_episodes SET published_at=$2,
			metadata=$3::jsonb || jsonb_build_object('created_at',metadata->'created_at'),upstream_audio=$4 WHERE id=$1`,
			episodeID, episode.published, episode.metadata, episode.audio); err != nil {
			return "", err
		}
	}
	if !initial && len(fresh) > 0 {
		if err := deliverNewEpisodes(ctx, tx, id, fresh); err != nil {
			return "", err
		}
	}
	patch := object{"author": feed.author, "description": feed.description, "upstream_cover": feed.cover, "serial": feed.serial, "last_updated_at": now}
	if _, err := tx.Exec(ctx, `UPDATE podcast_shows SET title=coalesce(metadata->>'title_override',$2),
		metadata=metadata||$3::jsonb,refresh_at=CASE WHEN (metadata->>'auto_update')::boolean
		THEN now()+make_interval(mins=>(metadata->>'update_interval_minutes')::int) END WHERE id=$1`, id, feed.title, patch); err != nil {
		return "", err
	}
	if subscriber != "" {
		if err := addPodcastSubscription(ctx, tx, subscriber, id); err != nil {
			return "", err
		}
		if body.DownloadPolicy != nil || body.RetentionPolicy != nil {
			policy, retention := "none", "keep"
			if body.DownloadPolicy != nil {
				policy = *body.DownloadPolicy
			}
			if body.RetentionPolicy != nil {
				retention = *body.RetentionPolicy
			}
			if _, err := tx.Exec(ctx, `INSERT INTO podcast_download_preferences(user_id,show_id,version,download_policy,retention_policy)
				VALUES($1,$2,1,$3,$4) ON CONFLICT DO NOTHING`, subscriber, id, policy, retention); err != nil {
				return "", err
			}
		}
	}
	if err := reconcilePodcastDownloads(ctx, tx, id, ""); err != nil {
		return "", err
	}
	return id, tx.Commit(ctx)
}

func (s *server) refreshStoredRSS(ctx context.Context, id string) error {
	var raw string
	err := s.db.QueryRow(ctx, "SELECT feed_url FROM podcast_shows WHERE id=$1", id).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	}
	if err != nil {
		return err
	}
	u, err := feedURL(raw)
	if err != nil {
		return failure(422, "podcast_feed_invalid")
	}
	feed, err := s.loadRSS(ctx, u)
	if err != nil {
		return err
	}
	_, err = s.storeRSS(ctx, feed, id, "", feedInput{})
	return err
}

func (s *server) refreshRSS(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastRole(r, u, r.PathValue("show"), true); err != nil {
		return err
	}
	if err := s.refreshStoredRSS(r.Context(), r.PathValue("show")); err != nil {
		return err
	}
	return s.podcast(w, r, u)
}

func (s *server) readRefreshIDs(ctx context.Context, due bool) ([]string, error) {
	rows, err := s.db.Query(ctx, `SELECT id FROM podcast_shows s WHERE feed_url<>'' AND
		CASE WHEN $1 THEN refresh_at<=now() AND EXISTS(SELECT FROM podcast_follows f WHERE f.show_id=s.id)
		ELSE EXISTS(SELECT FROM podcast_publications p WHERE p.show_id=s.id AND p.library_id='family') END
		ORDER BY refresh_at NULLS LAST,id`, due)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *server) refreshAllRSS(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.requirePodcastDirectoryManager(r, u); err != nil {
		return err
	}
	ids, err := s.readRefreshIDs(r.Context(), false)
	if err != nil {
		return err
	}
	var completed int
	for _, id := range ids {
		if err := s.refreshStoredRSS(r.Context(), id); err == nil {
			completed++
		}
	}
	writeJSON(w, 200, object{"refreshed_count": completed, "failed_count": len(ids) - completed})
	return nil
}

func (s *server) updateRSSSettings(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		feedInput
		Title *string `json:"title"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !body.valid() || body.FeedURL != "" || body.ItunesID != nil {
		return failure(422, "invalid_podcast_settings")
	}
	if err := s.podcastRole(r, u, r.PathValue("show"), body.advanced() || body.Title == nil); err != nil {
		return err
	}
	patch := settingsDocument(body.feedInput)
	if body.Title != nil {
		title := trimText(*body.Title, 256)
		if title == "" {
			return failure(422, "invalid_podcast_settings")
		}
		patch["title_override"] = title
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("show")
	var before string
	if err = tx.QueryRow(ctx, "SELECT title FROM podcast_shows WHERE id=$1 FOR UPDATE", id).Scan(&before); errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "podcast_not_found")
	} else if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `UPDATE podcast_shows SET title=coalesce($2::jsonb->>'title_override',title),
		metadata=metadata||$2::jsonb,refresh_at=CASE WHEN feed_url<>'' AND
		((metadata||$2::jsonb)->>'auto_update')::boolean THEN
		now()+make_interval(mins=>((metadata||$2::jsonb)->>'update_interval_minutes')::int) END WHERE id=$1`,
		id, patch)
	if err != nil {
		return err
	}
	if title, ok := patch["title_override"].(string); ok && title != before {
		if _, err = tx.Exec(ctx, "UPDATE podcast_publications SET title=$2 WHERE show_id=$1", id, title); err != nil {
			return err
		}
		if err = auditSharing(ctx, tx, u, "podcast", "family", "title", id, object{"before": before, "after": title}); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.podcast(w, r, u)
}

func (s *server) catalogSettings(w http.ResponseWriter, r *http.Request, u user) error {
	var allowed bool
	var version int
	var blocked []string
	if err := s.db.QueryRow(r.Context(), "SELECT allow_user_subscriptions,version,blocked_user_ids FROM podcast_catalog_settings").Scan(&allowed, &version, &blocked); err != nil {
		return err
	}
	policy := object{"version": version, "allow_user_subscriptions": allowed, "can_add": managesPodcasts(u) || (allowed && !slices.Contains(blocked, u.ID))}
	if u.Profile == "owner" {
		policy["blocked_user_ids"] = blocked
	}
	writeJSON(w, 200, policy)
	return nil
}

func (s *server) saveCatalogSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Version int      `json:"version"`
		Allowed *bool    `json:"allow_user_subscriptions"`
		Blocked []string `json:"blocked_user_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Allowed == nil {
		return failure(422, "invalid_podcast_settings")
	}
	if body.Blocked != nil {
		var valid bool
		if err := s.db.QueryRow(r.Context(), "SELECT count(*)=cardinality($1::text[]) FROM users WHERE id=ANY($1)", body.Blocked).Scan(&valid); err != nil {
			return err
		}
		if !valid {
			return failure(422, "invalid_podcast_settings")
		}
	}
	result, err := s.db.Exec(r.Context(), `UPDATE podcast_catalog_settings SET allow_user_subscriptions=$1,
		blocked_user_ids=COALESCE($3,blocked_user_ids),version=version+1 WHERE version=$2`, *body.Allowed, body.Version, body.Blocked)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "podcast_catalog_settings_conflict")
	}
	return s.catalogSettings(w, r, u)
}

func deliverNewEpisodes(ctx context.Context, tx pgx.Tx, show string, fresh []string) error {
	rows, err := tx.Query(ctx, `SELECT f.user_id,coalesce(
		p.preferences->'shows'->$1::text->>'action',p.preferences->>'default_action','queue_last')
		FROM podcast_follows f LEFT JOIN podcast_queue_prefs p ON p.user_id=f.user_id
		WHERE f.show_id=$1 ORDER BY f.user_id`, show)
	if err != nil {
		return err
	}
	type recipient struct{ user, action string }
	users, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (recipient, error) {
		var value recipient
		err := row.Scan(&value.user, &value.action)
		return value, err
	})
	if err != nil {
		return err
	}
	now := time.Now().UTC()
	for _, recipient := range users {
		if recipient.action == "ignore" {
			continue
		}
		if _, err := tx.Exec(ctx, "SELECT 1 FROM users WHERE id=$1 FOR UPDATE", recipient.user); err != nil {
			return err
		}
		var previous []queueItem
		var notice string
		err := tx.QueryRow(ctx, "SELECT items,notice FROM podcast_queues WHERE user_id=$1", recipient.user).Scan(&previous, &notice)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		existing := map[string]bool{}
		for _, entry := range previous {
			existing[entry.EpisodeID] = true
		}
		added := []queueItem{}
		for _, id := range fresh {
			if !existing[id] {
				added = append(added, queueItem{EpisodeID: id, Origin: "rule", AddedAt: &now})
			}
		}
		if len(added) == 0 {
			continue
		}
		if previous == nil {
			previous = []queueItem{}
		}
		switch {
		case len(previous)+len(added) > 5000:
			notice = "queue_full"
		case recipient.action == "queue_next":
			previous = append(added, previous...)
		default:
			for i := len(added) - 1; i >= 0; i-- {
				previous = append(previous, added[i])
			}
		}
		if _, err := tx.Exec(ctx, `INSERT INTO podcast_queues(user_id,version,items,device_id,updated_at,notice)
			VALUES($1,1,$2,'',$3,$4) ON CONFLICT(user_id) DO UPDATE SET version=podcast_queues.version+1,
			items=excluded.items,updated_at=excluded.updated_at,notice=excluded.notice`, recipient.user, previous, now, notice); err != nil {
			return err
		}
	}
	return nil
}

func (s *server) runPodcastRefresh(ctx context.Context) {
	tick := time.NewTicker(time.Minute)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if err := s.prunePodcastDirectory(ctx); err != nil && ctx.Err() == nil {
				log.Printf("podcast directory prune: %v", err)
			}
			ids, err := s.readRefreshIDs(ctx, true)
			if err != nil {
				if ctx.Err() == nil {
					log.Printf("list due RSS refreshes: %v", err)
				}
				continue
			}
			for _, id := range ids {
				if err := s.refreshStoredRSS(ctx, id); err != nil {
					if _, scheduleErr := s.db.Exec(ctx, "UPDATE podcast_shows SET refresh_at=now()+interval '5 minutes' WHERE id=$1 AND refresh_at<=now()", id); scheduleErr != nil && ctx.Err() == nil {
						log.Printf("reschedule RSS refresh: %v", scheduleErr)
					}
				}
			}
		}
	}
}

func (s *server) runPodcastJobs(ctx context.Context) {
	if _, err := s.db.Exec(ctx, "UPDATE podcast_download_jobs SET status='queued' WHERE status='downloading'"); err != nil {
		log.Printf("recover podcast downloads: %v", err)
	}
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if err := s.processPodcastDownload(ctx); err != nil && ctx.Err() == nil {
				log.Printf("podcast download: %v", err)
			}
		}
	}
}

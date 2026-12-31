package main

import (
	"context"
	"encoding/xml"
	"errors"
	"io"
	"log"
	"net/http"
	"net/url"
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
	GUID        string   `xml:"guid"`
	Title       string   `xml:"title"`
	Description string   `xml:"description"`
	Encoded     string   `xml:"encoded"`
	People      []string `xml:"person"`
	Published   string   `xml:"pubDate"`
	Duration    string   `xml:"duration"`
	Episode     string   `xml:"episode"`
	Season      string   `xml:"season"`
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
		People      []string   `xml:"person"`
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
	directoryCover                                            string
	serial                                                    bool
	people                                                    []string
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
		description: trimText(c.Description, 4000), serial: strings.EqualFold(c.Type, "serial"), people: mergePodcastHotwords(c.People)}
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
		words := item.People
		if item.Encoded != "" && item.Encoded != item.Description {
			words = append(words, podcastNoteTerms(trimText(item.Encoded, 20000))...)
		}
		result.episodes = append(result.episodes, feedEpisode{guid: guid, audio: audio, published: published, metadata: object{
			"guid": guid, "title": trimText(item.Title, 512), "description": trimText(item.Description, 20000),
			"rss_hotwords": mergePodcastHotwords(words),
			"pub_date":     trimText(item.Published, 128), "duration_seconds": episodeDuration(item.Duration),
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
}

func managesPodcasts(u user) bool { return u.Profile == "owner" }

func (s *server) podcastAddTarget(r *http.Request, u user) (mediaSpace, error) {
	id := r.URL.Query().Get("library_id")
	if id == "" {
		return mediaSpace{}, failure(422, "library_required")
	}
	a, err := s.space(r.Context(), u, "podcast", id)
	if err == nil && !a.canAdd() {
		return a, failure(403, "permission_denied")
	}
	return a, err
}

// A preview is scoped to the selected library. An Apple ID can match a
// locally verified show here, but is never used to publish unverified feeds.
func (s *server) localPodcastPreview(ctx context.Context, userID, library, requested, address string, itunes *string) (object, error) {
	var doc object
	err := s.db.QueryRow(ctx, `SELECT jsonb_build_object(
        'feed_url',$3::text,'resolved_feed_url',s.feed_url,'title',s.title,
        'author',coalesce(s.metadata->>'author',''),'description',coalesce(s.metadata->>'description',''),
        `+showCoverField+`,'in_catalog',true,'catalog_podcast_id',s.id,
        'followed',EXISTS(SELECT FROM podcast_follows WHERE user_id=$1 AND show_id=s.id),
        'episode_count',(SELECT count(*) FROM podcast_episodes WHERE show_id=s.id),
        'latest_episodes',coalesce((SELECT jsonb_agg(jsonb_build_object('title',coalesce(e.metadata->>'title',''),
            'pub_date',e.metadata->'pub_date','duration_seconds',e.metadata->'duration_seconds') ORDER BY e.published_at DESC,e.id)
            FROM (SELECT id,metadata,published_at FROM podcast_episodes WHERE show_id=s.id ORDER BY published_at DESC,id LIMIT 5) e),'[]'))
        FROM podcast_shows s JOIN podcast_library_shows m ON m.show_id=s.id
        WHERE m.library_id=$2 AND (s.feed_url=$4 OR s.itunes_id=$5 OR EXISTS(
            SELECT FROM podcast_feed_keys k WHERE k.show_id=s.id AND k.key=$6))
        ORDER BY (s.feed_url=$4) DESC,s.id LIMIT 1`, userID, library, requested, address, itunes, feedIdentityOf(address)).Scan(&doc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return doc, err
}

func (s *server) previewRSS(w http.ResponseWriter, r *http.Request, u user) error {
	a, err := s.podcastAddTarget(r, u)
	if err != nil {
		return err
	}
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
	if err != nil || input.RawQuery != "" || strings.Contains(body.FeedURL, "#") {
		return failure(422, "podcast_feed_invalid")
	}
	local, err := s.localPodcastPreview(r.Context(), u.ID, a.ID, input.String(), input.String(), body.ItunesID)
	if err != nil {
		return err
	}
	if local != nil {
		writeJSON(w, 200, local)
		return nil
	}
	if err := s.reservePodcastDirectory(r.Context(), "preview:"+u.ID, 12, "podcast_search_rate_limited"); err != nil {
		return directoryResponseError(w, err)
	}
	feed, err := s.loadRSS(r.Context(), input)
	if err != nil {
		return err
	}
	if feed.url != input.String() {
		local, err = s.localPodcastPreview(r.Context(), u.ID, a.ID, input.String(), feed.url, nil)
		if err != nil {
			return err
		}
		if local != nil {
			writeJSON(w, 200, local)
			return nil
		}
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
		"latest_episodes": latest, "in_catalog": false, "catalog_podcast_id": nil, "followed": false})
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
	a, err := s.podcastAddTarget(r, u)
	if err != nil {
		return err
	}
	id, title, status, err := s.subscribeRSSAddress(r.Context(), u, a, body)
	if err != nil {
		return err
	}
	if status == "pending" {
		writeJSON(w, 202, object{"submission_id": id, "title": title, "status": status})
		return nil
	}
	r.SetPathValue("show", id)
	return s.podcast(w, r, u)
}

func (s *server) subscribeRSSAddress(ctx context.Context, u user, a mediaSpace, body feedInput) (id, title, status string, err error) {
	if body.advanced() && a.Role != "manager" {
		return "", "", "", failure(403, "podcast_catalog_management_required")
	}
	input, err := feedURL(body.FeedURL)
	if err != nil {
		return "", "", "", failure(422, "podcast_feed_invalid")
	}
	if input.RawQuery != "" || strings.Contains(body.FeedURL, "#") {
		return "", "", "", failure(422, "public_feed_required")
	}
	id, _, _, err = findSubscribedFeed(ctx, s.db, input.String(), "", u.ID)
	if err != nil {
		return "", "", "", err
	}
	feed := loadedFeed{url: input.String()}
	if id == "" {
		feed, err = s.loadRSS(ctx, input)
		if err != nil {
			return "", "", "", err
		}
		if strings.ContainsAny(feed.url, "?#") {
			return "", "", "", failure(422, "public_feed_required")
		}
		if body.ItunesID != nil {
			feed.verifiedID, feed.directoryCover = s.verifiedDirectoryItem(ctx, *body.ItunesID, input.String(), feed.url)
		}
	}
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return "", "", "", err
	}
	defer tx.Rollback(ctx)
	if err = lockPodcastResources(ctx, tx); err != nil {
		return "", "", "", err
	}
	a, err = readSpace(tx.QueryRow(ctx, spaceQuery(sharingTables["podcast"], false)+` AND l.id=$2 FOR SHARE OF l,g`, u.ID, a.ID), "podcast")
	if err != nil {
		return "", "", "", err
	}
	if !a.canAdd() || (body.advanced() && a.Role != "manager") {
		return "", "", "", failure(403, "permission_denied")
	}
	id, title, followed, err := findSubscribedFeed(ctx, tx, feed.url, feed.verifiedID, u.ID)
	if err != nil {
		return "", "", "", err
	}
	status = "followed"
	if id == "" {
		id, err = storeRSSFeed(ctx, tx, feed, "", body)
		if err != nil {
			return "", "", "", err
		}
		title, status = feed.title, "added"
	} else if feed.verifiedID != "" {
		if _, err = tx.Exec(ctx, `UPDATE podcast_shows SET itunes_id=$2 WHERE id=$1 AND itunes_id IS NULL AND NOT EXISTS(
 SELECT FROM podcast_shows WHERE itunes_id=$2)`, id, feed.verifiedID); err != nil {
			return "", "", "", err
		}
	}
	var mounted bool
	v := mediaSubmission{Kind: "podcast", LibraryID: a.ID, SubmitterID: u.ID, Title: title, FileName: title + ".mp3", ContentType: "audio/mpeg"}
	var address string
	err = tx.QueryRow(ctx, `SELECT s.feed_url,coalesce(s.metadata->>'author',''),
 coalesce((SELECT e.id FROM podcast_episodes e WHERE e.show_id=s.id AND e.upstream_audio<>'' ORDER BY published_at DESC,id LIMIT 1),''),
 EXISTS(SELECT FROM podcast_library_shows m WHERE m.library_id=$2 AND m.show_id=s.id)
 FROM podcast_shows s WHERE s.id=$1`, id, a.ID).Scan(&address, &v.Author, &v.Path, &mounted)
	if err != nil {
		return "", "", "", err
	}
	v.Data = object{"show_id": id, "feed_url": address}
	if mounted {
		if followed {
			return id, title, "already_followed", tx.Commit(ctx)
		}
		if err = addPodcastSubscription(ctx, tx, u.ID, id); err == nil {
			err = reconcilePodcastDownloads(ctx, tx, id, u.ID)
		}
	} else if a.pending() {
		var duplicate bool
		if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM media_submissions WHERE kind='podcast' AND library_id=$1 AND status='pending' AND data->>'show_id'=$2)`, a.ID, id).Scan(&duplicate); err != nil {
			return "", "", "", err
		}
		if duplicate {
			return "", "", "", failure(409, "submission_pending")
		}
		id, err = s.enqueueSubmission(ctx, tx, v)
		status = "pending"
	} else {
		status = "added"
		if _, err = s.publishPodcast(ctx, tx, v); err == nil {
			err = auditSharing(ctx, tx, u, "podcast", a.ID, "add", id, nil)
		}
	}
	if err != nil {
		return "", "", "", err
	}
	if status != "pending" && (body.DownloadPolicy != nil || body.RetentionPolicy != nil) {
		_, err = tx.Exec(ctx, `INSERT INTO podcast_download_preferences(user_id,show_id,version,download_policy,retention_policy)
 VALUES($1,$2,1,coalesce($3,'none'),coalesce($4,'keep')) ON CONFLICT DO NOTHING`, u.ID, id, body.DownloadPolicy, body.RetentionPolicy)
		if err != nil {
			return "", "", "", err
		}
		if err = reconcilePodcastDownloads(ctx, tx, id, u.ID); err != nil {
			return "", "", "", err
		}
	}
	err = tx.Commit(ctx)
	if err == nil && status == "added" {
		s.schedulePodcastArtwork(id)
	}
	return id, title, status, err
}

func addPodcastSubscription(ctx context.Context, tx pgx.Tx, actor, show string) error {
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
	tx, err := s.beginEvents(ctx)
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

func storeRSSFeed(ctx context.Context, tx pgx.Tx, feed loadedFeed, id string, body feedInput) (string, error) {
	now := time.Now().UTC()
	initial := false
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
		// Promote a validated preview while it is still cached. Never do a
		// network fetch inside the subscription transaction.
		if initial && (feed.cover != "" || feed.directoryCover != "") {
			_, err = tx.Exec(ctx, `INSERT INTO podcast_show_artwork(show_id,source_url,image)
                SELECT $1,url,image FROM podcast_artwork_sources
                WHERE key IN ($2,$3) AND image IS NOT NULL AND expires_at>now()
                ORDER BY key=$2 DESC LIMIT 1`, id, tokenHash(feed.cover), tokenHash(feed.directoryCover))
			if err != nil {
				return "", err
			}
		}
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
	patch := object{"author": feed.author, "description": feed.description, "rss_people": feed.people, "upstream_cover": feed.cover, "serial": feed.serial, "last_updated_at": now}
	if _, err := tx.Exec(ctx, `UPDATE podcast_shows SET title=coalesce(metadata->>'title_override',$2),
		metadata=metadata||$3::jsonb||CASE WHEN metadata ? 'description_override' THEN jsonb_build_object('description',metadata->'description_override') ELSE '{}' END,refresh_at=CASE WHEN (metadata->>'auto_update')::boolean
		THEN now()+make_interval(mins=>(metadata->>'update_interval_minutes')::int) END WHERE id=$1`, id, feed.title, patch); err != nil {
		return "", err
	}
	return id, nil
}

func (s *server) refreshFeed(ctx context.Context, feed loadedFeed, id string) error {
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err = lockPodcastResources(ctx, tx); err != nil {
		return err
	}
	if _, err = storeRSSFeed(ctx, tx, feed, id, feedInput{}); err != nil {
		return err
	}
	if err = reconcilePodcastDownloads(ctx, tx, id, ""); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err == nil {
		s.schedulePodcastArtwork(id)
	}
	return err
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
	return s.refreshFeed(ctx, feed, id)
}

func (s *server) refreshRSS(w http.ResponseWriter, r *http.Request, u user) error {
	if err := s.podcastWriteTarget(r, u, true); err != nil {
		return err
	}
	if err := s.refreshStoredRSS(r.Context(), r.PathValue("show")); err != nil {
		return err
	}
	return s.podcast(w, r, u)
}

func (s *server) readRefreshIDs(ctx context.Context, library string) ([]string, error) {
	rows, err := s.db.Query(ctx, `SELECT id FROM podcast_shows s WHERE feed_url<>'' AND
		CASE WHEN $1='' THEN refresh_at<=now() AND EXISTS(SELECT FROM podcast_active_follows f WHERE f.show_id=s.id)
		ELSE EXISTS(SELECT FROM podcast_library_shows p WHERE p.show_id=s.id AND p.library_id=$1) END
		ORDER BY refresh_at NULLS LAST,id`, library)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

func (s *server) refreshAllRSS(w http.ResponseWriter, r *http.Request, u user) error {
	library := r.URL.Query().Get("library_id")
	if library == "" {
		return failure(422, "library_required")
	}
	a, err := s.space(r.Context(), u, "podcast", library)
	if err != nil {
		return err
	}
	if a.Role != "manager" {
		return failure(403, "podcast_catalog_management_required")
	}
	ids, err := s.readRefreshIDs(r.Context(), library)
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
		Title       *string `json:"title"`
		Description *string `json:"description"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if !body.valid() || body.FeedURL != "" || body.ItunesID != nil {
		return failure(422, "invalid_podcast_settings")
	}
	if err := s.podcastWriteTarget(r, u, body.advanced() || (body.Title == nil && body.Description == nil)); err != nil {
		return err
	}
	patch := settingsDocument(body.feedInput)
	if body.Description != nil {
		patch["description"] = trimText(*body.Description, 20000)
		patch["description_override"] = patch["description"]
	}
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
		if err = auditSharing(ctx, tx, u, "podcast", r.URL.Query().Get("library_id"), "title", id, object{"before": before, "after": title}); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.podcast(w, r, u)
}

func deliverNewEpisodes(ctx context.Context, tx pgx.Tx, show string, fresh []string) error {
	rows, err := tx.Query(ctx, `SELECT f.user_id,coalesce(
		p.preferences->'shows'->$1::text->>'action',p.preferences->>'default_action','queue_last')
		FROM podcast_active_follows f LEFT JOIN podcast_queue_prefs p ON p.user_id=f.user_id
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
			ids, err := s.readRefreshIDs(ctx, "")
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
	if _, err := s.updatePodcastDownloads(ctx, "UPDATE podcast_download_jobs SET status='queued' WHERE status='downloading'"); err != nil {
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

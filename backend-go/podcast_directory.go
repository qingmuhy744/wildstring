package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

const directorySearchURL = "https://itunes.apple.com/search"
const directoryLookupURL = "https://itunes.apple.com/lookup"
const directoryChartURL = "https://rss.marketingtools.apple.com/api/v2"

var directoryRegions = strings.Fields("ae ar at au be bg br ca ch cl cn co cz de dk ee eg es fi fr gb gr hk hr hu id ie il in it jp kr kz lt lu lv mo mx my nl no nz pe ph pl pt ro ru sa se sg sk th tr tw ua us vn za")
var itunesIDPattern = regexp.MustCompile(`^[1-9][0-9]{0,19}$`)

type directorySettings struct {
	Version   int      `json:"version"`
	Regions   []string `json:"regions"`
	Custom    bool     `json:"custom_regions"`
	Default   []string `json:"default_regions"`
	Filter    bool     `json:"filter_explicit"`
	Supported []string `json:"supported_regions"`
	Max       int      `json:"max_regions"`
	Manage    bool     `json:"can_manage"`
}

func normalizeDirectoryRegions(input []string) ([]string, error) {
	var normalized []string
	for _, region := range input {
		region = strings.ToLower(strings.TrimSpace(region))
		if region == "" {
			continue
		}
		if !slices.Contains(directoryRegions, region) {
			return nil, failure(422, "podcast_search_region_invalid")
		}
		if !slices.Contains(normalized, region) {
			normalized = append(normalized, region)
		}
	}
	if len(normalized) > 5 {
		return nil, failure(422, "podcast_search_region_invalid")
	}
	return normalized, nil
}

func (s *server) directorySettings(ctx context.Context, u user) (directorySettings, error) {
	defaults, err := normalizeDirectoryRegions(strings.Split(environment("WILDSTRING_PODCAST_SEARCH_REGIONS", "us,tw,cn"), ","))
	if err != nil || len(defaults) == 0 {
		defaults = []string{"us", "tw", "cn"}
	}
	value := directorySettings{Default: defaults, Supported: directoryRegions, Max: 5, Manage: managesPodcasts(u)}
	err = s.db.QueryRow(ctx, "SELECT regions,filter_explicit,version FROM podcast_search_settings").
		Scan(&value.Regions, &value.Filter, &value.Version)
	if err != nil {
		return value, err
	}
	value.Custom = len(value.Regions) > 0
	if !value.Custom {
		value.Regions = defaults
	}
	return value, nil
}

func (s *server) getDirectorySettings(w http.ResponseWriter, r *http.Request, u user) error {
	value, err := s.directorySettings(r.Context(), u)
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) updateDirectorySettings(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(403, "podcast_catalog_management_required")
	}
	var body struct {
		Version int      `json:"version"`
		Regions []string `json:"regions"`
		Filter  *bool    `json:"filter_explicit"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	regions, err := normalizeDirectoryRegions(body.Regions)
	if err != nil {
		return err
	}
	if body.Version < 1 || body.Filter == nil || len(body.Regions) > 60 {
		return failure(422, "invalid_request")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE podcast_search_settings SET regions=$1,filter_explicit=$2,version=version+1
		WHERE version=$3`, regions, *body.Filter, body.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "podcast_search_settings_conflict")
	}
	return s.getDirectorySettings(w, r, u)
}

func (s *server) reservePodcastDirectory(ctx context.Context, bucket string, limit int, code string) error {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1,278))", bucket); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM podcast_directory_usage WHERE bucket=$1 AND requested_at<=now()-interval '1 minute'", bucket); err != nil {
		return err
	}
	var count int
	if err := tx.QueryRow(ctx, "SELECT count(*) FROM podcast_directory_usage WHERE bucket=$1", bucket).Scan(&count); err != nil {
		return err
	}
	if count >= limit {
		return failure(429, code)
	}
	if _, err := tx.Exec(ctx, "INSERT INTO podcast_directory_usage(bucket) VALUES($1)", bucket); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func (s *server) fetchDirectory(ctx context.Context, key, address string, ttl time.Duration, destination any) (bool, error) {
	var cached json.RawMessage
	err := s.db.QueryRow(ctx, "SELECT payload FROM podcast_directory_cache WHERE key=$1 AND expires_at>now()", key).Scan(&cached)
	if err == nil {
		return true, json.Unmarshal(cached, destination)
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return false, err
	}
	budget := 18
	if reserved, ok := ctx.Value(podcastDirectoryBudgetKey{}).(int); ok {
		budget = reserved
	}
	if err := s.reservePodcastDirectory(ctx, "upstream", budget, "podcast_search_rate_limited"); err != nil {
		return false, err
	}
	fetchContext, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(fetchContext, http.MethodGet, address, nil)
	if err != nil {
		return false, err
	}
	req.Header.Set("Accept", "application/json")
	res, err := s.podcastHTTP.Do(req)
	if err != nil {
		if errors.Is(fetchContext.Err(), context.DeadlineExceeded) {
			return false, failure(504, "podcast_search_timeout")
		}
		return false, failure(502, "podcast_search_upstream_failed")
	}
	defer res.Body.Close()
	if res.StatusCode == 429 {
		return false, failure(429, "podcast_search_upstream_rate_limited")
	}
	if res.StatusCode != 200 {
		return false, failure(502, "podcast_search_upstream_failed")
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, (1<<20)+1))
	if err != nil || len(data) > 1<<20 || json.Unmarshal(data, destination) != nil {
		return false, failure(502, "podcast_search_upstream_failed")
	}
	_, err = s.db.Exec(ctx, `INSERT INTO podcast_directory_cache VALUES($1,$2,$3)
		ON CONFLICT(key) DO UPDATE SET payload=excluded.payload,expires_at=excluded.expires_at`, key, json.RawMessage(data), time.Now().Add(ttl))
	return false, err
}

type itunesListing struct {
	CollectionID   int64    `json:"collectionId"`
	TrackID        int64    `json:"trackId"`
	CollectionName string   `json:"collectionName"`
	TrackName      string   `json:"trackName"`
	ArtistName     string   `json:"artistName"`
	Feed           string   `json:"feedUrl"`
	Artwork600     string   `json:"artworkUrl600"`
	Artwork100     string   `json:"artworkUrl100"`
	Genres         []string `json:"genres"`
	TrackCount     int      `json:"trackCount"`
	Explicit       string   `json:"collectionExplicitness"`
	TrackExplicit  string   `json:"trackExplicitness"`
	Release        string   `json:"releaseDate"`
	Page           string   `json:"collectionViewUrl"`
}

type podcastDirectoryHit struct {
	iTunes  string
	feedKey string
	artwork string
	regions []string
	rank    int
	public  object
}

func directoryResult(listing itunesListing) (podcastDirectoryHit, bool) {
	feed, err := feedURL(listing.Feed)
	title := trimText(listing.CollectionName, 256)
	if title == "" {
		title = trimText(listing.TrackName, 256)
	}
	if err != nil || title == "" {
		return podcastDirectoryHit{}, false
	}
	id := listing.CollectionID
	if id == 0 {
		id = listing.TrackID
	}
	itunes := ""
	if id > 0 {
		itunes = strconv.FormatInt(id, 10)
	}
	art := listing.Artwork600
	if art == "" {
		art = listing.Artwork100
	}
	art = publicDirectoryURL(art)
	genres := listing.Genres
	if genres == nil {
		genres = []string{}
	}
	explicit := strings.EqualFold(listing.Explicit, "explicit") || strings.EqualFold(listing.TrackExplicit, "explicit")
	var publicID any
	if itunes != "" {
		publicID = itunes
	}
	return podcastDirectoryHit{iTunes: itunes, feedKey: podcastFeedIdentity(feed), artwork: art, public: object{
		"itunes_id": publicID, "title": title, "author": trimText(listing.ArtistName, 256), "feed_url": feed.String(),
		"artwork_url": "", "genres": genres, "episode_count": max(0, listing.TrackCount), "explicit": explicit,
		"latest_release_at": trimText(listing.Release, 128), "page_url": publicDirectoryURL(listing.Page),
	}}, true
}

func publicDirectoryURL(raw string) string {
	u, err := feedURL(raw)
	if err != nil {
		return ""
	}
	return u.String()
}

func podcastFeedIdentity(u *url.URL) string {
	host := strings.TrimSuffix(u.Hostname(), ".")
	if port := u.Port(); port != "" && port != "80" && port != "443" {
		host += ":" + port
	}
	path := u.EscapedPath()
	for strings.Contains(path, "//") {
		path = strings.ReplaceAll(path, "//", "/")
	}
	key := host + strings.TrimRight(path, "/")
	if u.RawQuery != "" {
		key += "?" + u.RawQuery
	}
	return key
}

func (s *server) lookupDirectory(ctx context.Context, ids []string, region string) ([]itunesListing, bool, error) {
	var listing struct {
		Results []itunesListing `json:"results"`
	}
	params := url.Values{"id": {strings.Join(ids, ",")}, "entity": {"podcast"}}
	if region != "" {
		params.Set("country", region)
	}
	cached, err := s.fetchDirectory(ctx, "lookup:"+params.Encode(), directoryLookupURL+"?"+params.Encode(), 10*time.Minute, &listing)
	return listing.Results, cached, err
}

func (s *server) searchLibrary(r *http.Request, u user) (string, error) {
	id := r.URL.Query().Get("library_id")
	var allowed bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT FROM podcast_library_members WHERE user_id=$1 AND role<>'viewer' AND ($2='' OR library_id=$2))`, u.ID, id).Scan(&allowed); err != nil {
		return "", err
	}
	if !allowed {
		return "", failure(403, "permission_denied")
	}
	return id, nil
}

func (s *server) composeDirectory(ctx context.Context, u user, library string, hits []*podcastDirectoryHit, filter bool, limit int) ([]object, int, error) {
	results := []object{}
	hidden := 0
	sort.SliceStable(hits, func(i, j int) bool {
		if hits[i].rank != hits[j].rank {
			return hits[i].rank < hits[j].rank
		}
		return len(hits[i].regions) > len(hits[j].regions)
	})
	for _, hit := range hits {
		if filter && hit.public["explicit"] == true {
			hidden++
			continue
		}
		if len(results) >= limit {
			continue
		}
		var id *string
		var followed bool
		err := s.db.QueryRow(ctx, `SELECT s.id,EXISTS(SELECT 1 FROM podcast_follows f WHERE f.show_id=s.id AND f.user_id=$1)
			FROM podcast_shows s WHERE (s.feed_url=$2 OR s.itunes_id=nullif($3,'') OR
				EXISTS(SELECT 1 FROM podcast_feed_keys k WHERE k.show_id=s.id AND k.key=$4))
			AND EXISTS(SELECT FROM podcast_library_shows m JOIN podcast_library_members g USING(library_id)
 WHERE m.show_id=s.id AND g.user_id=$1 AND CASE WHEN $5='' THEN g.displayed ELSE m.library_id=$5 END)
			ORDER BY s.id LIMIT 1`, u.ID, hit.public["feed_url"], hit.iTunes, hit.feedKey, library).Scan(&id, &followed)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return nil, 0, err
		}
		hit.public["regions"], hit.public["in_catalog"], hit.public["catalog_podcast_id"], hit.public["followed"] = hit.regions, id != nil, id, followed
		hit.public["artwork_key"] = nil
		if hit.artwork != "" {
			key, err := s.registerPodcastArtwork(ctx, hit.artwork)
			if err != nil {
				return nil, 0, err
			}
			hit.public["artwork_key"] = key
			hit.public["artwork_url"] = "/api/v1/podcasts/directory-cover/" + key
		}
		results = append(results, hit.public)
	}
	return results, hidden, nil
}

func (s *server) searchDirectory(w http.ResponseWriter, r *http.Request, u user) error {
	library, err := s.searchLibrary(r, u)
	if err != nil {
		return err
	}
	term := strings.Join(strings.Fields(r.URL.Query().Get("q")), " ")
	if strings.HasPrefix(strings.ToLower(term), "http://") || strings.HasPrefix(strings.ToLower(term), "https://") {
		return failure(422, "podcast_search_query_is_url")
	}
	if term == "" || utf8.RuneCountInString(term) > 100 {
		return failure(422, "podcast_search_query_invalid")
	}
	limit, err := directoryLimit(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	if err := s.reservePodcastDirectory(ctx, "search:"+u.ID, 30, "podcast_search_rate_limited"); err != nil {
		return directoryResponseError(w, err)
	}
	settings, err := s.directorySettings(ctx, u)
	if err != nil {
		return err
	}
	hits := []*podcastDirectoryHit{}
	byKey := map[string]*podcastDirectoryHit{}
	byID := map[string]*podcastDirectoryHit{}
	failures := []object{}
	var last error
	fromCache := true
	for _, region := range settings.Regions {
		params := url.Values{"term": {term}, "country": {region}, "media": {"podcast"}, "entity": {"podcast"}, "limit": {strconv.Itoa(limit)}}
		var listing struct {
			Results []itunesListing `json:"results"`
		}
		cached, err := s.fetchDirectory(ctx, "search:"+region+":"+normalize(term)+":"+strconv.Itoa(limit),
			directorySearchURL+"?"+params.Encode(), 10*time.Minute, &listing)
		fromCache = fromCache && cached
		if err != nil {
			var problem apiError
			if !errors.As(err, &problem) {
				return err
			}
			last = err
			code := strings.TrimPrefix(problem.code, "podcast_search_")
			failures = append(failures, object{"region": region, "code": code})
			continue
		}
		for rank, row := range listing.Results {
			hit, ok := directoryResult(row)
			if !ok {
				continue
			}
			value := byKey[hit.feedKey]
			if value == nil && hit.iTunes != "" {
				value = byID[hit.iTunes]
			}
			if value == nil {
				value = &hit
				value.rank = rank
				hits = append(hits, value)
			}
			if !slices.Contains(value.regions, region) {
				value.regions = append(value.regions, region)
			}
			value.rank = min(value.rank, rank)
			byKey[hit.feedKey] = value
			if hit.iTunes != "" {
				byID[hit.iTunes] = value
			}
		}
	}
	if len(failures) == len(settings.Regions) {
		return directoryResponseError(w, last)
	}
	results, hidden, err := s.composeDirectory(ctx, u, library, hits, settings.Filter, limit)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"query": term, "provider": "itunes", "regions": settings.Regions, "failed_regions": failures,
		"cached": fromCache, "explicit_hidden": hidden, "results": results})
	return nil
}

func directoryLimit(r *http.Request) (int, error) {
	limit := 25
	if raw := r.URL.Query().Get("limit"); raw != "" {
		parsed, err := strconv.Atoi(raw)
		if err != nil || parsed < 1 || parsed > 50 {
			return 0, failure(422, "invalid_pagination")
		}
		limit = parsed
	}
	return limit, nil
}

func directoryResponseError(w http.ResponseWriter, err error) error {
	var problem apiError
	if errors.As(err, &problem) && problem.status == 429 {
		w.Header().Set("Retry-After", "60")
	}
	return err
}

func (s *server) discoverDirectory(w http.ResponseWriter, r *http.Request, u user) error {
	library, err := s.searchLibrary(r, u)
	if err != nil {
		return err
	}
	ctx := r.Context()
	settings, err := s.directorySettings(ctx, u)
	if err != nil {
		return err
	}
	region := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("region")))
	if region == "" {
		region = settings.Regions[0]
	}
	if !slices.Contains(directoryRegions, region) {
		return failure(422, "podcast_search_region_invalid")
	}
	limit, err := directoryLimit(r)
	if err != nil {
		return err
	}
	if err := s.reservePodcastDirectory(ctx, "search:"+u.ID, 30, "podcast_search_rate_limited"); err != nil {
		return directoryResponseError(w, err)
	}
	var chart struct {
		Feed struct {
			Results []struct {
				ID string `json:"id"`
			} `json:"results"`
		} `json:"feed"`
	}
	address := fmt.Sprintf("%s/%s/podcasts/top/%d/podcasts.json", directoryChartURL, region, limit)
	cached, err := s.fetchDirectory(ctx, "chart:"+region+":"+strconv.Itoa(limit), address, time.Hour, &chart)
	if err != nil {
		return directoryResponseError(w, err)
	}
	ids := []string{}
	for _, result := range chart.Feed.Results {
		if itunesIDPattern.MatchString(result.ID) {
			ids = append(ids, result.ID)
		}
		if len(ids) == limit {
			break
		}
	}
	hits := []*podcastDirectoryHit{}
	if len(ids) > 0 {
		listings, lookupCached, err := s.lookupDirectory(ctx, ids, region)
		if err != nil {
			return directoryResponseError(w, err)
		}
		cached = cached && lookupCached
		ranks := map[string]int{}
		for i, id := range ids {
			ranks[id] = i
		}
		byKey := map[string]*podcastDirectoryHit{}
		byID := map[string]*podcastDirectoryHit{}
		for _, listing := range listings {
			hit, ok := directoryResult(listing)
			rank, requested := ranks[hit.iTunes]
			if !ok || !requested {
				continue
			}
			value := byKey[hit.feedKey]
			if value == nil && hit.iTunes != "" {
				value = byID[hit.iTunes]
			}
			if value == nil {
				value = &hit
				value.rank, value.regions = rank, []string{region}
				hits = append(hits, value)
			} else {
				value.rank = min(value.rank, rank)
			}
			byKey[hit.feedKey] = value
			if hit.iTunes != "" {
				byID[hit.iTunes] = value
			}
		}
	}
	results, hidden, err := s.composeDirectory(ctx, u, library, hits, settings.Filter, limit)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"query": "", "provider": "itunes", "region": region, "regions": settings.Regions,
		"failed_regions": []any{}, "cached": cached, "explicit_hidden": hidden, "results": results})
	return nil
}

// Apple IDs from clients are hints. Require both the ID and a matching feed
// before associating directory artwork with a permanent show.
func (s *server) verifiedDirectoryItem(ctx context.Context, id string, urls ...string) (string, string) {
	if id == "" {
		return "", ""
	}
	match := func(listing itunesListing) (podcastDirectoryHit, bool) {
		item, ok := directoryResult(listing)
		if ok && item.iTunes == id {
			for _, address := range urls {
				if item.feedKey == feedIdentityOf(address) {
					return item, true
				}
			}
		}
		return podcastDirectoryHit{}, false
	}
	var cached itunesListing
	err := s.db.QueryRow(ctx, `SELECT item FROM podcast_directory_cache c,
        LATERAL jsonb_array_elements(c.payload->'results') item
        WHERE c.expires_at>now() AND item->>'collectionId'=$1
        ORDER BY c.expires_at DESC LIMIT 1`, id).Scan(&cached)
	if err == nil {
		if item, ok := match(cached); ok {
			return id, item.artwork
		}
	}
	listings, _, err := s.lookupDirectory(ctx, []string{id}, "")
	if err == nil {
		for _, listing := range listings {
			if item, ok := match(listing); ok {
				return id, item.artwork
			}
		}
	}
	return "", ""
}

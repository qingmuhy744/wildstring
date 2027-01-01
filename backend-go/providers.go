package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

const providerSchema = `
CREATE TABLE IF NOT EXISTS music_provider_settings (
 id integer PRIMARY KEY CHECK(id=1), version integer NOT NULL DEFAULT 1,
 settings jsonb NOT NULL DEFAULT '{"enabled":false,"auto_new":true,"musicbrainz":true,"lastfm":true,"caa":true,"acoustid":false,"priority":["musicbrainz","lastfm"],"public_url":"","proxy_mode":"environment"}',
 credentials text);
INSERT INTO music_provider_settings(id) VALUES(1) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS music_provider_seen (track_id text PRIMARY KEY REFERENCES tracks ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS music_provider_cache (cache_key text PRIMARY KEY, result jsonb NOT NULL, expires_at timestamptz NOT NULL);
`

const (
	musicBrainzAPI  = "https://musicbrainz.org/ws/2/"
	lastfmAPI       = "https://ws.audioscrobbler.com/2.0/"
	acoustidAPI     = "https://api.acoustid.org/v2/lookup"
	coverArchiveAPI = "https://coverartarchive.org/release/"
	providerAgent   = "WildString/1.0 (https://github.com/qingmuhy744/wildstring)"
)

type providerSettings struct {
	Version      int      `json:"version"`
	Enabled      bool     `json:"enabled"`
	AutoNew      bool     `json:"auto_new"`
	MusicBrainz  bool     `json:"musicbrainz"`
	LastFM       bool     `json:"lastfm"`
	AppleMusic   *bool    `json:"apple_music,omitempty"`
	ListenBrainz *bool    `json:"listenbrainz,omitempty"`
	CAA          bool     `json:"caa"`
	AcoustID     bool     `json:"acoustid"`
	Priority     []string `json:"priority"`
	PublicURL    string   `json:"public_url"`
	ProxyMode    string   `json:"proxy_mode"`
}

type providerCredentials struct {
	APIKey    string `json:"api_key"`
	APISecret string `json:"api_secret"`
	AcoustID  string `json:"acoustid_api_key"`
	ProxyURL  string `json:"proxy_url"`
}

func (s *server) loadProviders(ctx context.Context, db queryable, lock bool) (providerSettings, providerCredentials, *string, error) {
	var settings providerSettings
	var creds providerCredentials
	var version int
	var ref *string
	query := "SELECT version, settings, credentials FROM music_provider_settings WHERE id=1"
	if lock {
		query += " FOR UPDATE"
	}
	if err := db.QueryRow(ctx, query).Scan(&version, &settings, &ref); err != nil {
		return settings, creds, nil, err
	}
	settings.Version = version
	if ref != nil {
		data, err := s.media.ReadFile(*ref)
		if err != nil || json.Unmarshal(data, &creds) != nil {
			return settings, creds, ref, failure(503, "provider_credentials_unavailable")
		}
	}
	return settings, creds, ref, nil
}

func (s *server) writeProviderSecret(value any) (string, error) {
	data, err := json.Marshal(value)
	if err != nil {
		return "", err
	}
	id, err := agentID()
	if err != nil {
		return "", err
	}
	if err := s.media.MkdirAll(".provider-secrets", 0700); err != nil {
		return "", err
	}
	path := ".provider-secrets/" + id
	return path, s.media.WriteFile(path, data, 0600)
}

func publicProviderSettings(p providerSettings, c providerCredentials) object {
	_, fpErr := exec.LookPath("fpcalc")
	return object{
		"version": p.Version, "enabled": p.Enabled, "auto_new": p.AutoNew, "musicbrainz": p.MusicBrainz, "lastfm": p.LastFM,
		"apple_music": p.AppleMusic == nil || *p.AppleMusic, "listenbrainz": p.ListenBrainz == nil || *p.ListenBrainz,
		"caa": p.CAA, "acoustid": p.AcoustID, "priority": p.Priority, "public_url": p.PublicURL, "proxy_mode": p.ProxyMode,
		"lastfm_configured": c.APIKey != "" && c.APISecret != "", "acoustid_configured": c.AcoustID != "",
		"fingerprint_available": fpErr == nil, "proxy_configured": c.ProxyURL != "",
		"environment_proxy_configured": environment("HTTPS_PROXY", environment("https_proxy", environment("HTTP_PROXY", environment("http_proxy", environment("ALL_PROXY", environment("all_proxy", "")))))) != "",
	}
}

func (s *server) providerConfig(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicEditor(u); err != nil && u.Profile != "owner" {
		return err
	}
	config, creds, _, err := s.loadProviders(r.Context(), s.db, false)
	if err != nil {
		return err
	}
	writeJSON(w, 200, publicProviderSettings(config, creds))
	return nil
}

var providerKeyRE = regexp.MustCompile("^[a-fA-F0-9]{32}$")
var acoustidKeyRE = regexp.MustCompile("^[a-zA-Z0-9_-]{8,128}$")

func parseProviderProxy(raw string) (*url.URL, error) {
	if raw == "" {
		return nil, nil
	}
	u, err := url.Parse(raw)
	if err != nil || len(raw) > 2048 || u.Hostname() == "" || u.RawQuery != "" || u.Fragment != "" ||
		(u.Path != "" && u.Path != "/") || !slices.Contains([]string{"http", "https", "socks5", "socks5h"}, u.Scheme) {
		return nil, failure(422, "invalid_proxy_url")
	}
	return u, nil
}

func (s *server) saveProviderConfig(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		providerSettings
		APIKey      *string `json:"api_key"`
		APISecret   *string `json:"api_secret"`
		AcoustIDKey *string `json:"acoustid_api_key"`
		ProxyURL    *string `json:"proxy_url"`
	}
	body.providerSettings = providerSettings{AutoNew: true, MusicBrainz: true, LastFM: true, CAA: true,
		Priority: []string{"musicbrainz", "lastfm"}, ProxyMode: "environment"}
	if err := readJSON(w, r, &body); err != nil {
		return failure(422, "invalid_provider_settings")
	}
	if body.Version < 1 || len(body.Priority) != 2 || !slices.Contains(body.Priority, "musicbrainz") ||
		!slices.Contains(body.Priority, "lastfm") || !slices.Contains([]string{"environment", "custom", "direct"}, body.ProxyMode) {
		return failure(422, "invalid_provider_settings")
	}
	for _, key := range []*string{body.APIKey, body.APISecret} {
		if key != nil && *key != "" && !providerKeyRE.MatchString(*key) {
			return failure(422, "invalid_provider_credentials")
		}
	}
	if body.AcoustIDKey != nil && *body.AcoustIDKey != "" && !acoustidKeyRE.MatchString(*body.AcoustIDKey) {
		return failure(422, "invalid_acoustid_credentials")
	}
	if body.PublicURL != "" {
		public, err := url.Parse(body.PublicURL)
		if err != nil || len(body.PublicURL) > 2048 || (public.Scheme != "http" && public.Scheme != "https") || public.Hostname() == "" ||
			public.User != nil || public.RawQuery != "" || public.Fragment != "" || (public.Path != "" && public.Path != "/") {
			return failure(422, "invalid_public_url")
		}
		body.PublicURL = strings.TrimSuffix(body.PublicURL, "/")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	current, creds, oldRef, err := s.loadProviders(ctx, tx, true)
	if err != nil {
		return err
	}
	if current.Version != body.Version {
		return failure(409, "settings_version_conflict")
	}
	if body.AppleMusic == nil {
		body.AppleMusic = current.AppleMusic
	}
	if body.ListenBrainz == nil {
		body.ListenBrainz = current.ListenBrainz
	}
	previous := creds
	for _, update := range []struct{ dest, value *string }{
		{&creds.APIKey, body.APIKey}, {&creds.APISecret, body.APISecret}, {&creds.AcoustID, body.AcoustIDKey}, {&creds.ProxyURL, body.ProxyURL},
	} {
		if update.value != nil {
			*update.dest = *update.value
		}
	}
	if _, err := parseProviderProxy(creds.ProxyURL); err != nil {
		return err
	}
	if body.ProxyMode == "custom" && creds.ProxyURL == "" {
		return failure(422, "proxy_not_configured")
	}
	if body.AcoustID {
		if !body.MusicBrainz {
			return failure(422, "acoustid_requires_musicbrainz")
		}
		if creds.AcoustID == "" {
			return failure(422, "acoustid_not_configured")
		}
		if _, err := exec.LookPath("fpcalc"); err != nil {
			return failure(422, "fingerprint_tool_missing")
		}
	}
	if body.Enabled && !current.Enabled {
		if _, err := tx.Exec(ctx, "INSERT INTO music_provider_seen SELECT id FROM tracks ON CONFLICT DO NOTHING"); err != nil {
			return err
		}
	}
	ref := oldRef
	saved := false
	if previous != creds {
		next, err := s.writeProviderSecret(creds)
		if err != nil {
			return err
		}
		ref = &next
		defer func() {
			if !saved {
				_ = s.media.Remove(next)
			}
		}()
	}
	body.Version++
	if _, err := tx.Exec(ctx, "UPDATE music_provider_settings SET version=$1, settings=$2, credentials=$3 WHERE id=1", body.Version, body.providerSettings, ref); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	saved = true
	s.outbound.configure(body.ProxyMode, creds.ProxyURL)
	s.providerWake.notify()
	if previous != creds && oldRef != nil {
		_ = s.media.Remove(*oldRef)
	}
	writeJSON(w, 200, publicProviderSettings(body.providerSettings, creds))
	return nil
}

func (s *server) providerClient(mode string, proxy string, redirect func(*url.URL) bool) *http.Client {
	if s.providerTransport != nil {
		return &http.Client{Transport: s.providerTransport, Timeout: 20 * time.Second}
	}
	client := podcastHTTP()
	client.Timeout = 20 * time.Second
	transport := client.Transport.(*http.Transport)
	if mode == "environment" {
		transport.Proxy = http.ProxyFromEnvironment
	} else if mode == "custom" {
		value, _ := parseProviderProxy(proxy)
		transport.Proxy = http.ProxyURL(value)
		transport.DialContext = http.DefaultTransport.(*http.Transport).DialContext
	}
	client.CheckRedirect = func(r *http.Request, via []*http.Request) error {
		if len(via) >= 4 || r.URL.Scheme != "https" || !redirect(r.URL) || validatePodcastURL(r.URL) != nil {
			return errors.New("provider redirect blocked")
		}
		return nil
	}
	return client
}

var musicBrainzPace struct {
	sync.Mutex
	next time.Time
}

type providerRemoteError struct {
	Code   string
	Status int
	Retry  bool
}

func (e providerRemoteError) Error() string { return e.Code }

func providerRequestError(err error) providerRemoteError {
	var remote providerRemoteError
	if errors.As(err, &remote) {
		return remote
	}
	var problem apiError
	if errors.As(err, &problem) {
		switch problem.code {
		case pluginRateLimited:
			return providerRemoteError{pluginRateLimited, 429, true}
		case pluginAuthFailed:
			return providerRemoteError{pluginAuthFailed, 401, false}
		}
	}
	return providerRemoteError{"provider_unavailable", 0, true}
}

func (s *server) requestProvider(ctx context.Context, settings providerSettings, creds providerCredentials, endpoint string, values url.Values, post bool) (object, error) {
	u, err := url.Parse(endpoint)
	if err != nil {
		return nil, err
	}
	if u.Hostname() == "musicbrainz.org" && s.providerTransport == nil {
		musicBrainzPace.Lock()
		now := time.Now()
		wait := max(musicBrainzPace.next.Sub(now), 0)
		musicBrainzPace.next = now.Add(wait + time.Second)
		musicBrainzPace.Unlock()
		t := time.NewTimer(wait)
		defer t.Stop()
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-t.C:
		}
	}
	method := http.MethodGet
	var data io.Reader
	if post {
		method = http.MethodPost
		data = strings.NewReader(values.Encode())
	} else {
		// Public metadata cache keys do not contain the API credential.
		if endpoint == lastfmAPI {
			q := url.Values{}
			for k, v := range values {
				q[k] = v
			}
			q.Set("api_key", creds.APIKey)
			values = q
		}
		u.RawQuery = values.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, method, u.String(), data)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", providerAgent)
	req.Header.Set("Accept", "application/json")
	if post {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	client := s.providerClient(settings.ProxyMode, creds.ProxyURL, func(v *url.URL) bool {
		host := v.Hostname()
		return v.Host == u.Host || (u.Hostname() == "coverartarchive.org" && (host == "archive.org" || strings.HasSuffix(host, ".archive.org")))
	})
	start := time.Now()
	status := 0
	defer func() {
		s.diagnosticEmit(ctx, "DEBUG", "outbound.request", "outbound", object{"domain": u.Hostname(), "http_status": status, "elapsed_ms": time.Since(start).Milliseconds()}, nil)
	}()
	response, err := client.Do(req)
	if err != nil {
		return nil, providerRemoteError{"network_unavailable", 0, true}
	}
	defer response.Body.Close()
	status = response.StatusCode
	var result object
	if status == http.StatusOK || (endpoint == lastfmAPI && status == http.StatusForbidden) {
		decoder := json.NewDecoder(io.LimitReader(response.Body, 4<<20))
		if endpoint == listenBrainzSimilar {
			var artists []any
			err = decoder.Decode(&artists)
			if artists != nil {
				result = object{"artists": artists}
			}
		} else {
			err = decoder.Decode(&result)
		}
		if err == nil && endpoint == lastfmAPI && result["error"] == float64(33) {
			return nil, providerRemoteError{"lastfm_error_33", status, false}
		}
	}
	if status != http.StatusOK {
		return nil, providerRemoteError{"provider_http_error", status, status == 429 || status >= 500}
	}
	if err != nil || result == nil {
		return nil, providerRemoteError{"provider_invalid_response", status, false}
	}
	switch u.Hostname() {
	case "rss.marketingtools.apple.com":
		if _, ok := recMap(result["feed"])["results"].([]any); !ok {
			return nil, failure(502, "apple_music_invalid_response")
		}
	case "musicbrainz.org":
		if endpoint == musicBrainzAPI+"artist" {
			if _, ok := result["artists"].([]any); !ok {
				return nil, failure(502, "musicbrainz_invalid_response")
			}
		}
	case "ws.audioscrobbler.com":
		if code, ok := result["error"].(float64); ok {
			switch code {
			case 9:
				return nil, providerRemoteError{"lastfm_session_expired", status, false}
			case 10, 26:
				return nil, providerRemoteError{"lastfm_invalid_api_key", status, false}
			default:
				return nil, providerRemoteError{"lastfm_request_failed", status, code == 11 || code == 16 || code == 29}
			}
		}
	case "api.acoustid.org":
		if result["status"] != "ok" {
			return nil, providerRemoteError{"acoustid_request_failed", status, false}
		}
	}
	return result, nil
}

func (s *server) cachedProvider(ctx context.Context, cfg providerSettings, creds providerCredentials, endpoint string, values url.Values, force bool, budget *recommendationBudget) (object, error) {
	key := importID(endpoint, values.Encode())
	if budget != nil {
		key = "rec:" + importID(strconv.Itoa(cfg.Version), endpoint, values.Encode())
	}
	if !force {
		var result object
		err := s.db.QueryRow(ctx, "SELECT result FROM music_provider_cache WHERE cache_key=$1 AND expires_at>now()", key).Scan(&result)
		if err == nil {
			if budget != nil {
				if code := remoteText(result["error"]); code != "" {
					return nil, failure(502, code)
				}
				return object(recMap(result["payload"])), nil
			}
			return result, nil
		}
		if !errors.Is(err, pgx.ErrNoRows) {
			return nil, err
		}
	}
	// Only the cache miss that actually sends a request consumes a recommendation call.
	if budget != nil {
		if budget.remaining <= 0 {
			return nil, failure(429, "source_call_budget_exhausted")
		}
		budget.remaining--
	}
	result, err := s.requestProvider(ctx, cfg, creds, endpoint, values, false)
	ttl := 12 * time.Hour
	entry := result
	if budget != nil {
		ttl = 24 * time.Hour
		if strings.HasPrefix(endpoint, appleFeed) || values.Get("method") == "chart.getTopTracks" {
			ttl = 6 * time.Hour
		}
		entry = object{"payload": result}
		if err != nil {
			ttl = 5 * time.Minute
			entry = object{"error": recError(err)}
		}
	} else if err != nil {
		return nil, err
	}
	_, cacheErr := s.db.Exec(ctx, `INSERT INTO music_provider_cache VALUES($1,$2,now()+$3::interval)
   ON CONFLICT(cache_key) DO UPDATE SET result=excluded.result,expires_at=excluded.expires_at`, key, entry, ttl)
	if err != nil {
		return nil, err
	}
	if budget != nil && cacheErr == nil {
		_, _ = s.db.Exec(ctx, `DELETE FROM music_provider_cache WHERE cache_key LIKE 'rec:%' AND
    (expires_at<=now() OR cache_key IN (SELECT cache_key FROM music_provider_cache WHERE cache_key LIKE 'rec:%' ORDER BY expires_at DESC OFFSET 300))`)
	}
	return result, cacheErr
}

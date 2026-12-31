package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"golang.org/x/net/idna"
)

const serverSettingsSchema = `
ALTER TABLE instance_settings ADD COLUMN IF NOT EXISTS name text;
ALTER TABLE instance_settings ADD COLUMN IF NOT EXISTS connection_policy text;
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS transport text NOT NULL DEFAULT '';
CREATE TABLE IF NOT EXISTS site_access_settings (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton), enabled boolean NOT NULL DEFAULT false,
 hosts text[] NOT NULL DEFAULT '{}', version integer NOT NULL DEFAULT 1
);
INSERT INTO site_access_settings(singleton) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS user_avatars (
 user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE,
 jpeg bytea NOT NULL, version text NOT NULL
);
`

type serverAccessRecord struct {
	Enabled bool     `json:"enabled"`
	Hosts   []string `json:"hosts"`
	Version int      `json:"version"`
}

type instanceRecord struct {
	ID      string            `json:"instance_id"`
	Name    string            `json:"name"`
	Policy  string            `json:"connection_policy"`
	Sources map[string]string `json:"sources,omitempty"`
}

func (s *server) instance(ctx context.Context) (instanceRecord, error) {
	var id string
	var savedName, savedPolicy *string
	err := s.db.QueryRow(ctx, "SELECT instance_id::text,name,connection_policy FROM instance_settings").
		Scan(&id, &savedName, &savedPolicy)
	if err != nil {
		return instanceRecord{}, err
	}
	value := instanceRecord{ID: id, Name: "撒野", Policy: "legacy", Sources: map[string]string{"name": "default", "connection_policy": "default"}}
	if fallback := strings.TrimSpace(os.Getenv("WILDSTRING_SERVER_NAME")); validServerName(fallback) {
		value.Name, value.Sources["name"] = fallback, "environment"
	}
	if fallback := strings.TrimSpace(os.Getenv("WILDSTRING_CONNECTION_POLICY")); fallback == "mixed" || fallback == "https_only" || fallback == "legacy" {
		value.Policy, value.Sources["connection_policy"] = fallback, "environment"
	}
	if savedName != nil {
		value.Name, value.Sources["name"] = *savedName, "database"
	}
	if savedPolicy != nil {
		value.Policy, value.Sources["connection_policy"] = *savedPolicy, "database"
	}
	return value, nil
}

func validServerName(name string) bool {
	return name != "" && utf8.RuneCountInString(name) <= 80
}

func (s *server) publicServer(w http.ResponseWriter, r *http.Request) {
	value, err := s.instance(r.Context())
	if err != nil {
		writeError(w, failure(503, "server_settings_unavailable"))
		return
	}
	value.Sources = nil
	writeJSON(w, 200, value)
}

func (s *server) getServerSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	value, err := s.instance(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) changeServerSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body map[string]*string
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	var name, policy *string
	var updateName, updatePolicy bool
	for key, value := range body {
		switch key {
		case "name":
			updateName, name = true, value
			if name != nil {
				*name = strings.TrimSpace(*name)
				if !validServerName(*name) {
					return failure(422, "invalid_request")
				}
			} else if raw := os.Getenv("WILDSTRING_SERVER_NAME"); raw != "" && !validServerName(strings.TrimSpace(raw)) {
				return failure(422, "environment_setting_invalid")
			}
		case "connection_policy":
			updatePolicy, policy = true, value
			if policy != nil && *policy != "mixed" && *policy != "https_only" {
				return failure(422, "invalid_request")
			}
		default:
			return failure(422, "invalid_request")
		}
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if updateName || updatePolicy {
		var previous *string
		if err := tx.QueryRow(ctx, "SELECT connection_policy FROM instance_settings FOR UPDATE").Scan(&previous); err != nil {
			return err
		}
		changed := updatePolicy && ((previous == nil) != (policy == nil) || (previous != nil && policy != nil && *previous != *policy))
		if changed {
			if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE transport<>'https'"); err != nil {
				return err
			}
		}
		if _, err := tx.Exec(ctx, `UPDATE instance_settings SET name=CASE WHEN $1 THEN $2 ELSE name END,
			connection_policy=CASE WHEN $3 THEN $4 ELSE connection_policy END`, updateName, name, updatePolicy, policy); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if updatePolicy {
		hub := s.getCastHub()
		for _, id := range hub.subscribedAccounts() {
			hub.publish(id, "", nil)
		}
	}
	return s.getServerSettings(w, r, u)
}

var siteLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

func normalizeSiteHost(input string) (string, error) {
	if input == "" || strings.IndexFunc(input, unicode.IsSpace) >= 0 || strings.ContainsAny(input, "/\\@?#%") {
		return "", failure(422, "invalid_host")
	}
	if ip, err := netip.ParseAddr(input); err == nil {
		return ip.String(), nil
	}
	host, err := idna.Lookup.ToASCII(strings.TrimSuffix(input, "."))
	if err != nil || len(host) > 253 {
		return "", failure(422, "invalid_host")
	}
	host = strings.ToLower(host)
	for _, label := range strings.Split(host, ".") {
		if !siteLabel.MatchString(label) {
			return "", failure(422, "invalid_host")
		}
	}
	return host, nil
}

func requestSiteHost(authority string) string {
	if strings.IndexFunc(authority, unicode.IsSpace) >= 0 || strings.ContainsAny(authority, "/\\@?#%") || strings.HasSuffix(authority, ":") {
		return ""
	}
	u, err := url.Parse("//" + authority)
	if err != nil || u.Hostname() == "" || u.User != nil ||
		(!strings.HasPrefix(authority, "[") && strings.Count(authority, ":") > 1) {
		return ""
	}
	if port := u.Port(); port != "" {
		value, err := strconv.Atoi(port)
		if err != nil || value < 1 || value > 65535 {
			return ""
		}
	}
	host, err := normalizeSiteHost(u.Hostname())
	if err != nil {
		return ""
	}
	return host
}

func (s *server) readSiteAccess(ctx context.Context) (serverAccessRecord, error) {
	var value serverAccessRecord
	err := s.db.QueryRow(ctx, "SELECT enabled,hosts,version FROM site_access_settings").
		Scan(&value.Enabled, &value.Hosts, &value.Version)
	return value, err
}

func (s *server) siteAccessSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	value, err := s.readSiteAccess(r.Context())
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

func (s *server) updateSiteAccess(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Enabled *bool    `json:"enabled"`
		Hosts   []string `json:"hosts"`
		Version int      `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Enabled == nil || body.Hosts == nil || len(body.Hosts) > 50 || (*body.Enabled && len(body.Hosts) == 0) || body.Version < 1 {
		return failure(422, "invalid_request")
	}
	hosts := []string{}
	for _, raw := range body.Hosts {
		host, err := normalizeSiteHost(raw)
		if err != nil {
			return err
		}
		if !slices.Contains(hosts, host) {
			hosts = append(hosts, host)
		}
	}
	var value serverAccessRecord
	err := s.db.QueryRow(r.Context(), `UPDATE site_access_settings SET enabled=$1,hosts=$2,version=version+1
		WHERE version=$3 RETURNING enabled,hosts,version`, *body.Enabled, hosts, body.Version).
		Scan(&value.Enabled, &value.Hosts, &value.Version)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "settings_version_conflict")
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, value)
	return nil
}

type requestSecurityKey struct{}
type requestSecurity struct{ policy, transport string }

func requestTransport(r *http.Request) string {
	if state, ok := r.Context().Value(requestSecurityKey{}).(requestSecurity); ok {
		return state.transport
	}
	if r.TLS != nil {
		return "https"
	}
	return "http"
}

func sessionPolicy(r *http.Request) string {
	if state, ok := r.Context().Value(requestSecurityKey{}).(requestSecurity); ok {
		return state.policy
	}
	return "legacy"
}

func sessionCookieName(r *http.Request) string {
	if sessionPolicy(r) == "legacy" {
		return cookieName
	}
	if requestTransport(r) == "https" {
		return "wildstring_session_https"
	}
	return "wildstring_session_http"
}

func requestSessionToken(r *http.Request) string {
	if cookie, err := r.Cookie(sessionCookieName(r)); err == nil && cookie.Value != "" {
		return cookie.Value
	}
	if requestTransport(r) == "https" && sessionCookieName(r) != cookieName {
		if cookie, err := r.Cookie(cookieName); err == nil {
			return cookie.Value
		}
	}
	return ""
}

func trustedProxyPrefixes() []netip.Prefix {
	var prefixes []netip.Prefix
	for _, entry := range strings.Split(os.Getenv("WILDSTRING_TRUSTED_PROXIES"), ",") {
		raw := strings.TrimSpace(entry)
		prefix, err := netip.ParsePrefix(raw)
		if err == nil {
			prefixes = append(prefixes, prefix)
			continue
		}
		if ip, err := netip.ParseAddr(raw); err == nil {
			prefixes = append(prefixes, netip.PrefixFrom(ip, ip.BitLen()))
		}
	}
	return prefixes
}

func (s *server) requestSecurity(next http.Handler) http.Handler {
	trusted := trustedProxyPrefixes()
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		path := r.URL.Path
		if path == "/health" || path == "/health/ready" {
			next.ServeHTTP(w, r)
			return
		}
		api := strings.HasPrefix(path, "/api/v1/") || path == "/api/cast/ws"
		mcp := path == "/mcp" || strings.HasPrefix(path, "/mcp/") || path == "/oauth" ||
			strings.HasPrefix(path, "/oauth/") || strings.HasPrefix(path, "/.well-known/oauth")
		if api {
			w.Header().Set("Cache-Control", "private, no-store")
		}
		if mcp {
			w.Header().Set("Cache-Control", "no-store")
		}
		access, err := s.readSiteAccess(r.Context())
		if err != nil {
			writeError(w, failure(503, "access_settings_unavailable"))
			return
		}
		if access.Enabled && !slices.Contains(access.Hosts, requestSiteHost(r.Host)) {
			writeError(w, failure(400, "host_not_allowed"))
			return
		}
		if api || mcp {
			transport := requestTransport(r)
			addr, _, _ := net.SplitHostPort(r.RemoteAddr)
			if ip, err := netip.ParseAddr(addr); err == nil {
				for _, prefix := range trusted {
					if prefix.Contains(ip.Unmap()) {
						if forwarded := r.Header.Get("X-Forwarded-Proto"); forwarded == "http" || forwarded == "https" {
							transport = forwarded
						}
						break
					}
				}
			}
			server, err := s.instance(r.Context())
			if err != nil {
				writeError(w, failure(503, "server_settings_unavailable"))
				return
			}
			if server.Policy == "https_only" && transport != "https" && path != "/api/v1/server" {
				writeError(w, failure(403, "https_required"))
				return
			}
			r = r.WithContext(context.WithValue(r.Context(), requestSecurityKey{}, requestSecurity{server.Policy, transport}))
		}
		next.ServeHTTP(w, r)
	})
}

func (s *server) registerServerSettings(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/server", s.publicServer)
	mux.HandleFunc("GET /api/v1/manage/server", s.protected(s.getServerSettings))
	mux.HandleFunc("PATCH /api/v1/manage/server", s.protected(s.changeServerSettings))
	mux.HandleFunc("GET /api/v1/manage/access", s.protected(s.siteAccessSettings))
	mux.HandleFunc("PUT /api/v1/manage/access", s.protected(s.updateSiteAccess))
}

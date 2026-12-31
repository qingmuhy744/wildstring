package main

import (
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
)

// Keep only recognizable client names. User-Agent is untrusted display input.
func loginDevice(r *http.Request) string {
	switch r.Header.Get("X-Wildstring-Client") {
	case "android":
		return "Android"
	case "ios":
		return "iOS"
	case "macos":
		return "macOS"
	}
	ua := r.UserAgent()
	name := "Web"
	for _, app := range []struct{ key, label string }{
		{"Edg/", "Edge"}, {"Firefox/", "Firefox"}, {"Chrome/", "Chrome"}, {"Safari/", "Safari"},
	} {
		if strings.Contains(ua, app.key) {
			name = app.label
			break
		}
	}
	for _, os := range []struct{ key, label string }{
		{"Android", "Android"}, {"iPhone", "iOS"}, {"iPad", "iPadOS"}, {"Macintosh", "macOS"},
		{"Windows", "Windows"}, {"Linux", "Linux"},
	} {
		if strings.Contains(ua, os.key) {
			return name + " · " + os.label
		}
	}
	return name
}

func (s *server) loginDevices(w http.ResponseWriter, r *http.Request, u user) error {
	rows, err := s.db.Query(r.Context(), `SELECT device_id::text AS id, device, token_hash=$2 AS current,
		transport, coalesce(created_at,expires_at-$3::interval) AS created_at,
		coalesce(last_seen_at,created_at,expires_at-$3::interval) AS last_seen_at, expires_at
		FROM sessions WHERE user_id=$1 AND expires_at>now() ORDER BY current DESC, last_seen_at DESC, id`,
		u.ID, tokenHash(requestSessionToken(r)), sessionDuration)
	if err != nil {
		return err
	}
	items, err := pgx.CollectRows(rows, pgx.RowToMap)
	if err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) revokeLoginDevices(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("device")
	result, err := s.db.Exec(r.Context(), `DELETE FROM sessions WHERE user_id=$1 AND token_hash<>$2
		AND ($3='' OR device_id::text=$3)`, u.ID, tokenHash(requestSessionToken(r)), id)
	if err != nil {
		return err
	}
	if id != "" && result.RowsAffected() == 0 {
		return failure(404, "device_not_found")
	}
	if result.RowsAffected() > 0 {
		s.getCastHub().publish(u.ID, "", nil)
	}
	w.WriteHeader(204)
	return nil
}

package main

import (
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
)

const lastfmSchema = `
ALTER TABLE listening_sessions ADD COLUMN IF NOT EXISTS client_started_at timestamptz;
CREATE TABLE IF NOT EXISTS go_lastfm_state (
 state_hash text PRIMARY KEY, user_id text UNIQUE NOT NULL REFERENCES users ON DELETE CASCADE, expires_at timestamptz NOT NULL, claimed boolean NOT NULL DEFAULT false);
CREATE TABLE IF NOT EXISTS go_lastfm_accounts (
 user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE, username text NOT NULL, credential text NOT NULL,
 version integer NOT NULL DEFAULT 1, scrobble boolean NOT NULL DEFAULT false, now_playing boolean NOT NULL DEFAULT false,
 needs_auth boolean NOT NULL DEFAULT false, enabled_since timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS go_lastfm_outbox (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, session_id uuid NOT NULL, kind text NOT NULL, credential text NOT NULL,
 payload jsonb NOT NULL, status text NOT NULL DEFAULT 'queued', error text, attempts integer NOT NULL DEFAULT 0,
 created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
 next_attempt timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(user_id,session_id,kind));
CREATE INDEX IF NOT EXISTS go_lastfm_outbox_queue ON go_lastfm_outbox(next_attempt,created_at) WHERE status='queued';
`

func (s *server) registerLastfm(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/lastfm", s.protected(s.lastfmStatus))
	mux.HandleFunc("POST /api/v1/lastfm/authorize", s.protected(s.lastfmAuthorize))
	mux.HandleFunc("PUT /api/v1/lastfm", s.protected(s.lastfmPreferences))
	mux.HandleFunc("DELETE /api/v1/lastfm", s.protected(s.lastfmDisconnect))
	mux.HandleFunc("GET /api/v1/lastfm/callback", func(w http.ResponseWriter, r *http.Request) {
		if err := s.lastfmCallback(w, r); err != nil {
			writeError(w, err)
		}
	})
}

func (s *server) lastfmStatus(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	_, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	var version int
	var username string
	var scrobble, nowPlaying, needsAuth bool
	err = s.db.QueryRow(ctx, `SELECT version,username,scrobble,now_playing,needs_auth FROM go_lastfm_accounts WHERE user_id=$1`,
		u.ID).Scan(&version, &username, &scrobble, &nowPlaying, &needsAuth)
	connected := err == nil
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	var counts object
	if err := s.db.QueryRow(ctx, `SELECT coalesce(jsonb_object_agg(status,total),'{}') FROM
	 (SELECT status,count(*) total FROM go_lastfm_outbox WHERE user_id=$1 GROUP BY status) q`, u.ID).Scan(&counts); err != nil {
		return err
	}
	result := object{"configured": creds.APIKey != "" && creds.APISecret != "", "connected": connected, "scrobble": scrobble,
		"now_playing": nowPlaying, "version": version, "queue": counts}
	if connected {
		result["needs_auth"], result["username"] = needsAuth, username
	}
	writeJSON(w, 200, result)
	return nil
}

func (s *server) lastfmAuthorize(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	if !cfg.Enabled || cfg.PublicURL == "" || creds.APIKey == "" || creds.APISecret == "" {
		return failure(409, "lastfm_not_configured")
	}
	state, err := agentID()
	if err != nil {
		return err
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO go_lastfm_state(state_hash,user_id,expires_at) VALUES($1,$2,now()+interval '10 minutes')
	 ON CONFLICT(user_id) DO UPDATE SET state_hash=excluded.state_hash,expires_at=excluded.expires_at,claimed=false`, tokenHash(state), u.ID); err != nil {
		return err
	}
	query := url.Values{"api_key": {creds.APIKey}, "cb": {cfg.PublicURL + "/api/v1/lastfm/callback?state=" + state}}
	writeJSON(w, 200, object{"url": "https://www.last.fm/api/auth/?" + query.Encode()})
	return nil
}

func lastfmSign(values url.Values, creds providerCredentials) {
	keys := make([]string, 0, len(values)+1)
	values.Set("api_key", creds.APIKey)
	for name := range values {
		if name != "format" && name != "callback" && name != "api_sig" {
			keys = append(keys, name)
		}
	}
	slices.Sort(keys)
	// Last.fm requires this exact method signature. Stream the fields to avoid
	// retaining a concatenated copy of the request parameters and shared secret.
	signature := md5.New()
	for _, name := range keys {
		io.WriteString(signature, name)
		io.WriteString(signature, values.Get(name))
	}
	io.WriteString(signature, creds.APISecret)
	values.Set("api_sig", hex.EncodeToString(signature.Sum(nil)))
	values.Set("format", "json")
}

func (s *server) lastfmCallback(w http.ResponseWriter, r *http.Request) error {
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Cache-Control", "no-store")
	state, token := r.URL.Query().Get("state"), r.URL.Query().Get("token")
	if state == "" || token == "" || len(state) > 128 || len(token) > 128 {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	digest := tokenHash(state)
	var id string
	err := s.db.QueryRow(ctx, `UPDATE go_lastfm_state a SET claimed=true FROM users u
	 WHERE a.state_hash=$1 AND a.user_id=u.id AND u.enabled AND NOT a.claimed AND a.expires_at>now() RETURNING a.user_id`, digest).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(400, "lastfm_auth_expired")
	}
	if err != nil {
		return err
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer cancel()
		_, _ = s.db.Exec(cleanup, "DELETE FROM go_lastfm_state WHERE state_hash=$1", digest)
	}()
	cfg, creds, _, err := s.loadProviders(ctx, s.db, false)
	if err != nil {
		return err
	}
	if !cfg.Enabled || creds.APIKey == "" || creds.APISecret == "" {
		return failure(409, "lastfm_not_configured")
	}
	values := url.Values{"method": {"auth.getSession"}, "token": {token}}
	lastfmSign(values, creds)
	result, err := s.requestProvider(ctx, cfg, creds, lastfmAPI, values, false)
	if err != nil {
		return failure(502, "lastfm_auth_failed")
	}
	session, _ := result["session"].(map[string]any)
	key, _ := session["key"].(string)
	username, _ := session["name"].(string)
	if key == "" || len(key) > 256 || strings.IndexFunc(key, func(c rune) bool { return !unicode.IsPrint(c) || unicode.IsSpace(c) }) >= 0 ||
		username == "" || len(username) > 200 {
		return failure(502, "lastfm_auth_failed")
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	tag, err := tx.Exec(ctx, `DELETE FROM go_lastfm_state a USING users u
	 WHERE a.state_hash=$1 AND a.user_id=u.id AND u.enabled AND a.expires_at>now()`, digest)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "lastfm_auth_cancelled")
	}
	var oldRef string
	err = tx.QueryRow(ctx, "SELECT credential FROM go_lastfm_accounts WHERE user_id=$1 FOR UPDATE", id).Scan(&oldRef)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	ref, err := s.writeProviderSecret(key)
	if err != nil {
		return err
	}
	saved := false
	defer func() {
		if !saved {
			_ = s.media.Remove(ref)
		}
	}()
	if _, err = tx.Exec(ctx, `INSERT INTO go_lastfm_accounts(user_id,username,credential) VALUES($1,$2,$3)
	 ON CONFLICT(user_id) DO UPDATE SET username=excluded.username,credential=excluded.credential,version=go_lastfm_accounts.version+1,
	 scrobble=false,now_playing=false,needs_auth=false,enabled_since=now()`, id, username, ref); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, "UPDATE go_lastfm_outbox SET status='cancelled',updated_at=now() WHERE user_id=$1 AND status IN ('queued','sending')", id); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	saved = true
	if oldRef != "" {
		_ = s.media.Remove(oldRef)
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, err = fmt.Fprint(w, `<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="referrer" content="no-referrer"><title>Last.fm 已连接</title><p>已连接 Last.fm。请关闭此页，返回撒野刷新，再选择是否同步收听。</p></html>`)
	return err
}

func (s *server) lastfmPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Version    int   `json:"version"`
		Scrobble   *bool `json:"scrobble"`
		NowPlaying *bool `json:"now_playing"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Scrobble == nil || body.NowPlaying == nil {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	tag, err := tx.Exec(ctx, `UPDATE go_lastfm_accounts SET scrobble=$2,now_playing=$3,version=version+1,
	 enabled_since=CASE WHEN (NOT scrobble AND $2) OR (NOT now_playing AND $3 AND NOT scrobble) THEN now() ELSE enabled_since END
	 WHERE user_id=$1 AND version=$4`, u.ID, *body.Scrobble, *body.NowPlaying, body.Version)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(409, "settings_version_conflict")
	}
	if _, err = tx.Exec(ctx, `UPDATE go_lastfm_outbox SET status='cancelled',updated_at=now() WHERE user_id=$1 AND status IN ('queued','sending')
	 AND ((kind='scrobble' AND NOT $2::boolean) OR (kind='now_playing' AND NOT $3::boolean))`, u.ID, *body.Scrobble, *body.NowPlaying); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.lastfmStatus(w, r, u)
}

func (s *server) lastfmDisconnect(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, "DELETE FROM go_lastfm_state WHERE user_id=$1", u.ID); err != nil {
		return err
	}
	var ref string
	err = tx.QueryRow(ctx, "DELETE FROM go_lastfm_accounts WHERE user_id=$1 RETURNING credential", u.ID).Scan(&ref)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	if _, err = tx.Exec(ctx, "UPDATE go_lastfm_outbox SET status='cancelled',updated_at=now() WHERE user_id=$1 AND status IN ('queued','sending')", u.ID); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if ref != "" {
		_ = s.media.Remove(ref)
	}
	writeJSON(w, 200, object{"connected": false})
	return nil
}

func queueLastfmListening(ctx context.Context, tx pgx.Tx, userID string, session any, track trackRecord, playing bool, started time.Time, accepted int64) error {
	if !playing && track.Duration <= 30000 {
		return nil
	}
	var info struct {
		Title   string   `json:"title"`
		Album   string   `json:"album"`
		Artists []string `json:"artists"`
	}
	if err := json.Unmarshal(track.Metadata, &info); err != nil {
		return err
	}
	if info.Title == "" || len(info.Artists) == 0 {
		return nil
	}
	payload := map[string]string{"track": info.Title, "artist": info.Artists[0], "duration": strconv.FormatInt(track.Duration/1000, 10), "timestamp": strconv.FormatInt(started.Unix(), 10)}
	if info.Album != "" {
		payload["album"] = info.Album
	}
	_, err := tx.Exec(ctx, `INSERT INTO go_lastfm_outbox(user_id,session_id,kind,credential,payload)
	 SELECT a.user_id,$2,k.kind,a.credential,$3 FROM go_lastfm_accounts a JOIN music_provider_settings p ON p.id=1
	 CROSS JOIN (VALUES ('scrobble'),('now_playing')) k(kind)
	 WHERE a.user_id=$1 AND NOT a.needs_auth AND (p.settings->>'enabled')::boolean AND $4>=a.enabled_since-interval '1 second'
	 AND ((k.kind='scrobble' AND a.scrobble AND $5::boolean) OR (k.kind='now_playing' AND a.now_playing AND $6::boolean))
	 ON CONFLICT DO NOTHING`, userID, session, payload, started, track.Duration > 30000 && accepted >= min((track.Duration+1)/2, 240000),
		playing && time.Since(started) < time.Minute)
	return err
}

func (s *server) deliverLastfm(ctx context.Context, cfg providerSettings, creds providerCredentials) (bool, error) {
	if !cfg.Enabled || creds.APIKey == "" || creds.APISecret == "" {
		return false, nil
	}
	var id, session, kind, ref, status string
	var payload map[string]string
	var attempts int
	err := s.db.QueryRow(ctx, `WITH next AS (
	 SELECT o.user_id,o.session_id,o.kind,a.credential=o.credential AND NOT a.needs_auth AND u.enabled AND
	 CASE WHEN o.kind='scrobble' THEN a.scrobble ELSE a.now_playing AND o.created_at>now()-interval '30 seconds'
	   AND EXISTS(SELECT 1 FROM listening_sessions l WHERE l.id=o.session_id AND l.playback_state='playing'
	    AND l.id=(SELECT z.id FROM listening_sessions z WHERE z.user_id=o.user_id ORDER BY z.started_at DESC LIMIT 1)) END active
	 FROM go_lastfm_outbox o JOIN go_lastfm_accounts a USING(user_id) JOIN users u ON u.id=o.user_id
	 WHERE o.status='queued' AND o.next_attempt<=now() ORDER BY o.created_at LIMIT 1 FOR UPDATE OF o SKIP LOCKED)
	 UPDATE go_lastfm_outbox o SET status=CASE WHEN n.active THEN 'sending' ELSE 'cancelled' END, updated_at=now()
	 FROM next n WHERE (o.user_id,o.session_id,o.kind)=(n.user_id,n.session_id,n.kind)
	 RETURNING o.user_id,o.session_id::text,o.kind,o.credential,o.status,o.payload,o.attempts`).Scan(&id, &session, &kind, &ref, &status, &payload, &attempts)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil || status == "cancelled" {
		return err == nil, err
	}
	var sessionKey string
	data, readErr := s.media.ReadFile(ref)
	status = "failed"
	var remote providerRemoteError
	if readErr != nil || json.Unmarshal(data, &sessionKey) != nil {
		remote = providerRemoteError{"lastfm_reauthorize", 0, false}
	} else {
		values := url.Values{"method": {"track.scrobble"}, "sk": {sessionKey}}
		for key, value := range payload {
			values.Set(key, value)
		}
		if kind == "now_playing" {
			values.Set("method", "track.updateNowPlaying")
			values.Del("timestamp")
		}
		lastfmSign(values, creds)
		response, err := s.requestProvider(ctx, cfg, creds, lastfmAPI, values, true)
		if err != nil {
			remote = providerRequestError(err)
		} else {
			entry := response["nowplaying"]
			if kind == "scrobble" {
				report, _ := response["scrobbles"].(map[string]any)
				entry = report["scrobble"]
				if reports, ok := entry.([]any); ok && len(reports) == 1 {
					entry = reports[0]
				}
			}
			report, _ := entry.(map[string]any)
			ignored, _ := report["ignoredMessage"].(map[string]any)
			switch fmt.Sprint(ignored["code"]) {
			case "0":
				status = "sent"
			case "<nil>":
				remote = providerRemoteError{"lastfm_invalid_response", 0, true}
			default:
				remote = providerRemoteError{"lastfm_ignored", 0, false}
			}
		}
	}
	if remote.Retry && kind == "scrobble" && attempts < 8 {
		status = "queued"
	}
	if remote.Code == "lastfm_session_expired" || remote.Code == "lastfm_reauthorize" {
		if _, err = s.db.Exec(ctx, "UPDATE go_lastfm_accounts SET needs_auth=true WHERE user_id=$1 AND credential=$2", id, ref); err != nil {
			return false, err
		}
	}
	_, err = s.db.Exec(ctx, `UPDATE go_lastfm_outbox SET status=$4,error=nullif($5,''),attempts=attempts+1,
	 updated_at=now(),next_attempt=now()+$6*interval '1 second' WHERE user_id=$1 AND session_id=$2 AND kind=$3 AND status='sending'`,
		id, session, kind, status, remote.Code, 30*(1<<min(attempts, 6)))
	return true, err
}

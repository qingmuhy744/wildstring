package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"net"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/crypto/scrypt"
)

const cookieName = "wildstring_session"
const sessionDuration = 7 * 24 * time.Hour

type user struct {
	// Only used to expose relevant tools. The operation checks the actual target library.
	editsMusic, editsBooks, editsPodcasts, managesMusic bool

	ID          string `json:"id"`
	Username    string `json:"username"`
	Profile     string `json:"profile"`
	Version     int    `json:"version"`
	DisplayName string `json:"display_name"`
	Email       string `json:"email"`
	Language    string `json:"language"`
	Enabled     bool   `json:"enabled"`
}

const userColumns = `u.id,u.username,u.profile,u.version,coalesce(u.display_name,''),coalesce(u.email,''),u.language,u.enabled,
 EXISTS(SELECT FROM user_library_access g JOIN libraries l ON l.id=g.library_id WHERE g.user_id=u.id AND l.enabled AND g.role IN ('editor','manager')),
 EXISTS(SELECT FROM book_library_grants g WHERE g.user_id=u.id AND g.role IN ('editor','manager')),
 EXISTS(SELECT FROM podcast_library_members g WHERE g.user_id=u.id AND g.role IN ('editor','manager')),
 EXISTS(SELECT FROM user_library_access g JOIN libraries l ON l.id=g.library_id WHERE g.user_id=u.id AND l.enabled AND g.role='manager')`

func (u *user) fields() []any {
	return []any{&u.ID, &u.Username, &u.Profile, &u.Version, &u.DisplayName, &u.Email, &u.Language, &u.Enabled, &u.editsMusic, &u.editsBooks, &u.editsPodcasts, &u.managesMusic}
}

func hashPassword(password string) (string, error) {
	if n := utf8.RuneCountInString(password); n < 12 || n > 128 || len(password) > 512 {
		return "", errors.New("password must contain between 12 and 128 characters")
	}
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	digest, err := scrypt.Key([]byte(password), salt, 16384, 8, 1, 64)
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(salt) + ":" + hex.EncodeToString(digest), nil
}

func matchesPassword(encoded, password string) bool {
	saltHex, digestHex, ok := strings.Cut(encoded, ":")
	if !ok || len(password) > 512 {
		return false
	}
	salt, saltErr := hex.DecodeString(saltHex)
	want, digestErr := hex.DecodeString(digestHex)
	if saltErr != nil || digestErr != nil || len(salt) != 16 || len(want) != 64 {
		return false
	}
	got, err := scrypt.Key([]byte(password), salt, 16384, 8, 1, len(want))
	return err == nil && subtle.ConstantTimeCompare(want, got) == 1
}

func tokenHash(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func bootstrapOwner(ctx context.Context, db *pgxpool.Pool, password string) error {
	hash, err := hashPassword(password)
	if err != nil {
		return err
	}
	_, err = db.Exec(ctx, `WITH created AS (INSERT INTO users(id,username,password_hash,profile)
		VALUES('admin','admin',$1,'owner') ON CONFLICT DO NOTHING RETURNING id)
		INSERT INTO podcast_library_members(library_id,user_id,role)
		SELECT l.id,c.id,'manager' FROM created c JOIN podcast_libraries l ON l.id='family'`, hash)
	return err
}

func (s *server) session(r *http.Request) (user, error) {
	var u user
	token := requestSessionToken(r)
	if r.Header.Get("Authorization") != "" {
		switch r.Pattern {
		case "GET /api/v1/tracks/{track}/stream", "HEAD /api/v1/tracks/{track}/stream", "GET /api/v1/tracks/{track}/cover",
			"GET /api/v1/books/{book}/audiobook/files/{file}/stream", "GET /api/v1/books/{book}/cover",
			"GET /api/v1/podcasts/episodes/{episode}/stream", "HEAD /api/v1/podcasts/episodes/{episode}/stream", "GET /api/v1/podcasts/{show}/{section}":
			if r.PathValue("section") != "" && r.PathValue("section") != "cover" {
				return u, failure(401, "authentication_required")
			}
			bearer := castBearer(r)
			if bearer == "" {
				return u, failure(401, "authentication_required")
			}
			err := s.db.QueryRow(r.Context(), "SELECT "+userColumns+" FROM users u JOIN cast_nodes n ON n.owner_user_id=u.id WHERE n.token_hash=$1 AND n.revoked_at IS NULL AND u.enabled", tokenHash(bearer)).Scan(u.fields()...)
			if errors.Is(err, pgx.ErrNoRows) {
				err = failure(401, "authentication_required")
			}
			return u, err
		}
	}
	if token == "" || len(token) > 128 {
		return u, failure(401, "authentication_required")
	}
	hash := tokenHash(token)
	var touch bool
	err := s.db.QueryRow(r.Context(), "SELECT "+userColumns+`, ss.last_seen_at IS NULL OR ss.last_seen_at<now()-interval '5 minutes'
		FROM users u JOIN sessions ss ON ss.user_id=u.id
		WHERE ss.token_hash=$1 AND ss.expires_at>now() AND u.enabled
		AND (ss.transport=$2 OR (ss.transport='' AND $3))`, hash, requestTransport(r), sessionPolicy(r) == "legacy").Scan(append(u.fields(), &touch)...)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(401, "authentication_required")
	}
	if expected := r.Header.Get("X-Wildstring-Account"); err == nil && expected != "" && expected != u.ID {
		err = failure(401, "account_session_changed")
	}
	if err == nil && touch {
		_, err = s.db.Exec(r.Context(), `UPDATE sessions SET last_seen_at=now() WHERE token_hash=$1
			AND (last_seen_at IS NULL OR last_seen_at<now()-interval '5 minutes')`, hash)
	}
	return u, err
}

func (s *server) authStatus(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var configured bool
	if err := s.db.QueryRow(r.Context(), "SELECT EXISTS(SELECT 1 FROM users WHERE profile='owner' AND enabled)").Scan(&configured); err != nil {
		writeError(w, err)
		return
	}
	instance, err := s.instance(r.Context())
	if err != nil {
		writeError(w, err)
		return
	}
	instance.Sources = nil
	result := object{"configured": configured, "authenticated": false, "version": appVersion(), "build": buildInfo(), "server": instance}
	language := r.Header.Get("Accept-Language")
	if u, err := s.session(r); err == nil {
		result["user"], result["authenticated"] = u, true
		result["capabilities"] = []string{"rich_metadata_filters"}
		if u.Language != "auto" {
			language = u.Language
		}
	} else {
		var problem apiError
		if !errors.As(err, &problem) {
			writeError(w, err)
			return
		}
	}
	switch {
	case strings.HasPrefix(strings.ToLower(language), "zh"):
		result["language"] = "zh"
	default:
		result["language"] = "en"
	}
	writeJSON(w, 200, result)
}

func loginPost(handler func(http.ResponseWriter, *http.Request) error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if err := requireClient(r); err != nil {
			writeError(w, err)
			return
		}
		if err := handler(w, r); err != nil {
			writeError(w, err)
		}
	}
}

func (s *server) loginRequest(w http.ResponseWriter, r *http.Request) error {
	var body struct{ Username, Password string }
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	username := strings.ToLower(strings.TrimSpace(body.Username))
	if username == "" || len(username) > 128 || body.Password == "" || len(body.Password) > 512 {
		return failure(422, "invalid_account_input")
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	guard := tokenHash(host + "\x00" + username)
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var configured bool
	if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM users WHERE profile='owner' AND enabled)").Scan(&configured); err != nil {
		return err
	}
	if !configured {
		return failure(503, "owner_setup_required")
	}
	if err := lockLoginAttempt(ctx, tx, guard); err != nil {
		var problem apiError
		if errors.As(err, &problem) && problem.status == 429 {
			w.Header().Set("Retry-After", "60")
		}
		return err
	}
	var u user
	var hash string
	err = tx.QueryRow(ctx, "SELECT "+userColumns+", u.password_hash FROM users u WHERE lower(username)=$1 FOR SHARE", username).Scan(append(u.fields(), &hash)...)
	if errors.Is(err, pgx.ErrNoRows) {
		hash = s.dummyHash
	} else if err != nil {
		return err
	}
	if !matchesPassword(hash, body.Password) || !u.Enabled {
		if err := recordLoginFailure(ctx, tx, guard); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
		return failure(401, "invalid_credentials")
	}
	if _, err := tx.Exec(ctx, "DELETE FROM login_attempts WHERE identity=$1", guard); err != nil {
		return err
	}
	if err := s.commitSession(w, r, tx, u.ID, loginDevice(r)); err != nil {
		return err
	}
	writeJSON(w, 200, u)
	return nil
}

func (s *server) commitSession(w http.ResponseWriter, r *http.Request, tx pgx.Tx, userID, device string) error {
	ctx := r.Context()
	token := make([]byte, 32)
	if _, err := rand.Read(token); err != nil {
		return err
	}
	value := hex.EncodeToString(token)
	if _, err := tx.Exec(ctx, `INSERT INTO sessions(token_hash,user_id,expires_at,transport,device,created_at,last_seen_at)
		VALUES ($1,$2,now()+$3::interval,$4,$5,now(),now())`, tokenHash(value), userID, sessionDuration, requestTransport(r), device); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE expires_at<=now()"); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.setCookie(w, r, value, int(sessionDuration.Seconds()))
	return nil
}

func (s *server) setCookie(w http.ResponseWriter, r *http.Request, value string, age int) {
	secure := s.secureCookie
	if sessionPolicy(r) != "legacy" {
		secure = requestTransport(r) == "https"
	}
	http.SetCookie(w, &http.Cookie{Name: sessionCookieName(r), Value: value, MaxAge: age, Path: "/", HttpOnly: true, Secure: secure, SameSite: http.SameSiteStrictMode})
}

func (s *server) logout(w http.ResponseWriter, r *http.Request) {
	if err := requireClient(r); err != nil {
		writeError(w, err)
		return
	}
	if token := requestSessionToken(r); token != "" {
		var id string
		err := s.db.QueryRow(r.Context(), "DELETE FROM sessions WHERE token_hash=$1 RETURNING user_id", tokenHash(token)).Scan(&id)
		if err == nil {
			s.getCastHub().publish(id, "", nil)
		} else if !errors.Is(err, pgx.ErrNoRows) {
			writeError(w, err)
			return
		}
	}
	s.setCookie(w, r, "", -1)
	w.WriteHeader(204)
}

func (s *server) changePassword(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Current string `json:"current_password"`
		New     string `json:"new_password"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Current == "" || len(body.Current) > 512 {
		return failure(422, "invalid_account_input")
	}
	hash, err := hashPassword(body.New)
	if err != nil {
		return failure(422, "invalid_account_input")
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	guard := tokenHash(host + "\x00self:" + u.ID)
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockLoginAttempt(ctx, tx, guard); err != nil {
		var problem apiError
		if errors.As(err, &problem) && problem.status == 429 {
			w.Header().Set("Retry-After", "60")
		}
		return err
	}
	var current string
	if err := tx.QueryRow(ctx, "SELECT password_hash FROM users WHERE id=$1 AND enabled FOR UPDATE", u.ID).Scan(&current); err != nil {
		return err
	}
	if !matchesPassword(current, body.Current) {
		if err := recordLoginFailure(ctx, tx, guard); err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
		return failure(400, "current_password_incorrect")
	}
	if _, err := tx.Exec(ctx, "UPDATE users SET password_hash=$2,version=version+1 WHERE id=$1", u.ID, hash); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE user_id=$1", u.ID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM login_attempts WHERE identity=$1", guard); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.getCastHub().publish(u.ID, "", nil)
	s.setCookie(w, r, "", -1)
	w.WriteHeader(204)
	return nil
}

func lockLoginAttempt(ctx context.Context, tx pgx.Tx, guard string) error {
	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", guard); err != nil {
		return err
	}
	var locked bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM login_attempts
		WHERE identity=$1 AND failures>=5 AND last_failure>now()-interval '60 seconds')`, guard).Scan(&locked); err != nil {
		return err
	}
	if locked {
		return failure(429, "login_rate_limited")
	}
	return nil
}

func recordLoginFailure(ctx context.Context, tx pgx.Tx, guard string) error {
	_, err := tx.Exec(ctx, `INSERT INTO login_attempts VALUES ($1,1,now()) ON CONFLICT(identity)
		DO UPDATE SET failures=CASE WHEN login_attempts.last_failure>now()-interval '60 seconds'
		THEN login_attempts.failures+1 ELSE 1 END,last_failure=now()`, guard)
	return err
}

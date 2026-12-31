package main

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

var usernamePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$`)

func (s *server) registerAccounts(mux *http.ServeMux) {
	mux.HandleFunc("PUT /api/v1/auth/profile", s.protected(s.updateProfile))
	mux.HandleFunc("PUT /api/v1/auth/preferences", s.protected(s.updatePreferences))
	mux.HandleFunc("GET /api/v1/manage/users", s.protected(s.listUsers))
	mux.HandleFunc("POST /api/v1/manage/users", s.protected(s.createUser))
	mux.HandleFunc("PUT /api/v1/manage/users/{user}", s.protected(s.updateUser))
	mux.HandleFunc("POST /api/v1/manage/users/{user}/password", s.protected(s.resetUserPassword))
}

func duplicateUsername(err error) error {
	var dbError *pgconn.PgError
	if errors.As(err, &dbError) && dbError.Code == "23505" {
		return failure(409, "username_taken")
	}
	return err
}

func knownRole(profile string) bool {
	switch profile {
	case "owner", "user":
		return true
	}
	return false
}

func userOwner(u user) error {
	if u.Profile != "owner" {
		return failure(403, "owner_required")
	}
	return nil
}

func (s *server) updateProfile(w http.ResponseWriter, r *http.Request, u user) error {
	var value struct {
		Version     int    `json:"version"`
		Username    string `json:"username"`
		DisplayName string `json:"display_name"`
		Email       string `json:"email"`
	}
	if err := readJSON(w, r, &value); err != nil {
		return err
	}
	value.Username, value.DisplayName, value.Email = strings.TrimSpace(value.Username), strings.TrimSpace(value.DisplayName), strings.TrimSpace(value.Email)
	if !usernamePattern.MatchString(value.Username) || value.Version < 1 || len([]rune(value.DisplayName)) > 80 ||
		len(value.Email) > 254 || (value.Email != "" && (!strings.Contains(value.Email, "@") || strings.IndexFunc(value.Email, unicode.IsSpace) >= 0)) {
		return failure(422, "invalid_account_input")
	}
	err := s.db.QueryRow(r.Context(), `UPDATE users u SET username=$2,display_name=$3,email=$4,version=version+1
		WHERE id=$1 AND version=$5 RETURNING `+userColumns, u.ID, value.Username, value.DisplayName, value.Email, value.Version).Scan(u.fields()...)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "user_version_conflict")
	}
	if err != nil {
		return duplicateUsername(err)
	}
	writeJSON(w, 200, u)
	return nil
}

func (s *server) updatePreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var value struct {
		Language string `json:"language"`
	}
	if err := readJSON(w, r, &value); err != nil {
		return err
	}
	switch value.Language {
	case "auto", "zh", "en":
	default:
		return failure(422, "invalid_account_input")
	}
	err := s.db.QueryRow(r.Context(), "UPDATE users u SET language=$2 WHERE id=$1 RETURNING "+userColumns, u.ID, value.Language).Scan(u.fields()...)
	if err != nil {
		return err
	}
	writeJSON(w, 200, u)
	return nil
}

func (s *server) listUsers(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT `+userColumns+`,a.enabled,a.background_allowed,a.daily_limit,coalesce(d.calls,0)
 FROM users u JOIN go_agent_access a ON a.id=u.id
 LEFT JOIN go_agent_user_usage d ON d.user_id=u.id AND d.day=$1
 ORDER BY lower(u.username),u.id`, agentUsageDay(time.Now()))
	if err != nil {
		return err
	}
	defer rows.Close()
	type account struct {
		user
		AI struct {
			Enabled           bool   `json:"enabled"`
			BackgroundAllowed bool   `json:"background_allowed"`
			DailyLimit        *int   `json:"daily_limit"`
			UsedToday         int    `json:"used_today"`
			Timezone          string `json:"timezone"`
		} `json:"ai"`
	}
	items := []account{}
	for rows.Next() {
		var record account
		a := &record.AI
		a.Timezone = agentUsageZone.String()
		if err := rows.Scan(append(record.fields(), &a.Enabled, &a.BackgroundAllowed, &a.DailyLimit, &a.UsedToday)...); err != nil {
			return err
		}
		items = append(items, record)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items})
	return nil
}

func (s *server) createUser(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var value struct {
		Username   string   `json:"username"`
		Password   string   `json:"password"`
		Profile    string   `json:"profile"`
		LibraryIDs []string `json:"library_ids"`
	}
	if err := readJSON(w, r, &value); err != nil {
		return err
	}
	if value.Profile == "" {
		value.Profile = "user"
	}
	if !usernamePattern.MatchString(value.Username) || !knownRole(value.Profile) || len(value.LibraryIDs) > 1000 {
		return failure(422, "invalid_account_input")
	}
	hash, err := hashPassword(value.Password)
	if err != nil {
		return failure(422, "invalid_account_input")
	}
	random := make([]byte, 16)
	if _, err := rand.Read(random); err != nil {
		return err
	}
	id := hex.EncodeToString(random)
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var result user
	err = tx.QueryRow(ctx, `INSERT INTO users AS u(id,username,password_hash,profile)
		VALUES($1,$2,$3,$4) RETURNING `+userColumns, id, value.Username, hash, value.Profile).Scan(result.fields()...)
	if err != nil {
		return duplicateUsername(err)
	}
	if err = grantInitialMusicLibraries(r, tx, id, value.LibraryIDs); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 201, result)
	return nil
}

func (s *server) changeUser(w http.ResponseWriter, r *http.Request, u user, version int, profile string, enabled *bool, hash string) error {
	ctx := r.Context()
	id := r.PathValue("user")
	if id == u.ID {
		if hash != "" {
			return failure(409, "use_self_password_change")
		}
		return failure(409, "cannot_change_self_profile")
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var record user
	err = tx.QueryRow(ctx, "SELECT "+userColumns+" FROM users u WHERE id=$1 FOR UPDATE", id).Scan(record.fields()...)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "user_not_found")
	}
	if err != nil {
		return err
	}
	if record.Version != version {
		return failure(409, "user_version_conflict")
	}
	if hash != "" {
		_, err = tx.Exec(ctx, "UPDATE users SET password_hash=$2,version=version+1 WHERE id=$1", id, hash)
	} else {
		err = tx.QueryRow(ctx, "UPDATE users u SET profile=$2,enabled=$3,version=version+1 WHERE id=$1 RETURNING "+userColumns,
			id, profile, *enabled).Scan(record.fields()...)
	}
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE user_id=$1", id); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.getCastHub().publish(id, "", nil)
	if hash != "" {
		w.WriteHeader(204)
	} else {
		writeJSON(w, 200, record)
	}
	return nil
}

func (s *server) updateUser(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var value struct {
		Version int    `json:"version"`
		Profile string `json:"profile"`
		Enabled *bool  `json:"enabled"`
	}
	if err := readJSON(w, r, &value); err != nil {
		return err
	}
	if value.Version < 1 || !knownRole(value.Profile) || value.Enabled == nil {
		return failure(422, "invalid_account_input")
	}
	return s.changeUser(w, r, u, value.Version, value.Profile, value.Enabled, "")
}

func (s *server) resetUserPassword(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var value struct {
		Version     int    `json:"version"`
		NewPassword string `json:"new_password"`
	}
	if err := readJSON(w, r, &value); err != nil {
		return err
	}
	hash, err := hashPassword(value.NewPassword)
	if err != nil || value.Version < 1 {
		return failure(422, "invalid_account_input")
	}
	return s.changeUser(w, r, u, value.Version, "", nil, hash)
}

func grantInitialMusicLibraries(r *http.Request, tx pgx.Tx, id string, libraries []string) error {
	if len(libraries) == 0 {
		return nil
	}
	ctx := r.Context()
	var available bool
	err := tx.QueryRow(ctx, `SELECT NOT EXISTS(SELECT 1 FROM unnest($1::text[]) input(id)
		WHERE NOT EXISTS(SELECT 1 FROM libraries l WHERE l.id=input.id AND l.enabled))`, libraries).Scan(&available)
	if err != nil {
		return err
	}
	if !available {
		return failure(404, "library_not_found")
	}
	_, err = tx.Exec(ctx, `INSERT INTO user_library_access(user_id,library_id) SELECT $1,l.id FROM libraries l WHERE l.id=ANY($2) AND l.enabled ON CONFLICT DO NOTHING`, id, libraries)
	return err
}

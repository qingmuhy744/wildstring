package main

import (
	"errors"
	"io"
	"net/http"

	"github.com/jackc/pgx/v5"
)

func (s *server) registerAvatars(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/auth/avatar/info", s.protected(s.avatarInfo))
	mux.HandleFunc("GET /api/v1/auth/avatar", s.protected(s.avatarPicture))
	mux.HandleFunc("POST /api/v1/auth/avatar", s.protected(s.saveAvatar))
	mux.HandleFunc("DELETE /api/v1/auth/avatar", s.protected(s.deleteAvatar))
}

func requireAvatarAccount(r *http.Request, u user) error {
	if expected := r.URL.Query().Get("account"); expected != "" && expected != u.ID {
		return failure(409, "avatar_account_changed")
	}
	return nil
}

func (s *server) avatarInfo(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireAvatarAccount(r, u); err != nil {
		return err
	}
	var version *string
	err := s.db.QueryRow(r.Context(), "SELECT version FROM user_avatars WHERE user_id=$1", u.ID).Scan(&version)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	writeJSON(w, 200, object{"version": version})
	return nil
}

func (s *server) avatarPicture(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireAvatarAccount(r, u); err != nil {
		return err
	}
	var image []byte
	err := s.db.QueryRow(r.Context(), "SELECT jpeg FROM user_avatars WHERE user_id=$1", u.ID).Scan(&image)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "avatar_not_found")
	}
	if err != nil {
		return err
	}
	privateJPEG(w, r, image, "private, no-cache")
	return nil
}

func (s *server) saveAvatar(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireAvatarAccount(r, u); err != nil {
		return err
	}
	payload, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 5<<20))
	var limit *http.MaxBytesError
	if errors.As(err, &limit) {
		return failure(413, "avatar_too_large")
	}
	if err != nil {
		return failure(422, "invalid_avatar")
	}
	jpeg, err := normalizedPicture(payload, 256, true)
	if err != nil {
		return failure(422, "invalid_avatar")
	}
	version := tokenHash(string(jpeg))
	if _, err := s.db.Exec(r.Context(), `INSERT INTO user_avatars VALUES($1,$2,$3)
		ON CONFLICT(user_id) DO UPDATE SET jpeg=excluded.jpeg,version=excluded.version`, u.ID, jpeg, version); err != nil {
		return err
	}
	writeJSON(w, 200, object{"version": version})
	return nil
}

func (s *server) deleteAvatar(w http.ResponseWriter, r *http.Request, u user) error {
	if err := requireAvatarAccount(r, u); err != nil {
		return err
	}
	if _, err := s.db.Exec(r.Context(), "DELETE FROM user_avatars WHERE user_id=$1", u.ID); err != nil {
		return err
	}
	w.WriteHeader(204)
	return nil
}

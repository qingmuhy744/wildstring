package main

import (
	"errors"
	"net/http"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/jackc/pgx/v5"
)

type musicDownloadPolicy struct {
	WaitForAlbum    bool     `json:"wait_for_album"`
	PartialSuffixes []string `json:"partial_suffixes"`
}
type musicIntakeSettings struct {
	Version        int                 `json:"version"`
	Enabled        bool                `json:"enabled"`
	Interval       int                 `json:"interval_seconds"`
	Stable         int                 `json:"stable_seconds"`
	DownloadPolicy musicDownloadPolicy `json:"download_policy"`
}

func defaultMusicIntakeSettings() musicIntakeSettings {
	return musicIntakeSettings{Version: 1, Interval: 60, Stable: 120, DownloadPolicy: musicDownloadPolicy{WaitForAlbum: true, PartialSuffixes: []string{".part", ".partial", ".!qb", ".aria2", ".tmp"}}}
}
func (s *server) registerMusicIntake(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/manage/intake/settings", s.protected(s.musicIntakeSettings))
	mux.HandleFunc("PUT /api/v1/manage/intake/settings", s.protected(s.saveMusicIntakeSettings))
	mux.HandleFunc("GET /api/v1/manage/intake/items", s.protected(s.musicIntakeItems))
	mux.HandleFunc("POST /api/v1/manage/intake/items/{item}/approve", s.protected(s.approveMusicIntake))
	mux.HandleFunc("POST /api/v1/manage/intake/items/{item}/ignore", s.protected(s.ignoreMusicIntake))
	mux.HandleFunc("POST /api/v1/manage/intake/items/{item}/retry", s.protected(s.retryMusicIntake))
}
func (s *server) selectedMusicLibrary(r *http.Request, u user) (string, error) {
	id := selectedLibrary(r)
	if id == "" {
		return "", failure(409, "music_library_required")
	}
	var found bool
	err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM libraries l WHERE `+allowedLibrary+` AND l.id=$3)`, u.ID, u.Profile, id).Scan(&found)
	if err != nil {
		return "", err
	}
	if !found {
		return "", failure(404, "library_not_found")
	}
	return id, nil
}
func readMusicIntakeSettings(r *http.Request, db queryable, id string) (musicIntakeSettings, error) {
	settings := defaultMusicIntakeSettings()
	err := db.QueryRow(r.Context(), "SELECT version,enabled,interval_seconds,stable_seconds,download_policy FROM music_intake_settings WHERE library_id=$1", id).Scan(&settings.Version, &settings.Enabled, &settings.Interval, &settings.Stable, &settings.DownloadPolicy)
	if errors.Is(err, pgx.ErrNoRows) {
		return settings, nil
	}
	return settings, err
}
func (s *server) musicIntakeSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	id, err := s.selectedMusicLibrary(r, u)
	if err != nil {
		return err
	}
	settings, err := readMusicIntakeSettings(r, s.db, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, settings)
	return nil
}

var musicPartialSuffix = regexp.MustCompile(`^\.[a-zA-Z0-9_!~\-]{1,15}$`)

func (s *server) saveMusicIntakeSettings(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	id, err := s.selectedMusicLibrary(r, u)
	if err != nil {
		return err
	}
	body := defaultMusicIntakeSettings()
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Version < 1 || body.Interval < 15 || body.Interval > 86400 || body.Stable < 5 || body.Stable > 86400 || len(body.DownloadPolicy.PartialSuffixes) < 1 || len(body.DownloadPolicy.PartialSuffixes) > 16 {
		return failure(422, "invalid_intake_settings")
	}
	for i, suffix := range body.DownloadPolicy.PartialSuffixes {
		if !musicPartialSuffix.MatchString(suffix) {
			return failure(422, "invalid_intake_settings")
		}
		body.DownloadPolicy.PartialSuffixes[i] = strings.ToLower(suffix)
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if _, err = tx.Exec(r.Context(), "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", "intake-settings:"+id); err != nil {
		return err
	}
	current, err := readMusicIntakeSettings(r, tx, id)
	if err != nil {
		return err
	}
	if current.Version != body.Version {
		return failure(409, "settings_version_conflict")
	}
	body.Version++
	_, err = tx.Exec(r.Context(), `INSERT INTO music_intake_settings(library_id,version,enabled,interval_seconds,stable_seconds,download_policy) VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT(library_id) DO UPDATE SET version=excluded.version,enabled=excluded.enabled,interval_seconds=excluded.interval_seconds,stable_seconds=excluded.stable_seconds,download_policy=excluded.download_policy`, id, body.Version, body.Enabled, body.Interval, body.Stable, body.DownloadPolicy)
	if err != nil {
		return err
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	writeJSON(w, 200, body)
	return nil
}

type musicIntakeRow struct {
	ID, SourceID, Path, Status string
	Version                    int
	Error                      *string
	Review                     *musicReview
}

func (s *server) listIntakeRows(r *http.Request, u user) ([]musicIntakeRow, error) {
	library, err := s.selectedMusicLibrary(r, u)
	if err != nil {
		return nil, err
	}
	rows, err := s.db.Query(r.Context(), `SELECT f.source_id,f.path,f.status,f.version,f.error_code FROM music_source_files f JOIN music_sources ms ON ms.id=f.source_id WHERE ms.library_id=$1 AND f.status IN ('waiting','failed','retry','conflict') AND NOT EXISTS(SELECT 1 FROM music_intake_reviews q WHERE q.source_id=f.source_id AND q.source_path=f.path AND q.state IN ('review','approved','conflict','failed')) ORDER BY f.observed_at DESC,f.path`, library)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []musicIntakeRow{}
	for rows.Next() {
		var row musicIntakeRow
		if err := rows.Scan(&row.SourceID, &row.Path, &row.Status, &row.Version, &row.Error); err != nil {
			return nil, err
		}
		row.ID = importID(row.SourceID, row.Path)
		items = append(items, row)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	rows.Close()
	reviews, err := s.db.Query(r.Context(), "SELECT "+musicReviewColumns+" FROM music_intake_reviews WHERE library_id=$1 AND state IN ('review','approved','conflict','failed') ORDER BY updated_at DESC", library)
	if err != nil {
		return nil, err
	}
	defer reviews.Close()
	for reviews.Next() {
		var item musicReview
		if err := reviews.Scan(&item.ID, &item.Library, &item.SourceID, &item.Path, &item.Size, &item.Mtime, &item.Hash, &item.Stage, &item.State, &item.Version, &item.Metadata, &item.Overrides, &item.Issues); err != nil {
			return nil, err
		}
		items = append(items, musicIntakeRow{ID: item.ID, SourceID: item.SourceID, Path: item.Path, Status: item.State, Version: item.Version, Review: &item})
	}
	return items, reviews.Err()
}
func musicIntakeDoc(row musicIntakeRow) object {
	if row.Review != nil {
		return musicReviewDoc(*row.Review)
	}
	issues := []string{}
	if row.Error != nil {
		issues = append(issues, *row.Error)
	}
	return object{"id": row.ID, "source_path": row.Path, "state": row.Status, "metadata": object{}, "overrides": object{}, "issues": issues, "version": row.Version, "can_approve": false}
}
func (s *server) musicIntakeItems(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	if !r.URL.Query().Has("limit") {
		limit = 20
	}
	rows, err := s.listIntakeRows(r, u)
	if err != nil {
		return err
	}
	items := []object{}
	for i := offset; i < len(rows) && i < offset+limit; i++ {
		items = append(items, musicIntakeDoc(rows[i]))
	}
	writeJSON(w, 200, page(items, len(rows), limit, offset))
	return nil
}
func (s *server) findIntakeRow(r *http.Request, u user) (musicIntakeRow, error) {
	rows, err := s.listIntakeRows(r, u)
	if err != nil {
		return musicIntakeRow{}, err
	}
	for _, row := range rows {
		if row.ID == r.PathValue("item") {
			return row, nil
		}
	}
	return musicIntakeRow{}, failure(404, "intake_not_found")
}
func (s *server) ignoreMusicIntake(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	var body struct {
		Version int `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	row, err := s.findIntakeRow(r, u)
	if err != nil {
		return err
	}
	if row.Review != nil {
		result, err := s.db.Exec(r.Context(), "UPDATE music_intake_reviews SET state='ignored',version=version+1,updated_at=now() WHERE id=$1 AND version=$2 AND state IN ('review','failed','conflict')", row.ID, body.Version)
		if err != nil {
			return err
		}
		if result.RowsAffected() == 0 {
			return failure(409, "metadata_version_conflict")
		}
		_, err = s.db.Exec(r.Context(), "UPDATE music_source_files SET status='ignored',version=version+1 WHERE source_id=$1 AND path=$2", row.SourceID, row.Path)
		if err != nil {
			return err
		}
		row.Review.State = "ignored"
		row.Review.Version++
		writeJSON(w, 200, musicReviewDoc(*row.Review))
		return nil
	}
	result, err := s.db.Exec(r.Context(), "UPDATE music_source_files SET status='ignored',version=version+1 WHERE source_id=$1 AND path=$2 AND version=$3 AND status IN ('waiting','failed','conflict')", row.SourceID, row.Path, body.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "metadata_version_conflict")
	}
	row.Status = "ignored"
	row.Version++
	writeJSON(w, 200, musicIntakeDoc(row))
	return nil
}
func (s *server) retryMusicIntake(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r)); err != nil {
		return err
	}
	var body struct {
		Version int `json:"version"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	row, err := s.findIntakeRow(r, u)
	if err != nil {
		return err
	}
	if row.Version != body.Version || row.Status != "failed" {
		return failure(409, "metadata_version_conflict")
	}
	lib, err := s.selectedMusicLibrary(r, u)
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	if row.Review != nil {
		result, err := tx.Exec(r.Context(), "UPDATE music_intake_reviews SET state='approved',version=version+1,updated_at=now() WHERE id=$1 AND version=$2 AND state='failed'", row.ID, row.Version)
		if err != nil {
			return err
		}
		if result.RowsAffected() == 0 {
			return failure(409, "metadata_version_conflict")
		}
		job, err := agentID()
		if err != nil {
			return err
		}
		_, err = tx.Exec(r.Context(), `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path) VALUES($1,$2,$3,'import',false,$4,$5)`, job, lib, u.ID, row.SourceID, filepath.ToSlash(row.Path))
		if err != nil {
			return failure(409, "library_busy")
		}
		if err = tx.Commit(r.Context()); err != nil {
			return err
		}
		s.publishMusicJob(r.Context(), job)
		row.Review.State = "approved"
		row.Review.Version++
		writeJSON(w, 200, musicReviewDoc(*row.Review))
		return nil
	}
	result, err := tx.Exec(r.Context(), "UPDATE music_source_files SET status='retry',version=version+1 WHERE source_id=$1 AND path=$2 AND version=$3 AND status='failed'", row.SourceID, row.Path, row.Version)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(409, "metadata_version_conflict")
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	_, err = tx.Exec(r.Context(), `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path) VALUES($1,$2,$3,'import',false,$4,$5)`, id, lib, u.ID, row.SourceID, filepath.ToSlash(row.Path))
	if err != nil {
		return failure(409, "library_busy")
	}
	if err = tx.Commit(r.Context()); err != nil {
		return err
	}
	s.publishMusicJob(r.Context(), id)
	row.Status = "retry"
	row.Version++
	writeJSON(w, 200, musicIntakeDoc(row))
	return nil
}

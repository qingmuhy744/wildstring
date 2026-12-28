package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

const musicReport = `jsonb_build_object('id',j.id,'status',j.status,'started_at',coalesce(j.started_at,j.created_at),
 'finished_at',j.finished_at,'counts',coalesce(j.result->'counts','{}'),'errors',coalesce(j.result->'errors','[]'))`

const musicScanReport = `CASE WHEN j.kind='import' THEN j.result->'scan' ELSE ` + musicReport + ` END`

func (s *server) registerMusicHistory(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/scans", s.protected(s.musicHistory))
	mux.HandleFunc("GET /api/v1/scans/{job}", s.protected(s.musicHistory))
	mux.HandleFunc("GET /api/v1/imports", s.protected(s.musicHistory))
	mux.HandleFunc("POST /api/v1/manage/library/scan", s.protected(s.scanMusicNow))
}

func (s *server) musicHistory(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	scope := selectedLibrary(r)
	if id := r.PathValue("job"); id != "" {
		var result json.RawMessage
		err := s.db.QueryRow(ctx, `SELECT `+musicScanReport+` FROM music_jobs j JOIN libraries l ON l.id=j.library_id
		 WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR j.library_id=$3) AND j.status<>'queued'
		   AND ((j.kind='scan' AND j.id=$4) OR (j.kind='import' AND j.result->'scan'->>'id'=$4))`,
			u.ID, u.Profile, scope, id).Scan(&result)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "scan_not_found")
		}
		if err != nil {
			return err
		}
		writeJSON(w, 200, result)
		return nil
	}
	limit, _, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	if !r.URL.Query().Has("limit") {
		limit = 20
	}
	report, match := musicScanReport, `(j.kind='scan' OR j.result->'scan' IS NOT NULL)`
	if r.URL.Path == "/api/v1/imports" {
		report, match = musicReport, `j.kind='import'`
		if u.Profile == "owner" {
			scope = ""
		}
	}
	rows, err := s.db.Query(ctx, `SELECT `+report+` FROM music_jobs j JOIN libraries l ON l.id=j.library_id
	 WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR j.library_id=$3) AND `+match+` AND j.status<>'queued'
	 ORDER BY j.created_at DESC,j.id LIMIT $4`, u.ID, u.Profile, scope, limit)
	if err != nil {
		return err
	}
	values, err := collectJSON(rows)
	if err != nil {
		return err
	}
	writeJSON(w, 200, values)
	return nil
}

func (s *server) scanMusicNow(w http.ResponseWriter, r *http.Request, u user) error {
	if err := musicManager(r.Context(), s.db, u, selectedLibrary(r), true); err != nil {
		return err
	}
	ctx := r.Context()
	scope := selectedLibrary(r)
	var library string
	var remote bool
	err := s.db.QueryRow(ctx, `SELECT l.id,EXISTS(SELECT 1 FROM drive_music_libraries d WHERE d.library_id=l.id)
	 FROM libraries l WHERE `+allowedLibrary+` AND `+canManageMusic+` AND ($3='' OR l.id=$3) ORDER BY l.name,l.id LIMIT 1`, u.ID, u.Profile, scope).Scan(&library, &remote)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "library_not_found")
	}
	if err != nil {
		return err
	}
	if err := musicManager(ctx, s.db, u, library, true); err != nil {
		return err
	}
	if remote {
		if err := userOwner(u); err != nil {
			return err
		}
		data, _ := json.Marshal(object{"collection": "music", "library_id": library})
		copy := r.Clone(ctx)
		copy.Body = io.NopCloser(bytes.NewReader(data))
		service := &driveService{s: s, client: driveHTTPClient}
		return service.syncMusicLibrary(w, copy, u)
	}
	id, err := agentID()
	if err != nil {
		return err
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path)
	 VALUES($1,$2,$3,'scan',false,'','.')`, id, library, u.ID); err != nil {
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == "23505" {
			return failure(409, "scan_busy")
		}
		return err
	}
	go func() {
		worker, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Hour)
		defer cancel()
		if err := s.performMusicJob(worker, id); err != nil && worker.Err() == nil {
			s.diagnosticEmit(worker, "WARNING", "music.scan.failed", "", object{}, err)
		}
	}()
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	for {
		var result json.RawMessage
		err = s.db.QueryRow(ctx, `SELECT `+musicReport+` FROM music_jobs j WHERE id=$1 AND status NOT IN ('queued','running')`, id).Scan(&result)
		if err == nil {
			writeJSON(w, 200, result)
			return nil
		}
		if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}

package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	workerTokenPrefix         = "wstw_"
	defaultTranscriptionLease = 600 * time.Second
	maxTranscriptionAttempts  = 3
)

func (s *server) authenticateWorker(r *http.Request) (workerID, workerName string, caps object, err error) {
	authHeader := r.Header.Get("Authorization")
	token := ""
	if strings.HasPrefix(strings.ToLower(authHeader), "bearer ") {
		token = strings.TrimSpace(authHeader[7:])
	}
	if token == "" {
		token = strings.TrimSpace(r.Header.Get("X-Wildstring-Worker-Token"))
	}
	if token == "" {
		return "", "", nil, failure(http.StatusUnauthorized, "worker_unauthorized")
	}
	var capsRaw []byte
	err = s.db.QueryRow(r.Context(), `SELECT w.id, w.name, w.capabilities_json
		FROM transcription_workers w
		JOIN users u ON u.id=w.owner_user_id
		WHERE w.token_hash=$1 AND w.revoked_at IS NULL AND u.enabled=true`, tokenHash(token)).
		Scan(&workerID, &workerName, &capsRaw)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", "", nil, failure(http.StatusUnauthorized, "worker_unauthorized")
	}
	if err != nil {
		return "", "", nil, err
	}
	_ = json.Unmarshal(capsRaw, &caps)
	if caps == nil {
		caps = object{}
	}
	_, _ = s.db.Exec(r.Context(), `UPDATE transcription_workers SET last_seen_at=now() WHERE id=$1`, workerID)
	return workerID, workerName, caps, nil
}

func (s *server) listTranscriptionWorkers(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	cutoff := time.Now().UTC().Add(-workerOnlineWindowSec * time.Second)
	rows, err := s.db.Query(r.Context(), `SELECT id, name, token_prefix, capabilities_json, protocol_version, created_at, last_seen_at
		FROM transcription_workers WHERE revoked_at IS NULL ORDER BY created_at DESC`)
	if err != nil {
		return err
	}
	defer rows.Close()
	workers := []object{}
	for rows.Next() {
		var id, name, prefix string
		var capsRaw []byte
		var proto int
		var createdAt time.Time
		var lastSeen *time.Time
		if err := rows.Scan(&id, &name, &prefix, &capsRaw, &proto, &createdAt, &lastSeen); err != nil {
			return err
		}
		var caps object
		_ = json.Unmarshal(capsRaw, &caps)
		if caps == nil {
			caps = object{}
		}
		online := lastSeen != nil && !lastSeen.Before(cutoff)
		var ls any
		if lastSeen != nil {
			ls = lastSeen.UTC().Format(time.RFC3339)
		}
		workers = append(workers, object{
			"id":               id,
			"name":             name,
			"token_prefix":     prefix,
			"capabilities":     caps,
			"protocol_version": proto,
			"online":           online,
			"created_at":       createdAt.UTC().Format(time.RFC3339),
			"last_seen_at":     ls,
		})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	libraries := []object{}
	libRows, err := s.db.Query(r.Context(), `SELECT id, name FROM libraries WHERE enabled=true ORDER BY name`)
	if err == nil {
		defer libRows.Close()
		for libRows.Next() {
			var lid, lname string
			if err := libRows.Scan(&lid, &lname); err == nil {
				libraries = append(libraries, object{"id": lid, "name": lname})
			}
		}
	}
	bookLibraries := []object{}
	bookRows, err := s.db.Query(r.Context(), `SELECT b.id, b.name FROM book_libraries b WHERE NOT EXISTS (SELECT 1 FROM drive_book_libraries d WHERE d.library_id=b.id) ORDER BY b.name`)
	if err == nil {
		defer bookRows.Close()
		for bookRows.Next() {
			var bid, bname string
			if err := bookRows.Scan(&bid, &bname); err == nil {
				bookLibraries = append(bookLibraries, object{"id": bid, "name": bname})
			}
		}
	}
	workerLibs := map[string][]string{}
	if gRows, gErr := s.db.Query(r.Context(), `SELECT worker_id, library_id FROM worker_libraries`); gErr == nil {
		defer gRows.Close()
		for gRows.Next() {
			var wid, lid string
			if gRows.Scan(&wid, &lid) == nil {
				workerLibs[wid] = append(workerLibs[wid], lid)
			}
		}
	}
	workerBookLibs := map[string][]string{}
	if bgRows, bgErr := s.db.Query(r.Context(), `SELECT worker_id, library_id FROM worker_book_libraries`); bgErr == nil {
		defer bgRows.Close()
		for bgRows.Next() {
			var wid, lid string
			if bgRows.Scan(&wid, &lid) == nil {
				workerBookLibs[wid] = append(workerBookLibs[wid], lid)
			}
		}
	}
	for _, wObj := range workers {
		wid, _ := wObj["id"].(string)
		lids := workerLibs[wid]
		if lids == nil {
			lids = []string{}
		}
		bids := workerBookLibs[wid]
		if bids == nil {
			bids = []string{}
		}
		wObj["library_ids"] = lids
		wObj["book_library_ids"] = bids
	}
	queue := object{
		"transcribe":      0,
		"audiobook":       0,
		"voiceprint_only": 0,
		"lyrics_align":    0,
		"paused":          0,
		"retry":           0,
		"expired":         0,
		"prefetched":      0,
	}
	if qRows, qErr := s.db.Query(r.Context(), `SELECT CASE WHEN coalesce(b.paused,false) THEN 'paused' WHEN j.retry_at IS NOT NULL AND j.retry_at>now() THEN 'retry' WHEN j.book_id IS NOT NULL THEN 'audiobook' ELSE j.job_type END AS bucket, count(*) FROM compute_jobs j LEFT JOIN compute_batches b ON b.id=j.batch_id WHERE j.status='queued' GROUP BY bucket`); qErr == nil {
		defer qRows.Close()
		for qRows.Next() {
			var bucket string
			var cnt int
			if qRows.Scan(&bucket, &cnt) == nil {
				if _, ok := queue[bucket]; ok {
					queue[bucket] = cnt
				}
			}
		}
	}
	var expired int
	if s.db.QueryRow(r.Context(), `SELECT count(*) FROM compute_jobs WHERE status='running' AND (lease_expires_at IS NULL OR lease_expires_at<now())`).Scan(&expired) == nil {
		queue["expired"] = expired
	}
	var prefetched int
	if s.db.QueryRow(r.Context(), `SELECT count(*) FROM compute_jobs WHERE status='running' AND coalesce(prefetched,false) AND lease_expires_at>=now()`).Scan(&prefetched) == nil {
		queue["prefetched"] = prefetched
	}
	writeJSON(w, http.StatusOK, object{"workers": workers, "libraries": libraries, "book_libraries": bookLibraries, "queue": queue})
	return nil
}

func (s *server) createTranscriptionWorker(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	var body struct {
		Name         string `json:"name"`
		Capabilities object `json:"capabilities"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	name := strings.TrimSpace(body.Name)
	if name == "" || len([]rune(name)) > 64 {
		return failure(http.StatusUnprocessableEntity, "invalid_worker_name")
	}
	if body.Capabilities == nil {
		body.Capabilities = object{}
	}
	capsBytes, err := json.Marshal(body.Capabilities)
	if err != nil {
		return err
	}
	plain, prefix, hash, err := generatePrefixedToken(workerTokenPrefix)
	if err != nil {
		return err
	}
	id := newID("tw_")
	now := time.Now().UTC()
	_, err = s.db.Exec(r.Context(), `INSERT INTO transcription_workers
		(id, owner_user_id, name, token_prefix, token_hash, capabilities_json, protocol_version, created_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
		id, u.ID, name, prefix, hash, capsBytes, computeProtocolVersion, now)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"worker": object{
			"id":               id,
			"name":             name,
			"token_prefix":     prefix,
			"capabilities":     body.Capabilities,
			"protocol_version": computeProtocolVersion,
			"online":           false,
			"created_at":       now.Format(time.RFC3339),
			"last_seen_at":     nil,
		},
		"token": plain,
	})
	return nil
}

func (s *server) revokeTranscriptionWorker(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	workerID := r.PathValue("worker_id")
	tag, err := s.db.Exec(r.Context(), `UPDATE transcription_workers SET revoked_at=now()
		WHERE id=$1 AND revoked_at IS NULL`, workerID)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(http.StatusNotFound, "worker_not_found")
	}
	writeJSON(w, http.StatusOK, object{"status": "revoked", "id": workerID})
	return nil
}

func (s *server) setWorkerLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	workerID := r.PathValue("worker_id")
	var body struct {
		LibraryIDs []string `json:"library_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var exists bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM transcription_workers WHERE id=$1 AND revoked_at IS NULL)`, workerID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(http.StatusNotFound, "worker_not_found")
	}
	if _, err := tx.Exec(ctx, `DELETE FROM worker_libraries WHERE worker_id=$1`, workerID); err != nil {
		return err
	}
	for _, libID := range body.LibraryIDs {
		libID = strings.TrimSpace(libID)
		if libID == "" {
			continue
		}
		if _, err := tx.Exec(ctx, `INSERT INTO worker_libraries(worker_id, library_id) VALUES($1, $2) ON CONFLICT DO NOTHING`, workerID, libID); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"worker_id": workerID, "library_ids": body.LibraryIDs})
	return nil
}

func (s *server) setWorkerBookLibraries(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	workerID := r.PathValue("worker_id")
	var body struct {
		LibraryIDs []string `json:"library_ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var exists bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM transcription_workers WHERE id=$1 AND revoked_at IS NULL)`, workerID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(http.StatusNotFound, "worker_not_found")
	}
	if _, err := tx.Exec(ctx, `DELETE FROM worker_book_libraries WHERE worker_id=$1`, workerID); err != nil {
		return err
	}
	for _, libID := range body.LibraryIDs {
		libID = strings.TrimSpace(libID)
		if libID == "" {
			continue
		}
		if _, err := tx.Exec(ctx, `INSERT INTO worker_book_libraries(worker_id, library_id) VALUES($1, $2) ON CONFLICT DO NOTHING`, workerID, libID); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"worker_id": workerID, "library_ids": body.LibraryIDs})
	return nil
}

func (s *server) claimTranscriptionJob(w http.ResponseWriter, r *http.Request) {
	workerID, workerName, caps, err := s.authenticateWorker(r)
	if err != nil {
		writeError(w, err)
		return
	}
	var body struct {
		JobTypes []string `json:"job_types"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	allowedTypes := body.JobTypes
	if len(allowedTypes) == 0 {
		if raw, ok := caps["job_types"].([]any); ok {
			for _, v := range raw {
				if sv, ok := v.(string); ok {
					allowedTypes = append(allowedTypes, sv)
				}
			}
		}
	}
	if len(allowedTypes) == 0 {
		allowedTypes = []string{"transcribe", "voiceprint_only"}
	}

	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		writeError(w, err)
		return
	}
	defer tx.Rollback(ctx)

	var jobID, jobType, audioFetchMode string
	var epID, trackID, bookID, prompt, language *string
	var chapterIndex *int
	var extractVP bool
	var hotwordsRaw, extraRaw []byte
	leaseUntil := time.Now().UTC().Add(defaultTranscriptionLease)

	err = tx.QueryRow(ctx, `SELECT j.id, j.job_type, j.episode_id, j.track_id, j.book_id, j.chapter_index,
		j.audio_fetch_mode, j.extract_voiceprints, j.hotwords_json, j.prompt, j.language, j.extra_options_json
		FROM compute_jobs j
		LEFT JOIN compute_batches b ON b.id=j.batch_id
		WHERE j.status='queued' AND coalesce(b.paused,false)=false
		AND (j.retry_at IS NULL OR j.retry_at<=now())
		AND (j.mode<>'dedicated' OR j.target_worker=$1)
		AND (CASE WHEN j.book_id IS NOT NULL THEN 'audiobook' ELSE j.job_type END)=ANY($2)
		ORDER BY (j.batch_id IS NOT NULL), j.created_at, j.id
		FOR UPDATE OF j SKIP LOCKED LIMIT 1`, workerID, allowedTypes).Scan(
		&jobID, &jobType, &epID, &trackID, &bookID, &chapterIndex,
		&audioFetchMode, &extractVP, &hotwordsRaw, &prompt, &language, &extraRaw,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{"job": nil})
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET status='running', stage='downloading',
		worker_id=$2, worker_name=$3, lease_expires_at=$4, started_at=coalesce(started_at,now()),
		attempt_count=attempt_count+1, version=version+1, updated_at=now()
		WHERE id=$1`, jobID, workerID, workerName, leaseUntil)
	if err != nil {
		writeError(w, err)
		return
	}
	if err := tx.Commit(ctx); err != nil {
		writeError(w, err)
		return
	}
	var hotwords any
	var extra any
	_ = json.Unmarshal(hotwordsRaw, &hotwords)
	_ = json.Unmarshal(extraRaw, &extra)
	writeJSON(w, http.StatusOK, object{
		"job": object{
			"id":                  jobID,
			"job_type":            jobType,
			"episode_id":          epID,
			"track_id":            trackID,
			"book_id":             bookID,
			"chapter_index":       chapterIndex,
			"audio_fetch_mode":    audioFetchMode,
			"extract_voiceprints": extractVP,
			"hotwords":            hotwords,
			"prompt":              prompt,
			"language":            language,
			"extra_options":       extra,
			"lease_expires_at":    leaseUntil.Format(time.RFC3339),
			"audio_url":           "/api/v1/podcasts/transcription-jobs/" + jobID + "/audio",
		},
	})
}

func (s *server) transcriptionJobAudio(w http.ResponseWriter, r *http.Request) {
	workerID, _, _, err := s.authenticateWorker(r)
	if err != nil {
		writeError(w, err)
		return
	}
	jobID := r.PathValue("job_id")
	var epID *string
	err = s.db.QueryRow(r.Context(), `SELECT episode_id FROM compute_jobs
		WHERE id=$1 AND worker_id=$2 AND status='running'`, jobID, workerID).Scan(&epID)
	if errors.Is(err, pgx.ErrNoRows) || epID == nil || *epID == "" {
		writeError(w, failure(http.StatusNotFound, "job_audio_not_found"))
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}
	var relPath string
	err = s.db.QueryRow(r.Context(), `SELECT relative_path FROM podcast_episodes WHERE id=$1`, *epID).Scan(&relPath)
	if errors.Is(err, pgx.ErrNoRows) || relPath == "" {
		writeError(w, failure(http.StatusNotFound, "episode_audio_unavailable"))
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}
	f, err := s.media.Open(relPath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeError(w, failure(http.StatusNotFound, "episode_audio_unavailable"))
			return
		}
		writeError(w, err)
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		writeError(w, err)
		return
	}
	http.ServeContent(w, r, info.Name(), info.ModTime(), f)
}

func (s *server) transcriptionJobProgress(w http.ResponseWriter, r *http.Request) {
	workerID, _, _, err := s.authenticateWorker(r)
	if err != nil {
		writeError(w, err)
		return
	}
	jobID := r.PathValue("job_id")
	var body struct {
		Stage         string  `json:"stage"`
		ProgressChunk int     `json:"progress_chunk"`
		TotalChunks   int     `json:"total_chunks"`
		ElapsedSec    float64 `json:"elapsed_sec"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, err)
		return
	}
	if body.Stage == "" {
		body.Stage = "transcribing"
	}
	leaseUntil := time.Now().UTC().Add(defaultTranscriptionLease)
	tag, err := s.db.Exec(r.Context(), `UPDATE compute_jobs SET stage=$3, progress_chunk=$4,
		total_chunks=$5, elapsed_sec=$6, lease_expires_at=$7, version=version+1, updated_at=now()
		WHERE id=$1 AND worker_id=$2 AND status='running'`,
		jobID, workerID, body.Stage, body.ProgressChunk, body.TotalChunks, body.ElapsedSec, leaseUntil)
	if err != nil {
		writeError(w, err)
		return
	}
	if tag.RowsAffected() == 0 {
		writeError(w, failure(http.StatusConflict, "job_not_running"))
		return
	}
	writeJSON(w, http.StatusOK, object{"ok": true, "lease_expires_at": leaseUntil.Format(time.RFC3339)})
}

func (s *server) transcriptionJobComplete(w http.ResponseWriter, r *http.Request) {
	workerID, _, _, err := s.authenticateWorker(r)
	if err != nil {
		writeError(w, err)
		return
	}
	jobID := r.PathValue("job_id")
	var body struct {
		IdempotencyKey     string          `json:"idempotency_key"`
		TranscriptionModel *string         `json:"transcription_model"`
		EmbeddingModel     *string         `json:"embedding_model"`
		EmbeddingDim       *int            `json:"embedding_dim"`
		AudioSource        *string         `json:"audio_source"`
		AudioSHA256        *string         `json:"audio_sha256"`
		AudioDurationSec   *float64        `json:"audio_duration_sec"`
		Segments           json.RawMessage `json:"segments"`
		PolishedSegments   json.RawMessage `json:"polished_segments"`
		ClusterEmbeddings  json.RawMessage `json:"cluster_embeddings"`
		SpeakerMap         json.RawMessage `json:"speaker_map"`
		Metrics            json.RawMessage `json:"metrics"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, err)
		return
	}
	if len(body.Segments) == 0 {
		body.Segments = json.RawMessage("[]")
	}
	if len(body.ClusterEmbeddings) == 0 {
		body.ClusterEmbeddings = json.RawMessage("{}")
	}
	if len(body.SpeakerMap) == 0 {
		body.SpeakerMap = json.RawMessage("{}")
	}
	if len(body.Metrics) == 0 {
		body.Metrics = json.RawMessage("{}")
	}
	var segs []map[string]any
	_ = json.Unmarshal(body.Segments, &segs)
	speakerSet := map[string]bool{}
	for _, seg := range segs {
		if sp, ok := seg["speaker"].(string); ok && sp != "" {
			speakerSet[sp] = true
		}
	}

	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		writeError(w, err)
		return
	}
	defer tx.Rollback(ctx)

	var epID *string
	err = tx.QueryRow(ctx, `SELECT episode_id FROM compute_jobs
		WHERE id=$1 AND worker_id=$2 AND status='running'`, jobID, workerID).Scan(&epID)
	if errors.Is(err, pgx.ErrNoRows) {
		writeError(w, failure(http.StatusConflict, "job_not_running"))
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}

	resultBytes, _ := json.Marshal(object{
		"raw":      json.RawMessage(body.Segments),
		"polished": json.RawMessage(body.PolishedSegments),
	})
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET status='completed', stage='completed',
		complete_idempotency_key=$2, result_json=$3, metrics_json=$4,
		completed_at=now(), updated_at=now(), version=version+1 WHERE id=$1`,
		jobID, nullIfEmpty(body.IdempotencyKey), resultBytes, []byte(body.Metrics))
	if err != nil {
		writeError(w, err)
		return
	}
	if epID != nil && *epID != "" {
		_, err = tx.Exec(ctx, `INSERT INTO podcast_episode_transcripts
			(episode_id, job_id, status, transcript_version, transcription_model, embedding_model, embedding_dim,
			 audio_source, audio_sha256, audio_duration_sec, segment_count, speaker_count,
			 raw_segments_json, polished_segments_json, cluster_embeddings_json, speaker_map_json, metrics_json, updated_at)
			VALUES ($1,$2,'ready',1,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,now())
			ON CONFLICT (episode_id) DO UPDATE SET
			 job_id=EXCLUDED.job_id, status='ready', transcript_version=podcast_episode_transcripts.transcript_version+1,
			 transcription_model=EXCLUDED.transcription_model, embedding_model=EXCLUDED.embedding_model,
			 embedding_dim=EXCLUDED.embedding_dim, audio_source=EXCLUDED.audio_source, audio_sha256=EXCLUDED.audio_sha256,
			 audio_duration_sec=EXCLUDED.audio_duration_sec, segment_count=EXCLUDED.segment_count,
			 speaker_count=EXCLUDED.speaker_count, raw_segments_json=EXCLUDED.raw_segments_json,
			 polished_segments_json=EXCLUDED.polished_segments_json, cluster_embeddings_json=EXCLUDED.cluster_embeddings_json,
			 speaker_map_json=EXCLUDED.speaker_map_json, metrics_json=EXCLUDED.metrics_json, updated_at=now()`,
			*epID, jobID, body.TranscriptionModel, body.EmbeddingModel, body.EmbeddingDim,
			body.AudioSource, body.AudioSHA256, body.AudioDurationSec, len(segs), len(speakerSet),
			[]byte(body.Segments), nullableBytes(body.PolishedSegments),
			[]byte(body.ClusterEmbeddings), []byte(body.SpeakerMap), []byte(body.Metrics))
		if err != nil {
			writeError(w, err)
			return
		}
		_, _ = tx.Exec(ctx, `DELETE FROM podcast_episode_people WHERE episode_id=$1`, *epID)
		_, _ = tx.Exec(ctx, `DELETE FROM podcast_speaker_rejections WHERE episode_id=$1`, *epID)
	}
	if err := tx.Commit(ctx); err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, object{"ok": true, "job_id": jobID, "status": "completed"})
}

func (s *server) transcriptionJobFail(w http.ResponseWriter, r *http.Request) {
	workerID, _, _, err := s.authenticateWorker(r)
	if err != nil {
		writeError(w, err)
		return
	}
	jobID := r.PathValue("job_id")
	var body struct {
		ErrorCode      string `json:"error_code"`
		ErrorDetail    string `json:"error_detail"`
		Retryable      *bool  `json:"retryable"`
		IdempotencyKey string `json:"idempotency_key"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, err)
		return
	}
	retryable := true
	if body.Retryable != nil {
		retryable = *body.Retryable
	}
	var attempts int
	err = s.db.QueryRow(r.Context(), `SELECT attempt_count FROM compute_jobs
		WHERE id=$1 AND worker_id=$2 AND status='running'`, jobID, workerID).Scan(&attempts)
	if errors.Is(err, pgx.ErrNoRows) {
		writeError(w, failure(http.StatusConflict, "job_not_running"))
		return
	}
	if err != nil {
		writeError(w, err)
		return
	}
	if retryable && attempts < maxTranscriptionAttempts {
		_, err = s.db.Exec(r.Context(), `UPDATE compute_jobs SET status='queued', stage='queued',
			worker_id=NULL, worker_name=NULL, lease_expires_at=NULL, error_code=$2, error_detail=$3,
			retryable=true, fail_idempotency_key=$4, retry_at=now() + interval '30 seconds',
			version=version+1, updated_at=now() WHERE id=$1`,
			jobID, nullIfEmpty(body.ErrorCode), nullIfEmpty(body.ErrorDetail), nullIfEmpty(body.IdempotencyKey))
	} else {
		_, err = s.db.Exec(r.Context(), `UPDATE compute_jobs SET status='failed', stage='failed',
			error_code=$2, error_detail=$3, retryable=$4, fail_idempotency_key=$5,
			completed_at=now(), version=version+1, updated_at=now() WHERE id=$1`,
			jobID, nullIfEmpty(body.ErrorCode), nullIfEmpty(body.ErrorDetail), retryable, nullIfEmpty(body.IdempotencyKey))
	}
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, object{"ok": true, "job_id": jobID})
}

func (s *server) getEpisodeTranscript(w http.ResponseWriter, r *http.Request, u user) error {
	epID := r.PathValue("episode_id")
	if err := requireEpisode(r, s.db, u, epID); err != nil {
		return err
	}
	var status, reviewScope string
	var version, segCount, spkCount int
	var model, embModel *string
	var rawSegs, polSegs, spkMap, metrics []byte
	var updatedAt time.Time
	err := s.db.QueryRow(r.Context(), `SELECT status, transcript_version, review_scope,
		transcription_model, embedding_model, segment_count, speaker_count,
		raw_segments_json, polished_segments_json, speaker_map_json, metrics_json, updated_at
		FROM podcast_episode_transcripts WHERE episode_id=$1`, epID).Scan(
		&status, &version, &reviewScope, &model, &embModel, &segCount, &spkCount,
		&rawSegs, &polSegs, &spkMap, &metrics, &updatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		writeJSON(w, http.StatusOK, object{
			"episode_id": epID,
			"status":     "none",
			"segments":   []any{},
		})
		return nil
	}
	if err != nil {
		return err
	}
	segsRaw := rawSegs
	if len(polSegs) > 0 && string(polSegs) != "null" {
		segsRaw = polSegs
	}
	writeJSON(w, http.StatusOK, object{
		"episode_id":          epID,
		"status":              status,
		"transcript_version":  version,
		"review_scope":        reviewScope,
		"transcription_model": model,
		"embedding_model":     embModel,
		"segment_count":       segCount,
		"speaker_count":       spkCount,
		"segments":            json.RawMessage(segsRaw),
		"speaker_map":         json.RawMessage(spkMap),
		"metrics":             json.RawMessage(metrics),
		"updated_at":          updatedAt.UTC().Format(time.RFC3339),
	})
	return nil
}

func (s *server) enqueueEpisodeTranscribe(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	epID := r.PathValue("episode_id")
	if err := requireEpisode(r, s.db, u, epID); err != nil {
		return err
	}
	var body struct {
		JobType            string   `json:"job_type"`
		AudioFetchMode     string   `json:"audio_fetch_mode"`
		ExtractVoiceprints *bool    `json:"extract_voiceprints"`
		Hotwords           []string `json:"hotwords"`
		Prompt             *string  `json:"prompt"`
		Language           *string  `json:"language"`
		Mode               string   `json:"mode"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if body.JobType == "" {
		body.JobType = "transcribe"
	}
	if body.JobType != "transcribe" && body.JobType != "voiceprint_only" {
		return failure(http.StatusUnprocessableEntity, "invalid_job_type")
	}
	if body.AudioFetchMode == "" {
		body.AudioFetchMode = "source_first"
	}
	if body.Mode == "" {
		body.Mode = "after_episode"
	}
	extractVP := true
	if body.ExtractVoiceprints != nil {
		extractVP = *body.ExtractVoiceprints
	}
	hwBytes, _ := json.Marshal(body.Hotwords)
	if len(hwBytes) == 0 || string(hwBytes) == "null" {
		hwBytes = []byte("[]")
	}
	jobID := newID("cj_")
	tag, err := s.db.Exec(r.Context(), `INSERT INTO compute_jobs
		(id, episode_id, requested_by_user_id, job_type, status, stage, audio_fetch_mode,
		 extract_voiceprints, hotwords_json, prompt, language, mode, created_at, updated_at)
		VALUES ($1,$2,$3,$4,'queued','queued',$5,$6,$7,$8,$9,$10,now(),now())
		ON CONFLICT (episode_id) WHERE episode_id IS NOT NULL AND status IN ('queued','running') DO NOTHING`,
		jobID, epID, u.ID, body.JobType, body.AudioFetchMode, extractVP, hwBytes, body.Prompt, body.Language, body.Mode)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(http.StatusConflict, "transcription_job_active")
	}
	writeJSON(w, http.StatusCreated, object{"job_id": jobID, "episode_id": epID, "status": "queued"})
	return nil
}

func (s *server) cancelEpisodeTranscribe(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	epID := r.PathValue("episode_id")
	tag, err := s.db.Exec(r.Context(), `UPDATE compute_jobs
		SET status='cancelled', stage='cancelled', version=version+1, updated_at=now(), completed_at=now()
		WHERE episode_id=$1 AND status IN ('queued','running')`, epID)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return failure(http.StatusNotFound, "transcription_job_not_found")
	}
	writeJSON(w, http.StatusOK, object{"cancelled": true, "episode_id": epID})
	return nil
}

func (s *server) previewTranscriptionBatch(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	podcastID := r.PathValue("podcast_id")
	var eligible, alreadyReady, active int64
	err := s.db.QueryRow(r.Context(), `SELECT
		count(*) FILTER (WHERE t.status IS NULL AND j.id IS NULL) AS eligible,
		count(*) FILTER (WHERE t.status='ready') AS ready,
		count(*) FILTER (WHERE j.id IS NOT NULL) AS active
		FROM podcast_episodes e
		LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id
		LEFT JOIN compute_jobs j ON j.episode_id=e.id AND j.status IN ('queued','running')
		WHERE e.show_id=$1`, podcastID).Scan(&eligible, &alreadyReady, &active)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{
		"podcast_id":    podcastID,
		"eligible":      eligible,
		"already_ready": alreadyReady,
		"active":        active,
	})
	return nil
}

func (s *server) createTranscriptionBatch(w http.ResponseWriter, r *http.Request, u user) error {
	if !managesPodcasts(u) {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	podcastID := r.PathValue("podcast_id")
	var body struct {
		EpisodeIDs []string `json:"episode_ids"`
		Limit      int      `json:"limit"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if body.Limit <= 0 || body.Limit > 500 {
		body.Limit = 100
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var exists bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM podcast_shows WHERE id=$1)`, podcastID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return failure(http.StatusNotFound, "podcast_not_found")
	}
	batchID := newID("cb_")
	if _, err := tx.Exec(ctx, `INSERT INTO compute_batches(id, podcast_id, created_by, created_at) VALUES($1,$2,$3,now())`,
		batchID, podcastID, u.ID); err != nil {
		return err
	}

	var rows pgx.Rows
	if len(body.EpisodeIDs) > 0 {
		rows, err = tx.Query(ctx, `SELECT e.id FROM podcast_episodes e
			LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id
			WHERE e.show_id=$1 AND e.id=ANY($2) AND coalesce(t.status,'')<>'ready'
			ORDER BY e.published_at DESC`, podcastID, body.EpisodeIDs)
	} else {
		rows, err = tx.Query(ctx, `SELECT e.id FROM podcast_episodes e
			LEFT JOIN podcast_episode_transcripts t ON t.episode_id=e.id
			WHERE e.show_id=$1 AND coalesce(t.status,'')<>'ready'
			ORDER BY e.published_at DESC LIMIT $2`, podcastID, body.Limit)
	}
	if err != nil {
		return err
	}
	var epIDs []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return err
		}
		epIDs = append(epIDs, id)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}

	enqueued := 0
	skipped := 0
	for _, epID := range epIDs {
		tag, err := tx.Exec(ctx, `INSERT INTO compute_jobs
			(id, episode_id, requested_by_user_id, batch_id, job_type, status, stage, created_at, updated_at)
			VALUES ($1,$2,$3,$4,'transcribe','queued','queued',now(),now())
			ON CONFLICT (episode_id) WHERE episode_id IS NOT NULL AND status IN ('queued','running') DO NOTHING`,
			newID("cj_"), epID, u.ID, batchID)
		if err != nil {
			return err
		}
		if tag.RowsAffected() > 0 {
			enqueued++
		} else {
			skipped++
		}
	}
	_, _ = tx.Exec(ctx, `UPDATE compute_batches SET skipped=$2 WHERE id=$1`, batchID, skipped)
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusCreated, object{
		"batch_id":   batchID,
		"podcast_id": podcastID,
		"enqueued":   enqueued,
		"skipped":    skipped,
	})
	return nil
}

func nullIfEmpty(s string) *string {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	return &s
}

func nullableBytes(b []byte) []byte {
	if len(b) == 0 || string(b) == "null" {
		return nil
	}
	return b
}

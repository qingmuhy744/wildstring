package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	ebookTTSCacheDir          = "cache/ebook-tts"
	defaultEbookTTSCacheLimit = 1024 << 20
	defaultEbookQueuedJobTTL  = 5 * time.Minute
	defaultEbookFailureWindow = 60 * time.Second
	ebookTTSWriteGrace        = 15 * time.Minute
	ebookJobRetention         = 24 * time.Hour
)

func (s *server) ebookTTSLimit() int64 {
	if s.ebookTTSCacheLimit > 0 {
		return s.ebookTTSCacheLimit
	}
	return defaultEbookTTSCacheLimit
}

func (s *server) ebookQueuedJobTTL() time.Duration {
	if s.ebookQueuedTTL > 0 {
		return s.ebookQueuedTTL
	}
	return defaultEbookQueuedJobTTL
}

func (s *server) ebookFailureCooldown() time.Duration {
	if s.ebookFailureWindow > 0 {
		return s.ebookFailureWindow
	}
	return defaultEbookFailureWindow
}

// Persist the book location and digest only. Resolve the paragraph again under
// the current reader and worker grants before disclosing it to a worker.
type ebookWorkerRequest struct {
	Library        string `json:"library_id"`
	Revision       string `json:"revision"`
	Spine          int    `json:"spine_index"`
	Block          int    `json:"block_index"`
	Hash           string `json:"block_text_sha256"`
	Text           string `json:"-"`
	Model          string `json:"model"`
	Voice          string `json:"voice_id,omitempty"`
	TargetLanguage string `json:"target_lang,omitempty"`
	Prefetch       bool   `json:"-"`
}

type ebookTTSFile struct {
	Key    string
	Format string
}

func ebookTextSHA(text string) string {
	digest := sha256.Sum256([]byte(text))
	return hex.EncodeToString(digest[:])
}

func ebookTTSPath(cacheKey, format string) string {
	return ebookTTSCacheDir + "/" + cacheKey + "." + format
}

func ebookWorkerModel(ctx context.Context, db queryable, library, kind string) (string, error) {
	field := "tts_model"
	if kind == "ebook_translate" {
		field = "translation_model"
	}
	caps := object{"job_types": []string{kind}, kind: true}
	var model string
	err := db.QueryRow(ctx, `SELECT w.capabilities_json->>$3::text FROM worker_book_libraries g
 JOIN transcription_workers w ON w.id=g.worker_id JOIN users u ON u.id=w.owner_user_id
 WHERE g.library_id=$1 AND w.capabilities_json @> $2::jsonb AND w.capabilities_json->>$3::text<>''
 AND w.revoked_at IS NULL AND w.protocol_version=$4 AND w.last_seen_at>=$5
 AND u.enabled AND u.profile='owner' AND u.password_hash IS NOT NULL
 ORDER BY w.last_seen_at DESC,w.id LIMIT 1`, library, caps, field, computeProtocolVersion, time.Now().Add(-workerOnlineWindowSec*time.Second)).Scan(&model)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", nil
	}
	return model, err
}

func (s *server) hasRecentEbookFailure(ctx context.Context, book, kind, hash, variant string) (bool, error) {
	window := s.ebookFailureCooldown()
	if window <= 0 {
		return false, nil
	}
	var failed bool
	err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM compute_jobs
 WHERE book_id=$1 AND job_type=$2 AND status='failed'
 AND extra_options_json->>'block_text_sha256'=$3
 AND coalesce(extra_options_json->>'voice_id',extra_options_json->>'target_lang')=$4
 AND completed_at >= $5
 AND coalesce(error_code,'') NOT IN ('book_access_revoked','ebook_worker_offline','ebook_paragraph_changed','worker_not_authorized'))`,
		book, kind, hash, variant, time.Now().Add(-window)).Scan(&failed)
	return failed, err
}

func (s *server) expireStaleEbookJobs(ctx context.Context, db bookIntakeDB, now time.Time) (int64, error) {
	tag, err := db.Exec(ctx, `UPDATE compute_jobs j SET status='failed',stage='failed',error_code='ebook_worker_offline',
 retryable=false,completed_at=$1,version=version+1,updated_at=$1
 WHERE j.status='queued' AND j.job_type IN ('ebook_tts','ebook_translate')
 AND (j.created_at <= $2 OR NOT EXISTS (
   SELECT 1 FROM worker_book_libraries g
   JOIN transcription_workers w ON w.id=g.worker_id
   JOIN users u ON u.id=w.owner_user_id
   WHERE g.library_id=j.extra_options_json->>'library_id'
   AND w.revoked_at IS NULL AND w.protocol_version=$3 AND w.last_seen_at>=$4
   AND u.enabled AND u.profile='owner' AND u.password_hash IS NOT NULL
   AND w.capabilities_json->'job_types' ? j.job_type
   AND CASE WHEN j.job_type='ebook_tts' THEN
     (w.capabilities_json->'ebook_tts') = 'true'::jsonb AND w.capabilities_json->>'tts_model'=j.extra_options_json->>'model'
   ELSE
     (w.capabilities_json->'ebook_translate') = 'true'::jsonb AND w.capabilities_json->>'translation_model'=j.extra_options_json->>'model'
   END
 ))`, now, now.Add(-s.ebookQueuedJobTTL()), computeProtocolVersion, now.Add(-workerOnlineWindowSec*time.Second))
	if err != nil {
		return 0, err
	}
	return tag.RowsAffected(), nil
}

func (s *server) pruneEbookComputeJobs(ctx context.Context, now time.Time, retention time.Duration) error {
	_, err := s.db.Exec(ctx, `DELETE FROM compute_jobs
 WHERE job_type IN ('ebook_tts','ebook_translate')
 AND status IN ('completed','failed','cancelled')
 AND coalesce(completed_at,updated_at) < $1`, now.Add(-retention))
	return err
}

func (s *server) queueEbookJob(ctx context.Context, actor, book, kind string, opts ebookWorkerRequest) (string, error) {
	if expired, err := s.expireStaleEbookJobs(ctx, s.db, time.Now()); err == nil && expired > 0 {
		s.ebookDone.notify()
	} else if err != nil {
		return "", err
	}
	opts.Hash = ebookTextSHA(opts.Text)
	mode := "interactive"
	if opts.Prefetch {
		mode = "prefetch"
	}
	var id string
	err := s.db.QueryRow(ctx, `INSERT INTO compute_jobs AS j
 (id,book_id,requested_by_user_id,job_type,mode,extract_voiceprints,extra_options_json)
 VALUES ($1,$2,$3,$4,$5,false,$6)
 ON CONFLICT (book_id,job_type,(extra_options_json->>'block_text_sha256'),
              (coalesce(extra_options_json->>'voice_id',extra_options_json->>'target_lang')))
 WHERE status IN ('queued','running') AND job_type IN ('ebook_tts','ebook_translate')
 DO UPDATE SET mode=CASE WHEN j.mode='prefetch' THEN excluded.mode ELSE j.mode END,
 requested_by_user_id=CASE WHEN j.status='queued' THEN excluded.requested_by_user_id ELSE j.requested_by_user_id END,
 extra_options_json=CASE WHEN j.status='queued' THEN excluded.extra_options_json ELSE j.extra_options_json END
 RETURNING id`, newID("cj_"), book, actor, kind, mode, opts).Scan(&id)
	if err != nil {
		return "", err
	}
	s.workerQueue.notify()
	return id, nil
}

func (j workerJob) ebookParagraph(ctx context.Context, db queryable, node string) (ebookWorkerRequest, error) {
	var opts ebookWorkerRequest
	if err := json.Unmarshal(j.Options, &opts); err != nil {
		return opts, err
	}
	var allowed bool
	var revision string
	err := db.QueryRow(ctx, `SELECT b.sha256,coalesce(b.chapters->$4::int->'blocks'->$5::int->>'text',''),
 EXISTS(SELECT FROM worker_book_libraries g JOIN transcription_workers w ON w.id=g.worker_id
        WHERE g.library_id=b.library_id AND g.worker_id=$6 AND w.revoked_at IS NULL)
 FROM books b JOIN book_library_grants a ON a.library_id=b.library_id JOIN users u ON u.id=a.user_id
 WHERE b.id=$1 AND b.library_id=$2 AND a.user_id=$3 AND a.role IN ('editor','manager')
 AND u.enabled AND b.path<>'' AND b.trashed_at IS NULL`,
		j.Book, opts.Library, j.Actor, opts.Spine, opts.Block, node).Scan(&revision, &opts.Text, &allowed)
	if errors.Is(err, pgx.ErrNoRows) {
		return opts, failure(403, "book_access_revoked")
	}
	if err != nil {
		return opts, err
	}
	if !allowed {
		return opts, failure(403, "worker_not_authorized")
	}
	opts.Text = cleanEbookText(opts.Text)
	if revision != opts.Revision || ebookTextSHA(opts.Text) != opts.Hash {
		return opts, failure(409, "ebook_paragraph_changed")
	}
	return opts, nil
}

func (s *server) failStaleEbookJob(ctx context.Context, jobID, nodeID string, err error) {
	var problem apiError
	if !errors.As(err, &problem) {
		return
	}
	switch problem.code {
	case "book_access_revoked", "ebook_paragraph_changed":
		tag, updateErr := s.db.Exec(ctx, `UPDATE compute_jobs SET status='failed',stage='failed',error_code=$3,
 retryable=false,lease_expires_at=NULL,completed_at=now(),version=version+1,updated_at=now()
 WHERE id=$1 AND worker_id=$2 AND status='running'`, jobID, nodeID, problem.code)
		if updateErr == nil && tag.RowsAffected() > 0 {
			s.ebookDone.notify()
		}
	case "worker_not_authorized":
		_, _ = s.db.Exec(ctx, `UPDATE compute_jobs SET lease_expires_at=now()-interval '1 second',updated_at=now()
 WHERE id=$1 AND worker_id=$2 AND status='running'`, jobID, nodeID)
	}
}

func (body workerResult) ebookAudio() ([]byte, error) {
	const limit = 16 << 20
	audio, err := base64.StdEncoding.DecodeString(body.AudioBase64)
	if len(audio) > limit {
		return nil, failure(413, "ebook_audio_too_large")
	}
	invalid := failure(422, "invalid_ebook_audio")
	if err != nil || body.DurationMS <= 0 {
		return nil, invalid
	}
	switch body.Format {
	case "wav":
		if len(audio) < 44 || string(audio[:4]) != "RIFF" || string(audio[8:12]) != "WAVE" {
			return nil, invalid
		}
	case "ogg", "opus":
		if len(audio) < 28 || string(audio[:5]) != "OggS\x00" || audio[26] == 0 {
			return nil, invalid
		}
		// The first packet follows the Ogg page header and lacing table.
		start := 27 + int(audio[26])
		if start >= len(audio) || !(bytes.HasPrefix(audio[start:], []byte("OpusHead")) ||
			body.Format == "ogg" && bytes.HasPrefix(audio[start:], []byte("\x01vorbis"))) {
			return nil, invalid
		}
	default:
		return nil, invalid
	}
	return audio, nil
}

func (s *server) stageEbookTTSAudio(key, format string, audio []byte) (string, error) {
	if err := s.media.MkdirAll(ebookTTSCacheDir, 0700); err != nil {
		return "", err
	}
	path := ebookTTSPath(key, format)
	temp := ebookTTSCacheDir + "/.stage-" + key + "." + format
	defer s.media.Remove(temp)
	if err := s.media.WriteFile(temp, audio, 0600); err != nil {
		return "", err
	}
	if err := s.media.Rename(temp, path); err != nil {
		return "", err
	}
	return path, nil
}

func storeEbookTranslation(ctx context.Context, db bookIntakeDB, book string, userID *string, hash, target, text, model string) error {
	_, err := db.Exec(ctx, `INSERT INTO book_paragraph_translations
 (book_id,user_id,block_text_sha256,target_lang,translation,model) VALUES($1,$2,$3,$4,$5,$6)
 ON CONFLICT (book_id, coalesce(user_id, ''), block_text_sha256, target_lang) DO UPDATE
 SET translation=excluded.translation,model=excluded.model,created_at=now()`, book, userID, hash, target, text, model)
	return err
}

// Save database metadata inside tx while audio bytes are already staged on disk.
// Returns the previous audio path when replacing an existing cache_key.
func (s *server) saveEbookResult(ctx context.Context, tx pgx.Tx, job workerJob, node string, body workerResult, stagedKey string, stagedSize int64) (string, error) {
	opts, err := job.ebookParagraph(ctx, tx, node)
	if err != nil {
		return "", err
	}
	if job.Kind == "ebook_translate" {
		if body.TranslationModel != opts.Model {
			return "", failure(422, "translation_model_mismatch")
		}
		text := strings.TrimSpace(body.Translation)
		if text == "" || strings.ContainsRune(text, '\x00') {
			return "", failure(422, "invalid_translation")
		}
		return "", storeEbookTranslation(ctx, tx, job.Book, nil, opts.Hash, opts.TargetLanguage, text, opts.Model)
	}
	if body.TTSModel != opts.Model {
		return "", failure(422, "tts_model_mismatch")
	}
	var oldKey, oldFormat string
	err = tx.QueryRow(ctx, `SELECT cache_key,format FROM book_paragraph_tts
 WHERE book_id=$1 AND block_text_sha256=$2 AND voice_id=$3 FOR UPDATE`,
		job.Book, opts.Hash, opts.Voice).Scan(&oldKey, &oldFormat)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return "", err
	}
	var oldPath string
	if oldKey != "" && (oldKey != stagedKey || oldFormat != body.Format) {
		oldPath = ebookTTSPath(oldKey, oldFormat)
	}
	_, err = tx.Exec(ctx, `INSERT INTO book_paragraph_tts
 (book_id,block_text_sha256,voice_id,cache_key,duration_ms,format,model,size_bytes,last_accessed_at,created_at)
 VALUES ($1,$2,$3,$4,$5,$6,$7,$8,now(),now())
 ON CONFLICT (book_id,block_text_sha256,voice_id) DO UPDATE SET cache_key=excluded.cache_key,
 duration_ms=excluded.duration_ms,format=excluded.format,model=excluded.model,
 size_bytes=excluded.size_bytes,last_accessed_at=now(),created_at=now()`,
		job.Book, opts.Hash, opts.Voice, stagedKey, body.DurationMS, body.Format, opts.Model, stagedSize)
	if err != nil {
		return "", err
	}
	return oldPath, nil
}

func collectAndDeleteBookTTS(ctx context.Context, tx pgx.Tx, whereSQL string, arg any) ([]ebookTTSFile, error) {
	rows, err := tx.Query(ctx, `DELETE FROM book_paragraph_tts WHERE `+whereSQL+` RETURNING cache_key,format`, arg)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var files []ebookTTSFile
	for rows.Next() {
		var f ebookTTSFile
		if err := rows.Scan(&f.Key, &f.Format); err != nil {
			return nil, err
		}
		files = append(files, f)
	}
	return files, rows.Err()
}

func (s *server) removeEbookTTSFiles(files []ebookTTSFile) {
	for _, f := range files {
		if f.Key == "" || f.Format == "" {
			continue
		}
		_ = s.media.Remove(ebookTTSPath(f.Key, f.Format))
	}
}

func (s *server) evictEbookTTSCache(ctx context.Context) error {
	limit := s.ebookTTSLimit()
	s.ebookTTSMu.Lock()
	defer s.ebookTTSMu.Unlock()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var total int64
	if err = tx.QueryRow(ctx, `SELECT coalesce(sum(size_bytes),0) FROM book_paragraph_tts`).Scan(&total); err != nil {
		return err
	}
	if total <= limit {
		return tx.Commit(ctx)
	}
	rows, err := tx.Query(ctx, `SELECT cache_key,format,size_bytes FROM book_paragraph_tts
 ORDER BY last_accessed_at ASC,created_at ASC,cache_key ASC FOR UPDATE`)
	if err != nil {
		return err
	}
	var toDelete []string
	var removed []ebookTTSFile
	for rows.Next() && total > limit {
		var key, format string
		var size int64
		if err := rows.Scan(&key, &format, &size); err != nil {
			rows.Close()
			return err
		}
		toDelete = append(toDelete, key)
		removed = append(removed, ebookTTSFile{Key: key, Format: format})
		total -= size
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return err
	}
	rows.Close()
	if len(toDelete) > 0 {
		if _, err = tx.Exec(ctx, `DELETE FROM book_paragraph_tts WHERE cache_key=ANY($1)`, toDelete); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	s.removeEbookTTSFiles(removed)
	return nil
}

func (s *server) pruneEbookTTSCache(ctx context.Context, now time.Time, grace time.Duration) error {
	if expired, err := s.expireStaleEbookJobs(ctx, s.db, now); err != nil {
		return err
	} else if expired > 0 {
		s.ebookDone.notify()
	}
	if err := s.pruneEbookComputeJobs(ctx, now, ebookJobRetention); err != nil {
		return err
	}
	if err := s.evictEbookTTSCache(ctx); err != nil {
		return err
	}
	entries, err := fs.ReadDir(s.media.FS(), ebookTTSCacheDir)
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	orphans := make(map[string]bool)
	for _, e := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		info, err := e.Info()
		if err != nil || !info.Mode().IsRegular() {
			continue
		}
		name := e.Name()
		if now.Sub(info.ModTime()) <= grace {
			continue
		}
		if strings.HasPrefix(name, ".stage-") {
			_ = s.media.Remove(ebookTTSCacheDir + "/" + name)
			continue
		}
		if strings.HasSuffix(name, ".wav") || strings.HasSuffix(name, ".ogg") || strings.HasSuffix(name, ".opus") {
			orphans[name] = true
		}
	}
	if len(orphans) == 0 {
		return nil
	}
	rows, err := s.db.Query(ctx, `SELECT cache_key || '.' || format FROM book_paragraph_tts`)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return err
		}
		delete(orphans, name)
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for name := range orphans {
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := s.media.Remove(ebookTTSCacheDir + "/" + name); err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}

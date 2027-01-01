package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	embeddingModel = "Qwen/Qwen3-Embedding-0.6B"
	embeddingDim   = 1024
)

type embedItem struct {
	ID          string `json:"id"`
	Text        string `json:"text"`
	Purpose     string `json:"purpose"`
	Instruction string `json:"instruction,omitempty"`
}

type workerCapabilities struct {
	Types            []string `json:"job_types"`
	TextEmbed        bool     `json:"text_embed,omitempty"`
	EmbeddingModel   string   `json:"embedding_model,omitempty"`
	EmbeddingDim     int      `json:"embedding_dim,omitempty"`
	EbookTTS         bool     `json:"ebook_tts,omitempty"`
	TTSModel         string   `json:"tts_model,omitempty"`
	EbookTranslate   bool     `json:"ebook_translate,omitempty"`
	TranslationModel string   `json:"translation_model,omitempty"`
	Engines          []string `json:"engines,omitempty"`
	Device           string   `json:"device,omitempty"`
	DType            string   `json:"dtype,omitempty"`
	Target           float64  `json:"chunk_target_sec,omitempty"`
	Backends         []string `json:"voiceprint_backends,omitempty"`
	Aligner          string   `json:"lyrics_aligner,omitempty"`
	Separator        string   `json:"lyrics_separator,omitempty"`
	Compact          *bool    `json:"prefer_compact_nas_audio,omitempty"`
	Switch           bool     `json:"after_chunk"`
	Priority         bool     `json:"priority_only,omitempty"`
	Prefetch         bool     `json:"prefetch_only,omitempty"`
	Before           bool     `json:"before_prefetch,omitempty"`
}
type workerIdentity struct {
	ID, Name string
	Caps     workerCapabilities
}

func (s *server) workerEndpoint(fn func(http.ResponseWriter, *http.Request, workerIdentity) error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		scheme, token, _ := strings.Cut(r.Header.Get("Authorization"), " ")
		token = strings.TrimSpace(token)
		if !strings.EqualFold(scheme, "Bearer") || token == "" || len(token) > 128 {
			writeError(w, failure(401, "worker_auth_required"))
			return
		}
		var node workerIdentity
		err := s.db.QueryRow(r.Context(), `SELECT w.id,w.name,w.capabilities_json FROM transcription_workers w JOIN users u ON u.id=w.owner_user_id
    WHERE w.token_hash=$1 AND w.revoked_at IS NULL AND u.profile='owner' AND u.enabled AND u.password_hash IS NOT NULL`, tokenHash(token)).Scan(&node.ID, &node.Name, &node.Caps)
		if errors.Is(err, pgx.ErrNoRows) {
			err = failure(401, "invalid_worker_token")
		}
		if err == nil && r.Header.Get("X-WildString-Worker-Protocol") != "1" {
			err = failure(426, "unsupported_worker_protocol_version")
		}
		if err == nil {
			err = fn(w, r, node)
		}
		if err != nil {
			writeError(w, err)
		}
	}
}

// Workers may send additional hardware fields. Only persist protocol telemetry.
type workerSample struct {
	Active  string `json:"active_job_id,omitempty"`
	Version string `json:"version,omitempty"`
	Loaded  *bool  `json:"models_loaded,omitempty"`
	GPU     *struct {
		Name        string   `json:"name,omitempty"`
		Utilization *float64 `json:"utilization_pct,omitempty"`
		Temp        *float64 `json:"temperature_c,omitempty"`
		Used        *float64 `json:"used_mib,omitempty"`
		Total       *float64 `json:"total_mib,omitempty"`
		Allocated   *float64 `json:"allocated_mib,omitempty"`
		Reserved    *float64 `json:"reserved_mib,omitempty"`
		Peak        *float64 `json:"peak_mib,omitempty"`
	} `json:"gpu,omitempty"`
	Tuning *struct {
		Mode       string   `json:"mode,omitempty"`
		Preference string   `json:"preference,omitempty"`
		Strategy   string   `json:"strategy,omitempty"`
		Source     string   `json:"source,omitempty"`
		Prefetch   *bool    `json:"prefetch,omitempty"`
		VocalCache *bool    `json:"vocal_cache_enabled,omitempty"`
		Idle       *float64 `json:"idle_unload_sec,omitempty"`
		Target     *float64 `json:"chunk_target_sec,omitempty"`
		VRAM       *float64 `json:"vram_limit_mib,omitempty"`
		Wait       *float64 `json:"wait_limit_sec,omitempty"`
	} `json:"tuning,omitempty"`
}

func decodeWorker(w http.ResponseWriter, r *http.Request, body any) error {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32<<20))
	if d.Decode(body) != nil || d.Decode(new(any)) != io.EOF {
		return failure(422, "invalid_request")
	}
	return nil
}
func (node workerIdentity) heartbeat(ctx context.Context, tx pgx.Tx, caps *workerCapabilities, sample *workerSample) error {
	if sample != nil && (len(sample.Version) > 64 || len(sample.Active) > 128 || sample.GPU != nil && (len(sample.GPU.Name) > 128 || sample.GPU.Utilization != nil && (*sample.GPU.Utilization < 0 || *sample.GPU.Utilization > 100))) {
		return failure(422, "invalid_telemetry")
	}
	var hardware *string
	if sample != nil && sample.GPU != nil && sample.GPU.Name != "" && sample.GPU.Total != nil && *sample.GPU.Total > 0 {
		key, _ := json.Marshal([]any{sample.GPU.Name, *sample.GPU.Total})
		hardware = nullIfEmpty(string(key))
	}
	tag, err := tx.Exec(ctx, `UPDATE transcription_workers SET last_seen_at=now(),protocol_version=$2,capabilities_json=coalesce($3,capabilities_json),
 telemetry=coalesce($4,telemetry),sampled_at=CASE WHEN $4::jsonb IS NULL THEN sampled_at ELSE now() END,
 hardware_key=coalesce($5,hardware_key),
 hardware_since=CASE WHEN $5::text IS NOT NULL AND hardware_key IS NOT NULL AND (
    hardware_key::jsonb->>0 <> $5::jsonb->>0 OR round((hardware_key::jsonb->>1)::numeric/1024)<>round(($5::jsonb->>1)::numeric/1024))
    THEN now() ELSE coalesce(hardware_since,created_at) END WHERE id=$1 AND revoked_at IS NULL
 AND EXISTS (SELECT FROM users u WHERE u.id=owner_user_id AND u.enabled AND u.profile='owner' AND u.password_hash IS NOT NULL)`, node.ID, computeProtocolVersion, caps, sample, hardware)
	if err == nil && tag.RowsAffected() == 0 {
		return failure(401, "invalid_worker_token")
	}
	return err
}

type workerJob struct {
	ID           string          `json:"id"`
	Kind         string          `json:"job_type"`
	Book         string          `json:"book_id"`
	Chapter      int             `json:"chapter_index"`
	Track        string          `json:"track_id"`
	Episode      string          `json:"episode_id"`
	Actor        string          `json:"requested_by_user_id"`
	Node         string          `json:"worker_id"`
	Status       string          `json:"status"`
	Lease        time.Time       `json:"lease_expires_at"`
	Options      json.RawMessage `json:"extra_options_json"`
	Fetch        string          `json:"audio_fetch_mode"`
	Extract      bool            `json:"extract_voiceprints"`
	Hotwords     json.RawMessage `json:"hotwords_json"`
	Prompt       *string         `json:"prompt"`
	Language     *string         `json:"language"`
	CompletedKey string          `json:"complete_idempotency_key"`
	FailedKey    string          `json:"fail_idempotency_key"`
	Attempts     int             `json:"attempt_count"`

	bookFileIndex int         // resolved from the authorized chapter for Drive audio
	items         []embedItem // resolved from the authorized text sources at claim
	paragraph     ebookWorkerRequest
}

func (j workerJob) textStage() string {
	switch j.Kind {
	case "text_embed":
		return "embedding"
	case "ebook_tts":
		return "synthesizing"
	case "ebook_translate":
		return "translating"
	}
	return ""
}

func (j workerJob) running(node string) bool {
	return j.Status == "running" && j.Node == node && j.Lease.After(time.Now())
}
func fetchWorkerJob(ctx context.Context, db queryable, id string, lock bool) (workerJob, error) {
	var job workerJob
	query := `SELECT to_jsonb(j)-'result_json'-'metrics_json' FROM compute_jobs j WHERE j.id=$1`
	if lock {
		query += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, query, id).Scan(&job)
	if errors.Is(err, pgx.ErrNoRows) {
		err = failure(404, "job_not_found")
	}
	return job, err
}

func (s *server) nextWorkerJob(ctx context.Context, tx pgx.Tx, node string, c workerCapabilities) (workerJob, error) {
	for {
		var job workerJob
		err := tx.QueryRow(ctx, `SELECT to_jsonb(j) FROM compute_jobs j LEFT JOIN compute_batches b ON j.batch_id=b.id
 LEFT JOIN tracks t ON j.track_id=t.id LEFT JOIN books bk ON j.book_id=bk.id
 WHERE j.status='queued' AND NOT coalesce(b.paused,false) AND (j.retry_at IS NULL OR j.retry_at<=now())
 AND (CASE WHEN j.book_id IS NOT NULL AND j.job_type='transcribe' THEN 'audiobook' ELSE j.job_type END)=ANY($1)
 AND (NOT $2 OR (j.job_type='transcribe' AND (j.batch_id IS NOT NULL OR j.book_id IS NOT NULL)))
 AND (NOT $3 OR j.mode='after_chunk') AND ($4 OR j.mode!='after_chunk')
 AND (j.mode!='dedicated' OR j.target_worker=$5)
 AND (j.job_type!='ebook_tts' OR j.extra_options_json->>'model'=$6)
 AND (j.job_type!='ebook_translate' OR j.extra_options_json->>'model'=$7)
 AND (j.track_id IS NULL OR EXISTS (SELECT 1 FROM worker_libraries g WHERE g.library_id=t.library_id AND g.worker_id=$5))
 AND CASE WHEN j.job_type='text_embed' AND j.extra_options_json->>'kind'='podcast' THEN EXISTS (
   SELECT FROM podcast_embedding_access a WHERE a.worker_id=$5 AND a.library_id=j.extra_options_json->>'library_id')
 ELSE (j.book_id IS NULL AND j.job_type!='text_embed') OR EXISTS (
   SELECT FROM worker_book_libraries g WHERE g.worker_id=$5 AND g.library_id=
   CASE WHEN j.job_type='text_embed' THEN j.extra_options_json->>'library_id' ELSE bk.library_id END) END
 ORDER BY CASE
   WHEN j.mode='interactive' OR j.extra_options_json->>'purpose'='query' THEN 0
   WHEN j.job_type IN ('transcribe','audiobook','lyrics_align','voiceprint_only') THEN 1
   WHEN j.mode='prefetch' THEN 2
   WHEN j.job_type='text_embed' THEN 3
   ELSE 1
 END,
 j.batch_id IS NOT NULL,j.created_at,j.id LIMIT 1 FOR UPDATE OF j SKIP LOCKED`, c.Types, c.Prefetch, c.Priority, c.Switch, node, c.TTSModel, c.TranslationModel).Scan(&job)
		if errors.Is(err, pgx.ErrNoRows) {
			return workerJob{}, nil
		}
		if err != nil {
			return job, err
		}
		switch {
		case job.Kind == "text_embed":
			job.items, err = s.embeddingItems(ctx, tx, job, node)
		case job.Kind == "ebook_tts" || job.Kind == "ebook_translate":
			job.paragraph, err = job.ebookParagraph(ctx, tx, node)
		case job.Episode != "":
			return job, nil
		default:
			var file *os.File
			_, file, err = s.authorizeWorkerMedia(ctx, tx, &job, node)
			if file != nil {
				file.Close()
			}
		}
		if err == nil {
			return job, nil
		}
		var problem apiError
		if !errors.As(err, &problem) || problem.status >= 500 {
			return job, err
		}
		if _, err = tx.Exec(ctx, `UPDATE compute_jobs SET status='failed',stage='failed',error_code=$2,retryable=false,version=version+1,updated_at=now(),completed_at=now() WHERE id=$1`, job.ID, problem.code); err != nil {
			return job, err
		}
	}
}

const reclaimLeases = `UPDATE compute_jobs SET
 status=CASE WHEN attempt_count<$1 THEN 'queued' ELSE 'failed' END,stage=CASE WHEN attempt_count<$1 THEN 'queued' ELSE 'failed' END,
 error_code=CASE WHEN attempt_count>=$1 THEN 'lease_expired' END,retryable=attempt_count<$1,completed_at=CASE WHEN attempt_count>=$1 THEN now() END,
 worker_id=NULL,worker_name=NULL,lease_expires_at=NULL,prefetched=false,switch_chunk=NULL,progress_chunk=0,total_chunks=0,version=version+1,updated_at=now()
 WHERE status='running' AND lease_expires_at<now()`

// Subscribe before checking the queue, then release the transaction while
// waiting. Every idle worker rechecks its own capabilities and permissions.
type workerQueueSignal struct {
	mu      sync.Mutex
	changed chan struct{}
}

func (q *workerQueueSignal) subscribe() <-chan struct{} {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.changed == nil {
		q.changed = make(chan struct{})
	}
	return q.changed
}

func (q *workerQueueSignal) notify() {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.changed != nil {
		close(q.changed)
		q.changed = nil
	}
}

func (s *server) claimTranscriptionJob(w http.ResponseWriter, r *http.Request, node workerIdentity) error {
	var body struct {
		Version      int                `json:"protocol_version"`
		Name         string             `json:"worker_name"`
		WaitSec      *int               `json:"wait_sec"`
		Capabilities workerCapabilities `json:"capabilities"`
		Telemetry    *workerSample      `json:"telemetry"`
	}
	body.Version = computeProtocolVersion
	body.WaitSec = new(int)
	if err := decodeWorker(w, r, &body); err != nil {
		return err
	}
	if body.Version != computeProtocolVersion {
		return failure(426, "unsupported_worker_protocol_version")
	}
	if body.WaitSec == nil || *body.WaitSec < 0 || *body.WaitSec > 25 {
		return failure(422, "invalid_wait_sec")
	}
	c := body.Capabilities
	c.TTSModel, c.TranslationModel = strings.TrimSpace(c.TTSModel), strings.TrimSpace(c.TranslationModel)
	raw, _ := json.Marshal(c)
	if len(raw) > 16384 {
		return failure(413, "capabilities_payload_too_large")
	}
	temporary := c.Priority || c.Prefetch || c.Before
	if len(c.Types) == 0 || c.Before && !slices.Equal(c.Types, []string{"lyrics_align"}) {
		return failure(422, "invalid_worker_job_types")
	}
	for _, kind := range c.Types {
		switch kind {
		case "transcribe", "audiobook", "lyrics_align", "voiceprint_only":
		case "text_embed":
			if temporary || !c.TextEmbed || c.EmbeddingModel != embeddingModel || c.EmbeddingDim != embeddingDim {
				return failure(422, "invalid_text_embed_capability")
			}
		case "ebook_tts":
			if temporary || !c.EbookTTS || c.TTSModel == "" || len(c.TTSModel) > 256 || strings.ContainsRune(c.TTSModel, '\x00') {
				return failure(422, "invalid_ebook_tts_capability")
			}
		case "ebook_translate":
			if temporary || !c.EbookTranslate || c.TranslationModel == "" || len(c.TranslationModel) > 256 || strings.ContainsRune(c.TranslationModel, '\x00') {
				return failure(422, "invalid_ebook_translate_capability")
			}
		default:
			return failure(422, "invalid_worker_job_types")
		}
		if temporary && (!slices.Contains(node.Caps.Types, kind) || c.Priority && !node.Caps.Switch) {
			return failure(409, "worker_capability_required")
		}
	}
	if name := strings.TrimSpace(body.Name); name != "" {
		node.Name = trimText(name, 80)
	}
	var stored *workerCapabilities
	if temporary {
		c.Switch = node.Caps.Switch
	} else {
		stored = &c
	}
	ctx := r.Context()
	deadline := time.Now().Add(time.Duration(*body.WaitSec) * time.Second)
	for {
		var changed <-chan struct{}
		if *body.WaitSec > 0 {
			changed = s.workerQueue.subscribe()
		}
		claimed, err := s.claimReadyJob(ctx, w, node, c, stored, body.Telemetry)
		if err != nil || claimed {
			return err
		}
		if !time.Now().Before(deadline) {
			w.WriteHeader(204)
			return nil
		}
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(time.Until(deadline)):
		case <-changed:
		}
	}
}

func (s *server) claimReadyJob(ctx context.Context, w http.ResponseWriter, node workerIdentity, c workerCapabilities, stored *workerCapabilities, sample *workerSample) (bool, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer func() {
		if tx != nil {
			_ = tx.Rollback(ctx)
		}
	}()
	if err = node.heartbeat(ctx, tx, stored, sample); err != nil {
		return false, err
	}
	if _, err = tx.Exec(ctx, reclaimLeases, maxTranscriptionAttempts); err != nil {
		return false, err
	}
	expired, err := s.expireStaleEbookJobs(ctx, tx, time.Now())
	if err != nil {
		return false, err
	}
	notifyExpired := func() {
		if expired > 0 {
			s.ebookDone.notify()
			expired = 0
		}
	}
	job, err := s.nextWorkerJob(ctx, tx, node.ID, c)
	if err != nil {
		return false, err
	}
	if job.ID == "" && slices.Contains(c.Types, "text_embed") {
		queued, err := queuePendingEmbeddingDocuments(ctx, tx, node.ID)
		if err != nil {
			return false, err
		}
		if queued {
			job, err = s.nextWorkerJob(ctx, tx, node.ID, c)
			if err != nil {
				return false, err
			}
		}
	}
	if job.ID == "" && slices.Contains(c.Types, "text_embed") {
		if err = tx.Commit(ctx); err != nil {
			return false, err
		}
		tx = nil
		notifyExpired()
		for range 16 {
			stagedBook, err := s.stageNextEmbeddingBook(ctx, node.ID)
			if err != nil {
				return false, err
			}
			stagedPodcast := false
			if !stagedBook {
				stagedPodcast, err = s.stageNextEmbeddingPodcast(ctx, node.ID)
				if err != nil {
					return false, err
				}
			}
			if !stagedBook && !stagedPodcast {
				return false, nil
			}
			nextTx, err := s.db.Begin(ctx)
			if err != nil {
				return false, err
			}
			if err = node.heartbeat(ctx, nextTx, nil, nil); err != nil {
				nextTx.Rollback(ctx)
				return false, err
			}
			if _, err = nextTx.Exec(ctx, reclaimLeases, maxTranscriptionAttempts); err != nil {
				nextTx.Rollback(ctx)
				return false, err
			}
			job, err = s.nextWorkerJob(ctx, nextTx, node.ID, c)
			if err != nil {
				nextTx.Rollback(ctx)
				return false, err
			}
			if job.ID == "" {
				queued, err := queuePendingEmbeddingDocuments(ctx, nextTx, node.ID)
				if err != nil {
					nextTx.Rollback(ctx)
					return false, err
				}
				if queued {
					job, err = s.nextWorkerJob(ctx, nextTx, node.ID, c)
					if err != nil {
						nextTx.Rollback(ctx)
						return false, err
					}
				}
			}
			if job.ID != "" {
				tx = nextTx
				break
			}
			if err = nextTx.Commit(ctx); err != nil {
				return false, err
			}
		}
		if job.ID == "" {
			return false, nil
		}
	}
	if job.ID == "" {
		if err = tx.Commit(ctx); err != nil {
			return false, err
		}
		notifyExpired()
		return false, nil
	}
	stage := job.textStage()
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET status='running',stage=coalesce(nullif($7,''),'downloading'),worker_id=$2,worker_name=$3,lease_expires_at=now()+$4::interval,
 switch_chunk=CASE WHEN $5 THEN (SELECT progress_chunk FROM compute_jobs WHERE worker_id=$2 AND status='running' AND stage='transcribing'
 AND episode_id IS NOT NULL AND progress_chunk BETWEEN 1 AND total_chunks-1 ORDER BY updated_at DESC LIMIT 1) END,
 prefetched=$6,chunk_finished_at=NULL,total_chunks=0,progress_chunk=0,elapsed_sec=0,
 started_at=coalesce(started_at,now()),attempt_count=attempt_count+1,version=version+1,updated_at=now(),
 fail_idempotency_key=NULL,retry_at=NULL,error_code=NULL,error_detail=NULL WHERE id=$1`, job.ID, node.ID, node.Name, defaultTranscriptionLease, c.Priority, c.Prefetch, stage)
	if err != nil {
		return false, err
	}
	result := object{"job_id": job.ID, "job_type": job.Kind, "lease_sec": int(defaultTranscriptionLease.Seconds())}
	if stage != "" {
		if err = tx.Commit(ctx); err != nil {
			return false, err
		}
		notifyExpired()
		switch job.Kind {
		case "text_embed":
			result["items"] = job.items
		case "ebook_tts":
			result["text"], result["voice_id"], result["tts_model"] = job.paragraph.Text, job.paragraph.Voice, job.paragraph.Model
		case "ebook_translate":
			result["text"], result["target_lang"], result["translation_model"] = job.paragraph.Text, job.paragraph.TargetLanguage, job.paragraph.Model
		}
		writeJSON(w, 200, result)
		return true, nil
	}
	url := "/api/v1/podcasts/transcription-jobs/" + job.ID + "/audio"
	result["nas_audio_url"], result["audio_fetch_mode"] = url, "nas_only"
	var local string
	switch {
	case job.Book != "":
		var snap chapterSnapshot
		if err = json.Unmarshal(job.Options, &snap); err != nil {
			return false, err
		}
		result["book_id"], result["chapter_index"], result["extract_voiceprints"] = job.Book, job.Chapter, false
		result["extra_options"] = object{"content_mode": snap.Mode}
		result["audio_duration_sec"] = float64(snap.End-snap.Start) / 1000
	case job.Track != "":
		var payload object
		if err = json.Unmarshal(job.Options, &payload); err != nil {
			return false, err
		}
		for _, key := range []string{"track_title", "track_artists", "lyrics_mode", "lyrics_text", "lyrics_line_ids", "lyrics_lead_ms"} {
			result[key] = payload[key]
		}
		var snap alignmentPayload
		if err = json.Unmarshal(job.Options, &snap); err != nil {
			return false, err
		}
		result["track_id"], result["audio_duration_sec"] = job.Track, float64(snap.Snapshot.Duration)/1000
	default:
		var upstream *string
		var duration *float64
		err = tx.QueryRow(ctx, `SELECT nullif(upstream_audio,''),(metadata->>'duration_seconds')::float8,relative_path FROM podcast_episodes WHERE id=$1`, job.Episode).Scan(&upstream, &duration, &local)
		if err != nil {
			return false, err
		}
		compact := "1"
		if c.Compact != nil && !*c.Compact {
			compact = "0"
		}
		result["episode_id"], result["source_audio_url"], result["nas_audio_url"] = job.Episode, upstream, url+"?compact="+compact
		result["audio_duration_sec"], result["audio_sha256"], result["audio_fetch_mode"] = duration, nil, job.Fetch
		result["extract_voiceprints"], result["hotwords"], result["prompt"], result["language"] = job.Extract, job.Hotwords, job.Prompt, job.Language
		result["chunk_target_sec"], result["extra_options"], result["input_segments"] = nil, job.Options, []object{}
		if job.Kind == "voiceprint_only" {
			var segments json.RawMessage
			if err = tx.QueryRow(ctx, `SELECT coalesce(polished_segments_json,raw_segments_json) FROM podcast_episode_transcripts WHERE episode_id=$1`, job.Episode).Scan(&segments); err != nil {
				return false, err
			}
			result["input_segments"] = segments
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return false, err
	}
	notifyExpired()
	if local != "" {
		if f, e := s.media.Open(local); e == nil {
			defer f.Close()
			if hash, _, e := musicRebindDigest(f); e == nil {
				result["audio_sha256"] = hash
			}
		}
	}
	if job.Episode != "" {
		s.publishTranscription(ctx, job.ID, "")
	}
	writeJSON(w, 200, result)
	return true, nil
}

func (s *server) transcriptionJobProgress(w http.ResponseWriter, r *http.Request, node workerIdentity) error {
	var body struct {
		Stage   string        `json:"stage"`
		Chunk   int           `json:"chunk"`
		Total   int           `json:"total_chunks"`
		Elapsed float64       `json:"elapsed_sec"`
		Sample  *workerSample `json:"telemetry"`
	}
	if err := decodeWorker(w, r, &body); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	job, err := fetchWorkerJob(ctx, tx, r.PathValue("job_id"), true)
	if err != nil {
		return err
	}
	if job.Status == "cancelled" {
		writeJSON(w, 200, object{"ok": false, "cancelled": true})
		return nil
	}
	if !job.running(node.ID) {
		return failure(409, "job_lease_lost")
	}
	if stage := job.textStage(); stage != "" {
		if job.Kind == "text_embed" {
			_, err = s.embeddingItems(ctx, tx, job, node.ID)
			if err != nil {
				return err
			}
		} else if _, err = job.ebookParagraph(ctx, tx, node.ID); err != nil {
			_ = tx.Rollback(ctx)
			s.failStaleEbookJob(ctx, job.ID, node.ID, err)
			return err
		}
		body.Stage = stage
	} else {
		switch body.Stage {
		case "queued", "downloading", "chunking", "transcribing", "voiceprint", "separating", "aligning", "completed", "failed", "cancelled":
		default:
			body.Stage = "transcribing"
		}
	}
	if err = node.heartbeat(ctx, tx, nil, body.Sample); err != nil {
		return err
	}
	preparing := (body.Stage == "downloading" || body.Stage == "chunking") && (body.Sample == nil || body.Sample.Active != job.ID)
	lease := time.Now().UTC().Add(defaultTranscriptionLease)
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET chunk_finished_at=CASE WHEN $2='transcribing' AND $3>progress_chunk THEN now() ELSE chunk_finished_at END,
 stage=$2,progress_chunk=$3,total_chunks=$4,elapsed_sec=$5,lease_expires_at=$6,prefetched=prefetched AND $7,updated_at=now() WHERE id=$1`,
		job.ID, body.Stage, max(0, body.Chunk), max(0, body.Total), max(0, body.Elapsed), lease, preparing)
	if err != nil {
		return err
	}
	var pending workerJob
	if job.Episode != "" && node.Caps.Switch && slices.Contains(node.Caps.Types, "lyrics_align") {
		node.Caps.Priority = true
		pending, err = s.nextWorkerJob(ctx, tx, node.ID, node.Caps)
		if err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if job.Episode != "" {
		s.publishTranscription(ctx, job.ID, "")
	}
	writeJSON(w, 200, object{"ok": true, "cancelled": false, "lease_expires_at": lease, "priority_pending": pending.ID != ""})
	return nil
}

func (s *server) transcriptionJobAudio(w http.ResponseWriter, r *http.Request, node workerIdentity) error {
	ctx := r.Context()
	job, err := fetchWorkerJob(ctx, s.db, r.PathValue("job_id"), false)
	if err != nil {
		return err
	}
	if job.textStage() != "" {
		return failure(404, "job_not_found")
	}
	if job.Node != node.ID {
		return failure(403, "job_owned_by_other_worker")
	}
	if !job.running(node.ID) {
		return failure(409, "job_lease_lost")
	}
	actor, file, err := s.authorizeWorkerMedia(ctx, s.db, &job, node.ID)
	if err != nil {
		return err
	}
	if file != nil {
		defer file.Close()
	}
	if job.Track != "" {
		if file == nil {
			if handled, err := s.streamDriveTrack(w, r, actor, job.Track); handled {
				return err
			}
			return failure(409, "track_unavailable")
		}
	} else {
		args := []string{"-v", "error", "-nostdin"}
		if job.Book != "" {
			var snap chapterSnapshot
			if err = json.Unmarshal(job.Options, &snap); err != nil {
				return err
			}
			if file == nil {
				var release func()
				file, release, err = s.openDriveBookInput(r, job.Book, "audio", job.bookFileIndex, snap.SHA)
				if err != nil {
					return err
				}
				defer release()
			}
			args = append(args, "-ss", strconv.FormatFloat(float64(snap.Start)/1000, 'f', 3, 64), "-i", "/dev/fd/3", "-t", strconv.FormatFloat(float64(snap.End-snap.Start)/1000, 'f', 3, 64))
		} else {
			var release func()
			var origin podcastOrigin
			var title string
			file, release, origin, title, err = s.acquirePodcastMedia(ctx, r, actor, job.Episode)
			if err != nil {
				return err
			}
			if file == nil && origin.drive != nil && r.URL.Query().Get("compact") != "0" {
				file, release, err = origin.open(r)
				if err != nil {
					return err
				}
			}
			if file == nil {
				w.Header().Set("X-Wildstring-Audio-Mode", "original")
				return origin.serve(s, w, r, title)
			}
			defer release()
			args = append(args, "-i", "/dev/fd/3")
		}
		if job.Book != "" || r.URL.Query().Get("compact") != "0" {
			args = append(args, "-vn", "-map_metadata", "-1", "-ac", "1", "-ar", "16000", "-c:a", "libopus", "-b:a", "32k", "-f", "ogg", "pipe:1")
			cmd := exec.CommandContext(ctx, "ffmpeg", args...)
			cmd.ExtraFiles = []*os.File{file}
			pipe, err := cmd.StdoutPipe()
			if err != nil {
				return err
			}
			if cmd.Start() == nil {
				buf := make([]byte, 32768)
				n, _ := pipe.Read(buf)
				if n > 0 {
					w.Header().Set("Content-Type", "audio/ogg")
					w.Header().Set("X-Content-Type-Options", "nosniff")
					w.Header().Set("X-Wildstring-Audio-Mode", "compact")
					if _, err = w.Write(buf[:n]); err == nil {
						_, _ = io.Copy(w, pipe)
					}
					pipe.Close()
					_ = cmd.Wait()
					return nil
				}
				_ = cmd.Wait()
			}
			if job.Book != "" {
				return failure(503, "chapter_encoder_unavailable")
			}
		}
	}
	info, err := file.Stat()
	if err != nil {
		return err
	}
	w.Header().Set("X-Wildstring-Audio-Mode", "original")
	http.ServeContent(w, r, info.Name(), info.ModTime(), file)
	return nil
}

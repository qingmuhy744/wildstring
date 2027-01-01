package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	workerTokenPrefix         = "wstw_"
	defaultTranscriptionLease = 600 * time.Second
	maxTranscriptionAttempts  = 3
)

func (s *server) listTranscriptionWorkers(w http.ResponseWriter, r *http.Request, u user) error {
	if u.Profile != "owner" {
		return failure(http.StatusForbidden, "transcription_forbidden")
	}
	rows, err := s.db.Query(r.Context(), `SELECT jsonb_build_object(
 'id',w.id,'name',w.name,'token_prefix',w.token_prefix,'capabilities',w.capabilities_json,
 'podcast_library_ids',ARRAY(SELECT library_id FROM worker_podcast_libraries WHERE worker_id=w.id AND library_id IS NOT NULL ORDER BY library_id),
 'podcast_global',EXISTS(SELECT FROM worker_podcast_libraries WHERE worker_id=w.id AND library_id IS NULL),
 'protocol_version',w.protocol_version,'created_at',w.created_at,'last_seen_at',w.last_seen_at,
 'online',coalesce(w.last_seen_at>=$1,false),'sampled_at',w.sampled_at,
 'telemetry',CASE WHEN w.last_seen_at>=$1 AND w.sampled_at>=$1 THEN w.telemetry-'active_job_id' END,
 'jobs',coalesce(running.jobs,'[]'),'recent',recent.summary)
 FROM transcription_workers w
 LEFT JOIN LATERAL (
 SELECT jsonb_agg(jsonb_build_object('job_type',job_type,'stage',stage,'progress_chunk',progress_chunk,'total_chunks',total_chunks,
 'elapsed_sec',elapsed_sec,'switch_chunk',switch_chunk,'content_mode',CASE WHEN job_type NOT IN ('text_embed','ebook_tts','ebook_translate') THEN extra_options_json->'content_mode' END,
 'audiobook',job_type='transcribe' AND book_id IS NOT NULL,
 'title',title,'role',CASE WHEN prefetched THEN 'prefetched' WHEN idx=1 THEN 'active' ELSE 'suspended' END) ORDER BY idx) AS jobs
 FROM (SELECT j.*,CASE WHEN j.job_type NOT IN ('text_embed','ebook_tts','ebook_translate') THEN coalesce(t.metadata->>'title',e.metadata->>'title',b.title) END AS title,
 row_number() OVER(ORDER BY j.prefetched,j.job_type='lyrics_align' DESC,(j.id=w.telemetry->>'active_job_id') DESC,j.started_at) AS idx
 FROM compute_jobs j LEFT JOIN tracks t ON t.id=j.track_id LEFT JOIN podcast_episodes e ON e.id=j.episode_id LEFT JOIN books b ON b.id=j.book_id
 WHERE j.worker_id=w.id AND j.status='running' AND j.lease_expires_at>=now()) a) running ON true
 LEFT JOIN LATERAL (
 WITH done AS (SELECT started_at,completed_at,metrics_json->'stage_seconds' AS stages,
 CASE WHEN jsonb_typeof(metrics_json->'audio_duration_sec')='number' THEN (metrics_json->>'audio_duration_sec')::numeric END AS audio
 FROM compute_jobs WHERE worker_id=w.id AND started_at>=coalesce(w.hardware_since,w.created_at) AND job_type='transcribe' AND status='completed' AND completed_at>started_at ORDER BY completed_at DESC LIMIT 10),
 stats AS (SELECT count(*) AS n,sum(audio) AS audio,range_agg(tstzrange(started_at,completed_at)) AS spans FROM done WHERE audio>0),
 wall AS (SELECT sum(extract(epoch FROM upper(span)-lower(span))) AS seconds FROM stats,unnest(spans) span)
 SELECT jsonb_build_object('count',n,'speed',CASE WHEN seconds>=1 THEN round(audio/seconds,2) END) ||
 coalesce((SELECT jsonb_build_object('elapsed_sec',round(extract(epoch FROM completed_at-started_at),1),'completed_at',completed_at,'stages',coalesce(stages,'{}')) FROM done ORDER BY completed_at DESC LIMIT 1),'{}') ||
 coalesce((SELECT jsonb_build_object('failure',jsonb_build_object('error_code',error_code,'completed_at',completed_at))
 FROM compute_jobs WHERE worker_id=w.id AND status='failed' AND completed_at>=coalesce(w.hardware_since,w.created_at)
 AND completed_at>coalesce((SELECT max(completed_at) FROM done),'-infinity') ORDER BY completed_at DESC LIMIT 1),'{}') AS summary
 FROM stats,wall) recent ON true
 WHERE w.revoked_at IS NULL ORDER BY w.created_at DESC`, time.Now().UTC().Add(-workerOnlineWindowSec*time.Second))
	if err != nil {
		return err
	}
	workers, err := pgx.CollectRows(rows, pgx.RowTo[object])
	if err != nil {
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
	bookRows, err := s.db.Query(r.Context(), `SELECT b.id, b.name FROM book_libraries b ORDER BY b.name`)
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
	if bgRows, bgErr := s.db.Query(r.Context(), `SELECT g.worker_id,g.library_id FROM worker_book_libraries g`); bgErr == nil {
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
		"text_embed":      0,
		"ebook_tts":       0,
		"ebook_translate": 0,
		"paused":          0,
		"retry":           0,
		"expired":         0,
		"prefetched":      0,
	}
	if qRows, qErr := s.db.Query(r.Context(), `SELECT CASE WHEN coalesce(b.paused,false) THEN 'paused' WHEN j.retry_at IS NOT NULL AND j.retry_at>now() THEN 'retry'
 WHEN j.job_type='transcribe' AND j.book_id IS NOT NULL THEN 'audiobook' ELSE j.job_type END AS bucket, count(*)
 FROM compute_jobs j LEFT JOIN compute_batches b ON b.id=j.batch_id WHERE j.status='queued' GROUP BY bucket`); qErr == nil {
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
	w.Header().Set("Cache-Control", "no-store")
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
	tag, err := s.db.Exec(r.Context(), `WITH removed AS (DELETE FROM worker_book_libraries WHERE worker_id=$1),
  podcasts AS (DELETE FROM worker_podcast_libraries WHERE worker_id=$1)
		UPDATE transcription_workers SET revoked_at=now(), telemetry=NULL, sampled_at=NULL,hardware_key=NULL,hardware_since=NULL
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
	s.workerQueue.notify()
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
	for i, id := range body.LibraryIDs {
		body.LibraryIDs[i] = strings.TrimSpace(id)
	}
	if err := tx.QueryRow(ctx, `SELECT EXISTS (SELECT FROM unnest($1::text[]) AS t(id)
        WHERE t.id<>'' AND NOT EXISTS(SELECT FROM book_libraries l WHERE l.id=t.id))`, body.LibraryIDs).Scan(&exists); err != nil {
		return err
	}
	if exists {
		return failure(404, "book_library_not_found")
	}
	if _, err := tx.Exec(ctx, `DELETE FROM worker_book_libraries WHERE worker_id=$1
        AND library_id NOT IN (SELECT unnest($2::text[]))`, workerID, body.LibraryIDs); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO worker_book_libraries(worker_id,library_id)
        SELECT $1,id FROM unnest($2::text[]) AS t(id) WHERE id<>'' ON CONFLICT DO NOTHING`, workerID, body.LibraryIDs); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.workerQueue.notify()
	writeJSON(w, http.StatusOK, object{"worker_id": workerID, "library_ids": body.LibraryIDs})
	return nil
}

func (s *server) getEpisodeTranscript(w http.ResponseWriter, r *http.Request, u user) error {
	id := r.PathValue("episode_id")
	ctx := r.Context()
	editable, err := podcastEpisodeRole(ctx, s.db, u, id, false)
	if err != nil {
		return err
	}
	if _, err := s.db.Exec(ctx, reclaimLeases+" AND episode_id=$2", maxTranscriptionAttempts, id); err != nil {
		return err
	}
	var state object
	err = s.db.QueryRow(ctx, `WITH last_job AS (
 SELECT id,episode_id,batch_id,job_type,status,stage,hotwords_json,CASE WHEN $4 THEN worker_name END AS worker_name,progress_chunk,total_chunks,elapsed_sec,error_code,
 CASE WHEN $4 THEN error_detail END AS error_detail,retryable,attempt_count,created_at,updated_at,started_at,completed_at
 FROM compute_jobs WHERE episode_id=$1 ORDER BY created_at DESC LIMIT 1),
 nodes AS (SELECT count(*) AS configured,count(*) FILTER (WHERE last_seen_at>=now()-interval '120 seconds') AS online
 FROM transcription_workers WHERE revoked_at IS NULL AND protocol_version=1 AND (last_seen_at IS NULL OR capabilities_json->'job_types' ? 'transcribe'))
 SELECT jsonb_build_object('episode_id',$1::text,'can_edit',$2::boolean,'transcript_version',t.transcript_version,'can_transcribe',a.allowed,'transcription_available',n.configured>0,'transcription_online',n.online>0,
 'job',to_jsonb(j)-'hotwords_json'-'batch_id','hotwords',CASE WHEN a.allowed THEN j.hotwords_json END,
 'status',CASE WHEN j.status IN ('queued','running') THEN j.status WHEN t.status='ready' THEN 'ready' WHEN j.status='failed' THEN 'failed' ELSE 'none' END,
 'transcript',CASE WHEN t.status='ready' THEN jsonb_build_object('transcript_version',t.transcript_version,'transcription_model',t.transcription_model,'embedding_model',t.embedding_model,'audio_source',t.audio_source,
 'updated_at',t.updated_at,'segments',p.items,'speaker_count',p.speakers,'segment_count',jsonb_array_length(p.items)) END)
 FROM nodes n LEFT JOIN last_job j ON true LEFT JOIN podcast_episode_transcripts t ON t.episode_id=$1
 CROSS JOIN LATERAL (SELECT $2 AND (j.status IS NULL OR j.status NOT IN ('queued','running')
 OR (j.batch_id IS NULL AND j.job_type='transcribe')
 OR EXISTS(SELECT FROM podcast_edit_access g JOIN podcast_episodes e USING(show_id) WHERE e.id=$1 AND g.user_id=$3 AND g.role='manager')) AS allowed) a
 LEFT JOIN LATERAL (SELECT jsonb_agg(jsonb_build_object('text',v->>'text','start',v->'start','end',v->'end','speaker',speaker,'person_id',a.person_id) ORDER BY idx) AS items,count(distinct speaker) AS speakers
 FROM `+podcastTranscriptSegments+` AS lines(v,idx)
 CROSS JOIN LATERAL (SELECT coalesce(nullif(v->>'speaker_override',''),t.speaker_map_json->>`+podcastSegmentSpeaker+`,v->>'speaker','说话人') AS speaker) names
 LEFT JOIN podcast_episode_people a ON a.episode_id=t.episode_id AND a.speaker_id=`+podcastSegmentSpeaker+`
 AND a.name=speaker AND `+confirmedPodcastSpeaker+`) p ON true`, id, editable, u.ID, u.Profile == "owner").Scan(&state)
	if err != nil {
		return err
	}
	if state["can_transcribe"] == true && state["transcription_available"] == true && (state["status"] == "none" || state["status"] == "failed") {
		words, err := podcastGlossaries(ctx, s.db, []string{id}, nil)
		if err != nil {
			return err
		}
		state["hotwords"] = words[id]
	}
	writeJSON(w, 200, state)
	return nil
}

func (s *server) enqueueEpisodeTranscribe(w http.ResponseWriter, r *http.Request, u user) error {
	epID := r.PathValue("episode_id")
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, epID); err != nil {
		return err
	}
	var body struct {
		JobType            string   `json:"job_type"`
		ContentMode        string   `json:"content_mode"`
		Force              bool     `json:"force"`
		AudioFetchMode     string   `json:"audio_fetch_mode"`
		ExtractVoiceprints bool     `json:"extract_voiceprints"`
		Hotwords           []string `json:"hotwords"`
		ReplaceHotwords    bool     `json:"replace_hotwords"`
		Prompt             *string  `json:"prompt"`
		Language           *string  `json:"language"`
	}
	body.JobType, body.ContentMode, body.AudioFetchMode, body.ExtractVoiceprints, body.Hotwords = "transcribe", "podcast", "source_first", true, []string{}
	if r.ContentLength != 0 {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
	}
	if body.JobType != "transcribe" && body.JobType != "voiceprint_only" {
		return failure(422, "invalid_job_type")
	}
	if body.JobType == "voiceprint_only" {
		if err := requirePodcastEpisodeRole(r.Context(), s.db, u, epID, true); err != nil {
			return err
		}
	}
	if body.ContentMode != "podcast" && body.ContentMode != "audiobook" && body.ContentMode != "pingshu" {
		return failure(422, "invalid_content_mode")
	}
	if body.AudioFetchMode != "source_first" && body.AudioFetchMode != "nas_only" {
		return failure(422, "invalid_audio_fetch_mode")
	}
	var ready bool
	if err := s.db.QueryRow(r.Context(), `SELECT EXISTS(SELECT 1 FROM podcast_episode_transcripts WHERE episode_id=$1 AND status='ready')`, epID).Scan(&ready); err != nil {
		return err
	}
	if !ready && body.JobType == "voiceprint_only" {
		return failure(409, "transcript_required")
	}
	if !ready || body.Force || body.JobType == "voiceprint_only" {
		hotwords := []string{}
		if body.JobType == "transcribe" {
			if body.ReplaceHotwords {
				hotwords = mergePodcastHotwords(body.Hotwords)
			} else {
				words, err := podcastGlossaries(r.Context(), s.db, []string{epID}, body.Hotwords)
				if err != nil {
					return err
				}
				hotwords = words[epID]
			}
		}
		jobID := newID("cj_")
		tag, err := s.db.Exec(r.Context(), `INSERT INTO compute_jobs(id,episode_id,requested_by_user_id,job_type,audio_fetch_mode,extract_voiceprints,hotwords_json,prompt,language,extra_options_json)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) ON CONFLICT DO NOTHING`, jobID, epID, u.ID, body.JobType, body.AudioFetchMode, body.ExtractVoiceprints, hotwords, body.Prompt, body.Language, object{"content_mode": body.ContentMode})
		if err != nil {
			return err
		}
		if tag.RowsAffected() > 0 {
			s.workerQueue.notify()
			s.publishTranscription(r.Context(), jobID, "")
		}
	}
	return s.getEpisodeTranscript(w, r, u)
}
func (s *server) cancelEpisodeTranscribe(w http.ResponseWriter, r *http.Request, u user) error {
	epID := r.PathValue("episode_id")
	if err := requirePodcastEpisodeEditor(r.Context(), s.db, u, epID); err != nil {
		return err
	}
	var jobID string
	err := s.db.QueryRow(r.Context(), `UPDATE compute_jobs SET status='cancelled',stage='cancelled',version=version+1,lease_expires_at=NULL,updated_at=now(),completed_at=now() WHERE episode_id=$1 AND status IN ('queued','running')
 AND ((batch_id IS NULL AND job_type='transcribe') OR EXISTS (
 SELECT FROM podcast_edit_access g JOIN podcast_episodes e USING(show_id) WHERE e.id=$1 AND g.user_id=$2 AND g.role='manager')) RETURNING id`, epID, u.ID).Scan(&jobID)
	if err == nil {
		s.publishTranscription(r.Context(), jobID, "")
	} else if err == pgx.ErrNoRows {
		if err := requirePodcastEpisodeRole(r.Context(), s.db, u, epID, true); err != nil {
			return err
		}
	} else {
		return err
	}
	return s.getEpisodeTranscript(w, r, u)
}

func nullIfEmpty(s string) *string {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	return &s
}

func (s *server) correctEpisodeTranscript(w http.ResponseWriter, r *http.Request, u user) error {
	var in struct {
		Version int    `json:"transcript_version"`
		Index   *int   `json:"index"`
		Text    string `json:"text"`
	}
	if err := readJSON(w, r, &in); err != nil {
		return err
	}
	in.Text = strings.TrimSpace(in.Text)
	if in.Index == nil || *in.Index < 0 || in.Text == "" || len([]rune(in.Text)) > 2000 {
		return failure(422, "invalid_request")
	}
	ctx, id := r.Context(), r.PathValue("episode_id")
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err = requirePodcastEpisodeEditor(ctx, tx, u, id); err != nil {
		return err
	}
	state, err := loadPodcastReview(ctx, tx, id)
	if err != nil {
		return err
	}
	if state.Version != in.Version {
		return failure(409, "podcast_transcript_conflict")
	}
	if *in.Index >= len(state.Segments) {
		return failure(422, "invalid_request")
	}
	state.Segments[*in.Index]["text"] = in.Text
	if _, err = tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET polished_segments_json=$2,
 review_scope=CASE WHEN review_scope='complete' THEN 'complete' ELSE 'partial' END,
 transcript_version=transcript_version+1,updated_at=now() WHERE episode_id=$1`, id, state.Segments); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	return s.getEpisodeTranscript(w, r, u)
}

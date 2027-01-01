package main

import (
	"context"
	"encoding/json"
	"log"
	"math"
	"net/http"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

type embedVector struct {
	ID        string    `json:"id"`
	Embedding []float32 `json:"embedding"`
}

type workerResult struct {
	Version          int     `json:"protocol_version"`
	Kind             string  `json:"job_type"`
	Model            *string `json:"transcription_model"`
	EmbeddingModel   string  `json:"embedding_model"`
	EmbeddingDim     int     `json:"embedding_dim"`
	TTSModel         string  `json:"tts_model"`
	AudioBase64      string  `json:"audio_base64"`
	Format           string  `json:"format"`
	DurationMS       int32   `json:"duration_ms"`
	TranslationModel string  `json:"translation_model"`
	Translation      string  `json:"translation"`
	Vectors          []struct {
		ID        string `json:"id"`
		Embedding []any  `json:"embedding"`
	} `json:"vectors"`
	Segments []object          `json:"segments"`
	Clusters map[string]object `json:"cluster_embeddings"`
	Seeds    []object          `json:"cue_seeds"`
	Lyrics   json.RawMessage   `json:"lyrics_result"`
	Metrics  object            `json:"metrics"`
}

func (body workerResult) embeddingVectors(items []embedItem) ([]embedVector, error) {
	if body.EmbeddingModel != embeddingModel || body.EmbeddingDim != embeddingDim {
		return nil, failure(422, "embedding_model_mismatch")
	}
	invalid := failure(422, "invalid_embedding")
	if len(items) == 0 || len(body.Vectors) != len(items) {
		return nil, invalid
	}
	vectors := make([]embedVector, len(items))
	for i, v := range body.Vectors {
		if v.ID != items[i].ID || len(v.Embedding) != embeddingDim {
			return nil, invalid
		}
		// Decoding directly into []float32 silently turns JSON null into zero.
		values := make([]float32, embeddingDim)
		var nonzero bool
		for j, raw := range v.Embedding {
			n, ok := raw.(float64)
			if !ok || math.Abs(n) > math.MaxFloat32 || math.IsNaN(n) {
				return nil, invalid
			}
			values[j] = float32(n)
			nonzero = nonzero || values[j] != 0
		}
		if !nonzero {
			return nil, invalid
		}
		vectors[i] = embedVector{ID: v.ID, Embedding: values}
	}
	return vectors, nil
}

func (body workerResult) cleanSegments(mode string, chapter bool) []object {
	cleaned := []object{}
	for _, row := range body.Segments {
		start, ok := row["start"].(float64)
		end, okEnd := row["end"].(float64)
		start = math.Round(max(0, start)*1000) / 1000
		end = math.Round(end*1000) / 1000
		text, _ := row["text"].(string)
		text = strings.TrimSpace(text)
		if !ok || !okEnd || text == "" || end <= start {
			continue
		}
		speaker, _ := row["speaker"].(string)
		speaker = strings.TrimSpace(speaker)
		if speaker == "" {
			speaker = "说话人"
		}
		if chapter && mode == "pingshu" {
			speaker = "说书人"
		}
		item := object{"start": start, "end": end, "text": text, "speaker": speaker}
		if !chapter {
			if cluster, ok := row["cluster_id"].(string); ok && cluster != "" {
				item["cluster_id"] = cluster
			}
			if chunk, ok := row["chunk"].(float64); ok && math.Trunc(chunk) == chunk {
				item["chunk"] = chunk
			}
			if confidence, ok := row["confidence"].(float64); ok {
				item["confidence"] = confidence
			}
		}
		cleaned = append(cleaned, item)
	}
	sort.SliceStable(cleaned, func(i, j int) bool {
		if cleaned[i]["start"] == cleaned[j]["start"] {
			return cleaned[i]["end"].(float64) < cleaned[j]["end"].(float64)
		}
		return cleaned[i]["start"].(float64) < cleaned[j]["start"].(float64)
	})
	return cleaned
}
func (body workerResult) saveEpisode(ctx context.Context, tx pgx.Tx, job workerJob, reply object, mode string) error {
	dim, _ := body.Metrics["embedding_dim"].(float64)
	entries := body.Seeds
	for _, entry := range body.Clusters {
		entries = append(entries, entry)
	}
	for _, entry := range entries {
		vector := voiceVector(entry)
		if vector == nil {
			return failure(422, "invalid_embedding")
		}
		if dim == 0 {
			dim = float64(len(vector))
		}
		if body.EmbeddingModel == "" || entry["embedding_model"] != nil && entry["embedding_model"] != body.EmbeddingModel || float64(len(vector)) != dim {
			return failure(422, "embedding_model_mismatch")
		}
	}
	reply["episode_id"] = job.Episode
	if job.Kind == "voiceprint_only" {
		if len(body.Clusters) == 0 {
			return failure(422, "empty_voiceprints")
		}
		tag, err := tx.Exec(ctx, `UPDATE podcast_episode_transcripts SET embedding_model=$2,embedding_dim=$3,cluster_embeddings_json=$4,cue_seeds_json=$5 WHERE episode_id=$1`, job.Episode, body.EmbeddingModel, int(dim), body.Clusters, body.Seeds)
		if err == nil && tag.RowsAffected() == 0 {
			return failure(409, "transcript_required")
		}
		return err
	}
	segments := body.cleanSegments(mode, false)
	if len(segments) == 0 {
		return failure(422, "empty_transcript")
	}
	speakerMap := body.localSpeakers(segments, mode)
	speakers := map[string]bool{}
	for _, seg := range segments {
		speakers[speakerMap[segmentCluster(seg)]] = true
	}
	_, err := tx.Exec(ctx, `INSERT INTO podcast_episode_transcripts
 (episode_id,job_id,status,transcription_model,embedding_model,embedding_dim,audio_source,audio_sha256,audio_duration_sec,segment_count,speaker_count,raw_segments_json,cluster_embeddings_json,cue_seeds_json,speaker_map_json,metrics_json)
 VALUES ($1,$2,'ready',$3,$4,nullif($5,0),$6,$7,$8,$9,$10,$11,$12,$13,$14,$15)
 ON CONFLICT(episode_id) DO UPDATE SET job_id=excluded.job_id,status='ready',transcript_version=podcast_episode_transcripts.transcript_version+1,
 review_scope='unreviewed',transcription_model=coalesce(excluded.transcription_model,podcast_episode_transcripts.transcription_model),
 embedding_model=excluded.embedding_model,embedding_dim=excluded.embedding_dim,audio_source=excluded.audio_source,audio_sha256=excluded.audio_sha256,
 audio_duration_sec=excluded.audio_duration_sec,segment_count=excluded.segment_count,speaker_count=excluded.speaker_count,
 raw_segments_json=excluded.raw_segments_json,polished_segments_json=NULL,cluster_embeddings_json=excluded.cluster_embeddings_json,
 cue_seeds_json=excluded.cue_seeds_json,speaker_map_json=excluded.speaker_map_json,metrics_json=excluded.metrics_json,updated_at=now()`,
		job.Episode, job.ID, body.Model, nullIfEmpty(body.EmbeddingModel), int(dim), body.Metrics["audio_source"], body.Metrics["audio_sha256"], body.Metrics["audio_duration_sec"], len(segments), len(speakers), segments, body.Clusters, body.Seeds, speakerMap, body.Metrics)
	if err != nil {
		return err
	}
	for _, q := range []string{"DELETE FROM podcast_episode_people WHERE episode_id=$1", "DELETE FROM podcast_speaker_rejections WHERE episode_id=$1"} {
		if _, err = tx.Exec(ctx, q, job.Episode); err != nil {
			return err
		}
	}
	count := len(speakers)
	if len(body.Clusters) > 0 {
		transcript, err := loadEpisodeVoices(ctx, tx, job.Episode, "", false, false)
		if err != nil {
			return err
		}
		changed := false
		for _, g := range transcript.Groups {
			if g.Reason != "confirm" || g.Candidates[0].Score < automaticVoiceThreshold {
				continue
			}
			person := g.Candidates[0]
			if err = transcript.assign(ctx, tx, g.Key, person.Name, person.ID, false, "", &person.Score); err != nil {
				return err
			}
			changed = true
		}
		if changed {
			count, err = transcript.save(ctx, tx, false)
			if err != nil {
				return err
			}
		}
	}
	reply["segment_count"], reply["speaker_count"] = len(segments), count
	return nil
}
func (s *server) transcriptionJobComplete(w http.ResponseWriter, r *http.Request, node workerIdentity) error {
	body := workerResult{Version: computeProtocolVersion, Kind: "transcribe", Clusters: map[string]object{}, Seeds: []object{}, Metrics: object{}}
	if err := decodeWorker(w, r, &body); err != nil {
		return err
	}
	if body.Version != computeProtocolVersion {
		return failure(426, "unsupported_worker_protocol_version")
	}
	if body.Clusters == nil || body.Seeds == nil || body.Metrics == nil {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	var stagedKey, stagedAudioPath string
	var stagedSize int64
	if body.Kind == "ebook_tts" {
		preJob, err := fetchWorkerJob(ctx, s.db, r.PathValue("job_id"), false)
		if err != nil {
			return err
		}
		key := r.Header.Get("Idempotency-Key")
		if preJob.Status == "completed" && preJob.Node == node.ID && key != "" && key == preJob.CompletedKey {
			writeJSON(w, 200, object{"ok": true, "idempotent": true})
			return nil
		}
		if !preJob.running(node.ID) {
			return failure(409, "job_cancelled_or_lease_lost")
		}
		if body.Kind != preJob.Kind {
			return failure(422, "job_type_mismatch")
		}
		opts, err := preJob.ebookParagraph(ctx, s.db, node.ID)
		if err != nil {
			s.failStaleEbookJob(ctx, preJob.ID, node.ID, err)
			return err
		}
		if body.TTSModel != opts.Model {
			return failure(422, "tts_model_mismatch")
		}
		audio, err := body.ebookAudio()
		if err != nil {
			return err
		}
		stagedKey = newID("")
		stagedSize = int64(len(audio))
		stagedAudioPath, err = s.stageEbookTTSAudio(stagedKey, body.Format, audio)
		if err != nil {
			return err
		}
		defer func() {
			if stagedAudioPath != "" {
				_ = s.media.Remove(stagedAudioPath)
			}
		}()
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	job, err := fetchWorkerJob(ctx, tx, r.PathValue("job_id"), true)
	if err != nil {
		return err
	}
	key := r.Header.Get("Idempotency-Key")
	if job.Status == "completed" && job.Node == node.ID && key != "" && key == job.CompletedKey {
		writeJSON(w, 200, object{"ok": true, "idempotent": true})
		return nil
	}
	if !job.running(node.ID) {
		return failure(409, "job_cancelled_or_lease_lost")
	}
	if body.Kind != job.Kind {
		return failure(422, "job_type_mismatch")
	}
	var output any
	reply := object{"ok": true}
	var snap chapterSnapshot
	if job.textStage() == "" {
		_, file, err := s.authorizeWorkerMedia(ctx, tx, &job, node.ID)
		if err != nil {
			return err
		}
		if file != nil {
			file.Close()
		}
		if err = json.Unmarshal(job.Options, &snap); err != nil {
			return err
		}
	}
	var oldAudioPath string
	switch {
	case job.Kind == "text_embed":
		items, err := s.embeddingItems(ctx, tx, job, node.ID)
		if err != nil {
			return err
		}
		vectors, err := body.embeddingVectors(items)
		if err != nil {
			return err
		}
		if items[0].Purpose == "query" {
			output = object{"embedding": vectors[0].Embedding}
		} else if err := s.saveEmbeddings(ctx, tx, job, vectors); err != nil {
			return err
		}
	case job.Kind == "ebook_tts" || job.Kind == "ebook_translate":
		oldAudioPath, err = s.saveEbookResult(ctx, tx, job, node.ID, body, stagedKey, stagedSize)
		if err != nil {
			_ = tx.Rollback(ctx)
			s.failStaleEbookJob(ctx, job.ID, node.ID, err)
			return err
		}
		body.Metrics = nil
	case job.Book != "":
		segments := body.cleanSegments(snap.Mode, true)
		if len(segments) == 0 || len(segments) != len(body.Segments) {
			return failure(422, "invalid_chapter_transcript")
		}
		for _, seg := range segments {
			if seg["end"].(float64) > float64(snap.End-snap.Start)/1000+0.25 {
				return failure(422, "invalid_chapter_transcript")
			}
		}
		output = object{"raw": segments}
		reply["book_id"], reply["chapter_index"], reply["segment_count"] = job.Book, job.Chapter, len(segments)
	case job.Track != "":
		var payload alignmentPayload
		if err = json.Unmarshal(job.Options, &payload); err != nil {
			return err
		}
		var result alignmentResult
		if json.Unmarshal(body.Lyrics, &result) != nil || !result.valid(payload.Snapshot) {
			return failure(422, "invalid_lyrics_result")
		}
		output = result
		reply["track_id"] = job.Track
	default:
		if err = body.saveEpisode(ctx, tx, job, reply, snap.Mode); err != nil {
			return err
		}
	}
	chunks, _ := body.Metrics["total_chunks"].(float64)
	elapsed, _ := body.Metrics["elapsed_sec"].(float64)
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET status='completed',stage='completed',lease_expires_at=NULL,complete_idempotency_key=$2,
 result_json=$3,metrics_json=$4,completed_at=now(),updated_at=now(),version=version+1,
 progress_chunk=greatest(1,coalesce(nullif($5::integer,0),total_chunks)),total_chunks=greatest(1,coalesce(nullif($5::integer,0),total_chunks)),elapsed_sec=coalesce(nullif($6::float8,0),elapsed_sec)
 WHERE id=$1`, job.ID, nullIfEmpty(key), output, body.Metrics, int(chunks), elapsed)
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	stagedAudioPath = ""
	if oldAudioPath != "" {
		_ = s.media.Remove(oldAudioPath)
	}
	if job.Kind == "ebook_tts" {
		if err := s.evictEbookTTSCache(ctx); err != nil {
			log.Printf("ebook tts cache eviction failed: %v", err)
		}
		s.ebookDone.notify()
	} else if job.Kind == "ebook_translate" {
		s.ebookDone.notify()
	}
	if job.Episode != "" {
		s.publishTranscription(ctx, job.ID, "")
	}
	writeJSON(w, 200, reply)
	return nil
}

func (s *server) transcriptionJobFail(w http.ResponseWriter, r *http.Request, node workerIdentity) error {
	var body struct {
		Code      string `json:"error_code"`
		Detail    string `json:"error"`
		Retryable bool   `json:"retryable"`
	}
	body.Code, body.Retryable = "worker_internal_error", true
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
	key := r.Header.Get("Idempotency-Key")
	if (job.Status == "failed" || job.Status == "queued") && job.Node == node.ID && key != "" && key == job.FailedKey {
		writeJSON(w, 200, object{"ok": true, "idempotent": true})
		return nil
	}
	if job.Status == "cancelled" {
		writeJSON(w, 200, object{"ok": true, "cancelled": true})
		return nil
	}
	if !job.running(node.ID) {
		return failure(409, "job_lease_lost")
	}
	status := "failed"
	retry := body.Retryable && job.Attempts < maxTranscriptionAttempts
	if job.textStage() != "" {
		// Errors may quote the input. Keep only known protocol codes.
		body.Detail = ""
		switch body.Code {
		case "invalid_text_embed_job", "invalid_ebook_tts_job", "invalid_ebook_translate_job", "unsupported_job_type":
			retry = false
		case "network_error", "upload_failed", "inference_oom", "lease_expired":
		default:
			body.Code = "worker_internal_error"
		}
		if job.Kind == "text_embed" {
			var opts embeddingRequest
			if err = json.Unmarshal(job.Options, &opts); err != nil {
				return err
			}
			// A search falls back to keyword matches before the first retry.
			retry = retry && opts.Purpose == "document"
		} else if _, err = job.ebookParagraph(ctx, tx, node.ID); err != nil {
			_ = tx.Rollback(ctx)
			s.failStaleEbookJob(ctx, job.ID, node.ID, err)
			return err
		}
		body.Retryable = retry
	} else {
		switch body.Code {
		case "download_failed", "audio_download_failed", "network_error", "download_timeout", "upload_failed":
		default:
			retry = false
		}
	}
	if retry {
		status = "queued"
	}
	_, err = tx.Exec(ctx, `UPDATE compute_jobs SET status=$2,stage=$2,lease_expires_at=NULL,prefetched=false,error_code=$3,error_detail=$4,retryable=$5,fail_idempotency_key=$6,
 retry_at=CASE WHEN $2='queued' THEN now()+interval '30 seconds'*attempt_count END,completed_at=CASE WHEN $2='failed' THEN now() END,version=version+1,updated_at=now() WHERE id=$1`,
		job.ID, status, body.Code, nullIfEmpty(body.Detail), body.Retryable, nullIfEmpty(key))
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if (job.Kind == "ebook_tts" || job.Kind == "ebook_translate") && status == "failed" {
		s.ebookDone.notify()
	}
	if job.Episode != "" {
		s.publishTranscription(ctx, job.ID, "")
	}
	writeJSON(w, 200, object{"ok": true, "status": status})
	return nil
}

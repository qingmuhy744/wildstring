package main

import (
	"context"
	"log"
)

// A notification is a hint to refetch. Only send committed job state to
// connected accounts which still have catalog access to the episode.
func (s *server) publishTranscription(ctx context.Context, jobID, batchID string) {
	hub := s.getCastHub()
	hub.mu.RLock()
	accounts := make([]string, 0, len(hub.subscribers))
	for id := range hub.subscribers {
		accounts = append(accounts, id)
	}
	hub.mu.RUnlock()
	if len(accounts) == 0 {
		return
	}
	var payload object
	var audience []string
	err := s.db.QueryRow(ctx, `WITH changed AS (
 SELECT j.id,j.episode_id,j.status,j.stage,j.progress_chunk,j.total_chunks,j.created_at,e.show_id
 FROM compute_jobs j JOIN podcast_episodes e ON e.id=j.episode_id
 WHERE j.id=$1 OR ($2<>'' AND j.batch_id=$2))
 SELECT CASE WHEN $2='' THEN (SELECT jsonb_build_object('job_id',id,'episode_id',episode_id,'status',status,'stage',stage,
 'progress_chunk',progress_chunk,'total_chunks',total_chunks) FROM changed)
 ELSE (SELECT jsonb_build_object('episode_ids',jsonb_agg(episode_id ORDER BY created_at),'status','queued') FROM changed) END,
 ARRAY(SELECT u.id FROM users u WHERE u.id=ANY($3) AND u.enabled AND (u.profile IN ('owner','librarian') OR
 EXISTS(SELECT 1 FROM podcast_catalog_access a JOIN changed c ON c.show_id=a.show_id WHERE a.user_id=u.id)))`, jobID, batchID, accounts).Scan(&payload, &audience)
	if err != nil {
		if ctx.Err() == nil {
			log.Printf("transcription event lookup failed: %v", err)
		}
		return
	}
	if payload == nil {
		return
	}
	for _, id := range audience {
		hub.publish(id, "podcast.transcription", payload)
	}
}

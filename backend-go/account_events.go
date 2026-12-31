package main

import (
	"context"
	"log"
	"maps"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"
)

// These writes can be nested (e.g. applying several drafts, or approving a
// submission). Collect affected inboxes and queues once per transaction. A
// rollback never reaches the hub and a reader can immediately refetch on commit.
type eventTx struct {
	pgx.Tx
	server           *server
	inboxes          map[string]bool
	musicJob         string
	downloadShow     string
	downloadEpisodes []string
}

func (s *server) beginEvents(ctx context.Context) (*eventTx, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	return &eventTx{Tx: tx, server: s, inboxes: make(map[string]bool)}, nil
}

func (tx *eventTx) Commit(ctx context.Context) error {
	if err := tx.Tx.Commit(ctx); err != nil {
		return err
	}
	if tx.musicJob != "" {
		tx.server.publishMusicJob(ctx, tx.musicJob)
	}
	if tx.downloadShow != "" || len(tx.downloadEpisodes) > 0 {
		tx.server.publishDownloads(ctx, tx.downloadShow, tx.downloadEpisodes)
	}
	for id := range tx.inboxes {
		tx.server.getCastHub().publish(id, "notification.created", object{})
	}
	return nil
}

func (h *castHub) subscribedAccounts() []string {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return slices.Collect(maps.Keys(h.subscribers))
}

// Check current grants against the committed rows, never the role when the
// stream opened. The resource IDs used by the lookup stay on the server.
func (s *server) publishScoped(ctx context.Context, name string, data object, access string, args ...any) {
	hub := s.getCastHub()
	accounts := hub.subscribedAccounts()
	if len(accounts) == 0 {
		return
	}
	var recipients []string
	err := s.db.QueryRow(ctx, `SELECT ARRAY(SELECT u.id FROM users u WHERE u.enabled AND u.id=ANY($1)
		AND EXISTS (`+access+`))`, append([]any{accounts}, args...)...).Scan(&recipients)
	if err != nil {
		if ctx.Err() == nil {
			log.Printf("%s event lookup failed: %v", name, err)
		}
		return
	}
	for _, id := range recipients {
		hub.publish(id, name, data)
	}
}

func (s *server) publishMusicJob(ctx context.Context, job string) {
	s.publishScoped(ctx, "job.updated", object{"kind": "music"}, `
		SELECT FROM music_jobs j JOIN libraries l ON l.id=j.library_id
		JOIN user_library_access a ON a.library_id=l.id
		WHERE j.id=$2 AND l.enabled AND a.user_id=u.id AND a.role='manager'`, job)
}

func (s *server) publishAgentJob(ctx context.Context, job string) {
	s.publishScoped(ctx, "job.updated", object{"kind": "agent"}, `
		SELECT FROM go_agent_tasks j JOIN libraries l ON l.id=j.library_id
		JOIN user_library_access a ON a.library_id=l.id AND a.user_id=j.user_id
		WHERE j.id=$2 AND l.enabled AND j.user_id=u.id AND a.role IN ('editor','manager')`, job)
}

func (s *server) publishDownloads(ctx context.Context, show string, episodes []string) {
	s.publishScoped(ctx, "podcast_download.updated", object{}, `
		SELECT FROM podcast_library_shows p
		WHERE (p.show_id=$2 OR p.show_id IN (SELECT show_id FROM podcast_episodes WHERE id=ANY($3)))
		AND (u.profile='owner' OR EXISTS (SELECT FROM podcast_library_members m
			WHERE m.library_id=p.library_id AND m.user_id=u.id AND m.role='manager'))`, show, episodes)
}

// Keep long scans and inspections visible without refetching once per track.
// Starts, stage changes and completions are published separately.
func jobProgress(publish func()) func() {
	last := time.Now()
	return func() {
		if time.Since(last) >= 2*time.Second {
			publish()
			last = time.Now()
		}
	}
}

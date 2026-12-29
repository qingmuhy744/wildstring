package main

import (
	"context"
	"net/http"
	"time"
)

type recommendationDiscard struct {
	header http.Header
	status int
}

func (w *recommendationDiscard) Header() http.Header            { return w.header }
func (w *recommendationDiscard) WriteHeader(status int)         { w.status = status }
func (w *recommendationDiscard) Write(data []byte) (int, error) { return len(data), nil }
func (s *server) runScheduledRecommendations(ctx context.Context) {
	ticker := time.NewTicker(time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			_ = s.stepScheduledRecommendations(ctx)
		}
	}
}
func (s *server) stepScheduledRecommendations(ctx context.Context) error {
	ctx = context.WithValue(ctx, agentBackgroundKey{}, true)
	now := time.Now().In(time.FixedZone("UTC+8", 8*3600))
	day := now.Format("2006-01-02")
	clock := now.Format("15:04")
	rows, err := s.db.Query(ctx, `SELECT p.user_id,p.scope FROM music_recommendation_preferences p JOIN users u ON u.id=p.user_id AND u.enabled WHERE coalesce((p.settings->>'daily_enabled')::boolean,false) AND p.settings->>'daily_time'<=$1 AND NOT EXISTS(SELECT 1 FROM music_recommendation_daily d WHERE d.user_id=p.user_id AND d.scope=p.scope AND d.day=$2::date)`, clock, day)
	if err != nil {
		return err
	}
	type target struct{ id, scope string }
	targets := []target{}
	for rows.Next() {
		var v target
		if err := rows.Scan(&v.id, &v.scope); err != nil {
			rows.Close()
			return err
		}
		targets = append(targets, v)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, item := range targets {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		var u user
		err = s.db.QueryRow(ctx, "SELECT "+userColumns+" FROM users u WHERE u.id=$1 AND u.enabled", item.id).Scan(u.fields()...)
		if err != nil {
			continue
		}
		settings, err := loadRecommendations(ctx, s.db, u, item.scope)
		if err != nil {
			continue
		}
		if settings.ConnectionID != "local" {
			if _, err := s.agentConnection(ctx, u, settings.ConnectionID); err != nil {
				continue
			}
		}
		jobCtx, cancel := context.WithTimeout(ctx, 60*time.Second)
		request, err := http.NewRequestWithContext(jobCtx, "GET", "http://localhost/api/v1/recommendations/daily", nil)
		if err == nil {
			request.Header.Set("X-Wildstring-Library", item.scope)
			_ = s.generateDaily(&recommendationDiscard{header: http.Header{}}, request, u, false, recommendationOptions{})
		}
		cancel()
	}
	return nil
}

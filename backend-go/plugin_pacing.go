package main

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
)

const pluginRateLimited = "source_plugin_rate_limited"

const pluginPacingSchema = `
CREATE TABLE IF NOT EXISTS go_plugin_pacing (
 plugin_id text PRIMARY KEY REFERENCES source_plugins ON DELETE CASCADE,
 next_at timestamptz NOT NULL DEFAULT 'epoch',
 last_at timestamptz NOT NULL DEFAULT 'epoch',
 cooldown_until timestamptz NOT NULL DEFAULT 'epoch');
`

type pluginRateOptions struct {
	batch       string
	interval    time.Duration
	interactive bool
}
type pluginRateKey struct{}

func pluginLookupContext(ctx context.Context, batch string, interval time.Duration, interactive bool) context.Context {
	return context.WithValue(ctx, pluginRateKey{}, pluginRateOptions{batch, interval, interactive})
}

func (s *server) reservePluginRequest(ctx context.Context, id string, options pluginRateOptions) (object, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx)
	if options.batch != "" {
		var status string
		err := tx.QueryRow(ctx, "SELECT status FROM go_lyric_batches WHERE id=$1", options.batch).Scan(&status)
		if errors.Is(err, pgx.ErrNoRows) || (err == nil && status != "running") {
			return object{"error": "lyric_scan_paused"}, nil
		}
		if err != nil {
			return nil, err
		}
	}
	if _, err = tx.Exec(ctx, "INSERT INTO go_plugin_pacing(plugin_id) VALUES($1) ON CONFLICT DO NOTHING", id); err != nil {
		return nil, err
	}
	var next, last, cooldown time.Time
	err = tx.QueryRow(ctx, "SELECT next_at,last_at,cooldown_until FROM go_plugin_pacing WHERE plugin_id=$1 FOR UPDATE", id).Scan(&next, &last, &cooldown)
	if err != nil {
		return nil, err
	}
	clock := time.Now()
	if cooldown.After(clock) {
		return object{"error": pluginRateLimited, "cooldown_until": float64(cooldown.UnixMilli()) / 1000}, nil
	}
	interactive := options.interactive && options.batch == ""
	minimum := time.Second
	if interactive {
		minimum = pluginWasmDefaultPace
	}
	interval := max(minimum, min(options.interval, 120*time.Second))
	due := last.Add(interval)
	if !interactive && next.After(due) {
		due = next
	}
	if due.After(clock) {
		wait := due.Sub(clock).Seconds()
		if !interactive {
			wait = min(1.0, wait)
		}
		return object{"wait": wait}, nil
	}
	if _, err = tx.Exec(ctx, "UPDATE go_plugin_pacing SET next_at=greatest(next_at,$2),last_at=$3 WHERE plugin_id=$1", id, clock.Add(interval), clock); err != nil {
		return nil, err
	}
	return object{"wait": 0.0}, tx.Commit(ctx)
}

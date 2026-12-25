package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"path/filepath"
	"time"

	"github.com/jackc/pgx/v5"
)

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

func (s *server) pluginPacingSocket(ctx context.Context, dir, id string, options pluginRateOptions) (string, func(), error) {
	path := filepath.Join(dir, "pacing")
	listener, err := net.Listen("unix", path)
	if err != nil {
		return "", nil, err
	}
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			_ = conn.SetDeadline(time.Now().Add(4 * time.Second))
			var request struct {
				Action string `json:"action"`
				Delay  int    `json:"delay"`
			}
			var result object
			if json.NewDecoder(io.LimitReader(conn, 1024)).Decode(&request) == nil {
				result, err = s.reservePluginRequest(ctx, id, options, request.Action, request.Delay)
				if err != nil {
					result = object{"error": "source_plugin_worker_failed"}
					s.diagnosticEmit(ctx, "WARNING", "source_plugin.pacing.failed", "outbound", object{"service": id}, err)
				}
			} else {
				result = object{"error": "source_plugin_worker_failed"}
			}
			_ = json.NewEncoder(conn).Encode(result)
			_ = conn.Close()
		}
	}()
	return path, func() { _ = listener.Close() }, nil
}

func (s *server) reservePluginRequest(ctx context.Context, id string, options pluginRateOptions, action string, delay int) (object, error) {
	clock := time.Now()
	if action == "cooldown" {
		until := clock.Add(time.Duration(max(1, min(delay, 86400))) * time.Second)
		err := s.db.QueryRow(ctx, `INSERT INTO go_plugin_pacing(plugin_id,cooldown_until) VALUES($1,$2)
		 ON CONFLICT(plugin_id) DO UPDATE SET cooldown_until=greatest(go_plugin_pacing.cooldown_until,excluded.cooldown_until)
		 RETURNING cooldown_until`, id, until).Scan(&until)
		return object{"cooldown_until": float64(until.UnixMilli()) / 1000}, err
	}
	if action != "permit" {
		return object{"error": "source_plugin_worker_failed"}, nil
	}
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
	clock = time.Now()
	if cooldown.After(clock) {
		return object{"error": "source_plugin_rate_limited", "cooldown_until": float64(cooldown.UnixMilli()) / 1000}, nil
	}
	minimum := time.Second
	if options.interactive && options.batch == "" {
		minimum = 800 * time.Millisecond
	}
	interval := max(minimum, min(options.interval, 120*time.Second))
	due := last.Add(interval)
	if minimum == time.Second && next.After(due) {
		due = next
	}
	if due.After(clock) {
		return object{"wait": min(0.25, due.Sub(clock).Seconds())}, nil
	}
	if _, err = tx.Exec(ctx, "UPDATE go_plugin_pacing SET next_at=greatest(next_at,$2),last_at=$3 WHERE plugin_id=$1", id, clock.Add(interval), clock); err != nil {
		return nil, err
	}
	return object{"wait": 0}, tx.Commit(ctx)
}

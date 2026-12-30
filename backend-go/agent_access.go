package main

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"
)

const agentAccessSchema = `
ALTER TABLE users
 ADD COLUMN IF NOT EXISTS ai_enabled boolean,
 ADD COLUMN IF NOT EXISTS ai_daily_limit integer CHECK(ai_daily_limit BETWEEN 1 AND 10000),
 ADD COLUMN IF NOT EXISTS ai_background_allowed boolean,
 ADD COLUMN IF NOT EXISTS ai_search_enabled boolean NOT NULL DEFAULT false;
CREATE TABLE IF NOT EXISTS go_agent_user_usage (
 user_id text NOT NULL REFERENCES users ON DELETE CASCADE, day date NOT NULL, calls integer NOT NULL,
 PRIMARY KEY(user_id,day));
CREATE OR REPLACE VIEW go_agent_access AS
 SELECT id, profile='owner' AS owner, enabled AS active, coalesce(ai_enabled,profile='owner') AS enabled,
 ai_daily_limit AS daily_limit, coalesce(ai_background_allowed,profile='owner') AS background_allowed,
 ai_search_enabled AS search_enabled FROM users;
`

// Only explicitly instance-scoped credentials were intended for server use.
// Keep conversations and runs, including their historical model identifiers.
const migrateAgentAccess = `
DROP TABLE IF EXISTS go_agent_endpoint_policy;
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_attribute WHERE attrelid='go_agent_connections'::regclass AND attname='scope' AND NOT attisdropped) THEN
   DELETE FROM go_agent_connections c WHERE scope<>'instance'
     OR NOT EXISTS(SELECT FROM users u WHERE u.id=c.user_id AND u.profile='owner');
   ALTER TABLE go_agent_connections DROP COLUMN scope, DROP COLUMN user_id;
 END IF;
 IF EXISTS (SELECT FROM pg_attribute WHERE attrelid='go_agent_search_settings'::regclass AND attname='user_id' AND NOT attisdropped) THEN
   DROP TABLE go_agent_search_settings,go_agent_search_usage;
   DELETE FROM go_agent_search_cache;
   DELETE FROM go_agent_search_sources;
 END IF;
END $$;` + agentSearchSettingsSchema

var agentUsageZone = agentLocation()

func agentLocation() *time.Location {
	zone, err := time.LoadLocation(environment("TZ", "Asia/Shanghai"))
	if err != nil || zone == time.Local {
		return time.FixedZone("Asia/Shanghai", 8*3600)
	}
	return zone
}

// Use the local date as a PostgreSQL DATE, independent of the database timezone.
// A reservation keeps this exact date even if it is refunded after midnight.
func agentUsageDay(at time.Time) time.Time {
	year, month, day := at.In(agentUsageZone).Date()
	return time.Date(year, month, day, 0, 0, 0, 0, time.UTC)
}

type agentAccess struct {
	Timezone          string `json:"timezone"`
	Enabled           bool   `json:"enabled"`
	DailyLimit        *int   `json:"daily_limit"`
	UsedToday         int    `json:"used_today"`
	Remaining         *int   `json:"remaining"`
	BackgroundAllowed bool   `json:"background_allowed"`
	SearchAvailable   bool   `json:"search_available"`
	SearchEnabled     bool   `json:"search_enabled"`
	externalSearch    bool
}

func (s *server) loadAgentAccess(ctx context.Context, id string) (agentAccess, error) {
	a := agentAccess{Timezone: agentUsageZone.String()}
	err := s.db.QueryRow(ctx, `SELECT a.enabled,a.daily_limit,coalesce(d.calls,0),a.background_allowed,a.search_enabled,
 a.enabled AND EXISTS(SELECT FROM go_agent_search_settings WHERE enabled AND secret_ref IS NOT NULL),
 a.enabled AND EXISTS(SELECT FROM go_agent_connections c WHERE c.enabled AND (c.shared OR a.owner) AND c.options->>'native_search'='true')
 FROM go_agent_access a LEFT JOIN go_agent_user_usage d ON d.user_id=a.id AND d.day=$2 WHERE a.id=$1`, id, agentUsageDay(time.Now())).Scan(
		&a.Enabled, &a.DailyLimit, &a.UsedToday, &a.BackgroundAllowed, &a.SearchEnabled, &a.externalSearch, &a.SearchAvailable)
	a.SearchAvailable = a.externalSearch || a.SearchAvailable
	if errors.Is(err, pgx.ErrNoRows) {
		return a, failure(404, "user_not_found")
	}
	if a.DailyLimit != nil {
		n := max(0, *a.DailyLimit-a.UsedToday)
		a.Remaining = &n
	}
	return a, err
}

func (s *server) agentAccess(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	id := r.PathValue("user")
	if id != "" {
		if err := userOwner(u); err != nil {
			return err
		}
		if r.Method == http.MethodPut {
			var body struct {
				Enabled           *bool `json:"enabled"`
				DailyLimit        *int  `json:"daily_limit"`
				BackgroundAllowed *bool `json:"background_allowed"`
			}
			if err := readJSON(w, r, &body); err != nil {
				return err
			}
			if body.Enabled == nil || body.BackgroundAllowed == nil || (body.DailyLimit != nil && (*body.DailyLimit < 1 || *body.DailyLimit > 10000)) {
				return failure(422, "agent_invalid_input")
			}
			if _, err := s.db.Exec(ctx, `UPDATE users SET ai_enabled=$2,ai_daily_limit=$3,ai_background_allowed=$4 WHERE id=$1`, id, body.Enabled, body.DailyLimit, body.BackgroundAllowed); err != nil {
				return err
			}
		}
	} else {
		id = u.ID
		if r.Method == http.MethodPut {
			var body struct {
				SearchEnabled *bool `json:"search_enabled"`
			}
			if err := readJSON(w, r, &body); err != nil {
				return err
			}
			if body.SearchEnabled == nil {
				return failure(422, "agent_invalid_input")
			}
			if *body.SearchEnabled {
				access, err := s.loadAgentAccess(ctx, id)
				if err != nil {
					return err
				}
				if !access.Enabled {
					return failure(403, "ai_access_denied")
				}
				if !access.SearchAvailable {
					return failure(409, "search_not_configured")
				}
			}
			if _, err := s.db.Exec(ctx, `UPDATE users SET ai_search_enabled=$2 WHERE id=$1`, id, body.SearchEnabled); err != nil {
				return err
			}
		}
	}
	a, err := s.loadAgentAccess(ctx, id)
	if err != nil {
		return err
	}
	writeJSON(w, 200, a)
	return nil
}

type agentBackgroundKey struct{}

// Reserve both counters in a short transaction. Never hold a database connection
// while a provider is running. The two counters share one calendar day.
func (s *server) reserveAgentCall(ctx context.Context, id string, c modelConnection) (time.Time, error) {
	day := agentUsageDay(time.Now())
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return day, err
	}
	defer tx.Rollback(ctx)
	var limit *int
	var background bool
	err = tx.QueryRow(ctx, `SELECT a.daily_limit,a.background_allowed AND c.background_allowed
 FROM go_agent_access a JOIN go_agent_connections c ON c.id=$2
 WHERE a.id=$1 AND a.active AND a.enabled AND (a.owner OR c.shared) AND c.enabled AND c.version=$3 FOR SHARE OF c`, id, c.ID, c.Version).Scan(&limit, &background)
	if errors.Is(err, pgx.ErrNoRows) {
		return day, failure(403, "ai_access_denied")
	}
	if err != nil {
		return day, err
	}
	if ctx.Value(agentBackgroundKey{}) != nil && !background {
		return day, failure(403, "ai_background_denied")
	}
	tag, err := tx.Exec(ctx, `INSERT INTO go_agent_user_usage(user_id,day,calls) VALUES($1,$2,1)
 ON CONFLICT(user_id,day) DO UPDATE SET calls=go_agent_user_usage.calls+1
 WHERE $3::int IS NULL OR go_agent_user_usage.calls<$3`, id, day, limit)
	if err != nil {
		return day, err
	}
	if tag.RowsAffected() == 0 {
		return day, failure(429, "ai_daily_limit_exhausted")
	}
	tag, err = tx.Exec(ctx, `INSERT INTO go_agent_connection_usage(connection_id,day,calls) VALUES($1,$2,1)
 ON CONFLICT(connection_id,day) DO UPDATE SET calls=go_agent_connection_usage.calls+1
 WHERE go_agent_connection_usage.calls<$3`, c.ID, day, c.DailyBudget)
	if err != nil {
		return day, err
	}
	if tag.RowsAffected() == 0 {
		return day, failure(429, "ai_daily_budget_exhausted")
	}
	return day, tx.Commit(ctx)
}

func (s *server) refundAgentUsage(ctx context.Context, cause error, query string, args ...any) error {
	// Provider timeouts can cancel the original request before the refund.
	cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	if _, err := s.db.Exec(cleanup, query, args...); err != nil {
		return errors.Join(cause, err)
	}
	return cause
}

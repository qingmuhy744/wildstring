package main

import (
	"context"
	"errors"
	"maps"
	"net/http"
	"slices"

	"github.com/jackc/pgx/v5"
)

type showPreference struct {
	Action        string `json:"action"`
	AutoLimit     *int   `json:"auto_limit"`
	Order         string `json:"order"`
	SkipCompleted *bool  `json:"skip_completed"`
	AutoContinue  *bool  `json:"auto_continue"`
}

type queuePreferences struct {
	DefaultAction string                    `json:"default_action"`
	AutoLimit     int                       `json:"auto_limit"`
	AutoContinue  bool                      `json:"auto_continue"`
	Shows         map[string]showPreference `json:"shows"`
}

type queuePreferencesView struct {
	queuePreferences
	Dropped []string `json:"dropped_podcast_ids,omitempty"`
}

func defaultQueuePreferences() queuePreferences {
	return queuePreferences{DefaultAction: "queue_last", AutoLimit: 3, AutoContinue: true, Shows: map[string]showPreference{}}
}

func (s *server) visibleQueuePreferences(ctx context.Context, u user, prefs queuePreferences) (queuePreferencesView, error) {
	view := queuePreferencesView{queuePreferences: prefs}
	if len(view.Shows) == 0 {
		view.Shows = map[string]showPreference{}
		return view, nil
	}
	err := s.db.QueryRow(ctx, `SELECT array_agg(id ORDER BY id) FROM unnest($1::text[]) ids(id)
		WHERE NOT EXISTS (SELECT 1 FROM podcast_shows p WHERE p.id=ids.id AND
			($2 OR EXISTS (SELECT 1 FROM podcast_catalog_access a WHERE a.show_id=p.id AND a.user_id=$3)))`,
		slices.Collect(maps.Keys(prefs.Shows)), managesPodcasts(u), u.ID).Scan(&view.Dropped)
	if err != nil {
		return view, err
	}
	for _, id := range view.Dropped {
		delete(view.Shows, id)
	}
	return view, nil
}

func (s *server) getQueuePreferences(w http.ResponseWriter, r *http.Request, u user) error {
	result := defaultQueuePreferences()
	err := s.db.QueryRow(r.Context(), "SELECT preferences FROM podcast_queue_prefs WHERE user_id=$1", u.ID).Scan(&result)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	view, err := s.visibleQueuePreferences(r.Context(), u, result)
	if err != nil {
		return err
	}
	writeJSON(w, 200, view)
	return nil
}

func queueActionValid(action string) bool {
	return action == "queue_last" || action == "queue_next" || action == "ignore"
}

func (s *server) saveQueuePreferences(w http.ResponseWriter, r *http.Request, u user) error {
	// Web may send back a previous response. Recompute its dropped IDs below.
	prefs := queuePreferencesView{queuePreferences: defaultQueuePreferences()}
	if err := readJSON(w, r, &prefs); err != nil {
		return err
	}
	if !queueActionValid(prefs.DefaultAction) || prefs.AutoLimit < 0 || prefs.AutoLimit > 100 || len(prefs.Shows) > 2000 {
		return failure(422, "invalid_podcast_queue_preferences")
	}
	three, yes := 3, true
	for id, show := range prefs.Shows {
		if show.Action == "" {
			show.Action = "queue_last"
		}
		if show.Order == "" {
			show.Order = "follow"
		}
		if show.AutoLimit == nil {
			show.AutoLimit = &three
		}
		if show.SkipCompleted == nil {
			show.SkipCompleted = &yes
		}
		if show.AutoContinue == nil {
			show.AutoContinue = &yes
		}
		if !queueActionValid(show.Action) || *show.AutoLimit < 0 || *show.AutoLimit > 100 {
			return failure(422, "invalid_podcast_queue_preferences")
		}
		switch show.Order {
		case "follow", "asc", "desc", "off":
		default:
			return failure(422, "invalid_podcast_queue_preferences")
		}
		prefs.Shows[id] = show
	}
	ctx := r.Context()
	view, err := s.visibleQueuePreferences(ctx, u, prefs.queuePreferences)
	if err != nil {
		return err
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO podcast_queue_prefs VALUES($1,$2)
		ON CONFLICT(user_id) DO UPDATE SET preferences=excluded.preferences`, u.ID, view.queuePreferences); err != nil {
		return err
	}
	writeJSON(w, 200, view)
	return nil
}

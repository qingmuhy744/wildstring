package main

import (
	"errors"
	"net/http"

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

func defaultQueuePreferences() queuePreferences {
	return queuePreferences{DefaultAction: "queue_last", AutoLimit: 3, AutoContinue: true, Shows: map[string]showPreference{}}
}

func (s *server) getQueuePreferences(w http.ResponseWriter, r *http.Request, u user) error {
	result := defaultQueuePreferences()
	err := s.db.QueryRow(r.Context(), "SELECT preferences FROM podcast_queue_prefs WHERE user_id=$1", u.ID).Scan(&result)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return err
	}
	writeJSON(w, 200, result)
	return nil
}

func queueActionValid(action string) bool {
	return action == "queue_last" || action == "queue_next" || action == "ignore"
}

func (s *server) saveQueuePreferences(w http.ResponseWriter, r *http.Request, u user) error {
	prefs := defaultQueuePreferences()
	if err := readJSON(w, r, &prefs); err != nil {
		return err
	}
	if !queueActionValid(prefs.DefaultAction) || prefs.AutoLimit < 0 || prefs.AutoLimit > 100 || len(prefs.Shows) > 2000 {
		return failure(422, "invalid_podcast_queue_preferences")
	}
	three, yes := 3, true
	ids := make([]string, 0, len(prefs.Shows))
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
		ids = append(ids, id)
	}
	ctx := r.Context()
	var dropped []string
	if err := s.db.QueryRow(ctx, `SELECT coalesce(array_agg(id ORDER BY id),'{}') FROM unnest($1::text[]) ids(id)
		WHERE NOT EXISTS (SELECT 1 FROM podcast_shows p WHERE p.id=ids.id)`, ids).Scan(&dropped); err != nil {
		return err
	}
	for _, id := range dropped {
		delete(prefs.Shows, id)
	}
	if prefs.Shows == nil {
		prefs.Shows = map[string]showPreference{}
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO podcast_queue_prefs VALUES($1,$2)
		ON CONFLICT(user_id) DO UPDATE SET preferences=excluded.preferences`, u.ID, prefs); err != nil {
		return err
	}
	if len(dropped) > 0 {
		writeJSON(w, 200, object{"default_action": prefs.DefaultAction, "auto_limit": prefs.AutoLimit,
			"auto_continue": prefs.AutoContinue, "shows": prefs.Shows, "dropped_podcast_ids": dropped})
	} else {
		writeJSON(w, 200, prefs)
	}
	return nil
}

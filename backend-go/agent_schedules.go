package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type agentScheduleInput struct {
	Name          string          `json:"name"`
	Enabled       bool            `json:"enabled"`
	IntervalHours int             `json:"interval_hours"`
	Timezone      string          `json:"timezone"`
	Parameters    agentInspection `json:"parameters"`
	Version       int             `json:"version"`
}

const agentScheduleJSON = `jsonb_build_object('id',id,'name',name,'enabled',enabled,'interval_hours',interval_hours,'timezone',timezone,'parameters',parameters,'next_run_at',next_run_at,'version',version,'created_at',created_at,'updated_at',updated_at)`

const editableSchedule = `EXISTS(SELECT FROM user_library_access g JOIN libraries l ON l.id=g.library_id
 WHERE g.user_id=go_agent_schedules.user_id AND g.library_id=go_agent_schedules.library_id AND l.enabled AND g.role IN ('editor','manager'))`

func (s *server) agentSchedules(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	var items []json.RawMessage
	var total int
	err = s.db.QueryRow(r.Context(), `WITH matched AS (SELECT * FROM go_agent_schedules WHERE user_id=$1 AND `+editableSchedule+`),listed AS (SELECT * FROM matched ORDER BY created_at DESC,id DESC LIMIT $2 OFFSET $3) SELECT (SELECT count(*) FROM matched),coalesce(jsonb_agg(`+agentScheduleJSON+` ORDER BY created_at DESC,id DESC),'[]'::jsonb) FROM listed`, u.ID, limit, offset).Scan(&total, &items)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page(items, total, limit, offset))
	return nil
}
func (s *server) agentSaveSchedule(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	id := r.PathValue("schedule")
	body := agentScheduleInput{IntervalHours: 24, Timezone: "Asia/Shanghai", Parameters: agentInspection{Scope: "recent", MaxTracks: 500}}
	var library string
	var oldVersion int
	if id != "" {
		var raw []byte
		err = tx.QueryRow(ctx, `SELECT name,enabled,interval_hours,timezone,parameters,version,library_id FROM go_agent_schedules WHERE id=$1 AND user_id=$2 AND `+editableSchedule+` FOR UPDATE`, id, u.ID).Scan(&body.Name, &body.Enabled, &body.IntervalHours, &body.Timezone, &raw, &oldVersion, &library)
		if errors.Is(err, pgx.ErrNoRows) {
			return failure(404, "agent_schedule_not_found")
		}
		if err != nil {
			return err
		}
		if err = json.Unmarshal(raw, &body.Parameters); err != nil {
			return err
		}
		body.Version = oldVersion
	} else {
		library, err = agentTaskLibrary(ctx, tx, u, selectedLibrary(r))
		if err != nil {
			return err
		}
	}
	var raw json.RawMessage
	if err = readJSON(w, r, &raw); err != nil {
		return err
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &fields) != nil || fields == nil {
		return failure(422, "invalid_request")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&body) != nil {
		return failure(422, "invalid_request")
	}
	if id != "" {
		if _, ok := fields["version"]; !ok || body.Version != oldVersion {
			return failure(409, "schedule_version_conflict")
		}
	} else {
		id, err = agentID()
		if err != nil {
			return err
		}
	}
	body.Name = strings.TrimSpace(body.Name)
	if body.Name == "" || utf8.RuneCountInString(body.Name) > 100 || body.IntervalHours < 1 || body.IntervalHours > 720 {
		return failure(422, "agent_invalid_input")
	}
	if _, err = time.LoadLocation(body.Timezone); err != nil {
		return failure(422, "agent_invalid_input")
	}
	if err = validateAgentInspection(&body.Parameters); err != nil {
		return err
	}
	if err = agentCheckTaskConnection(ctx, tx, u, body.Parameters, true); err != nil {
		return err
	}
	params, err := json.Marshal(body.Parameters)
	if err != nil {
		return err
	}
	var doc json.RawMessage
	if r.Method == "POST" {
		err = tx.QueryRow(ctx, `INSERT INTO go_agent_schedules(id,user_id,library_id,name,enabled,interval_hours,timezone,parameters,next_run_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,CASE WHEN $5 THEN now()+$6::integer*interval '1 hour' ELSE NULL END) RETURNING `+agentScheduleJSON, id, u.ID, library, body.Name, body.Enabled, body.IntervalHours, body.Timezone, params).Scan(&doc)
	} else {
		err = tx.QueryRow(ctx, `UPDATE go_agent_schedules SET name=$1,enabled=$2,interval_hours=$3,timezone=$4,parameters=$5,next_run_at=CASE WHEN $2 THEN now()+$3::integer*interval '1 hour' ELSE NULL END,version=version+1,updated_at=now() WHERE id=$6 AND user_id=$7 AND version=$8 RETURNING `+agentScheduleJSON, body.Name, body.Enabled, body.IntervalHours, body.Timezone, params, id, u.ID, body.Version).Scan(&doc)
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(409, "schedule_version_conflict")
	}
	if err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, doc)
	return nil
}
func (s *server) agentDeleteSchedule(w http.ResponseWriter, r *http.Request, u user) error {
	if err := agentTaskPermission(u); err != nil {
		return err
	}
	result, err := s.db.Exec(r.Context(), `DELETE FROM go_agent_schedules WHERE id=$1 AND user_id=$2 AND `+editableSchedule, r.PathValue("schedule"), u.ID)
	if err != nil {
		return err
	}
	if result.RowsAffected() == 0 {
		return failure(404, "agent_schedule_not_found")
	}
	writeJSON(w, 200, object{"ok": true})
	return nil
}
func (s *server) runAgentScheduler(ctx context.Context) {
	tick := time.NewTicker(15 * time.Second)
	defer tick.Stop()
	for {
		s.agentDueSchedules(ctx)
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}
func (s *server) agentDueSchedules(ctx context.Context) {
	for n := 0; n < 20; n++ {
		tx, err := s.beginEvents(ctx)
		if err != nil {
			return
		}
		var id, userID, library string
		var hours int
		var raw []byte
		err = tx.QueryRow(ctx, `SELECT id,user_id,library_id,interval_hours,parameters FROM go_agent_schedules WHERE enabled AND next_run_at<=now() ORDER BY next_run_at,id FOR UPDATE SKIP LOCKED LIMIT 1`).Scan(&id, &userID, &library, &hours, &raw)
		if errors.Is(err, pgx.ErrNoRows) {
			tx.Rollback(ctx)
			return
		}
		if err != nil {
			tx.Rollback(ctx)
			return
		}
		_, err = tx.Exec(ctx, `UPDATE go_agent_schedules SET next_run_at=now()+$2::integer*interval '1 hour',updated_at=now() WHERE id=$1`, id, hours)
		if err != nil {
			tx.Rollback(ctx)
			return
		}
		var active bool
		err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM go_agent_tasks WHERE schedule_id=$1 AND status IN ('queued','running','cancel_requested'))`, id).Scan(&active)
		if err != nil {
			tx.Rollback(ctx)
			return
		}
		taskID := ""
		if !active {
			var u user
			err = tx.QueryRow(ctx, "SELECT "+userColumns+` FROM users u WHERE u.id=$1 AND u.enabled`, userID).Scan(u.fields()...)
			var p agentInspection
			if err == nil {
				err = json.Unmarshal(raw, &p)
			}
			if err == nil {
				_, err = agentTaskLibrary(ctx, tx, u, library)
			}
			if err == nil {
				taskID, err = agentInsertTask(ctx, tx, u, library, p, &id)
			}
			if err != nil {
				if errors.Is(err, pgx.ErrNoRows) {
					err = nil
				} else if _, ok := err.(apiError); ok {
					notice, genErr := agentID()
					if genErr == nil {
						_, err = tx.Exec(ctx, `INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,severity) VALUES($1,$2,'inspection.failed','曲库巡检需要处理','计划任务未运行，请检查账号、曲库和模型授权。','warning')`, notice, userID)
						if err == nil {
							tx.inboxes[userID] = true
							err = agentQueueDeliveries(ctx, tx, userID, notice, "inspection.failed", "warning")
						}
					}
				}
			}
			if err != nil {
				tx.Rollback(ctx)
				return
			}
		}
		if err = tx.Commit(ctx); err != nil {
			return
		}
		if taskID != "" {
			s.publishAgentJob(ctx, taskID)
			s.spawn(func(ctx context.Context) { s.agentProcessTask(ctx, taskID) })
		}
	}
}

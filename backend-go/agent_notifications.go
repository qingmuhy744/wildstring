package main

import (
	"context"
	"encoding/json"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const agentMusicJobNotificationSchema = `
ALTER TABLE go_agent_notifications ADD COLUMN IF NOT EXISTS trace_id text;
ALTER TABLE go_agent_notifications ADD COLUMN IF NOT EXISTS counts jsonb;
`

const agentNotificationSchema = `
CREATE SEQUENCE IF NOT EXISTS go_agent_notification_changes;
CREATE TABLE IF NOT EXISTS go_agent_notifications (
 id text PRIMARY KEY, user_id text NOT NULL REFERENCES users ON DELETE CASCADE,
 event_type text NOT NULL, title text NOT NULL, summary text NOT NULL, severity text NOT NULL DEFAULT 'info',
 draft_id text, task_id text,
 created_at timestamptz NOT NULL DEFAULT now(), read_at timestamptz, version integer NOT NULL DEFAULT 1,
 changed_seq bigint NOT NULL DEFAULT nextval('go_agent_notification_changes'));
ALTER TABLE go_agent_notifications DROP CONSTRAINT IF EXISTS go_agent_notifications_draft_id_fkey;
CREATE INDEX IF NOT EXISTS go_agent_notifications_user ON go_agent_notifications(user_id,changed_seq);
CREATE TABLE IF NOT EXISTS go_agent_notification_preferences (
 user_id text PRIMARY KEY REFERENCES users ON DELETE CASCADE, settings jsonb NOT NULL);
` + agentMusicJobNotificationSchema

func (s *server) registerAgentNotifications(mux *http.ServeMux) {
	mux.HandleFunc("GET /api/v1/agent/notifications", s.protected(s.agentNotifications))
	mux.HandleFunc("POST /api/v1/agent/notifications/read", s.protected(s.agentNotificationsRead))
	mux.HandleFunc("POST /api/v1/agent/notifications/read-all", s.protected(s.agentNotificationsReadAll))
	mux.HandleFunc("GET /api/v1/agent/notification-preferences", s.protected(s.agentNotificationPreferences))
	mux.HandleFunc("PUT /api/v1/agent/notification-preferences", s.protected(s.agentSaveNotificationPreferences))
}
func agentNotify(ctx context.Context, tx *eventTx, userID, event, title, summary string, draftID *string, read bool) error {
	id, err := agentID()
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,draft_id,read_at) VALUES($1,$2,$3,$4,$5,$6,CASE WHEN $7 THEN now() ELSE NULL END)`, id, userID, event, title, summary, draftID, read)
	if err != nil {
		return err
	}
	tx.inboxes[userID] = true
	if !read {
		return agentQueueDeliveries(ctx, tx, userID, id, event, "info")
	}
	return nil
}
func notifyMusicJob(ctx context.Context, tx *eventTx, jobID, kind, status string) error {
	const event = "library.task.completed"
	severity, completed := "info", 1
	summary := "任务已完成，请到曲库管理查看逐项结果。"
	if status != "completed" {
		severity, completed = "warning", 0
		summary = "任务已结束，存在需要处理的项目，请到曲库管理查看结果。"
	}
	title := "扫描任务结束"
	if kind == "import" {
		title = "导入任务结束"
	} else if kind == "reorganize" {
		title = "文件重排任务结束"
	} else if kind == "tag_writeback" {
		title = "音频标签写回任务结束"
	}
	rows, err := tx.Query(ctx, `INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,severity,trace_id,counts)
        SELECT replace(gen_random_uuid()::text,'-',''),id,$1,$2,$3,$4,$5,jsonb_build_object('total',1,'completed',$6::int)
        FROM users u WHERE enabled AND password_hash<>'' AND EXISTS (
            SELECT FROM music_jobs j JOIN user_library_access g ON g.library_id=j.library_id
            WHERE j.id=$7 AND g.user_id=u.id AND g.role='manager') RETURNING user_id,id`,
		event, title, summary, severity, strings.ReplaceAll(jobID, "-", ""), completed, jobID)
	if err != nil {
		return err
	}
	return queueNotificationRecipients(ctx, tx, rows, event, severity)
}

const pluginAuthExpiredEvent = "plugin.auth.expired"

func (s *server) expirePluginAuth(ctx context.Context, p pluginConfig) error {
	tx, err := s.beginEvents(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// A successful lookup can clear the status, but not the alert for this version.
	_, err = tx.Exec(ctx, `UPDATE source_plugins SET auth_status='expired',auth_failed_at=coalesce(auth_failed_at,now())
		WHERE id=$1 AND version=$2 AND auth_status<>'expired'`, p.Manifest.ID, p.Version)
	if err != nil {
		return err
	}
	const severity = "warning"
	rows, err := tx.Query(ctx, `WITH claimed AS (
		UPDATE source_plugins SET auth_alerted_version=version
		WHERE id=$1 AND version=$2 AND auth_alerted_version<version RETURNING manifest->>'name' AS name)
		INSERT INTO go_agent_notifications(id,user_id,event_type,title,summary,severity)
		SELECT replace(gen_random_uuid()::text,'-',''),u.id,$3,claimed.name||' 登录已过期','请前往管理中心重新扫码或更新凭据。',$4
		FROM users u CROSS JOIN claimed WHERE u.enabled AND u.profile='owner' RETURNING user_id,id`,
		p.Manifest.ID, p.Version, pluginAuthExpiredEvent, severity)
	if err != nil {
		return err
	}
	if err = queueNotificationRecipients(ctx, tx, rows, pluginAuthExpiredEvent, severity); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func queueNotificationRecipients(ctx context.Context, tx *eventTx, rows pgx.Rows, event, severity string) error {
	type recipient struct{ UserID, EventID string }
	recipients, err := pgx.CollectRows(rows, pgx.RowToStructByPos[recipient])
	if err != nil {
		return err
	}
	for _, r := range recipients {
		tx.inboxes[r.UserID] = true
		if err := agentQueueDeliveries(ctx, tx, r.UserID, r.EventID, event, severity); err != nil {
			return err
		}
	}
	return nil
}

func agentSettleDraftNotification(ctx context.Context, tx *eventTx, userID, draftID string) error {
	updated, err := tx.Exec(ctx, `UPDATE go_agent_notifications SET read_at=coalesce(read_at,now()),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND draft_id=$2 AND event_type='draft.pending'`, userID, draftID)
	if updated.RowsAffected() > 0 {
		tx.inboxes[userID] = true
	}
	return err
}
func (s *server) agentNotifications(w http.ResponseWriter, r *http.Request, u user) error {
	limit, offset, err := pageValues(r, 100)
	if err != nil {
		return err
	}
	cursor := r.URL.Query().Get("cursor")
	var since int64
	if cursor != "" {
		since, err = strconv.ParseInt(cursor, 10, 64)
		if err != nil || since < 0 {
			return failure(422, "invalid_notification_cursor")
		}
	}
	clause, err := s.revisionClause(r, u)
	if err != nil {
		return err
	}
	clause += " AND (c.id IS NULL OR EXISTS (" + coverDraftRole + "))"
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var unread, total int
	var high int64
	err = tx.QueryRow(ctx, `SELECT count(*) FILTER(WHERE read_at IS NULL),coalesce(max(changed_seq),0),count(*) FILTER(WHERE $2::boolean=false OR changed_seq>$3) FROM go_agent_notifications n LEFT JOIN go_agent_drafts d ON d.id=n.draft_id AND d.user_id=n.user_id LEFT JOIN go_agent_cover_drafts c ON c.id=n.draft_id AND c.user_id=n.user_id WHERE n.user_id=$1 AND `+clause, u.ID, cursor != "", since).Scan(&unread, &high, &total)
	if err != nil {
		return err
	}
	order := `n.created_at DESC,n.id DESC`
	if cursor != "" {
		order = `n.changed_seq ASC,n.id ASC`
	}
	rows, err := tx.Query(ctx, `SELECT jsonb_build_object('id',n.id,'event_id',n.id,'event_type',n.event_type,'title',n.title,'summary',n.summary,'severity',n.severity,'task_id',n.task_id,'draft_id',n.draft_id,'draft_status',coalesce(d.status,c.status,b.status),'draft_kind',coalesce(d.kind,CASE WHEN c.id IS NOT NULL THEN 'cover' END,b.kind),'draft_version',coalesce(d.version,c.version,b.version),
 'draft_revertible',CASE
   WHEN d.id IS NOT NULL THEN `+genericDraftRevertible+`
   WHEN c.id IS NOT NULL THEN c.status='applied' AND c.revert_values IS NOT NULL
   WHEN b.id IS NOT NULL THEN b.status='applied' AND b.revert_values IS NOT NULL
   ELSE false END,
 'trace_id',coalesce(n.trace_id,n.draft_id,n.task_id,n.id),'created_at',n.created_at,'read_at',n.read_at,'version',n.version,'detail_route',CASE WHEN n.event_type LIKE 'sharing.%' THEN 'sharing/'||n.trace_id WHEN n.draft_id IS NOT NULL THEN 'drafts/'||n.draft_id WHEN n.task_id IS NOT NULL THEN 'tasks/'||n.task_id ELSE 'notifications' END,'counts',coalesce(n.counts,jsonb_build_object('completed',0,'total',0)),'actions',CASE WHEN n.event_type LIKE 'sharing.%' THEN jsonb_build_array(jsonb_build_object('id',n.trace_id,'target','sharing','label','查看投稿','params',jsonb_build_object('submission_id',n.trace_id,'intent',CASE WHEN n.event_type='sharing.review' THEN 'review' ELSE 'mine' END))) ELSE '[]'::jsonb END),n.changed_seq FROM go_agent_notifications n LEFT JOIN go_agent_drafts d ON d.id=n.draft_id AND d.user_id=n.user_id LEFT JOIN go_agent_cover_drafts c ON c.id=n.draft_id AND c.user_id=n.user_id LEFT JOIN go_agent_book_drafts b ON b.id=n.draft_id AND b.user_id=n.user_id WHERE n.user_id=$1 AND `+clause+` AND ($2::boolean=false OR n.changed_seq>$3) ORDER BY `+order+` LIMIT $4 OFFSET $5`, u.ID, cursor != "", since, limit, offset)
	if err != nil {
		return err
	}
	items := []json.RawMessage{}
	next := since
	for rows.Next() {
		var item json.RawMessage
		var change int64
		if err = rows.Scan(&item, &change); err != nil {
			rows.Close()
			return err
		}
		items = append(items, item)
		if change > next {
			next = change
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	if cursor == "" {
		next = high
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"items": items, "total": total, "limit": limit, "offset": offset, "unread_count": unread, "high_watermark": high, "next_cursor": strconv.FormatInt(next, 10)})
	return nil
}
func (s *server) agentNotificationsRead(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		IDs []string `json:"ids"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if len(body.IDs) > 500 {
		return failure(422, "agent_invalid_input")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_notifications SET read_at=now(),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND read_at IS NULL AND id=ANY($2::text[])`, u.ID, body.IDs)
	if err != nil {
		return err
	}
	if result.RowsAffected() > 0 {
		s.getCastHub().publish(u.ID, "notification.created", object{})
	}
	writeJSON(w, 200, object{"updated": result.RowsAffected()})
	return nil
}
func (s *server) agentNotificationsReadAll(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		HighWatermark int64 `json:"high_watermark"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.HighWatermark < 0 {
		return failure(422, "agent_invalid_input")
	}
	result, err := s.db.Exec(r.Context(), `UPDATE go_agent_notifications SET read_at=now(),version=version+1,changed_seq=nextval('go_agent_notification_changes') WHERE user_id=$1 AND read_at IS NULL AND changed_seq<=$2`, u.ID, body.HighWatermark)
	if err != nil {
		return err
	}
	if result.RowsAffected() > 0 {
		s.getCastHub().publish(u.ID, "notification.created", object{})
	}
	writeJSON(w, 200, object{"updated": result.RowsAffected()})
	return nil
}

type agentNotificationSettings struct {
	Enabled     bool     `json:"telegram_enabled"`
	EventTypes  []string `json:"event_types"`
	MinSeverity string   `json:"min_severity"`
	QuietStart  *string  `json:"quiet_start"`
	QuietEnd    *string  `json:"quiet_end"`
	Timezone    string   `json:"timezone"`
}

func (settings agentNotificationSettings) doc() any {
	return struct {
		agentNotificationSettings
		OutboundEnabled bool `json:"outbound_enabled"`
	}{settings, settings.Enabled}
}

func defaultNotificationSettings() agentNotificationSettings {
	return agentNotificationSettings{EventTypes: []string{}, MinSeverity: "info", Timezone: "Asia/Shanghai"}
}

func (s *server) agentNotificationPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	settings := defaultNotificationSettings()
	var data []byte
	err := s.db.QueryRow(r.Context(), `SELECT settings FROM go_agent_notification_preferences WHERE user_id=$1`, u.ID).Scan(&data)
	if err == nil {
		if err = json.Unmarshal(data, &settings); err != nil {
			return err
		}
	} else if err != pgx.ErrNoRows {
		return err
	}
	writeJSON(w, 200, settings.doc())
	return nil
}

var agentClockTime = regexp.MustCompile(`^([01][0-9]|2[0-3]):[0-5][0-9]$`)

func (s *server) agentSaveNotificationPreferences(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		agentNotificationSettings
		TelegramEnabled *bool `json:"telegram_enabled"`
		OutboundEnabled *bool `json:"outbound_enabled"`
	}
	body.agentNotificationSettings = defaultNotificationSettings()
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.EventTypes == nil {
		body.EventTypes = []string{}
	}
	if len(body.EventTypes) > 30 || (body.MinSeverity != "info" && body.MinSeverity != "warning" && body.MinSeverity != "error") || (body.QuietStart != nil && !agentClockTime.MatchString(*body.QuietStart)) || (body.QuietEnd != nil && !agentClockTime.MatchString(*body.QuietEnd)) {
		return failure(422, "agent_invalid_input")
	}
	if _, err := time.LoadLocation(body.Timezone); err != nil {
		return failure(422, "agent_invalid_input")
	}
	// The existing Web form echoes the full GET result but only edits telegram_enabled.
	if body.TelegramEnabled != nil && (body.OutboundEnabled == nil || r.Header.Get("X-Wildstring-Client") == "web") {
		body.Enabled = *body.TelegramEnabled
	} else if body.OutboundEnabled != nil {
		body.Enabled = *body.OutboundEnabled
	}
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_notification_preferences(user_id,settings) VALUES($1,$2) ON CONFLICT(user_id) DO UPDATE SET settings=excluded.settings`, u.ID, body.agentNotificationSettings)
	if err != nil {
		return err
	}
	if !body.Enabled {
		if _, err = tx.Exec(ctx, `UPDATE go_agent_deliveries SET status='cancelled',error_code='subscription_disabled',updated_at=now() WHERE target_id IN (SELECT id FROM go_agent_telegram_targets WHERE user_id=$1) AND status IN ('queued','retry_wait')`, u.ID); err != nil {
			return err
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, body.doc())
	return nil
}

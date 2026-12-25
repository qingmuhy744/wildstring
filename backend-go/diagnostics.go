package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const diagnosticSchema = `
CREATE TABLE IF NOT EXISTS go_diagnostic_settings (
 id boolean PRIMARY KEY CHECK(id), level text NOT NULL DEFAULT 'INFO', capture_stack boolean NOT NULL DEFAULT true);
INSERT INTO go_diagnostic_settings(id) VALUES(true) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS go_diagnostic_events (
 id bigserial PRIMARY KEY, recorded_at timestamptz NOT NULL DEFAULT now(),
 level text NOT NULL, event text NOT NULL, trace_id text NOT NULL, task_id text NOT NULL DEFAULT '', details jsonb NOT NULL);
CREATE INDEX IF NOT EXISTS go_diagnostic_trace ON go_diagnostic_events(trace_id,id DESC);
CREATE INDEX IF NOT EXISTS go_diagnostic_time ON go_diagnostic_events(recorded_at);
`

type diagnosticScope struct{ trace, task string }
type diagnosticContextKey struct{}
type diagnosticState struct {
	sync.RWMutex
	Level   string
	Stack   bool
	Until   time.Time
	Module  string
	Events  chan diagnosticEvent
	dropped atomic.Int64
}
type diagnosticEvent struct {
	event, level string
	scope        diagnosticScope
	data         object
}

var diagnosticLevels = map[string]int{"DEBUG": 0, "INFO": 1, "WARNING": 2, "ERROR": 3, "CRITICAL": 4}

const diagnosticMaxEvents = 10000

func (s *server) startDiagnostics(ctx, setup context.Context) error {
	d := &diagnosticState{Module: "outbound", Events: make(chan diagnosticEvent, 512)}
	if err := s.db.QueryRow(setup, "SELECT level,capture_stack FROM go_diagnostic_settings WHERE id").Scan(&d.Level, &d.Stack); err != nil {
		return err
	}
	s.diagnostics = d
	go func() {
		timer := time.NewTicker(15 * time.Minute)
		defer timer.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case event := <-d.Events:
				_, _ = s.db.Exec(ctx, "INSERT INTO go_diagnostic_events(level,event,trace_id,task_id,details) VALUES($1,$2,$3,$4,$5)",
					event.level, event.event, event.scope.trace, event.scope.task, event.data)
			case <-timer.C:
				_, _ = s.db.Exec(ctx, `DELETE FROM go_diagnostic_events WHERE recorded_at<now()-interval '7 days'
				 OR id < coalesce((SELECT id FROM go_diagnostic_events ORDER BY id DESC OFFSET $1 LIMIT 1),0)`, diagnosticMaxEvents-1)
			}
		}
	}()
	return nil
}

func diagnosticTrace(ctx context.Context, task string) context.Context {
	trace, _ := agentID()
	return context.WithValue(ctx, diagnosticContextKey{}, diagnosticScope{trace: trace, task: task})
}

func (s *server) diagnosticEmit(ctx context.Context, level, event, module string, data object, cause error) {
	d := s.diagnostics
	if d == nil {
		return
	}
	d.RLock()
	enabled := diagnosticLevels[level] >= diagnosticLevels[d.Level] ||
		(level == "DEBUG" && time.Now().Before(d.Until) && (d.Module == "all" || d.Module == module))
	stack := d.Stack
	d.RUnlock()
	if !enabled {
		return
	}
	scope, _ := ctx.Value(diagnosticContextKey{}).(diagnosticScope)
	if scope.trace == "" {
		scope.trace, _ = agentID()
	}
	if cause != nil {
		data["exception_type"] = fmt.Sprintf("%T", cause)
		if stack {
			data["stack"] = diagnosticStack(cause)
		}
	}
	// Only structured values supplied by the caller are persisted. In particular,
	// trace events omit request URLs, query strings, bodies and raw errors.
	select {
	case d.Events <- diagnosticEvent{event: event, level: level, scope: scope, data: data}:
	default:
		d.dropped.Add(1)
	}
	if diagnosticLevels[level] >= diagnosticLevels["WARNING"] && event != "request.completed" {
		log.Printf("%s %s trace=%s", level, event, scope.trace)
	}
}

func diagnosticStack(cause error) object {
	var pcs [33]uintptr
	n := runtime.Callers(4, pcs[:])
	frames := runtime.CallersFrames(pcs[:min(n, 32)])
	location := make([]object, 0, n)
	for {
		frame, more := frames.Next()
		if frame.Function != "" {
			name := frame.Function[strings.LastIndex(frame.Function, "/")+1:]
			module, function, _ := strings.Cut(name, ".")
			location = append(location, object{"module": module, "function": function, "line": frame.Line})
		}
		if !more {
			break
		}
	}
	result := make([]object, 0, 5)
	for i := 0; cause != nil && i < 5; i++ {
		relation := "cause"
		if i == 0 {
			relation = "raised"
		}
		result = append(result, object{"type": fmt.Sprintf("%T", cause), "relation": relation, "frames": location, "frames_truncated": n == len(pcs)})
		cause = errors.Unwrap(cause)
	}
	return object{"exceptions": result, "chain_truncated": cause != nil}
}

type diagnosticWriter struct {
	http.ResponseWriter
	status int
}

func (w *diagnosticWriter) WriteHeader(status int) {
	if w.status != 0 {
		return
	}
	if status >= 200 {
		w.status = status
	}
	w.ResponseWriter.WriteHeader(status)
}
func (w *diagnosticWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	return w.ResponseWriter.Write(b)
}
func (w *diagnosticWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }
func (w *diagnosticWriter) Flush() {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	_ = http.NewResponseController(w.ResponseWriter).Flush()
}

func (s *server) diagnosticHandler(next http.Handler) http.Handler {
	if s.diagnostics == nil {
		return next
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasPrefix(r.URL.Path, "/api/") && !strings.HasPrefix(r.URL.Path, "/health") && r.URL.Path != "/mcp" {
			next.ServeHTTP(w, r)
			return
		}
		start := time.Now()
		ctx := diagnosticTrace(r.Context(), "")
		scope, _ := ctx.Value(diagnosticContextKey{}).(diagnosticScope)
		w.Header().Set("X-Trace-Id", scope.trace)
		w.Header().Set("X-Wildstring-Trace-Id", scope.trace)
		writer := &diagnosticWriter{ResponseWriter: w}
		defer func() {
			if recovered := recover(); recovered != nil {
				s.diagnosticEmit(ctx, "ERROR", "request.failed", "", object{}, errors.New("request panic"))
				if writer.status == 0 {
					writeError(writer, failure(500, "internal_error"))
				} else {
					panic(http.ErrAbortHandler)
				}
			}
			status := writer.status
			if status == 0 {
				status = 200
			}
			level := "INFO"
			switch {
			case status >= 500:
				level = "ERROR"
			case status >= 400:
				level = "WARNING"
			case strings.HasPrefix(r.URL.Path, "/health") || strings.Contains(r.URL.Path, "/stream"):
				level = "DEBUG"
			}
			s.diagnosticEmit(ctx, level, "request.completed", "", object{"method": r.Method, "http_status": status, "elapsed_ms": time.Since(start).Milliseconds()}, nil)
		}()
		next.ServeHTTP(writer, r.WithContext(ctx))
	})
}

func (s *server) registerDiagnostics(mux *http.ServeMux) {
	for pattern, handler := range map[string]actorHandler{
		"GET /api/v1/manage/diagnostics/status":         s.diagnosticStatus,
		"GET /api/v1/manage/diagnostics/events":         s.diagnosticEvents,
		"GET /api/v1/manage/diagnostics/traces/{trace}": s.diagnosticEvents,
		"GET /api/v1/manage/diagnostics/bundle":         s.diagnosticBundle,
		"PUT /api/v1/manage/diagnostics/settings":       s.diagnosticSave,
		"POST /api/v1/manage/diagnostics/debug":         s.diagnosticDebug,
	} {
		mux.HandleFunc(pattern, s.protected(func(w http.ResponseWriter, r *http.Request, u user) error {
			if err := userOwner(u); err != nil {
				return err
			}
			if s.diagnostics == nil {
				return failure(503, "diagnostic_settings_unavailable")
			}
			return handler(w, r, u)
		}))
	}
}

func (d *diagnosticState) status() object {
	d.RLock()
	defer d.RUnlock()
	var until any
	if time.Now().Before(d.Until) {
		until = d.Until.Unix()
	}
	return object{"level": d.Level, "capture_stack": d.Stack, "debug_until": until, "debug_module": d.Module,
		"retention_days": 7, "max_bytes": 32 << 20, "degraded": false, "dropped_events": d.dropped.Load()}
}
func (s *server) diagnosticStatus(w http.ResponseWriter, r *http.Request, u user) error {
	var version int
	if err := s.db.QueryRow(r.Context(), "SELECT current_setting('server_version_num')::integer").Scan(&version); err != nil {
		return err
	}
	writeJSON(w, 200, object{"version": environment("WILDSTRING_APP_VERSION", "go-preview"), "build": buildInfo(), "schema_version": version,
		"logging": s.diagnostics.status(), "external_services": []string{"musicbrainz", "lastfm", "caa", "acoustid"}, "agent_available": true})
	return nil
}

func (s *server) diagnosticSave(w http.ResponseWriter, r *http.Request, u user) error {
	body := struct {
		Level string `json:"level"`
		Stack bool   `json:"capture_stack"`
	}{Level: "INFO", Stack: true}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Level != "INFO" && body.Level != "WARNING" && body.Level != "ERROR" {
		return failure(422, "invalid_diagnostic_settings")
	}
	d := s.diagnostics
	d.Lock()
	_, err := s.db.Exec(r.Context(), "UPDATE go_diagnostic_settings SET level=$1,capture_stack=$2 WHERE id", body.Level, body.Stack)
	if err == nil {
		d.Level, d.Stack = body.Level, body.Stack
	}
	d.Unlock()
	if err != nil {
		return failure(503, "diagnostic_settings_unavailable")
	}
	writeJSON(w, 200, d.status())
	return nil
}

func (s *server) diagnosticDebug(w http.ResponseWriter, r *http.Request, u user) error {
	var body struct {
		Minutes *int   `json:"minutes"`
		Module  string `json:"module"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Minutes == nil || *body.Minutes < 0 || *body.Minutes > 15 || (body.Module != "all" && body.Module != "agent" && body.Module != "outbound") {
		return failure(422, "invalid_debug_settings")
	}
	d := s.diagnostics
	d.Lock()
	d.Module, d.Until = body.Module, time.Now().Add(time.Duration(*body.Minutes)*time.Minute)
	d.Unlock()
	writeJSON(w, 200, object{"debug_until": d.status()["debug_until"], "module": body.Module})
	return nil
}

func (s *server) diagnosticPage(r *http.Request, limit int) (object, error) {
	q := r.URL.Query()
	var cursor int64
	if q.Get("cursor") != "" {
		var err error
		cursor, err = strconv.ParseInt(q.Get("cursor"), 10, 64)
		if err != nil || cursor <= 0 {
			return nil, failure(422, "invalid_cursor")
		}
	}
	trace := r.PathValue("trace")
	if trace == "" {
		trace = q.Get("trace_id")
	}
	rows, err := s.db.Query(r.Context(), `SELECT id,recorded_at,event,level,trace_id,task_id,details FROM go_diagnostic_events
	 WHERE ($1::bigint=0 OR id<$1) AND ($2='' OR trace_id=$2) AND ($3='' OR level=$3) AND ($4='' OR event=$4)
	 AND ($5='' OR task_id=$5) AND recorded_at>now()-interval '7 days' ORDER BY id DESC LIMIT $6`, cursor, trace,
		q.Get("level"), q.Get("event"), q.Get("task_id"), limit+1)
	if err != nil {
		return nil, err
	}
	items := make([]object, 0, limit)
	var next any
	defer rows.Close()
	for rows.Next() {
		var id int64
		var clock time.Time
		var event, level, traceID, task string
		var data object
		if err := rows.Scan(&id, &clock, &event, &level, &traceID, &task, &data); err != nil {
			return nil, err
		}
		if len(items) == limit {
			next = items[limit-1]["id"]
			break
		}
		data["id"], data["time"], data["event"], data["level"], data["trace_id"] = strconv.FormatInt(id, 10), clock, event, level, traceID
		if task != "" {
			data["task_id"] = task
		}
		items = append(items, data)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return object{"items": items, "next_cursor": next, "debug_until": s.diagnostics.status()["debug_until"], "degraded": false}, nil
}

func (s *server) diagnosticEvents(w http.ResponseWriter, r *http.Request, u user) error {
	limit := 50
	if r.PathValue("trace") != "" {
		limit = 100
	}
	if value := r.URL.Query().Get("limit"); value != "" {
		var err error
		limit, err = strconv.Atoi(value)
		if err != nil || limit < 1 || limit > 100 {
			return failure(422, "invalid_limit")
		}
	}
	page, err := s.diagnosticPage(r, limit)
	if err != nil {
		return err
	}
	writeJSON(w, 200, page)
	return nil
}

func (s *server) diagnosticBundle(w http.ResponseWriter, r *http.Request, u user) error {
	page, err := s.diagnosticPage(r, 500)
	if err != nil {
		return err
	}
	page["version"], page["logging"], page["generated_at"] = environment("WILDSTRING_APP_VERSION", "go-preview"), s.diagnostics.status(), time.Now()
	w.Header().Set("Content-Disposition", `attachment; filename="wildstring-diagnostics.json"`)
	writeJSON(w, 200, page)
	return nil
}

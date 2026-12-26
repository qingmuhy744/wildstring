package main

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
)

type serverTimingKey struct{}

type serverTimingState struct {
	dbNanos atomic.Int64
}

func serverTimingEnabled() bool {
	return os.Getenv("WILDSTRING_SERVER_TIMING") == "1"
}

type timingQueryTracer struct{}

type timingQueryStartKey struct{}

func (t timingQueryTracer) TraceQueryStart(ctx context.Context, _ *pgx.Conn, _ pgx.TraceQueryStartData) context.Context {
	if _, ok := ctx.Value(serverTimingKey{}).(*serverTimingState); !ok {
		return ctx
	}
	return context.WithValue(ctx, timingQueryStartKey{}, time.Now())
}

func (t timingQueryTracer) TraceQueryEnd(ctx context.Context, _ *pgx.Conn, _ pgx.TraceQueryEndData) {
	state, ok := ctx.Value(serverTimingKey{}).(*serverTimingState)
	if !ok {
		return
	}
	start, ok := ctx.Value(timingQueryStartKey{}).(time.Time)
	if !ok {
		return
	}
	state.dbNanos.Add(time.Since(start).Nanoseconds())
}

type serverTimingResponseWriter struct {
	http.ResponseWriter
	state       *serverTimingState
	start       time.Time
	wroteHeader bool
}

func (w *serverTimingResponseWriter) emitHeader() {
	if w.wroteHeader {
		return
	}
	w.wroteHeader = true
	totalNanos := time.Since(w.start).Nanoseconds()
	if totalNanos < 0 {
		totalNanos = 0
	}
	dbNanos := w.state.dbNanos.Load()
	if dbNanos > totalNanos {
		dbNanos = totalNanos
	}
	appNanos := totalNanos - dbNanos
	dbMs := float64(dbNanos) / float64(time.Millisecond)
	appMs := float64(appNanos) / float64(time.Millisecond)
	totalMs := float64(totalNanos) / float64(time.Millisecond)
	w.Header().Set("Server-Timing", fmt.Sprintf("db;dur=%.3f, app;dur=%.3f, total;dur=%.3f", dbMs, appMs, totalMs))
}

func (w *serverTimingResponseWriter) WriteHeader(code int) {
	w.emitHeader()
	w.ResponseWriter.WriteHeader(code)
}

func (w *serverTimingResponseWriter) Write(p []byte) (int, error) {
	// A handler streaming untyped bytes must not trigger the browser's HTML sniffing.
	if !w.wroteHeader && w.Header().Get("Content-Type") == "" {
		w.Header().Set("Content-Type", "application/octet-stream")
	}
	w.emitHeader()
	return w.ResponseWriter.Write(p)
}

func (w *serverTimingResponseWriter) Flush() {
	w.emitHeader()
	if flusher, ok := w.ResponseWriter.(http.Flusher); ok {
		flusher.Flush()
	}
}

func (w *serverTimingResponseWriter) Unwrap() http.ResponseWriter {
	return w.ResponseWriter
}

func withServerTiming(next http.Handler) http.Handler {
	if !serverTimingEnabled() {
		return next
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		state := &serverTimingState{}
		ctx := context.WithValue(r.Context(), serverTimingKey{}, state)
		tw := &serverTimingResponseWriter{
			ResponseWriter: w,
			state:          state,
			start:          time.Now(),
		}
		next.ServeHTTP(tw, r.WithContext(ctx))
		tw.emitHeader()
	})
}

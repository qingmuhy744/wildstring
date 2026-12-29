package main

import (
	"compress/gzip"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
)

const compressionThreshold = 1024

var responseCompressors = sync.Pool{New: func() any {
	z, _ := gzip.NewWriterLevel(io.Discard, gzip.BestSpeed)
	return z
}}

func acceptsGzip(values []string) bool {
	wildcard := false
	for _, value := range values {
		for item := range strings.SplitSeq(value, ",") {
			name, params, _ := strings.Cut(item, ";")
			name = strings.TrimSpace(name)
			if !strings.EqualFold(name, "gzip") && name != "*" {
				continue
			}
			allowed := true
			if key, val, ok := strings.Cut(params, "="); ok && strings.EqualFold(strings.TrimSpace(key), "q") {
				q, err := strconv.ParseFloat(strings.TrimSpace(val), 64)
				allowed = err == nil && q > 0 && q <= 1
			}
			if name != "*" {
				return allowed
			}
			wildcard = allowed
		}
	}
	return wildcard
}

func compressible(h http.Header) bool {
	if h.Get("Content-Encoding") != "" || h.Get("Content-Range") != "" || strings.Contains(strings.ToLower(h.Get("Cache-Control")), "no-transform") {
		return false
	}
	kind, _, _ := strings.Cut(h.Get("Content-Type"), ";")
	kind = strings.ToLower(strings.TrimSpace(kind))
	switch kind {
	case "text/event-stream":
		return false
	case "application/json", "application/javascript", "application/xml", "application/xhtml+xml":
		return true
	}
	return strings.HasPrefix(kind, "text/") || strings.HasSuffix(kind, "+json")
}

func compressResponses(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := r.URL.Path
		if r.Header.Get("Upgrade") != "" || strings.HasSuffix(p, "/stream") || strings.HasSuffix(p, "/cover") || strings.Contains(p, "/directory-cover/") || strings.Contains(p, "/artwork/") {
			next.ServeHTTP(w, r)
			return
		}
		out := &compressionWriter{ResponseWriter: w,
			enabled: r.Method != http.MethodHead && r.Header.Get("Range") == "" && acceptsGzip(r.Header.Values("Accept-Encoding"))}
		next.ServeHTTP(out, r)
		if out.dst == nil && out.status != 0 {
			_ = out.start(false)
		}
		if out.gz != nil {
			_ = out.gz.Close()
			out.gz.Reset(io.Discard)
			responseCompressors.Put(out.gz)
		}
	})
}

// Delay committing headers until the threshold is reached. A flush before
// then opts out of compression so streaming responses never wait for a buffer.
type compressionWriter struct {
	http.ResponseWriter
	enabled bool
	status  int
	pending []byte
	dst     io.Writer
	gz      *gzip.Writer
}

func (w *compressionWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *compressionWriter) WriteHeader(code int) {
	if w.status != 0 {
		return
	}
	if code < 200 {
		w.ResponseWriter.WriteHeader(code)
		return
	}
	w.status = code
	h := w.Header()
	if code != http.StatusNotModified && h.Get("Content-Type") != "" && !compressible(h) {
		_ = w.start(false)
		return
	}
	// Preserve Vary set by the endpoint, on both encoded and identity responses.
	h.Add("Vary", "Accept-Encoding")
	if !w.enabled || code == http.StatusNoContent || code == http.StatusNotModified || code == http.StatusPartialContent {
		_ = w.start(false)
	}
}

func (w *compressionWriter) start(compress bool) error {
	w.dst = w.ResponseWriter
	if compress {
		h := w.Header()
		h.Del("Content-Length")
		h.Del("Accept-Ranges")
		h.Set("Content-Encoding", "gzip")
		if tag := h.Get("ETag"); strings.HasPrefix(tag, `"`) {
			h.Set("ETag", "W/"+tag)
		}
		w.gz = responseCompressors.Get().(*gzip.Writer)
		w.gz.Reset(w.ResponseWriter)
		w.dst = w.gz
	}
	w.ResponseWriter.WriteHeader(w.status)
	if len(w.pending) == 0 {
		return nil
	}
	_, err := w.dst.Write(w.pending)
	w.pending = nil
	return err
}

func (w *compressionWriter) Write(data []byte) (int, error) {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	if w.dst == nil {
		if len(data) > 0 && w.Header().Get("Content-Type") == "" {
			w.Header().Set("Content-Type", http.DetectContentType(data))
		}
		ok := compressible(w.Header())
		if ok && len(w.pending)+len(data) < compressionThreshold {
			w.pending = append(w.pending, data...)
			return len(data), nil
		}
		if err := w.start(ok); err != nil {
			return 0, err
		}
	}
	return w.dst.Write(data)
}

func (w *compressionWriter) Flush() {
	if w.status == 0 {
		w.WriteHeader(http.StatusOK)
	}
	if w.dst == nil {
		_ = w.start(false)
	}
	if w.gz != nil {
		_ = w.gz.Flush()
	}
	_ = http.NewResponseController(w.ResponseWriter).Flush()
}

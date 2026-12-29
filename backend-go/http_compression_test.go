package main

import (
	"bytes"
	"compress/gzip"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestCompressionNegotiation(t *testing.T) {
	for _, tc := range []struct {
		name, accept, content string
		size                  int
		want                  bool
	}{
		{"unsupported", "br", "application/json", 2048, false},
		{"denied", "*;q=1, gzip; q=0", "application/json", 2048, false},
		{"small", "gzip", "text/plain", 1023, false},
		{"split", "br, GZip;q=0.5", "application/json; charset=utf-8", 1024, true},
		{"script", "gzip", "text/javascript", 2048, true},
		{"image", "gzip", "image/jpeg", 2048, false},
		{"audio", "gzip", "audio/mpeg", 2048, false},
		{"archive", "gzip", "application/zip", 2048, false},
		{"sse", "gzip", "text/event-stream; charset=utf-8", 2048, false},
		{"stream", "gzip", "text/plain", 2048, false},
		{"range", "gzip", "application/json", 2048, false},
		{"encoded", "gzip", "application/json", 2048, false},
		{"early-flush", "gzip", "text/plain", 2048, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data := bytes.Repeat([]byte("x"), tc.size)
			w := httptest.NewRecorder()
			r := httptest.NewRequest("GET", "/api/v1/"+tc.name, nil)
			r.Header.Set("Accept-Encoding", tc.accept)
			if tc.name == "range" {
				r.Header.Set("Range", "bytes=0-2047")
			}
			compressResponses(http.HandlerFunc(func(out http.ResponseWriter, _ *http.Request) {
				out.Header().Set("Content-Type", tc.content)
				out.Header().Set("Content-Length", strconv.Itoa(tc.size))
				out.Header().Set("Vary", "Origin")
				if tc.name == "encoded" {
					out.Header().Set("Content-Encoding", "br")
				}
				out.WriteHeader(201)
				_, _ = out.Write(data[:500])
				if tc.name == "early-flush" || tc.name == "sse" {
					out.(http.Flusher).Flush()
					if !w.Flushed || w.Body.Len() != 500 {
						t.Fatal("first event buffered")
					}
				}
				_, _ = out.Write(data[500:])
				if tc.want {
					out.(http.Flusher).Flush()
					if !w.Flushed || w.Body.Len() == 0 {
						t.Fatal("compressed stream did not flush")
					}
				}
			})).ServeHTTP(w, r)
			res := w.Result()
			if res.StatusCode != 201 || (res.Header.Get("Content-Encoding") == "gzip") != tc.want {
				t.Fatalf("response %d %v", res.StatusCode, res.Header)
			}
			vary := strings.Join(res.Header.Values("Vary"), ",")
			if !strings.Contains(vary, "Origin") || ((tc.want || tc.name == "denied" || tc.name == "unsupported") && !strings.Contains(vary, "Accept-Encoding")) {
				t.Fatal("vary", vary)
			}
			var reader io.Reader = res.Body
			if tc.want {
				if res.Header.Get("Content-Length") != "" {
					t.Fatal("original length was retained")
				}
				z, err := gzip.NewReader(res.Body)
				if err != nil {
					t.Fatal(err)
				}
				defer z.Close()
				reader = z
			} else if res.ContentLength != int64(len(data)) {
				t.Fatal("identity length changed")
			}
			body, err := io.ReadAll(reader)
			if err != nil || !bytes.Equal(body, data) {
				t.Fatal("body changed", err)
			}
		})
	}
}

func TestWebCacheAndCompression(t *testing.T) {
	_, s := isolatedContractServer(t)
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "assets"), 0700); err != nil {
		t.Fatal(err)
	}
	handler := s.handler(dir)
	for _, name := range []string{"index.html", "", "sw.js", "manifest.webmanifest", "assets/index-Af1234.js"} {
		if name != "" {
			if err := os.WriteFile(filepath.Join(dir, name), bytes.Repeat([]byte("x"), 2048), 0600); err != nil {
				t.Fatal(err)
			}
		}
		req := httptest.NewRequest("GET", "/"+name, nil)
		req.Header.Set("Accept-Encoding", "gzip")
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		want := "no-cache"
		if strings.HasPrefix(name, "assets/") {
			want = "public, max-age=31536000, immutable"
		}
		if w.Header().Get("Cache-Control") != want || (name != "index.html" && (w.Code != 200 || w.Header().Get("Content-Encoding") != "gzip")) {
			t.Fatalf("%s %d %v", name, w.Code, w.Header())
		}
	}
}

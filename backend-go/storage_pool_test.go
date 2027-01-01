package main

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// These requests run serially. Fail on a nested acquire even if a helper
// accidentally discards the request deadline by using context.Background.
type serialPoolTrace struct {
	t      *testing.T
	begins int
}

func (tr *serialPoolTrace) TraceAcquireStart(ctx context.Context, p *pgxpool.Pool, _ pgxpool.TraceAcquireStartData) context.Context {
	if p.Stat().AcquiredConns() != 0 {
		tr.t.Error("request tried to borrow its own connection")
		var cancel context.CancelFunc
		ctx, cancel = context.WithCancel(ctx)
		cancel()
	}
	return ctx
}
func (*serialPoolTrace) TraceAcquireEnd(context.Context, *pgxpool.Pool, pgxpool.TraceAcquireEndData) {
}
func (tr *serialPoolTrace) TraceQueryStart(ctx context.Context, _ *pgx.Conn, data pgx.TraceQueryStartData) context.Context {
	if strings.EqualFold(data.SQL, "begin") {
		tr.begins++
	}
	return ctx
}
func (*serialPoolTrace) TraceQueryEnd(context.Context, *pgx.Conn, pgx.TraceQueryEndData) {}

func TestSingleConnectionStorage(t *testing.T) {
	ctx, fixture := isolatedContractServer(t)
	config := fixture.db.Config()
	config.MaxConns = 1
	trace := &serialPoolTrace{t: t}
	config.ConnConfig.Tracer = trace
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s := &server{db: db, media: fixture.media}
	sql := func(t *testing.T, q string, args ...any) {
		t.Helper()
		if _, err := db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	splitFFmpeg(t, "-f", "lavfi", "-i", "sine=d=14", filepath.Join(s.media.Name(), "tone.flac"))
	info, err := s.media.Stat("tone.flac")
	if err != nil {
		t.Fatal(err)
	}
	sql(t, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
		INSERT INTO libraries(id,name) VALUES('lib','Music');
		INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		VALUES('tone','lib','tone.flac',$1,$2,'','','{"title":"Tone","status":"available","format":"flac","duration_ms":14000,"track_number":1}');
		INSERT INTO book_libraries(id,name) VALUES('shelf','Books');
		INSERT INTO book_library_grants(library_id,user_id,role) VALUES('shelf','owner','manager');
		INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash) VALUES('node','owner','Worker','test','test');
		INSERT INTO worker_libraries VALUES('node','lib');
		INSERT INTO worker_book_libraries VALUES('node','shelf')`, info.Size(), info.ModTime().UnixNano())
	u := user{ID: "owner", Profile: "owner"}
	for _, tc := range []struct{ action, body, field string }{
		{"split/analyze", `{"expected_parts":2}`, "track_id"},
		{"split", `{"numbering":"sequential","segments":[{"title":"One","start_ms":0,"end_ms":7000},{"title":"Two","start_ms":7000,"end_ms":14000}]}`, "mother_track_id"},
	} {
		t.Run(tc.action, func(t *testing.T) {
			before := trace.begins
			req := httptest.NewRequestWithContext(ctx, "POST", "/", strings.NewReader(tc.body))
			req.SetPathValue("track", "tone")
			w := httptest.NewRecorder()
			var got object
			if err := s.musicSplit(tc.action)(w, req, u); err != nil || w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil || got[tc.field] != "tone" {
				t.Fatalf("%v: %.400s", err, w.Body.String())
			}
			if txs := trace.begins - before; tc.action == "split/analyze" && txs != 0 || tc.action == "split" && txs != 1 {
				t.Fatalf("%s opened %d transactions", tc.action, txs)
			}
		})
	}
	claim := func(t *testing.T, kind string) object {
		t.Helper()
		w := httptest.NewRecorder()
		caps := workerCapabilities{Types: []string{kind}}
		ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		ok, err := s.claimReadyJob(ctx, w, workerIdentity{ID: "node"}, caps, nil, nil)
		var got object
		if err != nil || !ok || w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil || got["job_type"] != kind {
			t.Fatalf("claim %s: %v %.400s", kind, err, w.Body.String())
		}
		return got
	}
	t.Run("lyrics", func(t *testing.T) {
		sql(t, `INSERT INTO compute_jobs(id,track_id,requested_by_user_id,job_type,extra_options_json)
			VALUES('lyrics','tone','owner','lyrics_align',jsonb_build_object('audio',jsonb_build_object('library_id','lib','size_bytes',$1::bigint,'mtime_ns',$2::bigint)))`, info.Size(), info.ModTime().UnixNano())
		if got := claim(t, "lyrics_align"); got["track_id"] != "tone" {
			t.Fatal(got)
		}
	})
	t.Run("pdf", func(t *testing.T) {
		pdf := makeMinimalPDF("book text")
		if err := s.media.WriteFile("book.pdf", pdf, 0600); err != nil {
			t.Fatal(err)
		}
		sql(t, `INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars)
			VALUES('pdf','shelf','PDF','[]','book.pdf',$1,'[{}]',9)`, tokenHash(string(pdf)))
		got := claim(t, "text_embed")
		items := remoteItems(got["items"])
		if len(items) != 1 || remoteObject(items[0])["text"] != "book text" {
			t.Fatal(got)
		}
	})
	t.Run("book scan", func(t *testing.T) {
		source := t.TempDir()
		splitFFmpeg(t, "-f", "lavfi", "-i", "sine=d=1", filepath.Join(source, "chapter.mp3"))
		if err := os.WriteFile(filepath.Join(source, "Novel.txt"), []byte("第一章 开始\n正文内容\n"), 0600); err != nil {
			t.Fatal(err)
		}
		sql(t, `INSERT INTO book_sources(id,library_id,root) VALUES('source','shelf',$1)`, source)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(ctx, "POST", "/", nil)
		var got object
		if err := s.scanBookSources(w, req, "shelf"); err != nil || json.Unmarshal(w.Body.Bytes(), &got) != nil || got["added_books"] != float64(1) || got["paired_books"] != float64(1) || got["errors"] != float64(0) {
			t.Fatalf("%v: %s", err, w.Body.String())
		}
	})
}

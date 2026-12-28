package main

import (
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestImportSQLiteBookTranscriptReview(t *testing.T) {
	ctx := t.Context()
	fx := buildSQLiteFixture(t)
	db, err := sql.Open("sqlite", fx.SQLitePath)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	_, err = db.Exec(`INSERT INTO book_audiobook_files(book_id,file_index,managed_path,relative_name,duration_ms,file_size,sha256,start_book_ms)
 SELECT book_id,0,managed_path,'audio.mp3',6000,file_size,sha256,0 FROM book_ebooks;
 INSERT INTO book_audiobook_chapters(book_id,chapter_index,file_index,title,start_file_ms,end_file_ms,start_book_ms,duration_ms)
 VALUES('bk-1',0,0,'Opening',0,6000,0,6000);
 INSERT INTO compute_jobs(id,book_id,chapter_index,status,version,result_json,extra_options_json,created_at,updated_at)
 SELECT 'audio','bk-1',0,'completed',2,'{"raw":[{"start":0,"end":1,"text":"Original"}],"polished":[{"start":0,"end":1,"text":"Edited"}]}',
 json_object('sha256',sha256,'start_file_ms',0,'end_file_ms',6000),datetime('now'),datetime('now') FROM book_audiobook_files;
 INSERT INTO agent_drafts(id,user_id,kind,title,payload,evidence,before_values,status,created_at,updated_at,trace_id,revert_values)
 VALUES('review1','admin','book_transcript_review','First',
 '{"book_id":"bk-1","chapter_index":0,"job_id":"audio","transcript_version":1,"patches":[{"index":0,"text":"Edited"}]}',
 '[{"source":"audio","summary":"check"}]','{"library_id":"bl-1","patches":[{"text":"Original"}]}','applied',datetime('now','-1 hour'),datetime('now','-1 hour'),'one',
 '{"kind":"book_transcript_review","book_id":"bk-1","chapter_index":0,"job_id":"audio","applied_version":2,"had_polished":false,"patches":[{"index":0,"text":"Original"}]}'),
 ('review2','admin','book_transcript_review','Second',
 '{"book_id":"bk-1","chapter_index":0,"job_id":"audio","transcript_version":2,"patches":[{"index":0,"text":"Final"}]}',
 '[{"source":"audio","summary":"check"}]','{"library_id":"bl-1","patches":[{"text":"Edited"}]}','pending',datetime('now'),datetime('now'),'two',null),
 ('gone','admin','book_transcript_review','Missing','{"job_id":"gone","chapter_index":0}','[]','{"library_id":"bl-1"}','applied',datetime('now'),datetime('now'),'three','{"kind":"book_transcript_review"}')`)
	if err != nil {
		t.Fatal(err)
	}
	media := filepath.Join(t.TempDir(), "media")
	t.Setenv("WILDSTRING_GO_AGENT_SECRETS_DIR", filepath.Join(media, ".agent-secrets"))
	pool := openMigrationTestPG(t, "test_import_sqlite_book_review")
	if _, err = importSQLite(ctx, pool, sqliteImportOptions{sqlitePath: fx.SQLitePath, dataDir: fx.DataDir, mediaDir: media}); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(media)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := server{db: pool, media: root}
	var digest string
	var unavailable bool
	if err = pool.QueryRow(ctx, `SELECT preview_digest,(SELECT revert_values IS NULL FROM go_agent_drafts WHERE id='gone') FROM go_agent_drafts WHERE id='review2'`).Scan(&digest, &unavailable); err != nil || digest == "" || !unavailable {
		t.Fatalf("migrated review %v, missing undo disabled %v", err, unavailable)
	}
	if _, err = pool.Exec(ctx, `UPDATE book_library_grants SET role='editor' WHERE user_id='admin'`); err != nil {
		t.Fatal(err)
	}
	owner := user{ID: "admin", Profile: "owner", editsBooks: true}
	body, _ := json.Marshal(object{"version": 1, "idempotency_key": "second-approval", "preview_digest": digest})
	req := httptest.NewRequest("POST", "/accept", strings.NewReader(string(body)))
	req.SetPathValue("draft", "review2")
	if err = s.agentAcceptDraft(httptest.NewRecorder(), req, owner); err != nil {
		t.Fatal(err)
	}
	req = httptest.NewRequest("POST", "/revert-batch", strings.NewReader(`{"draft_ids":["review1","review2"]}`))
	w := httptest.NewRecorder()
	if err = s.agentRevertBatch(w, req, owner); err != nil || w.Code != 200 {
		t.Fatalf("undo: %v %s", err, w.Body.String())
	}
	var restored bool
	if err = pool.QueryRow(ctx, `SELECT version=5 AND NOT(result_json?'polished') AND result_json->'raw'->0->>'text'='Original' FROM compute_jobs WHERE id='audio'`).Scan(&restored); err != nil || !restored {
		t.Fatalf("legacy undo failed: %v", err)
	}
}

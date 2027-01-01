package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func TestAgentArchiveBooks(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	pdf := makeMinimalPDF("Stamp PDF")
	sha := fmt.Sprintf("%x", sha256.Sum256(pdf))
	if err := s.media.WriteFile("shelf.pdf", pdf, 0600); err != nil {
		t.Fatal(err)
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('reader','reader','x','user'),('other','other','x','owner');
 INSERT INTO book_libraries(id,name) VALUES('shelf','Books'),('hidden','Hidden'),('private','Private');
 INSERT INTO book_library_grants(library_id,user_id,displayed) VALUES('shelf','reader',true),('shelf','other',true),('hidden','reader',false),('private','other',true);
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('txt','shelf','A','[]','a.txt','1','[{"blocks":[{"block_index":0,"text":"春🌿Stamp text"}]}]',10),
 ('epub','shelf','B','[]','b.epub','2','[{},{"blocks":[{"block_index":0,"text":"Stamp epub"}]}]',10),
 ('pdf','shelf','C','[]','shelf.pdf',$1,'[{}]',10),
 ('hidden','hidden','Hidden','[]','d.txt','3','[{"blocks":[{"block_index":0,"text":"stamp hidden"}]}]',10),
 ('private','private','Private','[]','e.epub','4','[{"blocks":[{"block_index":0,"text":"stamp private"}]}]',10);
 INSERT INTO book_personal_items VALUES
 ('anno','reader','txt','annotations','{"note":"Stamp note","spine_index":0,"start_block_index":0,"start_char_offset":2}',now()),
 ('highlight','reader','txt','annotations','{"selected_text":"Stamp highlight","spine_index":0,"start_block_index":0,"start_char_offset":1}',now()),
 ('mark','reader','epub','bookmarks','{"excerpt":"Stamp bookmark","kind":"ebook","spine_index":1,"block_index":0,"char_offset":0}',now()),
 ('listen','reader','txt','bookmarks','{"note":"Stamp listen","kind":"audio","chapter_index":1,"position_ms":2500}',now()),
 ('other','other','txt','annotations','{"note":"Stamp someone else"}',now()),
 ('hidden','reader','hidden','annotations','{"note":"Stamp hidden"}',now());
 INSERT INTO book_pdf_ink(book_id,user_id,sha256,page,version,strokes_json) VALUES('pdf','reader',$1,0,2,'[{}]');
 INSERT INTO book_pdf_ink_notes(book_id,user_id,sha256,page,language,ink_version,recognized_text,manual_text,updated_at)
 VALUES('pdf','reader',$1,0,'en',2,'Stamp misread','Stamp corrected',2);
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256,hidden)
 SELECT b,n,n::text,1,1,'a','a',20000,'mp3',1,20000*n,'Part '||n,'sound',n=2
 FROM unnest(ARRAY['txt','private','hidden']) b CROSS JOIN generate_series(0,2) n;
 INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json,created_at)
 SELECT b||n,'completed',b,n,'{"sha256":"sound","start_file_ms":0,"end_file_ms":20000}',
 CASE WHEN n=0 THEN '{"raw":[{"start":0,"text":"Stamp raw"}],"polished":[{"start":1.25,"text":"Stamp polished"}]}'::jsonb
 ELSE '{"raw":[{"start":3,"text":"Stamp fallback"}]}'::jsonb END,now()
 FROM unnest(ARRAY['txt','private','hidden']) b CROSS JOIN generate_series(0,2) n;
 INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json,created_at) VALUES
 ('outdated','completed','txt',0,'{"sha256":"old","start_file_ms":0,"end_file_ms":20000}','{"raw":[{"text":"Stamp old"}]}',now()+interval '1 hour'),
 ('resplit','completed','txt',1,'{"sha256":"sound","start_file_ms":0,"end_file_ms":15000}','{"raw":[{"text":"Stamp old split"}]}',now()+interval '1 hour'),
 ('failed','failed','txt',1,'{"sha256":"sound","start_file_ms":0,"end_file_ms":20000}','{"raw":[{"text":"Stamp failed"}]}',now()+interval '2 hours');`, sha)
	u := user{ID: "reader", Profile: "user"}
	all := map[string]bool{"ebook": true, "audiobook": true, "note": true}
	search := func(kinds map[string]bool, limit int) []map[string]any {
		t.Helper()
		hits, err := s.agentArchiveBooks(httptest.NewRequestWithContext(ctx, "GET", "/", nil), u, "stamp", kinds, limit, "")
		if err != nil {
			t.Fatal(err)
		}
		return hits
	}
	want := map[string]object{
		"春🌿Stamp text":    {"kind": "ebook", "book_id": "txt", "spine_index": 0, "block_index": 0, "char_offset": 2},
		"Stamp epub":      {"kind": "ebook", "book_id": "epub", "spine_index": 1, "char_offset": 0},
		"Stamp PDF":       {"kind": "ebook", "format": "pdf", "page": 0},
		"Stamp polished":  {"kind": "audiobook", "book_id": "txt", "chapter_title": "Part 0", "chapter_index": 0, "start_sec": 1.25},
		"Stamp fallback":  {"kind": "audiobook", "book_id": "txt", "chapter_index": 1, "start_sec": 3.0},
		"Stamp note":      {"kind": "note", "note_kind": "annotation_note", "char_offset": 2.0},
		"Stamp highlight": {"kind": "note", "note_kind": "highlight", "char_offset": 1.0},
		"Stamp bookmark":  {"kind": "note", "note_kind": "bookmark", "format": "ebook", "spine_index": 1.0},
		"Stamp listen":    {"kind": "note", "note_kind": "bookmark", "format": "audiobook", "chapter_index": 1, "start_sec": 2.5},
		"Stamp corrected": {"kind": "note", "note_kind": "pdf_ink", "format": "pdf", "page": 0},
	}
	for _, hit := range search(all, 12) {
		snippet := hit["snippet"].(string)
		if want[snippet] == nil || hit["match_kind"] != "exact" {
			t.Fatalf("unexpected or private hit %v", hit)
		}
		for key, value := range want[snippet] {
			if hit[key] != value {
				t.Fatalf("want %s=%v, got %v", key, value, hit)
			}
		}
		delete(want, snippet)
	}
	if len(want) != 0 {
		t.Fatalf("missing hits %v", want)
	}
	if _, err := s.media.Stat("cache/pdf-text/" + sha + ".json"); !os.IsNotExist(err) {
		t.Fatalf("archive wrote PDF cache: %v", err)
	}
	if err := s.media.MkdirAll("cache/pdf-text", 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile("cache/pdf-text/"+sha+".json", []byte(`["Stamp cached"]`), 0600); err != nil {
		t.Fatal(err)
	}
	exec(`UPDATE books SET path='gdrive/shelf.pdf' WHERE id='pdf'`)
	if hits := search(map[string]bool{"ebook": true}, 12); len(hits) != 3 || hits[2]["snippet"] != "Stamp cached" {
		t.Fatalf("missing cached remote text %v", hits)
	}
	if hits := search(all, 1); len(hits) != 3 {
		t.Fatalf("per-kind limit %v", hits)
	}
	exec(`INSERT INTO book_personal_items SELECT 'hidden-'||i,'reader','txt','bookmarks',
 '{"note":"Stamp listen hidden","kind":"audio","chapter_index":2,"position_ms":2500,"updated_at":220}'::jsonb,now() FROM generate_series(1,2) i`)
	if hits, err := s.agentArchiveBooks(httptest.NewRequestWithContext(ctx, "GET", "/", nil), u, "listen", map[string]bool{"note": true}, 2, ""); err != nil || len(hits) != 1 || hits[0]["snippet"] != "Stamp listen" {
		t.Errorf("valid bookmark displaced: %v %v", hits, err)
	}
	exec(`UPDATE book_personal_items SET state=jsonb_set(state,'{note}',to_jsonb(repeat('长',360)||'stamp'||repeat('长',360))) WHERE id='anno'`)
	if hits := search(map[string]bool{"note": true}, 10); len(hits) != 5 || !strings.Contains(hits[1]["snippet"].(string), "stamp") || utf8.RuneCountInString(hits[1]["snippet"].(string)) > 240 {
		t.Fatalf("lost keyword in excerpt %v", hits)
	}
	// The second file contains two parts. Its hidden first part still occupies index 1.
	exec(`UPDATE book_audio_files SET embedded_chapters='[{"title":"Hidden","hidden":true,"start_file_ms":0,"end_file_ms":8000},{"title":"Visible","start_file_ms":8000,"end_file_ms":20000}]'
 WHERE book_id='txt' AND file_index=1;
 INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json)
 VALUES('part','completed','txt',2,'{"sha256":"sound","start_file_ms":8000,"end_file_ms":20000}','{"raw":[{"start":0,"text":"Stamp part"}]}')`)
	if hits := search(map[string]bool{"audiobook": true}, 10); len(hits) != 2 || hits[1]["chapter_index"] != 2 || hits[1]["chapter_title"] != "Visible" || hits[1]["start_sec"] != 0.0 {
		t.Fatal(hits)
	}

}

func TestAgentArchiveBookVectors(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	vector := make([]float32, embeddingDim)
	vector[0] = 1
	encoded, _ := json.Marshal(vector)
	caps, _ := json.Marshal(object{"job_types": []string{"text_embed"}, "text_embed": true, "embedding_model": embeddingModel, "embedding_dim": embeddingDim})
	_, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('reader','reader','x','owner'),('other','other','x','user');
 INSERT INTO book_libraries(id,name) VALUES('shelf','Books'),('revoked','Revoked');
 INSERT INTO book_library_grants(library_id,user_id) VALUES('shelf','reader'),('revoked','reader'),('shelf','other');
 INSERT INTO books(id,library_id,title,authors,path,sha256,chapters,total_chars) VALUES
 ('book','shelf','Book','[]','book.txt','1','[{"blocks":[{"block_index":0,"text":"tree first"},{"block_index":1,"text":"tree second"}]}]',20),
 ('lost','revoked','Lost','[]','lost.txt','2','[{"blocks":[{"block_index":0,"text":"tree revoked"}]}]',10);
 INSERT INTO user_note_settings(user_id,allow_worker_note_processing,updated_at) VALUES('reader',true,1),('other',true,1);
 INSERT INTO book_personal_items VALUES
 ('mine','reader','book','annotations','{"note":"orchard","spine_index":0,"start_block_index":0,"start_char_offset":0}',now()),
 ('theirs','other','book','annotations','{"note":"private","spine_index":0,"start_block_index":0,"start_char_offset":0}',now());
 INSERT INTO book_audio_files(book_id,file_index,source_key,source_size,source_mtime_ns,managed_path,relative_name,duration_ms,codec,file_size,start_book_ms,chapter_title,source_sha256)
 SELECT 'book',n,n::text,1,1,'a','a',20000,'mp3',1,20000*n,'Part '||n,'sound' FROM generate_series(0,1) n;
 INSERT INTO compute_jobs(id,status,book_id,chapter_index,extra_options_json,result_json)
 SELECT 'audio'||n,'completed','book',n,'{"sha256":"sound","start_file_ms":0,"end_file_ms":20000}',
 '{"raw":[{"start":0,"text":"original"}],"polished":[{"start":1.25,"text":"canopy"}]}' FROM generate_series(0,1) n;
 INSERT INTO transcription_workers(id,owner_user_id,name,token_prefix,token_hash,capabilities_json,last_seen_at)
 VALUES('node','reader','Unit','mock','mock',$1,now());
 INSERT INTO worker_book_libraries VALUES ('node','shelf'),('node','revoked');
 INSERT INTO podcast_library_members(library_id,user_id) VALUES('family','reader');
 INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Radio','{}');
 INSERT INTO podcast_library_shows(library_id,show_id) VALUES('family','show');
 INSERT INTO podcast_episodes(id,show_id,relative_path,published_at,metadata) VALUES('episode','show','',now(),'{"description":"forest"}');
 INSERT INTO worker_podcast_libraries VALUES('node','family');`, pgx.QueryExecModeSimpleProtocol, string(caps))
	if err != nil {
		t.Fatal(err)
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	for range 2 {
		book, err := nextEmbeddingBook(ctx, tx, "node")
		if err != nil {
			t.Fatal(err)
		}
		if err := book.stage(ctx, tx, nil); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE book_embeddings SET embedding=$1::public.vector WHERE content<>'tree first'`, string(encoded)); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(ctx, `INSERT INTO podcast_embeddings(episode_id,kind,chunk,content,embedding_model,embedding)
  VALUES('episode','notes',0,'forest',$1,$2::public.vector)`, embeddingModel, string(encoded)); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	u := user{ID: "reader", Profile: "owner"}
	req := httptest.NewRequestWithContext(ctx, "GET", "/", nil)
	// Stand in for the worker at the job boundary. Hide a library before
	// returning the vector and reject unexpected or repeated queries.
	_, err = s.db.Exec(ctx, `CREATE FUNCTION reply_to_query() RETURNS trigger LANGUAGE plpgsql AS $$
 BEGIN
  IF NEW.extra_options_json->>'query' <> 'tree' OR NOT EXISTS (SELECT FROM book_library_grants WHERE library_id='revoked' AND displayed)
  THEN RAISE EXCEPTION 'unexpected worker query'; END IF;
  UPDATE book_library_grants SET displayed=false WHERE library_id='revoked';
  UPDATE compute_jobs SET extra_options_json='{"sha256":"outdated"}' WHERE id='audio0';
  NEW.status := 'completed';
  NEW.result_json := (SELECT jsonb_build_object('embedding',embedding::text::jsonb) FROM book_embeddings WHERE content='tree second');
  RETURN NEW;
 END $$;
 CREATE TRIGGER reply_to_query BEFORE INSERT ON compute_jobs FOR EACH ROW WHEN (NEW.job_type='text_embed') EXECUTE FUNCTION reply_to_query()`)
	if err != nil {
		t.Fatal(err)
	}
	result, err := s.agentSearchArchive(req, u, json.RawMessage(`{"q":"tree","kinds":["ebook","audiobook","note","podcast"],"allow_spoilers":true}`), agentSupportedScopes)
	if err != nil || len(result.Items) != 5 || result.Items[0]["snippet"] != "forest" || result.Items[0]["match_kind"] != "semantic" {
		t.Fatalf("shared podcast and book query failed: %v %+v", err, result)
	}
	hits := result.Items[1:]
	if hits[0]["snippet"] != "tree second" || hits[0]["match_kind"] != "exact" || hits[3]["snippet"] != "tree first" ||
		hits[1]["snippet"] != "canopy" || hits[1]["chapter_title"] != "Part 1" || hits[1]["start_sec"] != 1.25 ||
		hits[2]["snippet"] != "orchard" || hits[2]["match_kind"] != "semantic" || hits[2]["block_index"] != 0.0 {
		t.Fatalf("archive RRF or isolation failed %v %v", err, hits)
	}
	if _, err := s.db.Exec(ctx, `UPDATE user_note_settings SET allow_worker_note_processing=false WHERE user_id='reader'`); err != nil {
		t.Fatal(err)
	}
	if result, err := s.agentSearchArchive(req, u, json.RawMessage(`{"q":"orchard","kinds":["note"]}`), agentSupportedScopes); err != nil || len(result.Items) != 1 || result.Items[0]["match_kind"] != "exact" {
		t.Fatalf("private keyword fallback %v %v", err, result)
	}
}

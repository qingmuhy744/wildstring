package main

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestSQLiteLyricsPlaybackAndCalibration(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	src, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	src.SetMaxOpenConns(1)
	data := t.TempDir()
	imp := sqliteImporter{opts: sqliteImportOptions{dataDir: data, mediaDir: s.media.Name(), dryRun: true}, sdb: src, libRoots: map[string]string{"lib": data}, libIDs: map[string]bool{"lib": true}, trackIDs: map[string]bool{}}
	_, err = src.ExecContext(ctx, `
 CREATE TABLE tracks(id,library_id,path,title,title_source,artists,album,album_artists,track_number,disc_number,duration_ms,format,sample_rate,channels,has_cover,size_bytes,mtime_ns,status,search_text,album_id,added_at,extra,sha256);
 CREATE TABLE track_metadata(track_id,observed,overrides,version);
 CREATE TABLE track_lyrics(track_id,text,version,remote_text,selected_candidate,portable_bundle);
 CREATE TABLE lyric_candidates(id,track_id,normalized,source_id,source_url);
 INSERT INTO track_lyrics VALUES
 ('plain','平原',3,NULL,NULL,NULL),
 ('manual','[00:00.500]上行',4,'底稿',NULL,NULL),
 ('remote',NULL,6,'[00:00.200]远行',NULL,NULL),
 ('bundle',NULL,5,NULL,NULL,'{"schema":"wildstring.sidecar.lyrics.v1","kind":"synced","source":"wildstring-sidecar","lines":[{"time_ms":1000,"text":"远山"}],"layers":{"translation":[{"time_ms":1030,"text":"Hills"}]}}'),
 ('picked','[00:00.800]溪流',8,NULL,'{"id":"best","offset_ms":-200}','{"kind":"plain","lines":[{"time_ms":null,"text":"备用"}]}'),
 ('cleared',NULL,9,NULL,NULL,NULL);
 INSERT INTO lyric_candidates VALUES('best','picked','{"kind":"synced","source":"fixture","format":"lrc","lines":[{"time_ms":1000,"end_ms":1400,"text":"溪流","words":[{"text":"溪","start_ms":1100,"end_ms":1150}]}],"layers":{"romanization":[{"time_ms":1030,"text":"xi liu"}]}}','synthetic','https://example.invalid/id');
 INSERT INTO tracks SELECT track_id,'lib',track_id||'.mp3',track_id,'tag','[]',NULL,'[]',NULL,NULL,3000,'mp3',44100,2,0,1,1,'available','','','2025-01-01T00:00:00Z','{}',NULL FROM track_lyrics;`)
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"plain", "manual", "remote", "bundle", "picked", "cleared"} {
		if err := os.WriteFile(filepath.Join(data, id+".mp3"), []byte{0}, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err = imp.migrateCatalog(ctx, nil); err != nil {
		t.Fatal(err)
	}
	imp.opts.dryRun = false
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('lib','Library')"); err != nil {
		t.Fatal(err)
	}
	if err = imp.migrateCatalog(ctx, tx); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	u := user{ID: "owner", Profile: "owner"}
	for _, tt := range []struct {
		id, kind, text string
		ver            int
	}{
		{"plain", "plain", "平原", 3}, {"manual", "synced", "[00:00.500]上行", 4}, {"remote", "synced", "[00:00.200]远行", 6},
		{"bundle", "synced", "[00:01.000]远山", 5}, {"picked", "synced", "[00:00.800]溪流", 8}, {"cleared", "none", "", 9},
	} {
		r := httptest.NewRequest("GET", "/", nil)
		r.SetPathValue("track", tt.id)
		rec := httptest.NewRecorder()
		if err = s.lyrics(rec, r, u); err != nil {
			t.Fatal(err)
		}
		var playing lyricsValue
		if err = json.Unmarshal(rec.Body.Bytes(), &playing); err != nil || playing.Kind != tt.kind || musicLyricsText(playing) != tt.text {
			t.Fatalf("%s: playback %s (%v)", tt.id, rec.Body.String(), err)
		}
		track, doc, err := s.alignmentState(r, u, s.db)
		if err != nil {
			t.Fatal(err)
		}
		if doc["text"] != tt.text || doc["version"] != tt.ver || musicLyricDigest(playing) != doc["source_digest"] {
			t.Fatalf("%s editor: %+v", tt.id, doc)
		}
		switch tt.id {
		case "manual":
			if doc["observed_text"] != "底稿" {
				t.Fatal("lost observed lyrics")
			}
		case "bundle":
			if playing.Lines[0].Translation != "Hills" {
				t.Fatal("missing translation layer")
			}
		case "picked":
			if *doc["selected_candidate"].(*string) != `{"id":"best","offset_ms":-200}` || playing.Lines[0].Romanization != "xi liu" || playing.Lines[0].Words[0].Start != 900 || *playing.Lines[0].EndMS != 1200 || *playing.Layers["romanization"][0].TimeMS != 830 {
				t.Fatal("selection lost", doc)
			}
			for _, text := range []string{tt.text, "[00:01.500]平原"} {
				input, _ := json.Marshal(object{"version": doc["version"], "file_version": doc["file_version"], "text": text})
				req := httptest.NewRequest("PUT", "/", bytes.NewReader(input))
				req.SetPathValue("track", tt.id)
				rec := httptest.NewRecorder()
				if err = s.saveMusicLyrics(rec, req, u); err != nil {
					t.Fatal(err)
				}
				track, doc, err = s.alignmentState(r, u, s.db)
				if err != nil || doc["text"] != text {
					t.Fatal(err, doc)
				}
				current := doc["effective"].(lyricsValue)
				if text == tt.text {
					if doc["selected_candidate"].(*string) == nil || len(current.Lines[0].Words) != 1 {
						t.Fatal("unchanged lyrics lost candidate")
					}
				} else if doc["selected_candidate"].(*string) != nil || len(current.Lines[0].Words) != 0 {
					t.Fatal("changed lyrics retained candidate")
				}
			}
			payload, err := alignmentInput(doc, track, nil)
			if err != nil || payload.Text != "[00:01.500]平原" || payload.Mode != "calibrate" {
				t.Fatal("calibration", err, payload)
			}
		}
	}
}

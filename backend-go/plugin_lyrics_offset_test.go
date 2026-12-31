package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

const candidateOffsetFixture = `{"kind":"synced","lines":[
  {"time_ms":0,"end_ms":500,"text":"作词","words":[{"text":"作词","start_ms":5,"end_ms":490}]},
  {"time_ms":84900,"end_ms":86200,"text":"示例","words":[{"text":"示","start_ms":84950,"end_ms":85100},{"text":"例","start_ms":85120,"end_ms":86200}]}
],"layers":{
  "translation":[{"time_ms":84000,"end_ms":85200,"text":"example","words":[{"text":"example","start_ms":84800,"end_ms":85200}]}],
  "romanization":[{"time_ms":85100,"text":"shi li"},{"time_ms":null,"text":"untimed"}]
}}`

func TestLyricCandidateOffsetLayers(t *testing.T) {
	value := lyricValue([]byte(candidateOffsetFixture))
	value.shift(-85000)
	credit, sung := value.Lines[0], value.Lines[1]
	if *credit.TimeMS != 0 || *credit.EndMS != 0 || credit.Words[0].Start != 0 || credit.Words[0].End != 0 {
		t.Fatal("credit should stay at zero", credit)
	}
	if *sung.TimeMS != 0 || *sung.EndMS != 1200 || sung.Words[0].Start != 0 || sung.Words[0].End != 100 || sung.Words[1].Start != 120 || sung.Words[1].End != 1200 {
		t.Fatal("crossing zero must preserve the remaining duration", sung)
	}
	translation, roman := value.Layers["translation"][0], value.Layers["romanization"]
	if *translation.TimeMS != 0 || *translation.EndMS != 200 || translation.Words[0].Start != 0 || translation.Words[0].End != 200 || *roman[0].TimeMS != 100 || roman[1].TimeMS != nil {
		t.Fatal("independent layers", value.Layers)
	}
}

func TestApplyPluginLyricsOffset(t *testing.T) {
	s, mux := readerTestServer(t)
	s.registerPluginLyrics(mux)
	ctx := t.Context()
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('lib','Music');
      INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
      INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
      VALUES('song','lib','song.mp3',1,1,'s','song','{"format":"mp3","status":"available","title":"Song","duration_ms":120000}');
      INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids,status) VALUES('job','song','owner','{}','succeeded')`); err != nil {
		t.Fatal(err)
	}
	file := pluginTrackVersion("song", trackRecord{RelativePath: "song.mp3", Size: 1, Mtime: 1})
	version := 1
	for _, tc := range []struct{ offset, status int }{{-900001, 422}, {900001, 422}, {-85000, 200}, {-900000, 200}, {900000, 200}} {
		if _, err := s.db.Exec(ctx, `INSERT INTO plugin_lyric_candidates(id,track_id,job_id,data,normalized)
          VALUES('pick','song','job',jsonb_build_object('file_version',$1::text,'lyrics_version',$2::int),$3)
          ON CONFLICT(id) DO UPDATE SET data=excluded.data`, file, version, candidateOffsetFixture); err != nil {
			t.Fatal(err)
		}
		body, _ := json.Marshal(object{"version": version, "file_version": file, "offset_ms": tc.offset})
		req := httptest.NewRequest("POST", "/api/v1/manage/lyric-candidates/pick/apply", bytes.NewReader(body))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: "owner"})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != tc.status {
			t.Fatalf("offset %d: %d %s", tc.offset, w.Code, w.Body)
		}
		if tc.status != 200 {
			continue
		}
		version++
		var value lyricsValue
		var matches bool
		if err := s.db.QueryRow(ctx, `SELECT t.lyrics, t.lyrics=o.portable_bundle AND (o.selected_candidate::jsonb->>'offset_ms')::int=$1
          AND t.lyrics_version=$2 AND c.normalized=$3::jsonb
          FROM tracks t JOIN music_lyric_overrides o ON t.id=o.track_id JOIN plugin_lyric_candidates c ON c.track_id=t.id WHERE t.id='song'`,
			tc.offset, version, candidateOffsetFixture).Scan(&value, &matches); err != nil {
			t.Fatal(err)
		}
		if !matches || *value.Offset != tc.offset || *value.Lines[0].TimeMS != max(0, tc.offset) || *value.Layers["romanization"][0].TimeMS != max(0, 85100+tc.offset) {
			t.Fatalf("offset %d, saved layers %+v", tc.offset, value)
		}
	}
}

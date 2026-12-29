package main

import (
	"encoding/json"
	"fmt"
	"testing"
)

func TestPlaylistCopyAndRemove(t *testing.T) {
	s, call, check := trackTransferFixture(t, "hash")
	_, err := s.db.Exec(t.Context(), `
        INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
            SELECT 'new'||i,'family','copy/'||i,1,1,i,i,jsonb_build_object('title','Song','duration_ms',1000,'status','available')
            FROM generate_series(1,5000) i;
        INSERT INTO playlist_tracks(playlist_id,track_id,position)
            SELECT 'p','new'||i,500-i FROM generate_series(1,257) i;
        UPDATE tracks SET library_id='family' WHERE id='absent';
        INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES ('p','alt',5),('p','absent',6);
        INSERT INTO playlists(id,user_id,name) VALUES('full','one','Full');
        INSERT INTO playlist_tracks(playlist_id,track_id,position)
            SELECT 'full','new'||i,i FROM generate_series(1,5000) i;`)
	if err != nil {
		t.Fatal(err)
	}
	post := func(path, body string, status int) string {
		t.Helper()
		return call("one", "POST", "playlists"+path, body, status)
	}
	const source = `"source_playlist_id":"p","source_version":1`
	for _, tc := range []struct {
		path, body string
		status     int
	}{
		{"/p/tracks", `{"version":1,` + source + `}`, 422},
		{"/q/tracks", `{"version":1,"track_ids":["next"],` + source + `}`, 422},
		{"/q/tracks", `{"version":1,"source_playlist_id":"p"}`, 422},
		{"/q/tracks", `{"version":2,` + source + `}`, 409},
		{"/q/tracks", `{"version":1,"source_playlist_id":"p","source_version":2}`, 409},
		{"/q/tracks", `{"version":1,"source_playlist_id":"r","source_version":1}`, 404},
		{"/r/tracks", `{"version":1,` + source + `}`, 404},
		{"/full/tracks", `{"version":1,` + source + `}`, 422},
		{"", `{"name":"Failed","source_playlist_id":"p","source_version":2}`, 409},
		{"", `{"name":"Failed","source_playlist_id":"r","source_version":1}`, 404},
		{"", `{"name":"Failed","track_ids":["old1","alt"]}`, 404},
	} {
		post(tc.path, tc.body, tc.status)
	}
	check("SELECT NOT EXISTS(SELECT FROM playlists WHERE name='Failed' OR version<>1)")
	post("/q/tracks", `{"version":1,`+source+`}`, 200)
	check(`SELECT array_agg(track_id ORDER BY position)=ARRAY['match','next','old1','old2']||ARRAY(SELECT 'new'||i FROM generate_series(257,1,-1) i) FROM playlist_tracks WHERE playlist_id='q'`)
	for _, tc := range []struct{ input, expected string }{
		{source, `ARRAY['old1','next','old2','match']||ARRAY(SELECT 'new'||i FROM generate_series(257,1,-1) i)`},
		{`"track_ids":["next","old1","next"]`, `ARRAY['next','old1']`},
		{`"source_playlist_id":"favorites-one","source_version":1`, `ARRAY['old1']`},
	} {
		var list playlistSummary
		raw := post("", `{"name":"Copy",`+tc.input+`}`, 201)
		if err := json.Unmarshal([]byte(raw), &list); err != nil {
			t.Fatal(err)
		}
		check("SELECT array_agg(track_id ORDER BY position)="+tc.expected+" FROM playlist_tracks WHERE playlist_id=$1", list.ID)
	}
	if _, err := s.db.Exec(t.Context(), `INSERT INTO user_track_state(user_id,track_id,loved)
        SELECT 'one','new'||i,true FROM generate_series(1,5000) i`); err != nil {
		t.Fatal(err)
	}
	post("", `{"name":"Too many","source_playlist_id":"favorites-one","source_version":1}`, 422)
	check("SELECT NOT EXISTS(SELECT FROM playlists WHERE name='Too many')")
	var smart playlistSummary
	if err := json.Unmarshal([]byte(post("", `{"name":"Rules","kind":"smart","definition":{"all":[{"is":{"loved":true}},{"gt":{"playCount":0}}]}}`, 201)), &smart); err != nil {
		t.Fatal(err)
	}
	post("", fmt.Sprintf(`{"name":"From rules","source_playlist_id":"%s","source_version":1}`, smart.ID), 201)
	check("SELECT array_agg(track_id)=ARRAY['old1'] FROM playlist_tracks WHERE playlist_id=(SELECT id FROM playlists WHERE name='From rules')")
	call("one", "DELETE", "playlists/q/tracks", `{"version":2,"track_ids":["old1","alt"]}`, 404)
	call("one", "DELETE", "playlists/q/tracks", `{"version":2,"track_ids":["old1","new1"]}`, 200)
	check("SELECT count(*)=259 AND bool_and(track_id NOT IN ('old1','new1')) FROM playlist_tracks WHERE playlist_id='q'")
}

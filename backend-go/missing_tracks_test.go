package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5"
)

func trackTransferFixture(t *testing.T, digest string) (*server, func(string, string, string, string, int) string, func(string, ...any)) {
	t.Helper()
	ctx, s := isolatedContractServer(t)
	_, err := s.db.Exec(ctx, `
		INSERT INTO users(id,username,password_hash,profile) VALUES
			('owner','owner','x','owner'),('one','one','x','user'),('two','two','x','user');
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES
			($1,'owner',now()+interval '1 hour'),($2,'one',now()+interval '1 hour'),($3,'two',now()+interval '1 hour');
		INSERT INTO libraries(id,name,enabled) VALUES
			('old','Old',true),('family','Family',true),('private','Private',true),
			('inactive','Inactive',false),('later','Later',true);
		INSERT INTO user_library_access(user_id,library_id) VALUES
			('owner','old'),('owner','private'),('owner','inactive'),('one','old'),('one','family'),
			('two','old'),('two','later');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,source_sha256,trashed)
			SELECT id,lib,id,1,1,id,id,jsonb_build_object('title','Song','album','Album','artists',ARRAY['Artist'],
				'duration_ms',1000,'status',status),digest,trashed FROM (VALUES
			('old1','old',$4,'available',false),('old2','old',$4,'available',false),
			('history','old','other','available',false),('nohash','old','','available',false),
			('match','family',$4,'available',false),('next','family','next','available',false),
			('alt','private','alt','available',false),('unhashed','private','','available',false),
			('in-trash','private',$4,'available',true),('absent','private',$4,'missing',false),
			('disabled','inactive',$4,'available',false)) AS fixture(id,lib,digest,status,trashed);
		INSERT INTO playlists(id,user_id,name) VALUES
			('p','one','First'),('q','one','Second'),('r','owner','Third'),('s','owner','Fourth'),
			('t','two','Last'),('u','two','Also');
		INSERT INTO playlist_tracks(playlist_id,track_id,position) VALUES
			('p','old1',1),('p','next',2),('p','old2',3),('p','match',4),
			('q','match',1),('q','next',2),('q','old1',3),
			('r','unhashed',1),('r','old1',2),('r','alt',3),('s','old1',1),('s','nohash',2),
			('t','old1',1),('u','old1',1);
		INSERT INTO user_track_state(user_id,track_id,loved,play_count,listened_ms,last_played_at) VALUES
			('one','old1',true,2,1400,'2026-02-01'),('one','old2',false,3,1600,'2026-01-01'),
			('one','match',false,1,500,'2026-01-05'),('one','history',false,1,600,'2026-01-01'),
			('owner','old1',true,5,3400,'2026-01-01'),('owner','alt',false,4,2000,'2026-03-01'),
			('two','old1',true,7,5000,'2026-01-01'),('two','nohash',true,1,800,'2026-01-01');
		INSERT INTO listening_sessions(id,user_id,track_id,started_at,reported_ms,counted) VALUES
			('00000000-0000-0000-0000-000000000001','one','old1',now(),700,true),
			('00000000-0000-0000-0000-000000000002','owner','old1',now(),100,false)`,
		pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), tokenHash("one"), tokenHash("two"), digest)
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	s.registerPersonal(mux)
	s.registerMusicTrash(mux)
	s.registerMusicManagement(mux)
	call := func(who, method, path, body string, want int) string {
		t.Helper()
		req := httptest.NewRequest(method, "/api/v1/"+path, strings.NewReader(body))
		req.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		req.Header.Set("X-Wildstring-Client", "web")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != want {
			t.Fatalf("%s %s %s got %d, want %d: %s", who, method, path, w.Code, want, w.Body.String())
		}
		return w.Body.String()
	}
	check := func(query string, args ...any) {
		t.Helper()
		var ok bool
		if err := s.db.QueryRow(ctx, query, args...).Scan(&ok); err != nil || !ok {
			t.Fatalf("expected %s %v: %v", query, args, err)
		}
	}
	return s, call, check
}

func TestPlaylistLibraryTransfer(t *testing.T) {
	ctx := t.Context()
	source := t.TempDir()
	data, err := os.ReadFile(filepath.Join("..", "tests", "fixtures", "audio", "silence.flac"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(source, "song.flac"), data, 0600); err != nil {
		t.Fatal(err)
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(data))
	s, call, check := trackTransferFixture(t, digest)
	call("owner", "DELETE", "libraries/old", "", 204)
	check(`SELECT count(*)=2 AND bool_and(version=2 AND ids='{match,next}') FROM (
		SELECT p.id,p.version,array_agg(pt.track_id ORDER BY pt.position) ids FROM playlists p JOIN playlist_tracks pt ON p.id=pt.playlist_id
		WHERE p.user_id='one' GROUP BY p.id) x`)
	check(`SELECT loved AND play_count=6 AND listened_ms=3500 AND last_played_at='2026-02-01'
		FROM user_track_state WHERE user_id='one' AND track_id='match'`)
	check(`SELECT count(*)=1 AND bool_and(id='00000000-0000-0000-0000-000000000001' AND track_id='match'
		AND counted AND reported_ms=700) FROM listening_sessions`)
	if got := call("one", "GET", "missing-tracks", "", 200); !strings.Contains(got, `"total":0`) {
		t.Fatal(got)
	}
	if got := call("owner", "GET", "playlists/r/tracks?include_unavailable=true", "", 200); !strings.Contains(got, `"total":2`) {
		t.Fatal(got)
	}
	call("owner", "PUT", "playlists/r/order", `{"version":2,"track_ids":["alt","unhashed"]}`, 200)
	var list struct {
		Items []object `json:"items"`
		Total int      `json:"total"`
	}
	body := call("owner", "GET", "missing-tracks?playlist_id=r", "", 200)
	if err = json.Unmarshal([]byte(body), &list); err != nil || list.Total != 1 || len(list.Items) != 1 || strings.Contains(body, digest) {
		t.Fatal(body, err)
	}
	item := list.Items[0]
	if item["title"] != "Song" || item["album"] != "Album" || fmt.Sprint(item["artists"]) != "[Artist]" ||
		item["duration_ms"] != float64(1000) || item["loved"] != true || item["play_count"] != float64(5) ||
		item["listened_ms"] != float64(3400) || item["position"] != float64(2) {
		t.Fatal(item)
	}
	path := "missing-tracks/" + item["id"].(string)
	if got := call("owner", "GET", "missing-tracks?playlist_id=favorites-owner", "", 200); !strings.Contains(got, `"id":"`+item["id"].(string)+`"`) {
		t.Fatal(got)
	}
	call("one", "PUT", path, `{"track_id":"match"}`, 404)
	for _, target := range []string{"match", "in-trash", "absent", "disabled"} {
		call("owner", "PUT", path, `{"track_id":"`+target+`"}`, 404)
	}
	call("owner", "PUT", path, `{"track_id":"alt"}`, 204)
	call("owner", "PUT", path, `{"track_id":"alt"}`, 404)
	check(`SELECT loved AND play_count=9 AND listened_ms=5400 AND last_played_at='2026-03-01'
		FROM user_track_state WHERE user_id='owner' AND track_id='alt'`)
	check(`SELECT count(*)=2 AND bool_and(position=1) FROM playlist_tracks WHERE playlist_id IN ('r','s') AND track_id='alt'`)
	check(`SELECT count(*)=1 FROM user_track_state WHERE user_id='owner' AND track_id IS NULL AND NOT loved`)
	call("owner", "DELETE", "playlists/s?version=3", "", 204)
	check(`SELECT count(*)=0 FROM user_track_state WHERE user_id='owner' AND track_id IS NULL`)
	if err := importMusic(ctx, s.db, s.media.Name(), "later", source); err != nil {
		t.Fatal(err)
	}
	check(`SELECT s.loved AND s.play_count=7 AND s.listened_ms=5000 AND
		(SELECT count(*)=2 FROM playlist_tracks WHERE track_id=t.id AND playlist_id IN ('t','u'))
		FROM user_track_state s JOIN tracks t ON t.id=s.track_id WHERE s.user_id='two' AND t.library_id='later' AND t.source_sha256=$1`, digest)
	check(`SELECT count(*)=1 AND bool_and(loved AND play_count=1) FROM user_track_state WHERE user_id='two' AND track_id IS NULL`)
}

func TestPlaylistTrashTransfer(t *testing.T) {
	s, call, check := trackTransferFixture(t, "hash")
	_, err := s.db.Exec(t.Context(), `
		UPDATE user_library_access SET role='manager' WHERE user_id='owner' AND library_id='old';
		UPDATE tracks SET trashed=true WHERE id IN ('old1','history');
		INSERT INTO music_trash(id,library_id,album_id,created_by,entries)
		VALUES('batch','old','album','owner','[{"track_id":"old1"}]')`)
	if err != nil {
		t.Fatal(err)
	}
	call("owner", "DELETE", "manage/library/trash/batch?library_id=old", "", 200)
	check(`SELECT array_agg(id ORDER BY id)='{history,nohash,old2}' FROM tracks WHERE library_id='old'`)
	// The other copy in the source library and the other trash entry are outside the purge.
	check(`SELECT count(*)=2 FROM user_track_state WHERE user_id='one' AND track_id IN ('old2','history')`)
	check(`SELECT array_agg(track_id ORDER BY position)='{match,next,old2}' FROM playlist_tracks WHERE playlist_id='p'`)
	check(`SELECT loved AND play_count=3 AND listened_ms=1900 FROM user_track_state WHERE user_id='one' AND track_id='match'`)
	check(`SELECT count(*)=1 AND bool_and(user_id='one' AND track_id='match') FROM listening_sessions`)
	// Neither of these users belongs to the library containing the matching file.
	check(`SELECT count(*)=2 AND bool_and(loved AND snapshot->>'source_sha256'='hash' AND snapshot->>'title'='Song')
		FROM user_track_state WHERE user_id IN ('owner','two') AND track_id IS NULL`)
	check(`SELECT position=2 AND missing_id IS NOT NULL FROM playlist_tracks WHERE playlist_id='r' AND track_id IS NULL`)
}

func TestPlaylistRemoveMissingTrack(t *testing.T) {
	s, call, check := trackTransferFixture(t, "hash")
	call("owner", "DELETE", "libraries/old", "", 204)
	entryPath := func(who, condition string) string {
		t.Helper()
		var id int64
		if err := s.db.QueryRow(t.Context(), `SELECT entry_id FROM user_track_state WHERE user_id=$1 AND `+condition, who).Scan(&id); err != nil {
			t.Fatal(err)
		}
		return fmt.Sprintf("missing-tracks/%d", id)
	}
	active := entryPath("one", "track_id='match'")
	call("one", "DELETE", active, "", 404)
	first := entryPath("owner", "track_id IS NULL AND loved")
	call("one", "DELETE", first, "", 404)
	call("one", "DELETE", first+"?playlist_id=r", "", 404)
	call("owner", "DELETE", first+"?playlist_id=favorites-two", "", 404)
	call("owner", "DELETE", first+"?playlist_id=", "", 422)
	call("owner", "DELETE", first+"?playlist_id=r", "", 204)
	call("owner", "DELETE", first+"?playlist_id=r", "", 404)
	check(`SELECT version=3 AND NOT EXISTS(SELECT FROM playlist_tracks WHERE playlist_id='r' AND missing_id IS NOT NULL)
		FROM playlists WHERE id='r'`)
	check(`SELECT loved AND version=2 FROM playlist_tracks pt JOIN playlists p ON p.id=pt.playlist_id
		JOIN user_track_state s ON s.entry_id=pt.missing_id WHERE p.id='s' AND pt.position=1`)
	call("owner", "DELETE", first+"?playlist_id=favorites-owner", "", 204)
	check(`SELECT NOT loved AND loved_at IS NULL AND play_count=5 FROM playlist_tracks pt JOIN user_track_state s ON s.entry_id=pt.missing_id
		WHERE pt.playlist_id='s' AND pt.position=1`)
	call("owner", "DELETE", first+"?playlist_id=s", "", 204)
	check(`SELECT count(*)=1 AND bool_and(snapshot->>'source_sha256' IS NULL) FROM user_track_state WHERE user_id='owner' AND track_id IS NULL`)
	onlyLoved := entryPath("two", "track_id IS NULL AND play_count=1")
	call("two", "DELETE", onlyLoved+"?playlist_id=favorites-two", "", 204)
	check(`SELECT count(*)=1 FROM user_track_state WHERE user_id='two'`)
	all := entryPath("two", "track_id IS NULL AND play_count=7")
	call("two", "DELETE", all, "", 204)
	call("two", "DELETE", all, "", 404)
	check(`SELECT count(*)=0 FROM user_track_state WHERE user_id='two'`)
	check(`SELECT count(*)=2 AND bool_and(version=3 AND NOT EXISTS(SELECT FROM playlist_tracks WHERE playlist_id=p.id))
		FROM playlists p WHERE user_id='two'`)
}

func TestPlaylistEntryUpgrade(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	_, err = tx.Exec(ctx, `
		CREATE TEMP TABLE user_track_state(user_id text,track_id text,loved boolean,PRIMARY KEY(user_id,track_id));
		CREATE TEMP TABLE playlist_tracks(playlist_id text,track_id text,position integer,PRIMARY KEY(playlist_id,track_id));
		INSERT INTO user_track_state VALUES('user','song',true);
		INSERT INTO playlist_tracks VALUES('list','song',3);`+missingTrackMigration)
	if err != nil {
		t.Fatal(err)
	}
	var preserved bool
	if err := tx.QueryRow(ctx, `SELECT s.loved AND pt.position=3 AND pt.entry_id IS NOT NULL AND s.entry_id IS NOT NULL
		FROM user_track_state s JOIN playlist_tracks pt USING(track_id) WHERE s.user_id='user' AND pt.playlist_id='list'`).Scan(&preserved); err != nil || !preserved {
		t.Fatal(preserved, err)
	}
}

package main

import (
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestSQLiteMusicExtras(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	src, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer src.Close()
	src.SetMaxOpenConns(1)
	data := t.TempDir()
	imp := sqliteImporter{opts: sqliteImportOptions{dataDir: data, mediaDir: s.media.Name(), dryRun: true}, sdb: src,
		libRoots: map[string]string{"library": data}, trackDirs: map[string]string{"a": filepath.Join(data, "Artist", "专辑🙂"), "b": data},
		userIDs: map[string]bool{"owner": true, "other": true}}
	art := makeTestJPEG(t, 16, 16)
	digest := fmt.Sprintf("%x", sha256.Sum256(art))
	folder := filepath.Join(data, "Artist", "专辑🙂", portableDir)
	if err = os.MkdirAll(folder, 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(folder, "cover.jpg"), art, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(filepath.Join(data, "providers"), 0700); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(data, "providers", ".env"), []byte(`{"session":"synthetic","api_key":"unrelated"}`), 0600); err != nil {
		t.Fatal(err)
	}
	_, err = src.ExecContext(ctx, `
        CREATE TABLE provider_seen(track_id TEXT PRIMARY KEY);
        INSERT INTO provider_seen VALUES('a');
        CREATE TABLE recommendation_preferences(user_id,library_id,version,use_ai,use_lastfm,count,connection_id,sources,lastfm_tags,external_enabled,external_refresh_days,external_sources,external_use_ai,external_call_limit,daily_enabled,daily_time);
        INSERT INTO recommendation_preferences VALUES('owner','library',9,0,1,15,'local','["discovery","revisit","apple_music_charts","listenbrainz_artists"]','["Jazz"]',1,3,'["lastfm_charts","apple_music_charts"]',0,6,1,'16:15');
        CREATE TABLE recommendation_feedback(user_id,event_id,library_id,track_id,action,artists,created_at);
        INSERT INTO recommendation_feedback VALUES('owner','8ab9d546-3b6d-45d9-9e5d-9fbe51b72682','library','a','less_artist','["Artist"]','2026-11-11T10:00:00Z');
        CREATE TABLE recommendation_external_feedback(user_id,library_id,external_id,action,updated_at,item);
        INSERT INTO recommendation_external_feedback VALUES('owner','library','x','want','2026-11-12T10:00:00Z','{"title":"External"}');
        CREATE TABLE album_metadata(library_id,album_id,description,version,updated_at);
        INSERT INTO album_metadata VALUES('library','album','Independent description',4,'2026-10-01T10:00:00Z');
        CREATE TABLE playback_gain_settings(user_id,mode,preamp_db,prevent_clipping,version);
        INSERT INTO playback_gain_settings VALUES('owner','album',-1.5,1,7);
        CREATE TABLE playback_gain_adjustments(user_id,scope,target_id,gain_db,version);
        INSERT INTO playback_gain_adjustments VALUES('owner','track','a',2.5,5);
        CREATE TABLE users(id); INSERT INTO users VALUES('owner'),('other');
        CREATE TABLE tracks(id,library_id,path,size_bytes,mtime_ns);
        INSERT INTO tracks VALUES('a','library','Artist/专辑🙂/Disc 1/Track.mp3',25,990),('b','library','other.mp3',25,990);
        CREATE TABLE library_job_owners(kind,id,user_id,library_id);
        INSERT INTO library_job_owners VALUES('loudness_analysis','a','owner','library'),('loudness_analysis','b','owner','library');
        CREATE TABLE loudness_analysis(track_id,file_version,track_gain,track_peak,status,error,updated_at);
        INSERT INTO loudness_analysis VALUES('a','743c1a7a178d23ee0a0d48673422a917d30df4570938066c5035a8214aee810d',-2.5,0.8,'completed',NULL,1777777777),('b','stale',1.5,0.3,'completed',NULL,1777777777);
        CREATE TABLE lastfm_users(user_id,username,credential_ref,scrobble,now_playing,version,needs_auth,enabled_since);
        INSERT INTO lastfm_users VALUES('owner','Listener','session',1,0,5,0,1777777777),('other','Other','missing',0,1,2,0,1777777777);
        CREATE TABLE artwork_choices(track_id,filename,mode,version,source_url);
        CREATE TABLE lyric_candidates(id,track_id,normalized,source_id,source_url);
        CREATE TABLE edit_history(id,library_id,object_kind,object_id,user_id,source,source_ref,before_version,after_version,before_snapshot,after_snapshot,summary,created_at);
        INSERT INTO edit_history VALUES('lyrics','library','track_lyrics','a','owner','restore','ref',3,4,'{"text":null}','{"text":"test"}','{"after_line_count":1}','2026-10-07T00:00:00Z');
    `)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = src.ExecContext(ctx, "INSERT INTO artwork_choices VALUES('a',?,'chosen',2,NULL)", digest); err != nil {
		t.Fatal(err)
	}
	if err = os.Mkdir(filepath.Join(folder, "covers"), 0700); err != nil {
		t.Fatal(err)
	}
	old := makeTestJPEG(t, 18, 18)
	key := fmt.Sprintf("%x", sha256.Sum256(old))
	if err = os.WriteFile(filepath.Join(folder, "covers", key+".jpg"), old, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = src.ExecContext(ctx, `INSERT INTO edit_history VALUES('cover','library','cover','album','owner','manual',null,null,null,?,'{"tracks":[{"track_id":"a","filename":null}]}','{"tracks_updated":1}','2026-10-08T00:00:00Z')`, fmt.Sprintf(`{"tracks":[{"track_id":"a","filename":%q}]}`, key)); err != nil {
		t.Fatal(err)
	}
	if err = imp.migrateEditHistory(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if err = imp.migrateMusicExtras(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if files, err := os.ReadDir(s.media.Name()); err != nil || len(files) > 0 {
		t.Fatal("dry run wrote media or credentials")
	}
	imp.opts.dryRun = false
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if _, err = tx.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner'),('other','other','x','user');
        INSERT INTO libraries(id,name) VALUES('library','Music');
 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','library','manager');
        INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
            VALUES('a','library','new.mp3',25,1010,'a','a','{"status":"available","title":"a","duration_ms":5000,"album":"Album","album_id":"album","description":"Track text","format":"mp3"}'),
            ('b','library','other.mp3',25,991,'b','b','{"status":"available","title":"b","duration_ms":5000,"format":"mp3"}');`); err != nil {
		t.Fatal(err)
	}
	if err = imp.migrateEditHistory(ctx, tx); err != nil {
		t.Fatal(err)
	}
	if err = imp.migrateMusicExtras(ctx, tx); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if err := s.enqueueNewProviderTracks(ctx, time.Now(), &providerAutoScan{}); err != nil {
		t.Fatal(err)
	}
	var queued string
	if err := s.db.QueryRow(ctx, "SELECT coalesce(string_agg(track_id, ',' ORDER BY track_id),'') FROM music_provider_jobs").Scan(&queued); err != nil || queued != "b" {
		t.Fatalf("only unseen track b should be queued, got %q, err=%v", queued, err)
	}
	owner := user{ID: "owner", Profile: "owner", Enabled: true}
	history := httptest.NewRequest("GET", "/history?kind=track_lyrics", nil)
	history.SetPathValue("track", "a")
	response := httptest.NewRecorder()
	if err = s.listTrackHistory(response, history, owner); err != nil {
		t.Fatal(err)
	}
	var result struct {
		Items []object `json:"items"`
	}
	if err = json.Unmarshal(response.Body.Bytes(), &result); err != nil || len(result.Items) != 1 {
		t.Fatal("missing migrated lyric history", err)
	}
	entry := result.Items[0]
	if entry["source"] != "restore" || entry["source_ref"] != "ref" || entry["before_version"] != float64(3) || entry["after_version"] != float64(4) || entry["summary"].(map[string]any)["after_line_count"] != float64(1) {
		t.Fatal("incomplete edit history", entry)
	}
	history = httptest.NewRequest("GET", "/history/cover?target=before", nil)
	history.SetPathValue("album", "album")
	history.SetPathValue("entry", "cover")
	response = httptest.NewRecorder()
	if err = s.getAlbumHistoryCover(response, history, owner); err != nil || response.Body.String() != string(old) {
		t.Fatal("missing historical artwork", err)
	}
	prefs, err := loadRecommendations(ctx, s.db, owner, "library")
	if err != nil || prefs.Version != 9 || !prefs.UseLastFM || len(prefs.Sources) != 4 || !prefs.DailyEnabled || prefs.DailyTime != "16:15" {
		t.Fatal("preferences", err)
	}
	update := httptest.NewRequest("PUT", "/api/v1/recommendations/preferences", strings.NewReader(`{"version":9,"count":12}`))
	update.Header.Set("X-Wildstring-Library", "library")
	if err := s.saveRecommendationPreferences(httptest.NewRecorder(), update, owner); err != nil {
		t.Fatal("editing imported settings", err)
	}
	saved, err := loadRecommendations(ctx, s.db, owner, "library")
	if err != nil || saved.Count != 12 || !slices.Equal(saved.Sources, prefs.Sources) || !slices.Equal(saved.ExternalSources, []string{"lastfm_charts", "apple_music_charts"}) {
		t.Fatal("imported sources changed", saved, err)
	}
	var ok bool
	if err = s.db.QueryRow(ctx, `SELECT
        EXISTS(SELECT 1 FROM music_recommendation_feedback WHERE artists->>0='Artist' AND action='less_artist') AND
        EXISTS(SELECT 1 FROM music_recommendation_external_feedback WHERE item->>'title'='External' AND action='want') AND
        EXISTS(SELECT 1 FROM music_gain_settings WHERE prevent_clipping AND preamp_db=-1.5 AND version=7) AND
        EXISTS(SELECT 1 FROM music_gain_adjustments WHERE target_id='a' AND gain_db=2.5 AND version=5) AND
        EXISTS(SELECT 1 FROM music_loudness WHERE track_id='a' AND file_version=$1 AND track_gain=-2.5) AND
        EXISTS(SELECT 1 FROM music_loudness WHERE track_id='b' AND file_version='stale') AND
        EXISTS(SELECT 1 FROM go_lastfm_accounts WHERE user_id='other' AND needs_auth) AND
        NOT EXISTS(SELECT 1 FROM go_lastfm_outbox)`, musicFileVersion(trackRecord{RelativePath: "new.mp3", Size: 25, Mtime: 1010})).Scan(&ok); err != nil || !ok {
		t.Fatal("missing music settings or incorrect file version", err)
	}
	var ref string
	if err = s.db.QueryRow(ctx, `SELECT credential FROM go_lastfm_accounts WHERE user_id='owner' AND NOT needs_auth AND scrobble AND NOT now_playing`).Scan(&ref); err != nil {
		t.Fatal(err)
	}
	if b, err := s.media.ReadFile(ref); err != nil || string(b) != `"synthetic"` {
		t.Fatal("expected only the account's session credential")
	}
	req := httptest.NewRequest("GET", "/api/v1/albums/album", nil)
	req.SetPathValue("album", "album")
	w := httptest.NewRecorder()
	if err = s.album(w, req, owner); err != nil {
		t.Fatal(err)
	}
	var album object
	if err = json.Unmarshal(w.Body.Bytes(), &album); err != nil || album["description"] != "Independent description" || album["metadata_version"] != float64(4) {
		t.Fatal("album detail", err)
	}
	w = httptest.NewRecorder()
	if err = s.getMusicAlbumMetadata(w, httptest.NewRequest("GET", "/api/v1/manage/metadata/albums?album_id=album", nil), owner); err != nil {
		t.Fatal(err)
	}
	if err = json.Unmarshal(w.Body.Bytes(), &album); err != nil || album["description"] != "Independent description" || album["album_metadata_version"] != float64(4) {
		t.Fatal("album management", err)
	}
	req = httptest.NewRequest("GET", "/api/v1/tracks/a/cover", nil)
	req.SetPathValue("track", "a")
	w = httptest.NewRecorder()
	if err = s.cover(w, req, owner); err != nil || w.Code != 200 || w.Body.Len() == 0 {
		t.Fatal("sidecar cover", err)
	}
}

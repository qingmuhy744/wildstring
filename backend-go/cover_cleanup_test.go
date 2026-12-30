package main

import (
	"bytes"
	"fmt"
	"image/jpeg"
	"io"
	"os"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
)

func TestCoverThumbnailRebuildsTruncatedCacheAtomically(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := server{media: root}
	key := tokenHash(root.Name())[:32]
	path := coverCacheDir + "/" + key + ".jpg"
	art := makeTestJPEG(t, 96, 96)
	truncated := art[:len(art)-20]
	if err := publishPortableAsset(root, path, truncated); err != nil {
		t.Fatal(err)
	}
	// A concurrent reader that opened the old inode must never see the replacement.
	reader, err := root.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	if err := root.WriteFile("original.jpg", art, 0600); err != nil {
		t.Fatal(err)
	}
	original, err := root.Open("original.jpg")
	if err != nil {
		t.Fatal(err)
	}
	defer original.Close()
	got, err := s.coverThumbnail(t.Context(), original, key, 96)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := jpeg.Decode(bytes.NewReader(got)); err != nil {
		t.Fatal("served truncated JPEG", err)
	}
	if data, err := root.ReadFile(path); err != nil || !bytes.Equal(got, data) {
		t.Fatal("cache was not repaired", err)
	}
	if data, err := io.ReadAll(reader); err != nil || !bytes.Equal(data, truncated) {
		t.Fatal("replacement modified a concurrent reader's bytes", err)
	}
}

func TestCoverCachePrunesExpiredThenOldest(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	s := server{media: root}
	now := time.Now()
	for name, age := range map[string]time.Duration{
		"expired.jpg": coverCacheRetention + time.Hour, "older.jpg": 2 * time.Hour, "newer.jpg": time.Hour,
		".stage-abandoned": coverWriteGrace + time.Hour, ".stage-pending": time.Minute,
	} {
		path := coverCacheDir + "/" + name
		if err := publishPortableAsset(root, path, []byte("data")); err != nil {
			t.Fatal(err)
		}
		if err := root.Chtimes(path, now.Add(-age), now.Add(-age)); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.pruneCoverCache(t.Context(), now, coverCacheLimit); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"expired.jpg", ".stage-abandoned"} {
		if _, err := root.Stat(coverCacheDir + "/" + name); !os.IsNotExist(err) {
			t.Fatalf("did not expire %s: %v", name, err)
		}
	}
	if _, err := root.Stat(coverCacheDir + "/older.jpg"); err != nil {
		t.Fatal("active thumbnail expired", err)
	}
	if err := s.pruneCoverCache(t.Context(), now, 4); err != nil {
		t.Fatal(err)
	}
	if _, err := root.Stat(coverCacheDir + "/older.jpg"); !os.IsNotExist(err) {
		t.Fatal("least recently used thumbnail retained", err)
	}
	for _, name := range []string{"newer.jpg", ".stage-pending"} {
		if _, err := root.Stat(coverCacheDir + "/" + name); err != nil {
			t.Fatalf("lost %s: %v", name, err)
		}
	}
}

func TestProviderCoverCleanupPreservesReferences(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	now := time.Now()
	old := now.Add(-coverWriteGrace - time.Hour)
	// Give every independent reference a distinct file, so none can mask another.
	var paths []string
	for i := 1; i <= 13; i++ {
		paths = append(paths, fmt.Sprintf("provider-covers/%032x.jpg", i))
	}
	paths = append(paths, "provider-covers/unknown.txt")
	orphans := []string{fmt.Sprintf("provider-covers/%064x.jpg", 16), fmt.Sprintf("provider-covers/reuse-%032x", 14)}
	recent := fmt.Sprintf("provider-covers/%032x.jpg", 15)
	for _, path := range append(paths, orphans...) {
		if err := publishPortableAsset(s.media, path, []byte("art")); err != nil {
			t.Fatal(err)
		}
		if err := s.media.Chtimes(path, old, old); err != nil {
			t.Fatal(err)
		}
	}
	if err := publishPortableAsset(s.media, recent, []byte("new")); err != nil {
		t.Fatal(err)
	}
	_, err := s.db.Exec(ctx, `
	 INSERT INTO users(id,username,password_hash,profile) VALUES('u','u','','owner');
	 INSERT INTO libraries(id,name) VALUES('m','Music');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,cover_path)
	   VALUES('t','m','t.mp3',1,1,'t','t','{}',($1::text[])[1]);
	 INSERT INTO music_cover_overrides(track_id,original_path) VALUES('t',($1::text[])[2]);
	 INSERT INTO track_edit_history(id,track_id,library_id,actor_id,action,before_state,after_state)
	   VALUES('h','t','m','u','track_metadata',jsonb_build_object('cover',jsonb_build_object('path',($1::text[])[3])),
	      jsonb_build_object('cover',jsonb_build_object('path',($1::text[])[4])));
	 INSERT INTO album_edit_history(id,album_id,library_id,actor_id,action,before_state,after_state)
	   VALUES('a','album','m','u','cover',jsonb_build_object('tracks',jsonb_build_array(jsonb_build_object('filename',($1::text[])[5]))),
	      jsonb_build_object('tracks',jsonb_build_array(jsonb_build_object('filename',($1::text[])[6]))));
	 INSERT INTO podcast_shows(id,title,metadata) VALUES('show','Show','{}');
	 INSERT INTO podcast_library_shows(library_id,show_id,cover_path) VALUES('family','show',($1::text[])[13]);
	 INSERT INTO go_agent_cover_drafts(id,user_id,title,suggestion_id,candidate_digest,source_track_id,source_version,
	    provider,release_id,targets,image_path,image_sha256,preview_digest,before_values,revert_values)
	   VALUES('d','u','cover','sid','digest','t',1,'demo','',jsonb_build_array(jsonb_build_object('cover_path',($1::text[])[7])),
	    ($1::text[])[8],'sha','preview','{}',jsonb_build_object('applied_path',($1::text[])[9],
	    'targets',jsonb_build_array(jsonb_build_object('cover_path',($1::text[])[10]))));
	 INSERT INTO go_agent_drafts(id,user_id,title,kind,payload,revert_values)
	   VALUES('batch','u','Batch','metadata_batch','{}',jsonb_build_object('cover',jsonb_build_object('applied_path',($1::text[])[11],
	    'targets',jsonb_build_array(jsonb_build_object('cover_path',($1::text[])[12])))))`, pgx.QueryExecModeSimpleProtocol, paths)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.pruneProviderCovers(ctx, now); err != nil {
		t.Fatal(err)
	}
	for _, path := range append(paths, recent) {
		if _, err := s.media.Stat(path); err != nil {
			t.Errorf("lost %s: %v", path, err)
		}
	}
	for _, path := range orphans {
		if _, err := s.media.Stat(path); !os.IsNotExist(err) {
			t.Errorf("orphan %s retained: %v", path, err)
		}
	}
}

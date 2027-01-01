package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"image"
	"image/jpeg"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func portableTracks(t *testing.T, paths ...string) (context.Context, *server) {
	t.Helper()
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('music','Music');
		INSERT INTO music_album_metadata VALUES('music','album','专辑简介',3,now())`); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile("art.jpg", makeTestJPEG(t, 8, 8), 0600); err != nil {
		t.Fatal(err)
	}
	for _, path := range paths {
		if err := publishPortableAsset(s.media, path, []byte(path)); err != nil {
			t.Fatal(err)
		}
		info, err := s.media.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := s.db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata,lyrics,cover_path)
			VALUES($1,'music',$1,$2,$3,'song','song','{"status":"available","album_id":"album","description":"曲目简介"}',
			'{"kind":"synced","format":"lrc","lines":[{"text":"合成歌词","time_ms":300}]}','art.jpg')`, path, info.Size(), info.ModTime().UnixNano()); err != nil {
			t.Fatal(err)
		}
	}
	return ctx, s
}

func portableFiles(t *testing.T, s *server, folder string) map[string]string {
	t.Helper()
	assets := map[string]string{}
	dir := filepath.Join(folder, portableDir)
	err := fs.WalkDir(s.media.FS(), dir, func(path string, entry fs.DirEntry, err error) error {
		if err != nil || entry.IsDir() {
			return err
		}
		data, err := s.media.ReadFile(path)
		assets[strings.TrimPrefix(path, dir+"/")] = string(data)
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return assets
}

func TestMusicPortableRefreshFolders(t *testing.T) {
	ctx, s := portableTracks(t, "one.wav", "Cd1/two.wav", "A%_/three.wav", "A%_/dIsC -_2/four.wav",
		"A%_/碟-3/five.wav", "A%_/Disk4/six.wav", "./A%_//seven.wav", "A%_/Disk4/../eight.wav",
		`A%_\literal/nine.wav`, "A%_/DiſK5/ten.wav", "A%_/Disk4/CD1/nested.wav", "A%_/other/other.wav", "a%_/lower.wav", "ABC/sibling.wav")
	if _, err := s.db.Exec(ctx, `UPDATE tracks SET cover_path=NULL WHERE id='A%_/three.wav'`); err != nil {
		t.Fatal(err)
	}
	if _, err := s.writeMusicPortable(ctx, "music", nil); err != nil {
		t.Fatal(err)
	}
	targets := []string{"one.wav", "A%_/dIsC -_2/four.wav", `A%_\literal/nine.wav`}
	want := map[string]map[string]string{}
	for _, id := range targets {
		folder := musicAlbumFolder(id)
		want[folder] = portableFiles(t, s, folder)
		if err := s.media.RemoveAll(filepath.Join(folder, portableDir)); err != nil {
			t.Fatal(err)
		}
	}
	if want["."]["cover.jpg"] == "" || !strings.Contains(want["."]["manifest.json"], "曲目简介") ||
		!strings.Contains(want["A%_"]["manifest.json"], "covers/") || !strings.Contains(want["A%_"]["manifest.json"], "lyric_bundle_file") {
		t.Fatal("full export missing cover, lyrics or track description")
	}
	// A full-library fetch would try to decode this unrelated override as an object.
	if _, err := s.db.Exec(ctx, `INSERT INTO music_metadata(track_id,observed,overrides)
		VALUES('A%_/other/other.wav','{}','[]')`); err != nil {
		t.Fatal(err)
	}
	untouched := []string{"A%_/Disk4", "A%_/other", "a%_", "ABC"}
	for _, folder := range untouched {
		if err := s.media.WriteFile(filepath.Join(folder, portableDir, "manifest.json"), []byte("unchanged"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, id := range targets {
		s.refreshMusicPortable(ctx, id)
	}
	for folder, files := range want {
		if !maps.Equal(portableFiles(t, s, folder), files) {
			t.Fatalf("partial export differs from full export in %q", folder)
		}
	}
	var description string
	if err := s.db.QueryRow(ctx, `SELECT description FROM music_album_metadata WHERE library_id='music' AND album_id='album' AND version=3`).Scan(&description); err != nil || description != "专辑简介" {
		t.Fatalf("album description changed: %q, %v", description, err)
	}
	if _, err := s.db.Exec(ctx, "UPDATE tracks SET trashed=true"); err != nil {
		t.Fatal(err)
	}
	s.refreshMusicPortable(ctx, targets...)
	for folder := range want {
		if _, err := s.media.Stat(filepath.Join(folder, portableDir)); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("stale sidecar in %q: %v", folder, err)
		}
	}
	for _, folder := range untouched {
		if portableFiles(t, s, folder)["manifest.json"] != "unchanged" {
			t.Fatalf("unexpected write to %q", folder)
		}
	}
}

func TestMusicPortableConcurrentRefresh(t *testing.T) {
	ctx, s := portableTracks(t, "A/one.wav", "B/two.wav")
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	// Hold A's digest upsert mid-export, without blocking reads or writes in B.
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	if _, err := tx.Exec(ctx, `INSERT INTO music_portable_hashes VALUES('A/one.wav',0,0,'')`); err != nil {
		t.Fatal(err)
	}
	const rounds = 4
	const concurrent = 1 + 3*rounds
	done := make(chan error, concurrent)
	write := func(folders map[string]bool) {
		_, err := s.writeMusicPortable(ctx, "music", folders)
		done <- err
	}
	go write(map[string]bool{"A": true})
	for {
		var blocked bool
		if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))`).Scan(&blocked); err != nil {
			t.Fatal(err)
		}
		if blocked {
			break
		}
		time.Sleep(time.Millisecond)
	}
	go write(map[string]bool{"B": true})
	wait := func() {
		t.Helper()
		select {
		case err := <-done:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal("portable export blocked")
		}
	}
	wait()
	if portableFiles(t, s, "B")["manifest.json"] == "" {
		t.Fatal("B did not finish while A was blocked")
	}
	for range rounds {
		go write(map[string]bool{"A": true})
		go write(map[string]bool{"B": true, "A": true})
		go write(nil)
	}
	if err := tx.Rollback(ctx); err != nil {
		t.Fatal(err)
	}
	for range concurrent {
		wait()
	}
	a, b := portableFiles(t, s, "A"), portableFiles(t, s, "B")
	if _, err := s.writeMusicPortable(ctx, "music", nil); err != nil {
		t.Fatal(err)
	}
	if !maps.Equal(a, portableFiles(t, s, "A")) || !maps.Equal(b, portableFiles(t, s, "B")) {
		t.Fatal("concurrent exports left inconsistent files")
	}
	portablePublishMu.Lock()
	defer portablePublishMu.Unlock()
	if len(portablePublishLocks) != 0 {
		t.Fatalf("unused publish locks retained: %v", portablePublishLocks)
	}
}

func TestMusicPortableRoundTrip(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, "INSERT INTO libraries(id,name) VALUES('portable','Portable fixture')"); err != nil {
		t.Fatal(err)
	}
	source, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer source.Close()
	audio := rssFixtureWAV()
	hash := sha256.Sum256(audio)
	digest := hex.EncodeToString(hash[:])
	folder := filepath.Join("Album", portableDir)
	trackName := filepath.Join("Album", "CD1", "original.wav")
	if err := source.MkdirAll(filepath.Dir(trackName), 0700); err != nil {
		t.Fatal(err)
	}
	if err := source.WriteFile(trackName, audio, 0600); err != nil {
		t.Fatal(err)
	}
	var cover bytes.Buffer
	if err := jpeg.Encode(&cover, image.NewRGBA(image.Rect(0, 0, 8, 8)), nil); err != nil {
		t.Fatal(err)
	}
	coverHash := sha256.Sum256(cover.Bytes())
	lyricName := "lyrics/" + digest + ".json"
	if err := publishPortableAsset(source, filepath.Join(folder, lyricName), []byte(`{"schema":"wildstring.sidecar.lyrics.v1",
	 "kind":"synced","format":"lrc","lines":[{"text":"Portable fixture","time_ms":300,"words":[{"text":"Portable","start_ms":300,"end_ms":900}]}],
	 "layers":{"translation":[{"text":"合成歌词","time_ms":300}]}}`)); err != nil {
		t.Fatal(err)
	}
	if err := publishPortableAsset(source, filepath.Join(folder, "cover.jpg"), cover.Bytes()); err != nil {
		t.Fatal(err)
	}
	entry := object{"sha256": digest, "title": "Portable track", "artists": []string{"Artist"},
		"album": "Manifest album", "locked_fields": []string{"title"}, "lyric_bundle_file": lyricName,
		"description": "<script>unsafe()</script>", "track_number": 4, "external_ids": object{"recording": "synthetic-recording"}}
	writeManifest := func() {
		t.Helper()
		manifest := object{"schema": musicPortableType, "tracks": []object{entry}, "cover_sha256": hex.EncodeToString(coverHash[:])}
		payload, err := json.Marshal(manifest)
		if err != nil {
			t.Fatal(err)
		}
		if err := publishPortableAsset(source, filepath.Join(folder, "manifest.json"), payload); err != nil {
			t.Fatal(err)
		}
	}
	writeManifest()
	info, err := source.Stat(trackName)
	if err != nil {
		t.Fatal(err)
	}
	review, err := s.stageMusicReview(ctx, source, "portable", "source", trackName, info, nil)
	if err != nil || review != nil {
		t.Fatalf("complete manifest should avoid review: %v, %v", review, err)
	}
	doImport := func() {
		t.Helper()
		if err := importMusic(ctx, s.db, s.media.Name(), "portable", source.Name()); err != nil {
			t.Fatal(err)
		}
	}
	doImport()
	id := importID("portable", source.Name(), trackName)
	var metadata, lyrics json.RawMessage
	var version int
	var managed, coverPath string
	readTrack := func() {
		t.Helper()
		if err := s.db.QueryRow(ctx, "SELECT t.metadata,t.lyrics,coalesce(t.cover_path,''),t.relative_path,m.version FROM tracks t JOIN music_metadata m ON m.track_id=t.id WHERE t.id=$1",
			id).Scan(&metadata, &lyrics, &coverPath, &managed, &version); err != nil {
			t.Fatal(err)
		}
	}
	readTrack()
	decoded := providerMetadata(metadata)
	if decoded["title"] != "Portable track" || decoded["album"] != "Manifest album" || decoded["description"] != "" ||
		decoded["track_number"] != float64(4) || coverPath == "" || providerMetadata(lyrics)["source"] != "wildstring-sidecar" {
		t.Fatalf("unexpected restore %s %s %s", metadata, lyrics, coverPath)
	}
	originalVersion := version
	doImport()
	readTrack()
	if version != originalVersion {
		t.Fatalf("identical manifest changed metadata version %d -> %d", originalVersion, version)
	}
	count, err := s.writeMusicPortable(ctx, "portable", nil)
	if err != nil || count != 1 {
		t.Fatalf("export returned %d, %v", count, err)
	}
	roundTrip := readMusicPortable(s.media, managed, digest)
	if roundTrip == nil || roundTrip.Locked["title"] != "Portable track" || len(roundTrip.Cover) == 0 ||
		roundTrip.Lyrics == nil || lyricQuality(*roundTrip.Lyrics).Level != 5 {
		t.Fatalf("portable asset round-trip failed: %v", roundTrip)
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = saveMetadataEdit(ctx, tx, id, version, map[string]any{"title": "User title"}, trackRecord{RelativePath: managed}); err != nil {
		tx.Rollback(ctx)
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	entry["album"] = "Manifest album updated"
	writeManifest()
	doImport()
	readTrack()
	decoded = providerMetadata(metadata)
	if decoded["title"] != "User title" || decoded["album"] != "Manifest album updated" {
		t.Fatalf("scan overwrote local selection: %s", metadata)
	}
	if err := source.Remove(filepath.Join(folder, "manifest.json")); err != nil {
		t.Fatal(err)
	}
	doImport()
	readTrack()
	if current := providerMetadata(metadata); current["title"] != "User title" || current["album"] == "Manifest album updated" || coverPath != "" ||
		providerMetadata(lyrics)["source"] == "wildstring-sidecar" {
		t.Fatalf("removed sidecar not restored safely: %s %s %s", metadata, lyrics, coverPath)
	}
	audioAfter, err := source.ReadFile(trackName)
	if err != nil || !bytes.Equal(audio, audioAfter) {
		t.Fatal("read-only audio source changed")
	}
}

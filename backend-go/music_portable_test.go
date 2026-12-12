package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"image"
	"image/jpeg"
	"os"
	"path/filepath"
	"testing"
)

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

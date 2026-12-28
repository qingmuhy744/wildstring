package main

import (
	"bytes"
	"encoding/json"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestMusicCueLosslessIntake(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	dir := t.TempDir()
	name := filepath.Join(dir, "image.wav")
	if err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=2", "-ac", "2", "-c:a", "pcm_s24le", name).Run(); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(name)
	if err != nil {
		t.Fatal(err)
	}
	cue := []byte(`PERFORMER "合成艺人"
TITLE "合成整轨"
FILE "image.wav" WAVE
  TRACK 01 AUDIO
    TITLE "第一曲"
    INDEX 01 00:00:00
  TRACK 02 AUDIO
    TITLE "第二曲"
    INDEX 00 00:00:70
    INDEX 01 00:01:00
`)
	if err = os.WriteFile(filepath.Join(dir, "image.cue"), cue, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','unused','owner');
	 INSERT INTO libraries(id,name) VALUES('music','Conversion fixture'); INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','music','manager')`); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_sources(id,library_id,root) VALUES('synthetic','music',$1)`, dir); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.Exec(ctx, `INSERT INTO music_jobs(id,library_id,user_id,kind,full_scan,source_id,source_path)
	 VALUES('cue-job','music','owner','import',false,'synthetic','image.wav')`); err != nil {
		t.Fatal(err)
	}
	if err = s.workMusicJob(ctx); err != nil {
		t.Fatal(err)
	}
	rows, err := s.db.Query(ctx, `SELECT metadata,relative_path FROM tracks WHERE library_id='music' ORDER BY (metadata->>'track_number')::int`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	count := 0
	for rows.Next() {
		count++
		var value json.RawMessage
		var path string
		if err = rows.Scan(&value, &path); err != nil {
			t.Fatal(err)
		}
		metadata := providerMetadata(value)
		if metadata["format"] != "flac" || metadata["track_number"] != float64(count) || metadata["duration_ms"] != float64(1000) {
			t.Fatalf("invalid split %d: %s", count, value)
		}
		if metadata["title"] != []string{"第一曲", "第二曲"}[count-1] {
			t.Fatalf("unexpected CUE title %s", value)
		}
		file, err := s.media.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		probed, err := probeMusicPCM(ctx, file, "flac")
		file.Close()
		if err != nil || probed != (musicPCM{Rate: 44100, Channels: 2, Bits: 24}) {
			t.Fatalf("changed PCM parameters %v, %v", probed, err)
		}
	}
	if err = rows.Err(); err != nil {
		t.Fatal(err)
	}
	if count != 2 {
		t.Fatalf("published %d tracks", count)
	}
	archives, err := fs.ReadDir(s.media.FS(), "converted-sources")
	if err != nil || len(archives) != 1 {
		t.Fatalf("archive not preserved: %v %v", archives, err)
	}
	base := filepath.Join("converted-sources", archives[0].Name())
	copied, err := s.media.ReadFile(filepath.Join(base, "original.wav"))
	if err != nil || !bytes.Equal(copied, original) {
		t.Fatal("archived source changed")
	}
	stagedCue, err := s.media.ReadFile(filepath.Join(base, "source.cue"))
	if err != nil || !bytes.Equal(stagedCue, cue) {
		t.Fatal("archived CUE changed")
	}
	source, err := os.ReadFile(name)
	if err != nil || !bytes.Equal(source, original) {
		t.Fatal("read-only source was changed")
	}
}

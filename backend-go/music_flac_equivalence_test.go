package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestMusicFLACEquivalent(t *testing.T) {
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	dir := t.TempDir()
	old := filepath.Join(dir, "old.flac")
	updated := filepath.Join(dir, "updated.flac")
	changed := filepath.Join(dir, "changed.flac")
	if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-metadata", "title=Old title", "-metadata", "VERSION=人工剪辑", "-metadata", "PARTNUMBER=2", "-c:a", "flac", old).CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	if out, err := exec.Command("ffmpeg", "-v", "error", "-i", old, "-map", "0:a:0", "-c:a", "copy", "-metadata", "title=New title", "-metadata", "VERSION=", "-metadata", "SUBTITLE=原版", "-metadata", "PARTNUMBER=1", updated).CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=800:duration=1", "-metadata", "title=New title", "-c:a", "flac", changed).CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	a, err := os.Open(old)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	b, err := os.Open(updated)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	effective := object{"title": "Old title", "version": "人工剪辑", "part_number": 2}
	changes, reason := musicFLACEquivalent(context.Background(), a, b, effective)
	if reason != "" {
		t.Fatal("same decoded audio with portable tag change not matched", reason)
	}
	for field, want := range effective {
		change, ok := changes[field].(object)
		if !ok || change["value"] != want || change["source"] == "" {
			t.Fatalf("missing %s: %v", field, changes)
		}
	}
	c, err := os.Open(changed)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, reason := musicFLACEquivalent(context.Background(), a, c, effective); reason != "differentAudio" {
		t.Fatal("different decoded audio accepted or misclassified", reason)
	}
}

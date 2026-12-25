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
	if out, err := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-metadata", "title=Old title", "-c:a", "flac", old).CombinedOutput(); err != nil {
		t.Fatal(err, string(out))
	}
	if out, err := exec.Command("ffmpeg", "-v", "error", "-i", old, "-map", "0:a:0", "-c:a", "copy", "-metadata", "title=New title", updated).CombinedOutput(); err != nil {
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
	changes, reason := musicFLACEquivalent(context.Background(), a, b, map[string]any{"title": "Old title"})
	if reason != "" {
		t.Fatal("same decoded audio with portable tag change not matched", reason)
	}
	if changes["title"].(object)["value"] != "Old title" {
		t.Fatal(changes)
	}
	c, err := os.Open(changed)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, reason := musicFLACEquivalent(context.Background(), a, c, map[string]any{"title": "Old title"}); reason != "differentAudio" {
		t.Fatal("different decoded audio accepted or misclassified", reason)
	}
}

package main

import (
	"encoding/json"
	"testing"
)

func TestAlignmentKeepsOnlySungRows(t *testing.T) {
	lyrics, err := parseMusicLyrics("作词：甲\n[ Verse 2 ]:\n雨落\nHook\n雨落")
	if err != nil {
		t.Fatal(err)
	}
	payload, err := alignmentInput(object{"version": 1, "file_version": "v", "source_digest": "s", "effective": lyrics, "text": musicLyricsText(lyrics)}, trackRecord{Metadata: json.RawMessage(`{}`)}, nil)
	if err != nil || payload.Text != "雨落\n雨落" || len(payload.IDs) != 2 || payload.IDs[0] == payload.IDs[1] {
		t.Fatalf("payload=%+v, err=%v", payload, err)
	}
}

func TestHistoryIDAndRouteRegistration(t *testing.T) {
	if id := newHistoryEntryID("track", "t1"); len(id) != 32 {
		t.Fatalf("expected 32-char hex history id, got %q", id)
	}

	// Ensure no ServeMux pattern panics when registering full server handler routes.
	s := &server{}
	_ = s.handler(t.TempDir())
}

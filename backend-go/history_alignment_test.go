package main

import (
	"encoding/json"
	"testing"
	"time"
)

func TestAlignPlainLyricsLines(t *testing.T) {
	lines := alignPlainLyricsLines("Line 1\n\nLine 2\r\nLine 3\n", 12000)
	if len(lines) != 3 {
		t.Fatalf("expected 3 aligned lines, got %d", len(lines))
	}
	if lines[0].Text != "Line 1" || lines[0].Time == nil || *lines[0].Time != 0 {
		t.Fatalf("unexpected first line: %+v", lines[0])
	}
	if lines[1].Text != "Line 2" || lines[1].Time == nil || *lines[1].Time != 4000 {
		t.Fatalf("unexpected second line: %+v", lines[1])
	}
	if lines[2].Text != "Line 3" || lines[2].Time == nil || *lines[2].Time != 8000 {
		t.Fatalf("unexpected third line: %+v", lines[2])
	}

	empty := alignPlainLyricsLines("   \n\n  ", 10000)
	if len(empty) != 0 {
		t.Fatalf("expected 0 lines for blank input, got %d", len(empty))
	}
}

func TestEditHistorySummaryAndRoutes(t *testing.T) {
	now := time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)
	summary := buildTrackHistorySummary("h1", "t1", "l1", "admin", "edit", "fix title",
		json.RawMessage(`{"title":"old"}`), json.RawMessage(`{"title":"new"}`), now)
	if summary["id"] != "h1" || summary["track_id"] != "t1" || summary["created_at"] != "2026-12-19T12:00:00Z" {
		t.Fatalf("unexpected summary: %+v", summary)
	}
	if id := newHistoryEntryID("track", "t1"); len(id) != 32 {
		t.Fatalf("expected 32-char hex history id, got %q", id)
	}

	// Ensure no ServeMux pattern panics when registering full server handler routes.
	s := &server{}
	_ = s.handler(t.TempDir())
}

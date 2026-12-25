package main

import (
	"context"
	"net/http"
	"os"
	"strings"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
)

func TestRegisterMainParityNoServeMuxConflicts(t *testing.T) {
	s := &server{}
	mux := http.NewServeMux()
	// Register existing podcast and books wildcard routes that share prefixes with ours.
	s.registerPodcasts(mux)
	s.registerBooks(mux)
	// Must not panic with duplicate or ambiguous ServeMux patterns.
	s.registerMainParity(mux)
}

func TestMainParitySchemaEmbedded(t *testing.T) {
	if !strings.Contains(mainParitySchema, "CREATE TABLE IF NOT EXISTS cast_nodes") {
		t.Fatal("mainParitySchema missing cast_nodes DDL")
	}
	if !strings.Contains(mainParitySchema, "CREATE TABLE IF NOT EXISTS compute_jobs") {
		t.Fatal("mainParitySchema missing compute_jobs DDL")
	}
	if !strings.Contains(mainParitySchema, "CREATE TABLE IF NOT EXISTS podcast_episode_transcripts") {
		t.Fatal("mainParitySchema missing podcast_episode_transcripts DDL")
	}
	if !strings.Contains(mainParitySchema, "CREATE TABLE IF NOT EXISTS book_pdf_ink") {
		t.Fatal("mainParitySchema missing book_pdf_ink DDL")
	}
	if strings.Contains(mainParitySchema, "REFERENCES podcasts(") {
		t.Fatal("mainParitySchema must reference podcast_shows, not podcasts")
	}
}

func TestSSEEventFraming(t *testing.T) {
	frame, err := formatSSEEvent("cast_node_status", object{"node_id": "cn_1", "online": true})
	if err != nil {
		t.Fatalf("formatSSEEvent failed: %v", err)
	}
	got := string(frame)
	if !strings.HasPrefix(got, "event: cast_node_status\ndata: ") || !strings.HasSuffix(got, "\n\n") {
		t.Fatalf("unexpected SSE framing: %q", got)
	}
}

func TestPDFValidationAndArgs(t *testing.T) {
	validSHA := strings.Repeat("a", 64)
	if !validatePDFSHA256(validSHA) {
		t.Fatal("expected valid sha256 hex to pass")
	}
	for _, bad := range []string{"../etc/passwd", strings.Repeat("A", 64), "short", validSHA + "0"} {
		if validatePDFSHA256(bad) {
			t.Fatalf("expected invalid sha256 %q to be rejected", bad)
		}
	}
	args := buildPDFPageRenderArgs("/tmp/sample.pdf", 3, "jpeg", 2304)
	want := []string{"-jpeg", "-singlefile", "-f", "3", "-l", "3", "-scale-to", "2304", "/tmp/sample.pdf"}
	if strings.Join(args, " ") != strings.Join(want, " ") {
		t.Fatalf("unexpected pdftoppm args: got %v want %v", args, want)
	}
}

func TestPDFInkValidation(t *testing.T) {
	if err := validatePDFInkStrokes([]pdfInkStroke{{Tool: "pen", Points: [][2]float64{{0.1, 0.2}, {0.9, 0.8}}}}); err != nil {
		t.Fatalf("valid stroke rejected: %v", err)
	}
	if err := validatePDFInkStrokes([]pdfInkStroke{{Tool: "eraser", Points: [][2]float64{{0.1, 0.2}}}}); err == nil {
		t.Fatal("invalid tool accepted")
	}
	if err := validatePDFInkStrokes([]pdfInkStroke{{Tool: "marker", Points: [][2]float64{{1.2, 0.2}}}}); err == nil {
		t.Fatal("out-of-range coordinate accepted")
	}
}

func TestReviewHelpers(t *testing.T) {
	for _, k := range []string{reviewKindLyricsRevision, reviewKindPodcastTranscript, reviewKindBookTranscriptReview} {
		if !isSupportedReviewKind(k) {
			t.Fatalf("expected review kind %q supported", k)
		}
	}
	if isSupportedReviewKind("unknown") {
		t.Fatal("unknown review kind should not be supported")
	}
	clipped, truncated := truncateReviewText("你好世界", 2)
	if !truncated || clipped != "你好" {
		t.Fatalf("unexpected truncation: %q %v", clipped, truncated)
	}
}

func TestMainParitySchemaAppliesPostgres(t *testing.T) {
	dsn := os.Getenv("WILDSTRING_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("WILDSTRING_TEST_POSTGRES_DSN not set")
	}
	ctx := context.Background()
	db, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatalf("connect postgres: %v", err)
	}
	defer db.Close()
	if _, err := db.Exec(ctx, mainParitySchema); err != nil {
		t.Fatalf("apply mainParitySchema: %v", err)
	}
}

func TestCastStopOvertakesUnsentQueue(t *testing.T) {
	var node castNodeConn
	start, play := node.reserveSend("speaker", "play_queue", 1)
	start()
	waitSeek, seek := node.reserveSend("speaker", "seek", 2)
	waitOther, other := node.reserveSend("other", "play_queue", 3)
	waitOther()
	stopNow, stop := node.reserveSend("speaker", "stop", 4)
	stopNow()
	if stop() || other() {
		t.Fatal("stop or other device suppressed")
	}
	again, playAgain := node.reserveSend("speaker", "play_queue", 5)
	again()
	if !play() {
		t.Fatal("queued music restarted after stop")
	}
	waitSeek()
	if !seek() || playAgain() {
		t.Fatal("stop crossed a new queue boundary")
	}
}

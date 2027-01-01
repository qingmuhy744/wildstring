package main

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"reflect"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func TestArchiveSearchUpgradeAndWrites(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	archiveFixture(t, s)
	exec := func(q string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q); err != nil {
			t.Fatal(err)
		}
	}
	checkCount := func(sql string, want int) {
		t.Helper()
		var n int
		if err := s.db.QueryRow(ctx, sql).Scan(&n); err != nil || n != want {
			t.Fatalf("%s: %d want %d: %v", sql, n, want, err)
		}
	}
	owner := user{ID: "owner", Profile: "owner"}
	search := func(u user, q string) archiveResult {
		t.Helper()
		data, _ := json.Marshal(object{"q": q, "kinds": []string{"ebook", "audiobook", "podcast", "lyrics"}})
		result, err := s.agentSearchArchive(httptest.NewRequestWithContext(ctx, "GET", "/", nil), u, data, agentSupportedScopes)
		if err != nil {
			t.Fatal(err)
		}
		return result
	}
	// Updates replace the active layer rather than appending new matches.
	checkCount("SELECT count(DISTINCT source_kind) FROM archive_search_segments WHERE body LIKE '%tide%'", 4)
	exec(`UPDATE books SET chapters='[{},{"blocks":[{"block_index":7,"text":"春🌿星河%_Echo"}]}]' WHERE id='book';
 UPDATE compute_jobs SET result_json='{"raw":[{"text":"retired","start":1}],"polished":[{"text":"星河%_Echo","start":2.125}]}' WHERE id='job';
 UPDATE podcast_episode_transcripts SET polished_segments_json='[{"text":"星河%_Echo","start":3.25,"cluster_id":"c"},{"text":"星河%_Echo","start":8}]' WHERE episode_id='one';
 UPDATE tracks SET lyrics='{"lines":[{"text":"星河%_Echo","time_ms":321},{"text":"星河%_Echo","time_ms":900}]}' WHERE id='song';`)
	const hits = "SELECT count(*) FROM archive_search_segments WHERE body LIKE '%星河%'"
	checkCount(hits, 6)
	checkCount("SELECT count(*) FROM archive_search_segments WHERE source_id IN ('book','job','one','song') AND body NOT LIKE '%星河%'", 0)
	want := search(owner, "星河")
	if want.Count != 4 || want.Items[0]["kind"] != "podcast" || want.Items[0]["start_sec"] != 3.25 || want.Items[0]["speaker"] != "Kai" ||
		want.Items[1]["kind"] != "ebook" || want.Items[1]["spine_index"] != 1 || want.Items[1]["block_index"] != 7 || want.Items[1]["char_offset"] != 2 ||
		want.Items[2]["kind"] != "audiobook" || want.Items[2]["start_sec"] != 2.125 || want.Items[3]["kind"] != "lyrics" || want.Items[3]["start_ms"] != float64(321) {
		t.Fatalf("wrong ordering, location or shared episode: %+v", want)
	}
	assertResults := func() {
		t.Helper()
		for q, offset := range map[string]int{"河": 3, "星河": 2, "河%_eChO": 3, "%_": 4, "Echo": 6} {
			want.Items[1]["char_offset"] = offset
			if got := search(owner, q); !reflect.DeepEqual(got, want) {
				t.Fatalf("%q: %+v want %+v", q, got, want)
			}
		}
		if got := search(user{ID: "listener", Profile: "user"}, "星"); got.Count != 0 {
			t.Fatalf("unauthorized: %+v", got)
		}
	}
	// Reproduce a pre-upgrade database, then a mixture of indexed and
	// unindexed sources. Both must have exactly the same hits.
	exec(`INSERT INTO books(id,library_id,title,path,authors,sha256,chapters,total_chars)
 VALUES('a','b','First','a.txt','[]','xyz','[{"blocks":[]}]',0);
 DELETE FROM archive_search_state`)
	checkCount(hits, 0)
	assertResults()
	exec(`UPDATE tracks SET lyrics=lyrics||'{"kind":"synced"}' WHERE id='song'`)
	checkCount(hits, 2)
	assertResults()

	// A single connection must cover each batch, including its progress write.
	cfg := s.db.Config()
	cfg.MaxConns = 1
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	worker := &server{db: db}
	deadline, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	// Stop after one book (including empty books), then resume from the
	// durable cursor. A cancelled worker must not consume the next batch.
	if done, err := worker.indexArchiveBatch(deadline, archiveSearchBatches[0]); err != nil || done {
		t.Fatalf("first batch: done=%v err=%v", done, err)
	}
	stopped, stop := context.WithCancel(deadline)
	stop()
	worker.backfillArchiveSearch(stopped)
	checkCount("SELECT count(*) FROM archive_search_state WHERE source_kind='ebook'", 1)
	checkCount("SELECT count(*) FROM archive_search_progress WHERE source_kind='ebook' AND last_id='a' AND NOT complete", 1)
	assertResults()
	worker.backfillArchiveSearch(deadline)
	checkCount("SELECT count(*) FROM archive_search_progress WHERE complete", 4)
	checkCount(hits, 6)
	assertResults()
	// Reading progress protects later text and the unstarted paired recording.
	exec(`INSERT INTO book_reading_progress VALUES('book','owner','{"spine_index":0}',1,'s','d',1)`)
	if got := search(owner, "星河"); got.Count != 2 || !got.SpoilerProtected || got.Boundaries["book"]["spine_index"] != 0 {
		t.Fatalf("spoiler boundary: %+v", got)
	}
	exec(`DELETE FROM book_reading_progress;
 UPDATE book_library_grants SET displayed=false;
 UPDATE user_library_access SET displayed=false;
 UPDATE podcast_library_members SET displayed=false;`)
	if got := search(owner, "星河"); got.Count != 0 {
		t.Fatalf("hidden: %+v", got)
	}
	exec(`UPDATE book_library_grants SET displayed=true;
 UPDATE user_library_access SET displayed=true;
 UPDATE podcast_library_members SET displayed=true WHERE library_id='b';
 UPDATE tracks SET trashed=true WHERE id='song';
 UPDATE books SET trashed_at=now() WHERE id='book';
 UPDATE podcast_episode_transcripts SET status='pending' WHERE episode_id='one';`)
	checkCount(hits, 0)
	if got := search(owner, "星河"); got.Count != 0 {
		t.Fatalf("trashed: %+v", got)
	}
	exec(`UPDATE tracks SET trashed=false WHERE id='song';
 UPDATE books SET trashed_at=NULL WHERE id='book';
 UPDATE podcast_episode_transcripts SET status='ready' WHERE episode_id='one';`)
	checkCount(hits, 6)
	assertResults()
	exec(`UPDATE compute_jobs SET status='failed' WHERE id='job'`)
	checkCount(hits, 5)
	exec(`UPDATE compute_jobs SET status='completed' WHERE id='job'`)
	checkCount(hits, 6)
	exec(`DELETE FROM compute_jobs WHERE id='job';
 DELETE FROM podcast_shows WHERE id='show';
 DELETE FROM book_libraries WHERE id='b';
 DELETE FROM libraries WHERE id='m';`)
	checkCount(hits, 0)
	checkCount("SELECT count(*) FROM archive_search_state WHERE source_id IN ('book','job','one','song')", 0)
}

func TestArchiveSearchPlan(t *testing.T) {
	s, _ := readerTestServer(t)
	ctx := t.Context()
	archiveFixture(t, s)
	if _, err := s.db.Exec(ctx, `UPDATE books SET chapters=(SELECT jsonb_build_array(jsonb_build_object('blocks',
 jsonb_agg(jsonb_build_object('text','内容段落 '||n)))) FROM generate_series(1,12000) n) WHERE id='book'`); err != nil {
		t.Fatal(err)
	}
	s.backfillArchiveSearch(ctx)
	var version string
	if err := s.db.QueryRow(ctx, "SELECT extversion FROM pg_extension WHERE extname='pg_trgm'").Scan(&version); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, "VACUUM ANALYZE archive_search_segments"); err != nil {
		t.Fatal(err)
	}
	const needle = "内容段落 11223"
	rows, err := s.db.Query(ctx, "EXPLAIN (ANALYZE, COSTS OFF) "+archiveEbookText, "owner", "owner", needle, 5, catalogLikePattern(needle))
	if err != nil {
		t.Fatal(err)
	}
	lines, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		t.Fatal(err)
	}
	plan := strings.Join(lines, "\n")
	t.Logf("pg_trgm %s\n%s", version, plan)
	if !strings.Contains(plan, "Bitmap Index Scan on archive_search_body_trgm") || !regexp.MustCompile(`Function Scan on archive_search_expand [^ ]+ \(never executed\)`).MatchString(plan) {
		t.Fatal("expected GIN with inactive fallback")
	}
}

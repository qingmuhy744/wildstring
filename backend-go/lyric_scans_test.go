package main

import (
	"context"
	"encoding/json"
	"testing"
)

// A run of local skips must not cost one plugin interval per track, or let
// the worker exceed its per-tick budget or issue back-to-back searches.
func TestLyricScanLocalBatch(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	exec := func(sql string) {
		t.Helper()
		if _, err := s.db.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec(`INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
	 INSERT INTO libraries(id,name) VALUES('lib','Music');
	 INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
	 INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	 SELECT n::text,'lib',n||'.mp3',1,1,'song','song','{"title":"Song","status":"available","format":"mp3","duration_ms":60000}'
	 FROM generate_series(1,52) n;
	 INSERT INTO go_lyric_locks SELECT id,true,1 FROM tracks WHERE id::int<50;
	 UPDATE tracks SET lyrics='{"kind":"plain","lines":[{"text":"local"}]}' WHERE id='50';
	 INSERT INTO source_plugins(id,manifest,package,enabled)
	 VALUES('batchtest','{"id":"batchtest","api_version":3,"runtime":"builtin","capabilities":["lyrics"]}','',true);
	 INSERT INTO go_lyric_batches(id,library_id,user_id,options,status,total)
	 VALUES('batch','lib','owner','{"goal":1,"mode":"upgrade","interval_seconds":17,"providers":[{"id":"batchtest","version":1}]}','running',52);
	 INSERT INTO go_lyric_items(id,batch_id,track_id,title,position) SELECT id,'batch',id,'Song',id::int FROM tracks`)
	calls := 0
	registerNativePlugin("batchtest", func(_ context.Context, method string, _ any, _, _ map[string]string) (json.RawMessage, error) {
		if method != "search" {
			t.Fatalf("unexpected plugin call %s", method)
		}
		calls++
		return json.RawMessage("[]"), nil
	})
	t.Cleanup(func() {
		nativePluginRegistryMu.Lock()
		defer nativePluginRegistryMu.Unlock()
		delete(nativePluginRegistry, "batchtest")
	})
	run := func(wantCalls int, wantStatus string, wantQueued int, wantPaced bool) {
		t.Helper()
		if err := s.processLyricScan(ctx); err != nil {
			t.Fatal(err)
		}
		var status string
		var queued int
		var paced bool
		err := s.db.QueryRow(ctx, `SELECT status,(SELECT count(*) FROM go_lyric_items WHERE status='queued'),
		 next_at>now() FROM go_lyric_batches WHERE id='batch'`).Scan(&status, &queued, &paced)
		if err != nil || calls != wantCalls || status != wantStatus || queued != wantQueued || paced != wantPaced {
			t.Fatalf("calls=%d status=%s queued=%d paced=%v err=%v", calls, status, queued, paced, err)
		}
	}
	run(0, "running", 2, false)
	// A manual lookup owns the next track. Leave it queued without a batch delay.
	exec(`INSERT INTO plugin_lyric_jobs(id,track_id,user_id,plugin_ids,status) VALUES('manual','51','owner','{batchtest}','running')`)
	run(0, "running", 2, false)
	exec("DELETE FROM plugin_lyric_jobs WHERE id='manual'")
	run(1, "running", 1, true)
	run(1, "running", 1, true)
	var valid bool
	if err := s.db.QueryRow(ctx, `SELECT b.next_at-interval '17 seconds' BETWEEN j.created_at AND now()
	 FROM go_lyric_batches b CROSS JOIN plugin_lyric_jobs j`).Scan(&valid); err != nil || !valid {
		t.Fatalf("configured interval lost: %v", err)
	}
	// Recheck the same input after the interval. Its saved fingerprint should
	// allow the next real lookup in this very tick.
	exec(`UPDATE go_lyric_batches SET next_at='epoch';
	 UPDATE go_lyric_items SET status='queued',job_id=NULL WHERE track_id='51'`)
	run(2, "completed", 0, true)
	if err := s.db.QueryRow(ctx, `SELECT bool_and(status=CASE
	 WHEN position<50 THEN 'locked' WHEN position=50 THEN 'skipped_goal'
	 WHEN position=51 THEN 'skipped_scanned' ELSE 'no_match' END) FROM go_lyric_items`).Scan(&valid); err != nil || !valid {
		t.Fatalf("wrong local or online scan results: %v", err)
	}

	// A source in cooldown must not charge the batch. A later live source must.
	exec(`INSERT INTO source_plugins(id,manifest,package,enabled)
	 VALUES('cooling','{"id":"cooling","api_version":3,"runtime":"builtin","capabilities":["lyrics"]}','',true);
	 INSERT INTO go_plugin_pacing(plugin_id,cooldown_until) VALUES('cooling',now()+interval '15 minutes');
	 UPDATE go_lyric_batches SET status='running',next_at='epoch',
	  options=options||'{"providers":[{"id":"cooling","version":1}]}';
	 UPDATE go_lyric_items SET status='queued' WHERE track_id='52'`)
	run(2, "completed", 0, false)
	exec(`UPDATE go_lyric_batches SET status='running',
	  options=options||'{"providers":[{"id":"cooling","version":1},{"id":"batchtest","version":1}]}';
	 UPDATE go_lyric_items SET status='queued' WHERE track_id='52'`)
	run(3, "completed", 0, true)
}

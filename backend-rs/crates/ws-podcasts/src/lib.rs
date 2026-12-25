pub mod background;
pub mod common;
pub mod compute;
pub mod core;
pub mod downloads;
pub mod feed;
pub mod people;
pub mod playback;
pub mod search;
pub mod transcription;

use axum::Router;
use ws_core::AppState;

pub use background::spawn_background;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(search::router())
        .merge(playback::router())
        .merge(downloads::router())
        .merge(people::router())
        .merge(transcription::router())
        .merge(compute::router())
        .merge(core::router())
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusqlite::params;
    use serde_json::{json, Value};
    use tempfile::TempDir;
    use tokio::net::TcpListener;
    use ws_core::{Config, Db};

    static TEST_LOOPBACK_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    async fn spawn_test_server() -> (TempDir, AppState, String, String) {
        let dir = TempDir::new().unwrap();
        let data_dir = dir.path().join("data");
        let music_dir = dir.path().join("music");
        let cfg = Config::for_test(&data_dir, &music_dir);
        cfg.ensure_dirs().unwrap();
        let db = Db::open(cfg.db_path()).unwrap();
        let state = AppState::new(cfg, db);

        // Seed owner user + session token
        let token = "test-owner-session-token-12345";
        let token_hash = common::sha256_hex(token.as_bytes());
        let now = common::now_iso();
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO users (id, username, password_hash, enabled, version, profile, display_name, email, language)
                     VALUES ('owner-1', 'testadmin', 'x', 1, 1, 'owner', 'Admin', 'a@example.com', 'auto')",
                    [],
                ).map_err(|e| ws_core::ApiError::internal(format!("insert user: {e}")))?;
                let expires_at = chrono::Utc::now().timestamp() + 86400;
                conn.execute(
                    "INSERT INTO sessions (token_hash, expires_at, user_id, transport)
                     VALUES (?1, ?2, 'owner-1', '')",
                    params![token_hash, expires_at],
                ).map_err(|e| ws_core::ApiError::internal(format!("insert session: {e}")))?;
                // Seed podcast + episode
                conn.execute(
                    "INSERT INTO podcasts (id, title, author, description, feed_url, cover_url, created_at)
                     VALUES ('pod-1', 'Test Podcast', 'Host', 'Desc', 'https://example.com/feed.xml', '', ?1)",
                    params![now],
                ).map_err(|e| ws_core::ApiError::internal(format!("insert podcast: {e}")))?;
                conn.execute(
                    "INSERT INTO podcast_episodes (id, podcast_id, guid, title, description, audio_url, duration_seconds, pub_date, created_at)
                     VALUES ('ep-1', 'pod-1', 'g-1', 'Ep One', 'First', 'https://example.com/ep1.mp3', 600, '2024-01-01T00:00:00Z', ?1)",
                    params![now],
                ).map_err(|e| ws_core::ApiError::internal(format!("insert episode: {e}")))?;
                conn.execute(
                    "INSERT INTO podcast_user_catalog (user_id, podcast_id) VALUES ('owner-1', 'pod-1')",
                    [],
                ).map_err(|e| ws_core::ApiError::internal(format!("insert catalog: {e}")))?;
                Ok(())
            })
            .unwrap();

        let app = router().with_state(state.clone());
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        (dir, state, format!("http://{addr}"), token.to_string())
    }

    #[tokio::test]
    async fn queue_progress_favorites_flow() {
        let (_dir, _state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // Favorites toggle
        let r = client
            .put(format!("{base}/api/v1/podcasts/episodes/ep-1/favorite"))
            .header("Cookie", &cookie)
            .json(&json!({ "favorite": true }))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        let ids: Value = client
            .get(format!("{base}/api/v1/podcasts/favorites/ids"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(ids["ids"], json!(["ep-1"]));

        // Progress write + conflict check
        let r = client
            .put(format!("{base}/api/v1/podcasts/episodes/ep-1/progress"))
            .header("Cookie", &cookie)
            .json(&json!({
                "session_id": "sess-12345678",
                "device_id": "dev-1",
                "base_version": 0,
                "sequence": 1,
                "position_seconds": 120,
                "duration_seconds": 600,
                "event": "progress"
            }))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        let p: Value = r.json().await.unwrap();
        assert_eq!(p["version"], 1);
        assert_eq!(p["position_seconds"], 120);

        // Stale session conflicts with 409
        let r = client
            .put(format!("{base}/api/v1/podcasts/episodes/ep-1/progress"))
            .header("Cookie", &cookie)
            .json(&json!({
                "session_id": "sess-other-999",
                "device_id": "dev-2",
                "base_version": 0,
                "sequence": 1,
                "position_seconds": 50,
                "duration_seconds": 600,
                "event": "progress"
            }))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 409);

        // Queue update + resolve
        let r = client
            .put(format!("{base}/api/v1/podcasts/queue"))
            .header("Cookie", &cookie)
            .json(&json!({
                "base_version": 0,
                "device_id": "dev-1",
                "items": [{ "episode_id": "ep-1" }]
            }))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        let q: Value = r.json().await.unwrap();
        assert_eq!(q["version"], 1);

        let res: Value = client
            .post(format!("{base}/api/v1/podcasts/queue/resolve"))
            .header("Cookie", &cookie)
            .json(&json!({}))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(res["items"].as_array().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn transcription_worker_and_compute_flow() {
        let (_dir, state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // Create worker (200 OK, {worker, token})
        let create_resp = client
            .post(format!("{base}/api/v1/podcasts/transcription-workers"))
            .header("Cookie", &cookie)
            .json(&json!({ "name": "gpu-box" }))
            .send()
            .await
            .unwrap();
        assert_eq!(create_resp.status(), 200);
        let w: Value = create_resp.json().await.unwrap();
        let worker_token = w["token"].as_str().unwrap().to_string();
        let worker_id = w["worker"]["id"].as_str().unwrap().to_string();
        for key in [
            "id",
            "name",
            "token_prefix",
            "protocol_version",
            "capabilities",
            "online",
            "created_at",
            "last_seen_at",
        ] {
            assert!(w["worker"].get(key).is_some(), "missing worker key {key}");
        }

        // List workers returns Python's 14 worker keys + libraries + book_libraries + queue
        let lw: Value = client
            .get(format!("{base}/api/v1/podcasts/transcription-workers"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        for key in ["workers", "libraries", "book_libraries", "queue"] {
            assert!(lw.get(key).is_some(), "missing list_workers key {key}");
        }
        for key in [
            "id",
            "name",
            "token_prefix",
            "protocol_version",
            "capabilities",
            "online",
            "created_at",
            "last_seen_at",
            "library_ids",
            "book_library_ids",
            "sampled_at",
            "telemetry",
            "jobs",
            "recent",
        ] {
            assert!(
                lw["workers"][0].get(key).is_some(),
                "missing listed worker key {key}"
            );
        }

        // Request transcription
        let job: Value = client
            .post(format!("{base}/api/v1/podcasts/episodes/ep-1/transcribe"))
            .header("Cookie", &cookie)
            .json(&json!({ "language": "en" }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        let job_id = job["job_id"].as_str().unwrap().to_string();

        // Claim as worker
        let claim: Value = client
            .post(format!("{base}/api/v1/podcasts/transcription-jobs/claim"))
            .header("Authorization", format!("Bearer {worker_token}"))
            .json(&json!({}))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(claim["job"]["job_id"], job_id);

        // Complete job
        let comp = client
            .post(format!(
                "{base}/api/v1/podcasts/transcription-jobs/{job_id}/complete"
            ))
            .header("Authorization", format!("Bearer {worker_token}"))
            .json(&json!({
                "transcription_model": "whisper-v3",
                "segments": [{ "start": 0.0, "end": 1.5, "text": "Hello", "speaker": "SPEAKER_00" }],
                "speaker_map": { "SPEAKER_00": "Alice" }
            }))
            .send()
            .await
            .unwrap();
        assert_eq!(comp.status(), 200);

        // Verify transcript & speakers patch
        let tr: Value = client
            .get(format!("{base}/api/v1/podcasts/episodes/ep-1/transcript"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(tr["status"], "completed");
        assert_eq!(tr["segment_count"], 1);

        let sp = client
            .patch(format!("{base}/api/v1/podcasts/episodes/ep-1/speakers"))
            .header("Cookie", &cookie)
            .json(&json!({ "speakers": [{ "speaker_id": "SPEAKER_00", "name": "Alice" }] }))
            .send()
            .await
            .unwrap();
        assert_eq!(sp.status(), 200);

        // Compute workers & batches require query params (422 when missing)
        let missing = client
            .get(format!("{base}/api/v1/compute/workers"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap();
        assert_eq!(missing.status(), 422);

        let missing_batches = client
            .get(format!("{base}/api/v1/compute/batches"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap();
        assert_eq!(missing_batches.status(), 422);

        // playback-settings, search-settings, queue/preferences Python key parity
        let ps: Value = client
            .get(format!("{base}/api/v1/podcasts/playback-settings"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        for key in [
            "user_id",
            "auto_cache_current",
            "prefetch_next",
            "network_policy",
            "version",
        ] {
            assert!(ps.get(key).is_some(), "missing playback-settings key {key}");
        }

        let ss: Value = client
            .get(format!("{base}/api/v1/podcasts/search-settings"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        for key in [
            "version",
            "regions",
            "custom_regions",
            "default_regions",
            "filter_explicit",
            "supported_regions",
            "max_regions",
            "can_manage",
        ] {
            assert!(ss.get(key).is_some(), "missing search-settings key {key}");
        }

        let qp: Value = client
            .get(format!("{base}/api/v1/podcasts/queue/preferences"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        for key in ["default_action", "auto_limit", "auto_continue", "shows"] {
            assert!(qp.get(key).is_some(), "missing queue/preferences key {key}");
        }

        // Seed library, scan_run, track, and worker grant to verify 200 Python-identical shape
        state
            .db
            .write(|conn| {
                let now = common::now_iso();
                conn.execute(
                    "INSERT INTO libraries (id, root, name) VALUES ('lib-1', '/tmp/lib', 'Main')",
                    [],
                )
                .map_err(|e| ws_core::ApiError::internal(format!("insert lib: {e}")))?;
                conn.execute(
                    "INSERT INTO scan_runs (id, library_id, status, started_at, counts)
                     VALUES ('run-1', 'lib-1', 'completed', ?1, '{}')",
                    params![now],
                )
                .map_err(|e| ws_core::ApiError::internal(format!("insert scan_run: {e}")))?;
                conn.execute(
                    "INSERT INTO tracks
                     (id, library_id, path, title, title_source, artists, album, album_artists,
                      duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run, search_text, added_at)
                     VALUES ('trk-1', 'lib-1', 'a.mp3', 'Song', 'tag', '[\"Art\"]', 'Alb', '[\"Art\"]',
                             1000, 'mp3', 0, 100, 1, 'available', 'run-1', 'song art alb', ?1)",
                    params![now],
                )
                .map_err(|e| ws_core::ApiError::internal(format!("insert track: {e}")))?;
                conn.execute(
                    "UPDATE transcription_workers SET owner_user_id = 'owner-1', capabilities_json = '{\"job_types\":[\"transcribe\",\"lyrics_align\"],\"after_chunk\":true}', last_seen_at = ?1 WHERE id = ?2",
                    params![now, worker_id],
                )
                .map_err(|e| ws_core::ApiError::internal(format!("update worker: {e}")))?;
                conn.execute(
                    "INSERT INTO worker_libraries (worker_id, library_id) VALUES (?1, 'lib-1')",
                    params![worker_id],
                )
                .map_err(|e| ws_core::ApiError::internal(format!("insert worker_lib: {e}")))?;
                Ok(())
            })
            .unwrap();

        let cw: Value = client
            .get(format!("{base}/api/v1/compute/workers?track_id=trk-1"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(cw["workers"].as_array().unwrap().len(), 1);
        assert_eq!(cw["workers"][0]["id"], worker_id);
        assert_eq!(cw["workers"][0]["online"], true);
        assert_eq!(cw["workers"][0]["after_chunk"], true);

        let unknown_track = client
            .get(format!(
                "{base}/api/v1/compute/workers?track_id=does-not-exist"
            ))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap();
        assert_eq!(unknown_track.status(), 404);

        let cj: Value = client
            .get(format!("{base}/api/v1/compute/jobs/{job_id}"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(cj["status"], "completed");

        // Revoke worker returns {status: "revoked", id}
        let rev: Value = client
            .delete(format!(
                "{base}/api/v1/podcasts/transcription-workers/{worker_id}"
            ))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(rev["status"], "revoked");
        assert_eq!(rev["id"], worker_id);
    }

    #[tokio::test]
    async fn opml_and_ssrf_validation() {
        let (_dir, state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // SSRF check rejects loopback and private IPs
        let _guard = TEST_LOOPBACK_LOCK.lock().await;
        common::set_allow_loopback_for_tests(false);
        assert!(common::validate_external_url("http://127.0.0.1/feed.xml", &state.config).is_err());
        assert!(common::validate_external_url("http://10.0.0.1/feed.xml", &state.config).is_err());
        assert!(
            common::validate_external_url("http://192.168.1.1/feed.xml", &state.config).is_err()
        );
        assert!(common::validate_external_url("file:///etc/passwd", &state.config).is_err());
        assert!(
            common::validate_external_url("https://example.com/feed.xml", &state.config).is_ok()
        );

        // OPML export includes seeded show
        let opml = client
            .get(format!("{base}/api/v1/podcasts/opml/export"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        assert!(opml.contains("Test Podcast"));
        assert!(opml.contains("https://example.com/feed.xml"));
    }

    #[tokio::test]
    async fn background_feed_refresh_downloads_cleanup_and_backfill() {
        use axum::{
            extract::State as AxState,
            http::{header, HeaderMap, StatusCode},
            response::IntoResponse,
            routing::get,
            Router as AxRouter,
        };
        use std::sync::{
            atomic::{AtomicUsize, Ordering},
            Arc,
        };

        // Serialize loopback test flag across parallel unit tests
        let _guard = TEST_LOOPBACK_LOCK.lock().await;
        common::set_allow_loopback_for_tests(true);

        // Local mock RSS & audio server
        #[derive(Clone)]
        struct MockFeed {
            base_url: Arc<parking_lot::Mutex<String>>,
            feed_hits: Arc<AtomicUsize>,
            not_modified_hits: Arc<AtomicUsize>,
            fail_feed: Arc<std::sync::atomic::AtomicBool>,
            audio_hits: Arc<AtomicUsize>,
        }

        let mock = MockFeed {
            base_url: Arc::new(parking_lot::Mutex::new(String::new())),
            feed_hits: Arc::new(AtomicUsize::new(0)),
            not_modified_hits: Arc::new(AtomicUsize::new(0)),
            fail_feed: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            audio_hits: Arc::new(AtomicUsize::new(0)),
        };

        let mock_app = AxRouter::new()
            .route(
                "/feed.xml",
                get(
                    |AxState(m): AxState<MockFeed>, headers: HeaderMap| async move {
                        m.feed_hits.fetch_add(1, Ordering::SeqCst);
                        if m.fail_feed.load(Ordering::SeqCst) {
                            return (StatusCode::INTERNAL_SERVER_ERROR, "boom").into_response();
                        }
                        let etag = "\"v1-etag\"";
                        let last_mod = "Wed, 01 Jan 2025 00:00:00 GMT";
                        if headers
                            .get(header::IF_NONE_MATCH)
                            .and_then(|v| v.to_str().ok())
                            == Some(etag)
                            || headers
                                .get(header::IF_MODIFIED_SINCE)
                                .and_then(|v| v.to_str().ok())
                                == Some(last_mod)
                        {
                            m.not_modified_hits.fetch_add(1, Ordering::SeqCst);
                            return StatusCode::NOT_MODIFIED.into_response();
                        }
                        let base = m.base_url.lock().clone();
                        let rss = format!(
                            r#"<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
  <channel>
    <title>Mock Show</title>
    <itunes:author>Mock Host</itunes:author>
    <description>Synthetic mock feed</description>
    <item>
      <guid>g-new-1</guid>
      <title>Episode 1</title>
      <pubDate>Wed, 01 Jan 2025 00:00:00 GMT</pubDate>
      <enclosure url="{base}/ep1.mp3" length="1024" type="audio/mpeg"/>
    </item>
    <item>
      <guid>g-new-2</guid>
      <title>Episode 2</title>
      <pubDate>Thu, 02 Jan 2025 00:00:00 GMT</pubDate>
      <enclosure url="{base}/ep2.mp3" length="1024" type="audio/mpeg"/>
    </item>
  </channel>
</rss>"#
                        );
                        (
                            StatusCode::OK,
                            [
                                (header::CONTENT_TYPE, "application/rss+xml"),
                                (header::ETAG, etag),
                                (header::LAST_MODIFIED, last_mod),
                            ],
                            rss,
                        )
                            .into_response()
                    },
                ),
            )
            .route(
                "/ep1.mp3",
                get(|AxState(m): AxState<MockFeed>| async move {
                    m.audio_hits.fetch_add(1, Ordering::SeqCst);
                    (
                        StatusCode::OK,
                        [(header::CONTENT_TYPE, "audio/mpeg")],
                        vec![0x49u8; 512],
                    )
                }),
            )
            .route(
                "/ep2.mp3",
                get(|AxState(m): AxState<MockFeed>| async move {
                    m.audio_hits.fetch_add(1, Ordering::SeqCst);
                    (
                        StatusCode::OK,
                        [(header::CONTENT_TYPE, "audio/mpeg")],
                        vec![0x49u8; 512],
                    )
                }),
            )
            .with_state(mock.clone());

        let mock_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mock_addr = mock_listener.local_addr().unwrap();
        let mock_base = format!("http://{mock_addr}");
        *mock.base_url.lock() = mock_base.clone();
        tokio::spawn(async move {
            axum::serve(mock_listener, mock_app).await.unwrap();
        });

        let (_dir, state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // Point seeded podcast to mock RSS and follow it
        let feed_url = format!("{mock_base}/feed.xml");
        state
            .db
            .write(|conn| {
                conn.execute(
                    "UPDATE podcasts SET feed_url = ?1, auto_update = 1, update_interval_minutes = 5, last_updated_at = NULL, retry_backoff_base = 10 WHERE id = 'pod-1'",
                    params![feed_url],
                )?;
                conn.execute(
                    "INSERT OR IGNORE INTO podcast_follows (user_id, podcast_id) VALUES ('owner-1', 'pod-1')",
                    [],
                )?;
                Ok(())
            })
            .unwrap();

        // 1. First scheduled refresh pulls episodes and stores ETag/Last-Modified
        let s1 = background::run_scheduled_feed_refreshes(&state)
            .await
            .unwrap();
        assert_eq!(s1.refreshed, 1, "unexpected refresh summary: {s1:?}");
        assert_eq!(s1.new_episodes, 2);

        // 2. Second refresh with backdated last_updated_at hits 304 Not Modified
        state
            .db
            .write(|conn| {
                conn.execute(
                    "UPDATE podcasts SET last_updated_at = '2020-01-01T00:00:00Z' WHERE id = 'pod-1'",
                    [],
                )?;
                Ok(())
            })
            .unwrap();
        let s2 = background::run_scheduled_feed_refreshes(&state)
            .await
            .unwrap();
        assert_eq!(s2.not_modified, 1);
        assert!(mock.not_modified_hits.load(Ordering::SeqCst) >= 1);

        // 3. Failure sets exponential backoff (next_retry_at > now), next run skips it
        mock.fail_feed.store(true, Ordering::SeqCst);
        state
            .db
            .write(|conn| {
                conn.execute(
                    "UPDATE podcasts SET last_updated_at = '2020-01-01T00:00:00Z' WHERE id = 'pod-1'",
                    [],
                )?;
                Ok(())
            })
            .unwrap();
        let s3 = background::run_scheduled_feed_refreshes(&state)
            .await
            .unwrap();
        assert_eq!(s3.failed, 1);
        let s4 = background::run_scheduled_feed_refreshes(&state)
            .await
            .unwrap();
        assert_eq!(s4.skipped_backoff, 1);
        mock.fail_feed.store(false, Ordering::SeqCst);

        // 4. Per-user auto-download policy latest_3 queues the 2 new episodes + executes download
        let r = client
            .put(format!("{base}/api/v1/podcasts/pod-1/download-settings"))
            .header("Cookie", &cookie)
            .json(&json!({ "download_policy": "latest_3", "retention_policy": "keep" }))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        let ds: Value = r.json().await.unwrap();
        assert_eq!(ds["active"], true);
        assert_eq!(ds["download_policy"], "latest_3");

        let new_ep_ids: Vec<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare(
                    "SELECT id FROM podcast_episodes WHERE podcast_id = 'pod-1' AND guid LIKE 'g-new-%' ORDER BY guid",
                )?;
                let rows = stmt
                    .query_map([], |r| r.get(0))?
                    .collect::<Result<Vec<_>, _>>()?;
                Ok(rows)
            })
            .unwrap();
        assert_eq!(new_ep_ids.len(), 2);

        // Execute download for both episodes (writes temp file under podcasts_dir/.tmp and renames)
        for eid in &new_ep_ids {
            let p = background::execute_episode_download(&state, eid)
                .await
                .unwrap();
            assert!(p.starts_with(&state.config.podcasts_dir));
            assert!(p.is_file());
        }
        // No leftover .part files under podcasts_dir/.tmp
        let tmp_dir = state.config.podcasts_dir.join(".tmp");
        if tmp_dir.exists() {
            let leftovers: Vec<_> = std::fs::read_dir(&tmp_dir).unwrap().collect();
            assert!(
                leftovers.is_empty(),
                "leftover temp files found: {leftovers:?}"
            );
        }

        // Verify download_status is Python-identical 'downloaded'
        let ep_json: Value = client
            .get(format!("{base}/api/v1/podcasts/episodes/{}", new_ep_ids[0]))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(ep_json["download_status"], "downloaded");
        assert!(ep_json["local_path"].is_null());
        assert_eq!(ep_json["resource_automatic"], true);
        assert_eq!(ep_json["loved"], false);

        // 5. Retention cleanup MUST protect favorited episodes!
        let fav_ep = &new_ep_ids[0];
        let drop_ep = &new_ep_ids[1];
        client
            .put(format!("{base}/api/v1/podcasts/episodes/{fav_ep}/favorite"))
            .header("Cookie", &cookie)
            .json(&json!({ "loved": true }))
            .send()
            .await
            .unwrap();

        // Remove all refs and backdate zero_since for both episodes
        state
            .db
            .write(|conn| {
                conn.execute("DELETE FROM podcast_resource_refs", [])?;
                conn.execute(
                    "UPDATE podcast_resource_state SET zero_since = 1.0",
                    [],
                )?;
                conn.execute(
                    "INSERT OR REPLACE INTO podcast_resource_settings (id, enabled, retention_days, version) VALUES (1, 1, 7, 1)",
                    [],
                )?;
                Ok(())
            })
            .unwrap();

        let dry = background::run_resource_cleanup(&state, true, true, None)
            .await
            .unwrap();
        assert_eq!(dry["dry_run"], true);
        assert_eq!(dry["candidate_count"], 1);
        assert_eq!(dry["deleted_count"], 0);
        assert_eq!(dry["candidates"][0]["id"], *drop_ep);

        let real = background::run_resource_cleanup(&state, false, true, None)
            .await
            .unwrap();
        assert_eq!(real["deleted_count"], 1);
        assert_eq!(real["freed_bytes"], 512);

        // Verify favorite is still downloaded, unreferenced expired episode was deleted
        let (fav_st, drop_st): (String, String) = state
            .db
            .read(|conn| {
                let a: String = conn.query_row(
                    "SELECT download_status FROM podcast_episodes WHERE id = ?1",
                    params![fav_ep],
                    |r| r.get(0),
                )?;
                let b: String = conn.query_row(
                    "SELECT download_status FROM podcast_episodes WHERE id = ?1",
                    params![drop_ep],
                    |r| r.get(0),
                )?;
                Ok((a, b))
            })
            .unwrap();
        assert_eq!(fav_st, "downloaded");
        assert_eq!(drop_st, "none");

        // 6. Identity backfill resolves normalized feed URL and updates check status
        let bf = background::run_identity_backfill_once(&state, 10, false)
            .await
            .unwrap();
        assert_eq!(bf["processed"], 1);
        assert_eq!(bf["no_match"], 1);
        assert_eq!(bf["stopped_reason"], "done");

        // 7. JSON shape parity checks for podcasts list/detail/storage/publishers
        let list: Value = client
            .get(format!("{base}/api/v1/podcasts"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert!(list.is_array());
        let first = &list[0];
        for key in [
            "id",
            "title",
            "author",
            "feed_url",
            "total_episodes",
            "unplayed_episodes",
            "downloaded_episodes",
            "storage_path",
            "followed",
        ] {
            assert!(first.get(key).is_some(), "missing podcast key {key}");
        }

        let detail: Value = client
            .get(format!("{base}/api/v1/podcasts/pod-1"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert!(detail.get("podcast").is_some());
        assert!(detail.get("episodes").is_some());

        let storage: Value = client
            .get(format!("{base}/api/v1/podcasts/pod-1/storage"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        for key in [
            "podcast_id",
            "podcast_title",
            "storage_path",
            "relative_path",
            "total_episodes",
            "downloaded_episodes",
            "disk_usage_bytes",
            "disk_usage_human",
        ] {
            assert!(storage.get(key).is_some(), "missing storage key {key}");
        }

        // 8. spawn_background starts cleanly and exits on shutdown signal
        spawn_background(state.clone());
        let _ = state.shutdown.send(true);
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;

        common::set_allow_loopback_for_tests(false);
    }
}

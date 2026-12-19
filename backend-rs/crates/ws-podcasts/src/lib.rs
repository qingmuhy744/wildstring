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

    async fn spawn_test_server() -> (TempDir, AppState, String, String) {
        let dir = TempDir::new().unwrap();
        let data_dir = dir.path().join("data");
        let music_dir = dir.path().join("music");
        let cfg = Config::for_test(&data_dir, &music_dir);
        cfg.ensure_dirs().unwrap();
        let db = Db::open(&cfg.db_path()).unwrap();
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
        let (_dir, _state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // Create worker
        let w: Value = client
            .post(format!("{base}/api/v1/podcasts/transcription-workers"))
            .header("Cookie", &cookie)
            .json(&json!({ "name": "gpu-box" }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        let worker_token = w["token"].as_str().unwrap().to_string();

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

        // Compute workers & job detail
        let cw: Value = client
            .get(format!("{base}/api/v1/compute/workers"))
            .header("Cookie", &cookie)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(cw["workers"].as_array().unwrap().len(), 1);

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
    }

    #[tokio::test]
    async fn opml_and_ssrf_validation() {
        let (_dir, state, base, token) = spawn_test_server().await;
        let client = reqwest::Client::new();
        let cookie = format!("wildstring_session={token}");

        // SSRF check rejects loopback and private IPs
        assert!(common::validate_external_url("http://127.0.0.1/feed.xml", &state.config).is_err());
        assert!(common::validate_external_url("http://10.0.0.1/feed.xml", &state.config).is_err());
        assert!(common::validate_external_url("http://192.168.1.1/feed.xml", &state.config).is_err());
        assert!(common::validate_external_url("file:///etc/passwd", &state.config).is_err());
        assert!(common::validate_external_url("https://example.com/feed.xml", &state.config).is_ok());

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
}

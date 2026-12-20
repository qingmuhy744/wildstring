//! Shared harness for personal-route parity tests: tempdir DB, real axum server, seeded tracks.
#![allow(dead_code)]

use std::time::Duration;

use axum::Router;
use reqwest::{Client, Method};
use rusqlite::params;
use serde_json::{json, Value};
use tempfile::TempDir;
use tokio::net::TcpListener;

use ws_core::{auth, config::Config, db::Db, state::AppState};

pub const ADMIN_PASSWORD: &str = "test-admin-password-123";
pub const LISTENER_PASSWORD: &str = "listener-password-123";

pub struct Resp {
    pub status: u16,
    pub body: Value,
    pub headers: reqwest::header::HeaderMap,
}

pub struct Harness {
    pub base: String,
    pub state: AppState,
    pub lib_id: String,
    pub admin: Client,
    _tmp: TempDir,
}

pub struct SeedTrack<'a> {
    pub id: &'a str,
    pub title: &'a str,
    pub artists: &'a [&'a str],
    pub album: &'a str,
    pub duration_ms: i64,
    pub status: &'a str,
    pub extra: Value,
}

impl<'a> SeedTrack<'a> {
    pub fn new(id: &'a str, title: &'a str, artists: &'a [&'a str], album: &'a str) -> Self {
        Self {
            id,
            title,
            artists,
            album,
            duration_ms: 200_000,
            status: "available",
            extra: json!({}),
        }
    }
}

impl Harness {
    pub async fn start() -> Self {
        let tmp = tempfile::tempdir().unwrap();
        let data_dir = tmp.path().join("data");
        let music_dir = tmp.path().join("music");
        std::fs::create_dir_all(&music_dir).unwrap();
        let config = Config::for_test(&data_dir, &music_dir);
        let db = Db::open(config.db_path()).unwrap();
        auth::bootstrap_admin(&db, ADMIN_PASSWORD).unwrap();
        let state = AppState::new(config, db);
        let lib_id = "lib-test".to_string();
        state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO libraries(id, root, name, enabled, default_access) VALUES (?1, ?2, 'Test', 1, 1)",
                    params![lib_id, music_dir.to_string_lossy()],
                )?;
                conn.execute(
                    "INSERT INTO scan_runs(id, library_id, status, started_at, counts) VALUES ('run-1', ?1, 'completed', '2025-01-01T00:00:00+00:00', '{}')",
                    params![lib_id],
                )?;
                Ok(())
            })
            .unwrap();

        let app = Router::new()
            .merge(auth::router())
            .merge(ws_music::router())
            .with_state(state.clone());
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        let base = format!("http://{addr}");
        let admin = login(&base, "admin", ADMIN_PASSWORD).await;
        Self {
            base,
            state,
            lib_id,
            admin,
            _tmp: tmp,
        }
    }

    pub fn seed_track(&self, t: &SeedTrack) {
        let artists = serde_json::to_string(t.artists).unwrap();
        let search = format!("{} {} {}", t.title, t.artists.join(" "), t.album).to_lowercase();
        let extra = t.extra.to_string();
        self.state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO tracks(id, library_id, path, title, title_source, artists, album, album_artists,
                        track_number, disc_number, duration_ms, format, sample_rate, channels, has_cover, size_bytes,
                        mtime_ns, status, seen_run, search_text, album_id, added_at, extra, title_sort)
                     VALUES (?1, ?2, ?3, ?4, 'tags', ?5, ?6, ?5, 1, 1, ?7, 'mp3', 44100, 2, 0, 1000, 1, ?8, 'run-1',
                        ?9, ?10, '2025-01-02T00:00:00+00:00', ?11, ?12)",
                    params![
                        t.id,
                        self.lib_id,
                        format!("{}.mp3", t.id),
                        t.title,
                        artists,
                        t.album,
                        t.duration_ms,
                        t.status,
                        search,
                        format!("album-{}", t.album),
                        extra,
                        t.title.to_lowercase()
                    ],
                )?;
                Ok(())
            })
            .unwrap();
    }

    /// Create an enabled listener account and return a logged-in client.
    pub async fn listener(&self, username: &str) -> Client {
        let hash = auth::hash_password(LISTENER_PASSWORD, None).unwrap();
        let username = username.to_string();
        let name = username.clone();
        let lib_id = self.lib_id.clone();
        self.state
            .db
            .write(|conn| {
                conn.execute(
                    "INSERT INTO users(id, username, password_hash, enabled, profile) VALUES (?1, ?1, ?2, 1, 'listener')",
                    params![name, hash],
                )?;
                conn.execute(
                    "INSERT OR IGNORE INTO user_library_access(user_id, library_id) VALUES (?1, ?2)",
                    params![name, lib_id],
                )?;
                Ok(())
            })
            .unwrap();
        login(&self.base, &username, LISTENER_PASSWORD).await
    }

    pub async fn call(
        &self,
        client: &Client,
        method: Method,
        path: &str,
        body: Option<Value>,
        with_client_header: bool,
    ) -> Resp {
        let mut req = client.request(method, format!("{}{path}", self.base));
        if with_client_header {
            req = req.header("X-Wildstring-Client", "web");
        }
        if let Some(body) = body {
            req = req.json(&body);
        }
        let res = req.send().await.unwrap();
        let status = res.status().as_u16();
        let headers = res.headers().clone();
        let text = res.text().await.unwrap();
        let body = serde_json::from_str(&text).unwrap_or(Value::Null);
        Resp {
            status,
            body,
            headers,
        }
    }

    pub async fn get(&self, path: &str) -> Resp {
        self.call(&self.admin, Method::GET, path, None, true).await
    }
    pub async fn post(&self, path: &str, body: Value) -> Resp {
        self.call(&self.admin, Method::POST, path, Some(body), true)
            .await
    }
    pub async fn put(&self, path: &str, body: Value) -> Resp {
        self.call(&self.admin, Method::PUT, path, Some(body), true)
            .await
    }
    pub async fn delete(&self, path: &str) -> Resp {
        self.call(&self.admin, Method::DELETE, path, None, true)
            .await
    }
}

async fn login(base: &str, username: &str, password: &str) -> Client {
    let client = Client::builder()
        .cookie_store(true)
        .timeout(Duration::from_secs(15))
        .build()
        .unwrap();
    let res = client
        .post(format!("{base}/api/v1/auth/login"))
        .header("X-Wildstring-Client", "web")
        .json(&json!({ "username": username, "password": password }))
        .send()
        .await
        .unwrap();
    assert_eq!(
        res.status(),
        200,
        "login failed: {}",
        res.text().await.unwrap()
    );
    client
}

/// Sorted key list of a JSON object.
pub fn keys(value: &Value) -> Vec<String> {
    let mut keys: Vec<String> = value
        .as_object()
        .unwrap_or_else(|| panic!("not an object: {value}"))
        .keys()
        .cloned()
        .collect();
    keys.sort();
    keys
}

pub fn sorted(items: &[&str]) -> Vec<String> {
    let mut v: Vec<String> = items.iter().map(ToString::to_string).collect();
    v.sort();
    v
}

/// Python `Track` public shape (library/repository.py `public_track` over `personal_tracks`).
pub const TRACK_KEYS: &[&str] = &[
    "id",
    "library_id",
    "album_id",
    "path",
    "title",
    "title_source",
    "artists",
    "album",
    "album_artists",
    "track_number",
    "disc_number",
    "duration_ms",
    "format",
    "sample_rate",
    "channels",
    "has_cover",
    "size_bytes",
    "status",
    "loved",
    "play_count",
    "listened_ms",
    "last_played_at",
    "added_at",
    "artist_credit",
    "album_artist_credit",
    "composers",
    "lyricists",
    "arrangers",
    "vocalists",
    "genres",
    "track_total",
    "disc_total",
    "release_date",
    "original_date",
    "external_ids",
    "label",
    "catalog_number",
    "description",
    "tags",
];

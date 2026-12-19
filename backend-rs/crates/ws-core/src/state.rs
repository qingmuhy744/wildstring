use std::collections::VecDeque;
use std::sync::Arc;
use std::time::Duration;

use moka::sync::Cache;
use parking_lot::Mutex;
use serde_json::Value;

use crate::auth::AuthUser;
use crate::config::Config;
use crate::db::Db;
use crate::events::EventBus;

#[derive(Clone)]
pub struct CachedCover {
    pub bytes: Vec<u8>,
    pub content_type: String,
    pub etag: String,
    pub source: String,
}

pub struct AppStateInner {
    pub config: Config,
    pub db: Arc<Db>,
    pub events: EventBus,
    pub http: reqwest::Client,
    pub session_cache: Cache<String, AuthUser>,
    pub cover_cache: Cache<String, CachedCover>,
    pub browse_cache: Cache<String, Value>,
    pub diagnostics_events: Mutex<VecDeque<Value>>,
    pub shutdown: tokio::sync::watch::Sender<bool>,
}

#[derive(Clone)]
pub struct AppState(pub Arc<AppStateInner>);

impl std::ops::Deref for AppState {
    type Target = AppStateInner;
    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl AppState {
    pub fn new(config: Config, db: Db) -> Self {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .user_agent(format!("WildString/{}", crate::APP_VERSION))
            .build()
            .unwrap_or_default();
        let session_cache = Cache::builder()
            .max_capacity(1024)
            .time_to_live(Duration::from_secs(30))
            .build();
        let cover_cache = Cache::builder()
            .max_capacity(2048)
            .time_to_live(Duration::from_secs(600))
            .build();
        let browse_cache = Cache::builder()
            .max_capacity(512)
            .time_to_live(Duration::from_secs(300))
            .build();
        let (shutdown, _) = tokio::sync::watch::channel(false);
        Self(Arc::new(AppStateInner {
            config,
            db: Arc::new(db),
            events: EventBus::default(),
            http,
            session_cache,
            cover_cache,
            browse_cache,
            diagnostics_events: Mutex::new(VecDeque::with_capacity(500)),
            shutdown,
        }))
    }

    pub fn record_diagnostic(&self, entry: Value) {
        let mut q = self.diagnostics_events.lock();
        if q.len() >= 500 {
            q.pop_front();
        }
        q.push_back(entry);
    }

    pub fn invalidate_browse_cache(&self) {
        self.browse_cache.invalidate_all();
    }
}

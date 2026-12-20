use std::collections::{HashSet, VecDeque};
use std::sync::Arc;
use std::time::Duration;

use dashmap::DashMap;
use moka::sync::Cache;
use parking_lot::Mutex;
use serde_json::Value;

use crate::auth::AuthUser;
use crate::config::Config;
use crate::db::Db;
use crate::events::EventBus;
use crate::tasks::TaskRegistry;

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
    pub user_sessions: Arc<DashMap<String, HashSet<String>>>,
    pub cover_cache: Cache<String, CachedCover>,
    pub browse_cache: Cache<String, Value>,
    pub tasks: TaskRegistry,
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
        let user_sessions: Arc<DashMap<String, HashSet<String>>> = Arc::new(DashMap::new());
        let us_evict = Arc::clone(&user_sessions);
        let session_cache = Cache::builder()
            .max_capacity(1024)
            .time_to_live(Duration::from_secs(30))
            .eviction_listener(move |k: Arc<String>, v: AuthUser, cause| {
                if matches!(cause, moka::notification::RemovalCause::Replaced) {
                    return;
                }
                let mut should_remove = false;
                if let Some(mut entry) = us_evict.get_mut(&v.id) {
                    entry.remove(k.as_str());
                    should_remove = entry.is_empty();
                }
                if should_remove {
                    us_evict.remove_if(&v.id, |_, s| s.is_empty());
                }
            })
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
            user_sessions,
            cover_cache,
            browse_cache,
            tasks: TaskRegistry::new(),
            diagnostics_events: Mutex::new(VecDeque::with_capacity(500)),
            shutdown,
        }))
    }

    /// Insert a session into the cache and index it by user id for targeted invalidation.
    pub fn cache_session(&self, token_hash: String, user: AuthUser) {
        self.user_sessions
            .entry(user.id.clone())
            .or_default()
            .insert(token_hash.clone());
        self.session_cache.insert(token_hash, user);
    }

    /// Invalidate a single session token hash.
    pub fn invalidate_session(&self, token_hash: &str) {
        self.session_cache.invalidate(token_hash);
    }

    /// Invalidate all cached sessions belonging to `user_id` without affecting other users.
    pub fn invalidate_user_sessions(&self, user_id: &str) {
        if let Some((_, hashes)) = self.user_sessions.remove(user_id) {
            for hash in hashes {
                self.session_cache.invalidate(&hash);
            }
        }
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

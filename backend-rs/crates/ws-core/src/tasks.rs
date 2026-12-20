use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::Utc;
use dashmap::DashMap;
use rand::Rng;
use serde::Serialize;
use serde_json::{json, Value};
use tokio::task::JoinHandle;

use crate::state::AppState;

/// Diagnostic snapshot of a registered periodic background task.
#[derive(Debug, Clone, Serialize)]
pub struct TaskStatus {
    pub name: String,
    pub interval_secs: u64,
    pub run_count: u64,
    pub error_count: u64,
    pub consecutive_errors: u64,
    pub running: bool,
    pub last_started_at: Option<String>,
    pub last_finished_at: Option<String>,
    pub last_duration_ms: Option<u64>,
    pub last_error: Option<String>,
    pub last_error_at: Option<String>,
}

impl TaskStatus {
    fn new(name: &'static str, interval: Duration) -> Self {
        Self {
            name: name.to_string(),
            interval_secs: interval.as_secs(),
            run_count: 0,
            error_count: 0,
            consecutive_errors: 0,
            running: false,
            last_started_at: None,
            last_finished_at: None,
            last_duration_ms: None,
            last_error: None,
            last_error_at: None,
        }
    }
}

/// Thread-safe registry tracking periodic background tasks for diagnostics.
#[derive(Clone, Default)]
pub struct TaskRegistry {
    tasks: Arc<DashMap<&'static str, TaskStatus>>,
}

impl std::fmt::Debug for TaskRegistry {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TaskRegistry")
            .field("count", &self.tasks.len())
            .finish()
    }
}

impl TaskRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&self, name: &'static str, interval: Duration) {
        self.tasks
            .entry(name)
            .or_insert_with(|| TaskStatus::new(name, interval));
    }

    pub fn record_start(&self, name: &'static str) {
        let now = Utc::now().to_rfc3339();
        if let Some(mut entry) = self.tasks.get_mut(name) {
            entry.running = true;
            entry.last_started_at = Some(now);
        }
    }

    pub fn record_success(&self, name: &'static str, elapsed: Duration) {
        let now = Utc::now().to_rfc3339();
        if let Some(mut entry) = self.tasks.get_mut(name) {
            entry.running = false;
            entry.run_count += 1;
            entry.consecutive_errors = 0;
            entry.last_finished_at = Some(now);
            entry.last_duration_ms = Some(elapsed.as_millis() as u64);
        }
    }

    pub fn record_error(&self, name: &'static str, elapsed: Duration, error: &str) {
        let now = Utc::now().to_rfc3339();
        if let Some(mut entry) = self.tasks.get_mut(name) {
            entry.running = false;
            entry.run_count += 1;
            entry.error_count += 1;
            entry.consecutive_errors += 1;
            entry.last_finished_at = Some(now.clone());
            entry.last_duration_ms = Some(elapsed.as_millis() as u64);
            entry.last_error = Some(error.to_string());
            entry.last_error_at = Some(now);
        }
    }

    /// Return a snapshot of all registered tasks sorted by name.
    pub fn snapshot(&self) -> Vec<TaskStatus> {
        let mut items: Vec<TaskStatus> = self.tasks.iter().map(|e| e.value().clone()).collect();
        items.sort_by(|a, b| a.name.cmp(&b.name));
        items
    }

    pub fn get(&self, name: &str) -> Option<TaskStatus> {
        self.tasks.get(name).map(|e| e.value().clone())
    }

    pub fn to_json(&self) -> Value {
        let items = self.snapshot();
        json!({ "tasks": items, "total": items.len() })
    }
}

/// Compute a random startup jitter in `[0, min(every, 5s))`.
fn startup_jitter(every: Duration) -> Duration {
    let cap = every.min(Duration::from_secs(5));
    let cap_ms = cap.as_millis() as u64;
    if cap_ms == 0 {
        return Duration::ZERO;
    }
    let ms = rand::thread_rng().gen_range(0..cap_ms);
    Duration::from_millis(ms)
}

/// Spawn a periodic background task tracked in `state.tasks`.
///
/// - Applies a random startup jitter in `[0, min(every, 5s))`.
/// - Stops cleanly when `state.shutdown` becomes `true`.
/// - Logs returned errors via `tracing::error!` and records them in `state.tasks`.
pub fn spawn_periodic<F, Fut, E>(
    state: &AppState,
    name: &'static str,
    every: Duration,
    f: F,
) -> JoinHandle<()>
where
    F: FnMut() -> Fut + Send + 'static,
    Fut: std::future::Future<Output = Result<(), E>> + Send + 'static,
    E: std::fmt::Display + Send + 'static,
{
    let jitter = startup_jitter(every);
    spawn_periodic_with_delay(state, name, every, jitter, f)
}

/// Same as [`spawn_periodic`] with an explicit initial delay (useful for deterministic tests).
pub fn spawn_periodic_with_delay<F, Fut, E>(
    state: &AppState,
    name: &'static str,
    every: Duration,
    initial_delay: Duration,
    mut f: F,
) -> JoinHandle<()>
where
    F: FnMut() -> Fut + Send + 'static,
    Fut: std::future::Future<Output = Result<(), E>> + Send + 'static,
    E: std::fmt::Display + Send + 'static,
{
    let registry = state.tasks.clone();
    let mut shutdown = state.shutdown.subscribe();
    registry.register(name, every);

    tokio::spawn(async move {
        if *shutdown.borrow() {
            return;
        }
        if !initial_delay.is_zero() {
            tokio::select! {
                biased;
                _ = shutdown.changed() => return,
                _ = tokio::time::sleep(initial_delay) => {}
            }
        }
        loop {
            if *shutdown.borrow() {
                break;
            }
            registry.record_start(name);
            let started = Instant::now();
            match f().await {
                Ok(()) => registry.record_success(name, started.elapsed()),
                Err(err) => {
                    let msg = err.to_string();
                    tracing::error!(task = name, error = %msg, "periodic task failed");
                    registry.record_error(name, started.elapsed(), &msg);
                }
            }
            tokio::select! {
                biased;
                _ = shutdown.changed() => break,
                _ = tokio::time::sleep(every) => {}
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::db::Db;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[tokio::test]
    async fn periodic_task_records_runs_errors_and_stops_on_shutdown() {
        let dir = tempfile::tempdir().unwrap();
        let cfg = Config::for_test(dir.path(), dir.path());
        let db = Db::open(cfg.db_path()).unwrap();
        let state = AppState::new(cfg, db);

        let hits = Arc::new(AtomicUsize::new(0));
        let hits_c = Arc::clone(&hits);
        let handle = spawn_periodic_with_delay(
            &state,
            "test_ticker",
            Duration::from_millis(20),
            Duration::ZERO,
            move || {
                let n = hits_c.fetch_add(1, Ordering::SeqCst);
                async move {
                    if n == 1 {
                        Err("boom")
                    } else {
                        Ok(())
                    }
                }
            },
        );

        tokio::time::sleep(Duration::from_millis(90)).await;
        let _ = state.shutdown.send(true);
        tokio::time::timeout(Duration::from_secs(2), handle)
            .await
            .expect("task stopped on shutdown")
            .unwrap();

        let status = state.tasks.get("test_ticker").expect("task registered");
        assert!(
            status.run_count >= 2,
            "expected >=2 runs, got {}",
            status.run_count
        );
        assert_eq!(status.error_count, 1);
        assert_eq!(status.last_error.as_deref(), Some("boom"));
        assert!(!status.running);
        assert!(status.last_started_at.is_some());
        assert!(status.last_finished_at.is_some());
        assert!(status.last_error_at.is_some());
    }
}

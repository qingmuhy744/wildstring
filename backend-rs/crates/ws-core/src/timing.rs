use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::{
    extract::Request,
    http::HeaderValue,
    middleware::Next,
    response::Response,
};

#[derive(Default)]
pub struct RequestTiming {
    pub db_nanos: AtomicU64,
}

tokio::task_local! {
    static ACTIVE_TIMING: Arc<RequestTiming>;
}

pub fn record_db_elapsed(duration: Duration) {
    let _ = ACTIVE_TIMING.try_with(|t| {
        t.db_nanos
            .fetch_add(duration.as_nanos() as u64, Ordering::Relaxed);
    });
}

pub async fn server_timing_middleware(req: Request, next: Next) -> Response {
    let timing = Arc::new(RequestTiming::default());
    let start = Instant::now();
    let mut response = ACTIVE_TIMING
        .scope(timing.clone(), next.run(req))
        .await;
    let total_ms = start.elapsed().as_secs_f64() * 1000.0;
    let db_ms = timing.db_nanos.load(Ordering::Relaxed) as f64 / 1_000_000.0;
    let app_ms = (total_ms - db_ms).max(0.0);
    let header_val = format!("db;dur={db_ms:.3}, app;dur={app_ms:.3}, total;dur={total_ms:.3}");
    if let Ok(val) = HeaderValue::from_str(&header_val) {
        response.headers_mut().insert("server-timing", val);
    }
    response
}

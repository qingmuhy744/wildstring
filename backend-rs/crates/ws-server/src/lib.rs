use std::path::PathBuf;

use axum::{
    extract::{DefaultBodyLimit, State},
    http::{header, StatusCode},
    middleware,
    response::{Html, IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde_json::{json, Value};
use tower_http::services::{ServeDir, ServeFile};
use ws_core::{state::AppState, APP_VERSION};

pub fn build_app(state: AppState) -> Router {
    let web_dir = state.config.web_dir.clone();
    let enable_timing = state.config.server_timing;

    let mut router = Router::new()
        .route("/health", get(health))
        .route("/health/ready", get(ready))
        .route("/oauth/authorize", get(oauth_authorize_page))
        .merge(ws_core::auth::router())
        .merge(ws_music::router())
        .merge(ws_podcasts::router())
        .merge(ws_books::router())
        .merge(ws_providers::router())
        .merge(ws_agent::router())
        .layer(DefaultBodyLimit::max(512 * 1024 * 1024));

    if enable_timing {
        router = router.layer(middleware::from_fn(
            ws_core::timing::server_timing_middleware,
        ));
    }

    if let Some(dir) = web_dir {
        let index = dir.join("index.html");
        let serve = ServeDir::new(&dir).not_found_service(ServeFile::new(index));
        router = router.fallback_service(serve);
    }

    router.with_state(state)
}

async fn health() -> Json<Value> {
    Json(json!({ "status": "ok", "version": APP_VERSION }))
}

async fn ready(State(state): State<AppState>) -> Response {
    let data_ok = tempfile::NamedTempFile::new_in(&state.config.data_dir)
        .and_then(|mut f| {
            use std::io::Write;
            f.write_all(b"wildstring-readiness")?;
            f.flush()
        })
        .is_ok();

    let db_ok = state.db.check_ready();
    let music_ok = if db_ok {
        let roots: Vec<String> = state
            .db
            .read(|conn| {
                let mut stmt = conn.prepare("SELECT root FROM libraries WHERE enabled=1")?;
                let rows = stmt.query_map([], |r| r.get::<_, String>(0))?;
                Ok(rows.filter_map(Result::ok).collect())
            })
            .unwrap_or_default();
        match roots.first() {
            None => true,
            Some(root) => std::fs::read_dir(PathBuf::from(root)).is_ok(),
        }
    } else {
        false
    };

    let available = data_ok && music_ok && db_ok;
    let status = |ok: bool| if ok { "ok" } else { "unavailable" };
    let body = json!({
        "status": status(available),
        "checks": {
            "data_directory": status(data_ok),
            "music_directory": status(music_ok),
            "database": status(db_ok),
        }
    });
    let code = if available {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };
    (code, Json(body)).into_response()
}

async fn oauth_authorize_page(State(state): State<AppState>) -> Response {
    let mut headers = axum::http::HeaderMap::new();
    headers.insert(header::CACHE_CONTROL, "no-store".parse().unwrap());
    headers.insert(header::REFERRER_POLICY, "no-referrer".parse().unwrap());
    if let Some(ref web_dir) = state.config.web_dir {
        if let Ok(html) = tokio::fs::read_to_string(web_dir.join("index.html")).await {
            return (StatusCode::OK, headers, Html(html)).into_response();
        }
    }
    (
        StatusCode::SERVICE_UNAVAILABLE,
        headers,
        Json(json!({ "detail": "web_ui_unavailable" })),
    )
        .into_response()
}

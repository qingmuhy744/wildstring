use axum::{
    body::Body,
    http::{Request, StatusCode},
};
use http_body_util::BodyExt;
use tower::ServiceExt;
use ws_core::{AppState, Config, Db};

#[tokio::test]
async fn full_server_boots_without_route_conflicts() {
    let tmp = tempfile::tempdir().unwrap();
    let data = tmp.path().join("data");
    let music = tmp.path().join("music");
    std::fs::create_dir_all(&data).unwrap();
    std::fs::create_dir_all(&music).unwrap();
    let cfg = Config::for_test(&data, &music);
    let db = Db::open(cfg.db_path()).unwrap();
    ws_core::auth::bootstrap_admin(&db, "test-admin-password-123").unwrap();
    let state = AppState::new(cfg, db);
    let app = ws_server::build_app(state);

    for path in [
        "/health",
        "/health/ready",
        "/api/v1/auth/status",
        "/.well-known/oauth-authorization-server",
    ] {
        let resp = app
            .clone()
            .oneshot(Request::builder().uri(path).body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK, "GET {path} failed");
        if path == "/health/ready" {
            let timing = resp
                .headers()
                .get("server-timing")
                .and_then(|v| v.to_str().ok());
            assert!(timing.is_some(), "expected server-timing header");
            let bytes = resp.into_body().collect().await.unwrap().to_bytes();
            let v: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(v["status"], "ok");
        }
    }
}

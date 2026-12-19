use axum::Router;
use ws_core::AppState;

mod agent;
mod agent_ops;
mod cast;
mod common;
mod mcp;
mod oauth;
mod tools;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(agent::router())
        .merge(agent_ops::router())
        .merge(mcp::router())
        .merge(oauth::router())
        .merge(cast::router())
}

use axum::Router;
use ws_core::AppState;

mod agent;
mod agent_ops;
mod cast;
mod common;
mod discover;
mod mcp;
mod oauth;
mod protocol;
mod runs;
mod secrets;
mod tools;
mod worker;

pub use worker::spawn_background;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(agent::router())
        .merge(agent_ops::router())
        .merge(discover::router())
        .merge(mcp::router())
        .merge(oauth::router())
        .merge(cast::router())
}

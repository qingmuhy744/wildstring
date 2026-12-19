pub mod auth;
pub mod browse_keys;
pub mod config;
pub mod db;
pub mod error;
pub mod events;
pub mod http_cache;
pub mod state;
pub mod timing;

pub use config::Config;
pub use db::{Db, DbReadGuard, SqlScope};
pub use error::{ApiError, ApiResult};
pub use events::{EventBus, ServerEvent};
pub use state::AppState;
pub use auth::{AuthUser, Role};

pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

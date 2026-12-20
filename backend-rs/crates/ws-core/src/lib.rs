pub mod auth;
pub mod browse_keys;
pub mod config;
pub mod db;
pub mod error;
pub mod events;
pub mod http_cache;
pub mod migrate;
pub mod state;
pub mod tasks;
pub mod timing;

pub use auth::{AuthUser, Role};
pub use config::Config;
pub use db::{Db, DbReadGuard, SqlScope};
pub use error::{ApiError, ApiResult};
pub use events::{EventBus, ServerEvent};
pub use migrate::MigrationReport;
pub use state::AppState;
pub use tasks::{spawn_periodic, spawn_periodic_with_delay, TaskRegistry, TaskStatus};

pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

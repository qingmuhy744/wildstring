pub mod catalog;
pub mod helpers;
pub mod importer;
pub mod libraries;
pub mod manage;
pub mod personal;

use axum::Router;
use ws_core::AppState;

pub use importer::import_directory;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(libraries::router())
        .merge(importer::router())
        .merge(catalog::router())
        .merge(personal::router())
        .merge(manage::router())
}

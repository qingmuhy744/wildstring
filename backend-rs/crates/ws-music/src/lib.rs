pub mod background;
pub mod catalog;
pub mod helpers;
pub mod importer;
pub mod libraries;
pub mod manage;
pub mod manage_meta;
pub mod overview;
pub mod personal;
pub mod recommendation_external;
pub mod transcoding;

use axum::Router;
use ws_core::AppState;

pub use background::spawn_background;
pub use importer::import_directory;

pub fn router() -> Router<AppState> {
    Router::new()
        .merge(libraries::router())
        .merge(importer::router())
        .merge(catalog::router())
        .merge(personal::router())
        .merge(manage::router())
        .merge(manage_meta::router())
        .merge(overview::router())
        .merge(transcoding::router())
        .merge(recommendation_external::router())
}

//! Read-only catalog endpoints, mirroring `library/api.py` response shapes.

use axum::{routing::get, Router};
use ws_core::state::AppState;

mod albums;
mod artists;
mod browse;
mod common;
mod cover;
mod file_info;
mod lyrics;
mod tracks;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/v1/tracks", get(tracks::list_tracks))
        .route("/api/v1/tracks/{track_id}", get(tracks::get_track))
        .route("/api/v1/tracks/{track_id}/lyrics", get(lyrics::get_lyrics))
        .route("/api/v1/tracks/{track_id}/cover", get(cover::get_cover))
        .route(
            "/api/v1/tracks/{track_id}/file-info",
            get(file_info::get_file_info),
        )
        .route("/api/v1/albums", get(albums::list_albums))
        .route("/api/v1/albums/{album_id}", get(albums::get_album))
        .route(
            "/api/v1/albums/{album_id}/tracks",
            get(tracks::album_tracks),
        )
        .route("/api/v1/artists", get(artists::list_artists))
        .route("/api/v1/artists/{artist_id}", get(artists::get_artist))
        .route(
            "/api/v1/artists/{artist_id}/albums",
            get(albums::artist_albums),
        )
        .route(
            "/api/v1/artists/{artist_id}/tracks",
            get(tracks::artist_tracks),
        )
        .route("/api/v1/browse-index", get(browse::browse_index))
}

/// `SELECT <Python Track columns> FROM tracks t LEFT JOIN user_track_state s ...`,
/// without a `WHERE`. Rows map with [`crate::helpers::row_to_track_json`].
pub(crate) const TRACK_FROM: &str = concat!(
    "SELECT ",
    crate::track_columns!(),
    " FROM tracks t \
     LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user()"
);

/// [`TRACK_FROM`] limited to available tracks in visible libraries; append `AND ...`.
pub(crate) const TRACK_SELECT: &str = concat!(
    "SELECT ",
    crate::track_columns!(),
    " FROM tracks t \
     LEFT JOIN user_track_state s ON s.track_id = t.id AND s.user_id = active_user() \
     WHERE t.status = 'available' AND library_visible(t.library_id)"
);

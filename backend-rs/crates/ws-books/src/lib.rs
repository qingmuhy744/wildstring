pub mod access;
pub mod audiobook;
pub mod books;
pub mod epub;
pub mod ink_storage;
pub mod libraries;
pub mod notes;
pub mod pdf;
pub mod progress;
pub mod recap;
pub mod references;
pub mod txt;
pub mod watch;

use axum::{
    routing::{delete, get, patch, post, put},
    Router,
};
use ws_core::AppState;

/// Spawn background tasks owned by `ws-books` (library watch & auto-scan).
pub fn spawn_background(state: AppState) {
    watch::spawn_background(state);
}

pub fn router() -> Router<AppState> {
    Router::new()
        // Book libraries & intake
        .route(
            "/api/v1/book-libraries",
            get(libraries::list_libraries).post(libraries::create_library),
        )
        .route(
            "/api/v1/book-libraries/{library_id}",
            put(libraries::update_library).delete(libraries::delete_library),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/access",
            get(libraries::get_library_access),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/access/{user_id}",
            put(libraries::put_library_access),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/rules",
            get(libraries::get_library_rules).put(libraries::put_library_rules),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/rules/preview",
            post(libraries::preview_library_rules),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/scan",
            post(libraries::trigger_scan),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/scans",
            get(libraries::list_scans),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/repair",
            post(libraries::repair_library),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/skipped-files",
            get(libraries::list_skipped_files),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/skipped-files/batch-resolve",
            post(libraries::batch_resolve_skipped_files),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/skipped-files/{item_id}/resolve",
            post(libraries::resolve_skipped_file),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/export-sidecars",
            post(libraries::export_sidecars),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/migrations",
            get(libraries::list_migrations).post(libraries::create_migration),
        )
        .route(
            "/api/v1/book-libraries/{library_id}/migrations/{job_id}/retry",
            post(libraries::retry_migration),
        )
        // Books CRUD, series, metadata, pairing
        .route("/api/v1/books", get(books::list_books))
        .route("/api/v1/books/batch", post(books::batch_books))
        .route(
            "/api/v1/books/metadata/sources",
            get(books::get_metadata_sources).put(books::put_metadata_sources),
        )
        .route("/api/v1/books/series", get(books::list_series))
        .route(
            "/api/v1/books/note-settings",
            get(notes::get_note_settings_handler).put(notes::put_note_settings_handler),
        )
        .route("/api/v1/books/notes/search", get(notes::search_notes))
        .route("/api/v1/books/upload", post(books::upload_book))
        .route(
            "/api/v1/books/{book_id}",
            get(books::get_book).delete(books::delete_book),
        )
        .route(
            "/api/v1/books/{book_id}/carriers/{carrier}",
            delete(books::delete_carrier),
        )
        .route(
            "/api/v1/books/{book_id}/cover",
            get(books::get_cover).post(books::upload_cover),
        )
        .route(
            "/api/v1/books/{book_id}/metadata",
            get(books::get_metadata).patch(books::patch_metadata),
        )
        .route(
            "/api/v1/books/{book_id}/metadata/search",
            get(books::search_metadata),
        )
        .route("/api/v1/books/{book_id}/pair", post(books::pair_books))
        .route("/api/v1/books/{book_id}/split", post(books::split_book))
        .route("/api/v1/books/{book_id}/rescan", post(books::rescan_book))
        // Ebook content & download
        .route("/api/v1/books/{book_id}/ebook", post(books::attach_ebook))
        .route(
            "/api/v1/books/{book_id}/ebook/manifest",
            get(books::get_ebook_manifest),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/chapters/{spine_index}",
            get(books::get_ebook_chapter),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/assets/{*asset_path}",
            get(books::get_ebook_asset),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/download",
            get(books::download_ebook).head(books::head_ebook_download),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/search",
            get(books::search_ebook),
        )
        // PDF content, rendering, search & ink
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/outline",
            get(pdf::get_pdf_outline),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/search",
            get(pdf::search_pdf),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/ink-pages",
            get(pdf::get_ink_pages),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/ink-notes",
            get(pdf::get_ink_notes),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/ink",
            get(pdf::get_pdf_ink).put(pdf::put_pdf_ink),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/ink-note",
            put(pdf::put_ink_note).delete(pdf::delete_ink_note),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/page.jpg",
            get(pdf::get_pdf_page_jpg),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/detail.png",
            get(pdf::get_pdf_detail_png),
        )
        .route(
            "/api/v1/books/{book_id}/ebook/pdf/{sha256}/{page}/lines",
            get(pdf::get_pdf_page_lines),
        )
        // Audiobook manifest, chapters, streaming, transcripts & recap
        .route(
            "/api/v1/books/{book_id}/audiobook",
            get(audiobook::get_audiobook),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/chapters/batch",
            patch(audiobook::patch_chapters_batch),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/chapters/reset-from-tracks",
            post(audiobook::reset_chapters_from_tracks),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/chapters/{chapter_index}",
            patch(audiobook::patch_chapter),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/files/reorder",
            post(audiobook::reorder_files),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/files/{file_index}/stream",
            get(audiobook::stream_audiobook_file).head(audiobook::head_audiobook_file),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/transcribe",
            post(audiobook::transcribe_audiobook),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/transcripts/{chapter_index}",
            get(audiobook::get_transcript),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/transcripts/{chapter_index}/reference",
            get(audiobook::get_transcript_reference),
        )
        .route(
            "/api/v1/books/{book_id}/audiobook/recap",
            post(audiobook::audiobook_recap),
        )
        // Progress, bookmarks & annotations
        .route(
            "/api/v1/books/{book_id}/reading-progress",
            get(progress::get_reading_progress).put(progress::put_reading_progress),
        )
        .route(
            "/api/v1/books/{book_id}/listening-progress",
            get(progress::get_listening_progress).put(progress::put_listening_progress),
        )
        .route(
            "/api/v1/books/{book_id}/progress",
            delete(progress::delete_progress),
        )
        .route(
            "/api/v1/books/{book_id}/progress/complete",
            post(progress::complete_progress),
        )
        .route(
            "/api/v1/books/{book_id}/chapter-progress",
            get(progress::get_chapter_progress),
        )
        .route(
            "/api/v1/books/{book_id}/bookmarks",
            get(progress::list_bookmarks).post(progress::create_bookmark),
        )
        .route(
            "/api/v1/books/{book_id}/bookmarks/{identity}",
            put(progress::update_bookmark).delete(progress::delete_bookmark),
        )
        .route(
            "/api/v1/books/{book_id}/annotations",
            get(progress::list_annotations).post(progress::create_annotation),
        )
        .route(
            "/api/v1/books/{book_id}/annotations/{identity}",
            put(progress::update_annotation).delete(progress::delete_annotation),
        )
        // Reader shell route
        .route("/books/{book_id}/read", get(books::read_book_page))
}

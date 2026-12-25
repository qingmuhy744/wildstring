//! Shared SQL building blocks for the catalog read endpoints.
//!
//! Mirrors `library/repository.py`: library scope (`selected_libraries` / `statuses`),
//! LIKE-escaped search patterns and named-parameter plumbing.

use rusqlite::{types::Value as SqlValue, ToSql};
use ws_core::browse_keys::normalize;

pub const ROLES: [&str; 6] = [
    "artist",
    "album_artist",
    "vocalist",
    "lyricist",
    "composer",
    "arranger",
];

/// Ordered named parameters; only parameters referenced by the SQL may be bound.
#[derive(Default)]
pub struct Binds {
    items: Vec<(String, SqlValue)>,
}

impl Binds {
    pub fn add(&mut self, name: &str, value: impl Into<SqlValue>) {
        self.items.push((format!(":{name}"), value.into()));
    }

    pub fn params(&self) -> Vec<(&str, &dyn ToSql)> {
        self.items
            .iter()
            .map(|(k, v)| (k.as_str(), v as &dyn ToSql))
            .collect()
    }
}

/// `normalize(q)` with LIKE metacharacters escaped (`ESCAPE '\'`).
pub fn like_query(q: &str) -> String {
    normalize(q)
        .replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
}

/// Status filter for `include_unavailable` queries.
pub fn status_clause(alias: &str, include_unavailable: bool) -> String {
    if include_unavailable {
        format!("{alias}.status IN ('available','missing','unreadable')")
    } else {
        format!("{alias}.status = 'available'")
    }
}

/// Library scope: libraries visible to the user, narrowed to the `X-Library-Id` header.
pub fn library_clause(alias: &str, binds: &mut Binds, requested: Option<&str>) -> String {
    match requested.filter(|s| !s.is_empty()) {
        Some(lib) => {
            binds.add("selected_library", lib.to_string());
            format!(
                "library_visible({alias}.library_id) AND {alias}.library_id = :selected_library"
            )
        }
        None => format!("library_visible({alias}.library_id)"),
    }
}

/// Register the SQL `normalized()` function used by tag/genre/label filters.
pub fn register_normalized(conn: &rusqlite::Connection) -> rusqlite::Result<()> {
    use rusqlite::functions::FunctionFlags;
    conn.create_scalar_function(
        "normalized",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| {
            let value: Option<String> = ctx.get(0)?;
            Ok(normalize(value.as_deref().unwrap_or("")))
        },
    )
}

/// `(tag, genre, label)` stripped of whitespace; blank means "no filter".
pub fn trimmed(value: Option<String>) -> Option<String> {
    value
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

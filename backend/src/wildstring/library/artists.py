"""Artist identities and read-only credits derived from existing metadata."""

import hashlib
import json
import sqlite3

from wildstring.library.metadata import normalize
from wildstring.library.tag_fields import valid_date

ARTIST_CREDITS = """WITH artist_credits AS (
    SELECT DISTINCT t.id AS track_id, p.id AS artist_id, p.name, p.normalized, p.name_sort, p.name_group
    FROM track_credits c JOIN tracks t ON t.id=c.track_id JOIN people p ON p.id=c.person_id
    WHERE t.library_id IN (SELECT value FROM json_each(:selected_libraries))
    AND t.status IN (SELECT value FROM json_each(:statuses))
    AND (:role IS NULL OR c.role=:role)
)
"""
ARTIST_SUMMARY = """SELECT c.artist_id AS id, min(c.name) AS name,
    min(c.name_sort) AS name_sort, min(c.name_group) AS name_group,
    count(DISTINCT t.id) AS track_count, count(DISTINCT t.album_id) AS album_count,
    sum(t.duration_ms) AS duration_ms,
    COALESCE(min(CASE WHEN t.has_cover THEN t.id END), min(t.id)) AS cover_track_id
    FROM (SELECT artist_id, track_id, min(name) AS name, min(name_sort) AS name_sort,
          min(name_group) AS name_group, min(normalized) AS normalized FROM artist_credits
          GROUP BY artist_id, track_id) c JOIN tracks t ON t.id = c.track_id
"""


def artist_key(library_id: str, name: str) -> str:
    value = json.dumps([library_id, normalize(name)], ensure_ascii=False)
    return hashlib.sha256(value.encode()).hexdigest()


def configure_artist_queries(
    connection: sqlite3.Connection, role: str | None = None, *, include_unavailable: bool = False
) -> None:
    connection.create_function("artist_key", 2, artist_key, deterministic=True)
    connection.create_function("normalized", 1, normalize, deterministic=True)
    connection.create_function("valid_date", 1, valid_date, deterministic=True)
    connection.create_function("credit_role", 0, lambda: role)
    connection.create_function(
        "track_available",
        1,
        lambda status: (
            status == "available" or (include_unavailable and status in ("missing", "unreadable"))
        ),
    )

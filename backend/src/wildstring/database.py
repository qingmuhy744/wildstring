"""SQLite storage shared by the API and one-shot scanner."""

import json
import sqlite3
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

try:
    import fcntl
except ImportError:  # pragma: no cover - non-POSIX hosts
    fcntl = None

from wildstring.library.albums import album_key
from wildstring.provider_schema import SCHEMA as PROVIDER_SCHEMA
from wildstring.server_timing import TimedConnection, TimedReader, current_timing, measure_sqlite
from wildstring.sqlite_reads import Reader, read_pool

SCHEMA_VERSION = 88
PODCAST_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS podcasts (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    author TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    feed_url TEXT NOT NULL UNIQUE,
    cover_url TEXT NOT NULL DEFAULT '',
    auto_update INTEGER NOT NULL DEFAULT 1,
    update_interval_minutes INTEGER NOT NULL DEFAULT 60,
    download_policy TEXT NOT NULL DEFAULT 'latest_3',
    retention_policy TEXT NOT NULL DEFAULT 'keep',
    slow_download INTEGER NOT NULL DEFAULT 0,
    max_retries INTEGER NOT NULL DEFAULT 3,
    retry_backoff_base INTEGER NOT NULL DEFAULT 5,
    last_updated_at TEXT,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS podcast_episodes (
    id TEXT PRIMARY KEY,
    podcast_id TEXT NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
    guid TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    audio_url TEXT NOT NULL,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    pub_date TEXT NOT NULL DEFAULT '',
    episode_number INTEGER,
    season_number INTEGER,
    created_at TEXT NOT NULL,
    local_path TEXT,
    download_status TEXT NOT NULL DEFAULT 'none',
    UNIQUE(podcast_id, guid)
);
CREATE INDEX IF NOT EXISTS episodes_by_podcast ON podcast_episodes(podcast_id, pub_date DESC);
CREATE TABLE IF NOT EXISTS podcast_progress (
    user_id TEXT NOT NULL,
    episode_id TEXT NOT NULL REFERENCES podcast_episodes(id) ON DELETE CASCADE,
    position_seconds INTEGER NOT NULL DEFAULT 0,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    completed INTEGER NOT NULL DEFAULT 0,
    last_listened_at TEXT NOT NULL,
    PRIMARY KEY(user_id, episode_id)
);
PRAGMA user_version = 32;
COMMIT;
"""
TRANSCODING_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE transcoding_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    retention_days INTEGER NOT NULL DEFAULT 7,
    max_size_mb INTEGER NOT NULL DEFAULT 10240,
    max_concurrent INTEGER NOT NULL DEFAULT 2,
    version INTEGER NOT NULL DEFAULT 1,
    generation INTEGER NOT NULL DEFAULT 0
);
INSERT INTO transcoding_settings(id) VALUES (1);
CREATE TABLE transcoding_cache (
    key TEXT PRIMARY KEY,
    filename TEXT NOT NULL,
    track_id TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    accessed_at REAL NOT NULL
);
PRAGMA user_version = 11;
COMMIT;
"""
ACCESS_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE site_access (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 0 CHECK(enabled IN (0,1)),
    hosts TEXT NOT NULL DEFAULT '[]',
    version INTEGER NOT NULL DEFAULT 1
);
INSERT INTO site_access(id) VALUES (1);
PRAGMA user_version = 10;
COMMIT;
"""
LYRICS_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS track_lyrics (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    text TEXT,
    version INTEGER NOT NULL DEFAULT 1
);
PRAGMA user_version = 8;
COMMIT;
"""
USERS_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE users (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL COLLATE NOCASE UNIQUE,
    password_hash TEXT,
    role TEXT NOT NULL CHECK(role IN ('admin', 'user')),
    enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0, 1)),
    version INTEGER NOT NULL DEFAULT 1
);
INSERT INTO users(id, username, password_hash, role)
VALUES ('admin', 'admin', (SELECT password_hash FROM admin WHERE id=1), 'admin');
DROP TABLE admin;
ALTER TABLE sessions ADD COLUMN user_id TEXT NOT NULL DEFAULT 'admin';
CREATE INDEX sessions_user_id ON sessions(user_id);
ALTER TABLE playlists ADD COLUMN user_id TEXT NOT NULL DEFAULT 'admin';
DROP INDEX one_favorites_playlist;
CREATE UNIQUE INDEX one_favorites_playlist ON playlists(library_id, user_id) WHERE kind='favorites';
CREATE INDEX playlists_owner ON playlists(user_id, library_id);
ALTER TABLE listening_sessions ADD COLUMN user_id TEXT NOT NULL DEFAULT 'admin';
CREATE TABLE user_track_state (
    user_id TEXT NOT NULL REFERENCES users(id),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    loved INTEGER NOT NULL DEFAULT 0 CHECK(loved IN (0, 1)),
    loved_at TEXT,
    play_count INTEGER NOT NULL DEFAULT 0,
    listened_ms INTEGER NOT NULL DEFAULT 0,
    last_played_at TEXT,
    PRIMARY KEY(user_id, track_id)
);
INSERT INTO user_track_state
SELECT 'admin', id, loved, loved_at, play_count, listened_ms, last_played_at FROM tracks
WHERE loved OR play_count OR listened_ms OR last_played_at IS NOT NULL;
CREATE VIEW personal_tracks AS
SELECT t.id, t.library_id, t.path, t.title, t.title_source, t.artists, t.album, t.album_artists,
    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
    t.has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, t.search_text, t.album_id,
    t.added_at, COALESCE(s.loved,0) AS loved, s.loved_at,
    COALESCE(s.play_count,0) AS play_count, COALESCE(s.listened_ms,0) AS listened_ms,
    s.last_played_at
FROM tracks t LEFT JOIN user_track_state s ON s.track_id=t.id AND s.user_id=active_user();
PRAGMA user_version = 9;
COMMIT;
"""
INTAKE_SCHEMA = """
BEGIN IMMEDIATE;
ALTER TABLE admin_jobs ADD COLUMN automatic INTEGER NOT NULL DEFAULT 0;
CREATE TABLE intake_settings (
    library_id TEXT PRIMARY KEY REFERENCES libraries(id),
    enabled INTEGER NOT NULL DEFAULT 0,
    interval_seconds INTEGER NOT NULL DEFAULT 60,
    stable_seconds INTEGER NOT NULL DEFAULT 120,
    version INTEGER NOT NULL DEFAULT 1
);
CREATE TABLE intake_items (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    source_root TEXT NOT NULL,
    source_path TEXT NOT NULL,
    signature TEXT NOT NULL,
    state TEXT NOT NULL,
    metadata TEXT NOT NULL DEFAULT '{}',
    issues TEXT NOT NULL DEFAULT '[]',
    staged TEXT,
    staged_sha256 TEXT,
    overrides TEXT NOT NULL DEFAULT '{}',
    outputs TEXT NOT NULL DEFAULT '[]',
    version INTEGER NOT NULL DEFAULT 1,
    changed_at REAL NOT NULL,
    updated_at REAL NOT NULL,
    UNIQUE(library_id, source_root, source_path)
);
CREATE INDEX intake_library_state ON intake_items(library_id, state, updated_at);
PRAGMA user_version = 7;
COMMIT;
"""
MANAGEMENT_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE track_metadata (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    observed TEXT NOT NULL,
    overrides TEXT NOT NULL DEFAULT '{}',
    version INTEGER NOT NULL DEFAULT 1
);
INSERT INTO track_metadata(track_id, observed)
SELECT id, json_object('title', title, 'title_source', title_source,
    'artists', json(artists), 'album', album, 'album_artists', json(album_artists),
    'track_number', track_number, 'disc_number', disc_number) FROM tracks;
CREATE TABLE admin_jobs (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    kind TEXT NOT NULL CHECK(kind IN ('import', 'scan')),
    full INTEGER NOT NULL,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    import_id TEXT,
    scan_id TEXT,
    result TEXT,
    error TEXT
);
CREATE UNIQUE INDEX one_active_library_job ON admin_jobs(library_id)
    WHERE status IN ('queued', 'running');
CREATE TABLE library_preferences (
    library_id TEXT PRIMARY KEY REFERENCES libraries(id),
    name TEXT NOT NULL DEFAULT '我的曲库',
    version INTEGER NOT NULL DEFAULT 1
);
PRAGMA user_version = 6;
COMMIT;
"""
PERSONAL_SCHEMA = """
BEGIN IMMEDIATE;
ALTER TABLE tracks ADD COLUMN loved INTEGER NOT NULL DEFAULT 0 CHECK(loved IN (0, 1));
ALTER TABLE tracks ADD COLUMN loved_at TEXT;
ALTER TABLE tracks ADD COLUMN play_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE tracks ADD COLUMN listened_ms INTEGER NOT NULL DEFAULT 0;
ALTER TABLE tracks ADD COLUMN last_played_at TEXT;
ALTER TABLE tracks ADD COLUMN added_at TEXT NOT NULL DEFAULT '';
UPDATE tracks SET added_at = COALESCE(
    (SELECT started_at FROM scan_runs WHERE id = tracks.seen_run), strftime('%Y-%m-%dT%H:%M:%f+00:00', 'now')
);
CREATE TABLE playlists (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    name TEXT NOT NULL,
    kind TEXT NOT NULL CHECK(kind IN ('manual', 'smart', 'favorites')),
    definition TEXT,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX playlists_library ON playlists(library_id);
CREATE UNIQUE INDEX one_favorites_playlist ON playlists(library_id) WHERE kind = 'favorites';
CREATE TABLE playlist_tracks (
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK(position >= 0),
    PRIMARY KEY(playlist_id, track_id),
    UNIQUE(playlist_id, position)
);
CREATE TABLE listening_sessions (
    id TEXT PRIMARY KEY,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    started_at REAL NOT NULL,
    reported_ms INTEGER NOT NULL DEFAULT 0,
    counted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX listening_track ON listening_sessions(track_id);
PRAGMA user_version = 5;
COMMIT;
"""
IMPORT_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS import_runs (
    id TEXT PRIMARY KEY,
    status TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    counts TEXT NOT NULL,
    errors TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS imported_files (
    source_root TEXT NOT NULL,
    source_path TEXT NOT NULL,
    target_root TEXT NOT NULL,
    target_path TEXT NOT NULL,
    source_size INTEGER NOT NULL,
    source_mtime INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    PRIMARY KEY(source_root, source_path, target_root)
);
CREATE INDEX IF NOT EXISTS imports_by_hash ON imported_files(target_root, sha256);
PRAGMA user_version = 4;
COMMIT;
"""
AUTH_SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS admin (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    password_hash TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    expires_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS login_guard (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    failures INTEGER NOT NULL,
    blocked_until INTEGER NOT NULL
);
INSERT OR IGNORE INTO login_guard VALUES (1, 0, 0);
PRAGMA user_version = 2;
COMMIT;
"""
SCHEMA = """
BEGIN IMMEDIATE;
CREATE TABLE IF NOT EXISTS libraries (
    id TEXT PRIMARY KEY,
    root TEXT NOT NULL UNIQUE
);
CREATE TABLE IF NOT EXISTS scan_runs (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    status TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    counts TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tracks (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id),
    path TEXT NOT NULL,
    title TEXT NOT NULL,
    title_source TEXT NOT NULL,
    artists TEXT NOT NULL,
    album TEXT,
    album_artists TEXT NOT NULL,
    track_number INTEGER,
    disc_number INTEGER,
    duration_ms INTEGER NOT NULL,
    format TEXT NOT NULL,
    sample_rate INTEGER,
    channels INTEGER,
    has_cover INTEGER NOT NULL,
    size_bytes INTEGER NOT NULL,
    mtime_ns INTEGER NOT NULL,
    status TEXT NOT NULL,
    seen_run TEXT NOT NULL REFERENCES scan_runs(id),
    search_text TEXT NOT NULL,
    UNIQUE(library_id, path)
);
CREATE INDEX IF NOT EXISTS tracks_library_status ON tracks(library_id, status);
CREATE TABLE IF NOT EXISTS scan_errors (
    id INTEGER PRIMARY KEY,
    run_id TEXT NOT NULL REFERENCES scan_runs(id),
    path TEXT NOT NULL,
    code TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS errors_by_run ON scan_errors(run_id, id);
PRAGMA user_version = 1;
COMMIT;
"""


class Database:
    def __init__(self, data_dir: Path, user_id: str = "admin"):
        self.path = data_dir / "wildstring.sqlite3"
        self.user_id = user_id

    def close(self) -> None:
        """Release idle readers for this path and retire any outstanding leases."""
        read_pool.close(self.path)

    @contextmanager
    def connect(
        self, *, write: bool = False, create: bool = False, scoped: bool = True
    ) -> Iterator[sqlite3.Connection]:
        pooled = False
        if not scoped and (write or create):
            raise ValueError("scoped=False requires a read-only connection")
        if not write and not create:
            pooled = True
        mode = "rwc" if create else "rw" if write else "ro"
        timed = current_timing.get() is not None
        partition = scoped, timed
        entry = None
        connection = None
        if pooled:
            entry, connection = read_pool.take(self.path, partition)
        new = connection is None
        if new:
            factory = (
                (TimedReader if pooled else TimedConnection)
                if timed
                else (Reader if pooled else sqlite3.Connection)
            )
            connect = measure_sqlite(sqlite3.connect) if timed else sqlite3.connect
            connection = connect(
                f"{self.path.as_uri()}?mode={mode}",
                uri=True,
                timeout=10,
                check_same_thread=not pooled,
                factory=factory,
            )
        try:
            if new:
                connection.row_factory = sqlite3.Row
                connection.execute("PRAGMA foreign_keys = ON")
                if pooled:
                    connection.execute("PRAGMA temp_store = MEMORY")
                    connection.execute("PRAGMA cache_size = -1024")
            if not write:
                connection.execute("BEGIN")
            if scoped:
                from wildstring.library.scope import configure_scope

                current = pooled and connection.scope_supported
                version = 36 if current else connection.execute("PRAGMA user_version").fetchone()[0]
                if pooled and version == SCHEMA_VERSION:
                    connection.scope_supported = True
                configure_scope(
                    connection,
                    self.user_id,
                    supported=version >= 36,
                    fresh=write,
                    database_path=self.path,
                )
            yield connection
            if write:
                connection.commit()
        finally:
            try:
                if pooled:
                    connection.end_lease()
                elif connection.in_transaction:
                    connection.rollback()
            except BaseException:
                connection.close()
                raise
            if pooled and entry is not None:
                read_pool.put(self.path, partition, entry, connection)
            else:
                connection.close()

    @contextmanager
    def _initialize_lock(self) -> Iterator[None]:
        if fcntl is None:
            yield
            return
        lock_path = self.path.with_suffix(".init.lock")
        with lock_path.open("a+b") as handle:
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)

    def initialize(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self._initialize_lock(), self.connect(write=True, create=True) as connection:
            current = connection.execute("PRAGMA user_version").fetchone()[0]
            if current < SCHEMA_VERSION:
                self.close()
            if current > SCHEMA_VERSION:
                raise RuntimeError("Database schema is newer than this application")
            if current == 0:
                connection.executescript(SCHEMA)
            if current < 2:
                connection.executescript(AUTH_SCHEMA)
            if current < 3:
                connection.execute("BEGIN IMMEDIATE")
                if connection.execute("PRAGMA user_version").fetchone()[0] < 3:
                    connection.execute(
                        "ALTER TABLE tracks ADD COLUMN album_id TEXT NOT NULL DEFAULT ''"
                    )
                    rows = connection.execute(
                        "SELECT id, library_id, path, album, album_artists FROM tracks"
                    ).fetchall()
                    connection.executemany(
                        "UPDATE tracks SET album_id = ? WHERE id = ?",
                        [
                            (
                                album_key(
                                    row["library_id"],
                                    row["path"],
                                    row["album"],
                                    json.loads(row["album_artists"]),
                                ),
                                row["id"],
                            )
                            for row in rows
                        ],
                    )
                    connection.execute(
                        "CREATE INDEX tracks_album ON tracks(library_id, album_id, status)"
                    )
                    connection.execute("PRAGMA user_version = 3")
                connection.commit()
            if current < 4:
                connection.executescript(IMPORT_SCHEMA)
            if current < 5:
                connection.executescript(PERSONAL_SCHEMA)
            if current < 6:
                connection.executescript(MANAGEMENT_SCHEMA)
            if current < 7:
                connection.executescript(INTAKE_SCHEMA)
            if current < 8:
                connection.executescript(LYRICS_SCHEMA)
            if current < 9:
                connection.executescript(USERS_SCHEMA)
            if current < 10:
                connection.executescript(ACCESS_SCHEMA)
            if current < 11:
                connection.executescript(TRANSCODING_SCHEMA)
            if current < 12:
                connection.executescript(PROVIDER_SCHEMA)
                from wildstring.library.edits import apply_effective

                for row in connection.execute("SELECT id FROM tracks").fetchall():
                    apply_effective(connection, row["id"])
                connection.execute("PRAGMA user_version = 12")
                connection.commit()
            if current < 13:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    ALTER TABLE provider_settings ADD COLUMN acoustid INTEGER NOT NULL DEFAULT 0;
                    ALTER TABLE provider_settings ADD COLUMN priority TEXT NOT NULL DEFAULT '["musicbrainz","lastfm"]';
                    ALTER TABLE metadata_suggestions ADD COLUMN match TEXT NOT NULL DEFAULT '{}';
                    ALTER TABLE provider_jobs ADD COLUMN refresh_mode TEXT NOT NULL DEFAULT 'all';
                    ALTER TABLE provider_jobs ADD COLUMN force INTEGER NOT NULL DEFAULT 0;
                    PRAGMA user_version = 13;
                    COMMIT;
                """)
            if current < 14:
                from wildstring.experience_schema import SCHEMA as EXPERIENCE_SCHEMA

                connection.executescript(EXPERIENCE_SCHEMA)
            if current < 15:
                from wildstring.provider_batches import SCHEMA as REFRESH_BATCH_SCHEMA

                connection.executescript(REFRESH_BATCH_SCHEMA)
            if current < 16:
                from wildstring.provider_tasks import SCHEMA as PROVIDER_TASK_SCHEMA

                connection.executescript(PROVIDER_TASK_SCHEMA)
            if current < 17:
                from wildstring.agent_schema import SCHEMA as AGENT_SCHEMA

                connection.executescript(AGENT_SCHEMA)
            if current < 18:
                from wildstring.recommendation_schema import SCHEMA as RECOMMENDATION_SCHEMA

                connection.executescript(RECOMMENDATION_SCHEMA)
            if current < 19:
                from wildstring.research_schema import SCHEMA as RESEARCH_SCHEMA

                connection.executescript(RESEARCH_SCHEMA)
            if current < 20:
                from wildstring.music_plugin_schema import SCHEMA as MUSIC_PLUGIN_SCHEMA

                connection.executescript(MUSIC_PLUGIN_SCHEMA)
            if current < 21:
                from wildstring.lyric_scan_schema import SCHEMA as LYRIC_SCAN_SCHEMA

                connection.executescript(LYRIC_SCAN_SCHEMA)
            if current < 22:
                from wildstring.library.download_policy import SCHEMA as DOWNLOAD_SCHEMA

                connection.executescript(DOWNLOAD_SCHEMA)
            if current < 23:
                from wildstring.playback_handoff_schema import SCHEMA as PLAYBACK_HANDOFF_SCHEMA

                connection.executescript(PLAYBACK_HANDOFF_SCHEMA)
            if current < 24:
                from wildstring.album_release_locks import SCHEMA as ALBUM_RELEASE_LOCK_SCHEMA

                connection.executescript(ALBUM_RELEASE_LOCK_SCHEMA)
            if current < 25:
                columns = {row[1] for row in connection.execute("PRAGMA table_info(agent_events)")}
                if "actions" not in columns:
                    connection.execute(
                        "ALTER TABLE agent_events ADD COLUMN actions TEXT NOT NULL DEFAULT '[]'"
                    )
                connection.execute("PRAGMA user_version = 25")
            if current < 26:
                from wildstring.provider_refresh_schema import SCHEMA as PROVIDER_REFRESH_SCHEMA

                connection.executescript(PROVIDER_REFRESH_SCHEMA)
            if current < 27:
                if "profile" not in {
                    row[1] for row in connection.execute("PRAGMA table_info(users)")
                }:
                    connection.execute("BEGIN IMMEDIATE")
                    connection.execute(
                        "ALTER TABLE users ADD COLUMN profile TEXT NOT NULL DEFAULT 'listener' "
                        "CHECK(profile IN ('owner', 'librarian', 'editor', 'listener'))"
                    )
                    connection.execute("UPDATE users SET profile='owner' WHERE role='admin'")
                    connection.execute("PRAGMA user_version = 27")
                    connection.commit()
                else:
                    connection.execute("PRAGMA user_version = 27")
            if current < 28:
                connection.executescript(
                    """
                    BEGIN IMMEDIATE;
                    CREATE TABLE IF NOT EXISTS library_trash (
                        id TEXT PRIMARY KEY,
                        library_id TEXT NOT NULL REFERENCES libraries(id),
                        album_id TEXT NOT NULL,
                        entries TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        created_by TEXT NOT NULL,
                        status TEXT NOT NULL DEFAULT 'trashed'
                            CHECK(status IN ('trashed', 'restored', 'purged'))
                    );
                    CREATE INDEX IF NOT EXISTS library_trash_album ON library_trash(library_id, album_id, created_at);
                    PRAGMA user_version = 28;
                    COMMIT;
                    """
                )
            if current < 29:
                columns = {row[1] for row in connection.execute("PRAGMA table_info(admin_jobs)")}
                if "scope_path" not in columns:
                    connection.execute("BEGIN IMMEDIATE")
                    connection.execute(
                        "ALTER TABLE admin_jobs ADD COLUMN scope_path TEXT NOT NULL DEFAULT '.'"
                    )
                    connection.execute("PRAGMA user_version = 29")
                    connection.commit()
                else:
                    connection.execute("PRAGMA user_version = 29")
            if current < 30:
                columns = {row[1] for row in connection.execute("PRAGMA table_info(users)")}
                if "role" in columns:
                    connection.execute("BEGIN IMMEDIATE")
                    connection.execute("ALTER TABLE users DROP COLUMN role")
                    connection.execute("PRAGMA user_version = 30")
                    connection.commit()
                else:
                    connection.execute("PRAGMA user_version = 30")
            if current < 31:
                columns = {row[1] for row in connection.execute("PRAGMA table_info(users)")}
                connection.execute("BEGIN IMMEDIATE")
                if "display_name" not in columns:
                    connection.execute(
                        "ALTER TABLE users ADD COLUMN display_name TEXT NOT NULL DEFAULT ''"
                    )
                if "email" not in columns:
                    connection.execute(
                        "ALTER TABLE users ADD COLUMN email TEXT NOT NULL DEFAULT ''"
                    )
                columns = {
                    row[1]
                    for row in connection.execute("PRAGMA table_info(recommendation_preferences)")
                }
                if "daily_enabled" not in columns:
                    connection.execute(
                        "ALTER TABLE recommendation_preferences ADD COLUMN daily_enabled INTEGER NOT NULL DEFAULT 0"
                    )
                if "daily_time" not in columns:
                    connection.execute(
                        "ALTER TABLE recommendation_preferences ADD COLUMN daily_time TEXT NOT NULL DEFAULT '00:00'"
                    )
                connection.execute("PRAGMA user_version = 31")
                connection.commit()
            if current < 32:
                connection.executescript(PODCAST_SCHEMA)
            if current < 33:
                from wildstring.podcast_playback_schema import SCHEMA as PODCAST_PLAYBACK_SCHEMA

                connection.executescript(PODCAST_PLAYBACK_SCHEMA)
            if current < 34:
                from wildstring.podcast_progress import SCHEMA as PODCAST_PROGRESS_SCHEMA

                connection.executescript(PODCAST_PROGRESS_SCHEMA)
            if current < 35:
                from wildstring.podcast_publishers import migrate as migrate_publishers

                migrate_publishers(connection)
            if current < 36:
                from wildstring.library.catalog_schema import migrate as migrate_libraries

                migrate_libraries(connection)
            if current < 37:
                from wildstring.storage_schema import migrate as migrate_storage

                migrate_storage(connection)
            if current < 38:
                from wildstring.catalog_policy_schema import migrate as migrate_catalog_policy

                migrate_catalog_policy(connection)
            if current < 39:
                from wildstring.standard_audio_cleanup_schema import (
                    migrate as migrate_audio_cleanup,
                )

                migrate_audio_cleanup(connection)
            if current < 40:
                from wildstring.podcast_user_schema import migrate as migrate_podcast_users

                migrate_podcast_users(connection)
            if current < 41:
                from wildstring.podcast_playback_schema import CACHE_SCHEMA

                connection.executescript(CACHE_SCHEMA)
            if current < 42:
                from wildstring.login_guard_schema import migrate as migrate_login_guards

                migrate_login_guards(connection)
            # Pre-merge podcast-search development databases used versions 43-45
            # without the language column. Replay the additive migrations from 42.
            if 43 <= current <= 45:
                columns = {row[1] for row in connection.execute("PRAGMA table_info(users)")}
                if "language" not in columns:
                    current = 42
            if current < 43:
                from wildstring.user_language_schema import migrate as migrate_user_language

                migrate_user_language(connection)
            if current < 44:
                from wildstring.podcast_search_schema import migrate as migrate_podcast_search

                migrate_podcast_search(connection)
            if current < 45:
                from wildstring.podcast_search_schema import migrate_settings

                migrate_settings(connection)
            if current < 46:
                from wildstring.podcast_identity_backfill import migrate as migrate_identity

                migrate_identity(connection)
            if current < 47:
                from wildstring.login_guard_schema import migrate_timestamps

                migrate_timestamps(connection)
            if current < 48:
                from wildstring.server_settings import migrate as migrate_server_settings

                migrate_server_settings(connection)
            if current < 49:
                from wildstring.podcast_queue_schema import migrate as migrate_podcast_queue

                migrate_podcast_queue(connection)
            if current < 50:
                from wildstring.podcast_favorite_schema import (
                    migrate as migrate_podcast_favorites,
                )

                migrate_podcast_favorites(connection)
            if current < 51:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    UPDATE recommendation_preferences
                    SET connection_id='local', use_ai=0
                    WHERE connection_id='legacy';
                    UPDATE agent_conversations
                    SET connection_id=NULL
                    WHERE connection_id='legacy';
                    PRAGMA user_version=51;
                    COMMIT;
                """)
            if current < 52:
                from wildstring.podcast_queue_schema import migrate_v52

                migrate_v52(connection)
            if current < 53:
                from wildstring.library.browse_schema import migrate as migrate_browse_keys

                migrate_browse_keys(connection)
            if current < 54:
                from wildstring.podcast_resume import SCHEMA as PODCAST_RESUME_SCHEMA

                connection.executescript(PODCAST_RESUME_SCHEMA)
            if current < 55:
                with connection:
                    connection.execute("BEGIN IMMEDIATE")
                    for table, column, declaration in (
                        ("provider_jobs", "interactive", "INTEGER NOT NULL DEFAULT 0"),
                        ("provider_jobs", "busy_deferrals", "INTEGER NOT NULL DEFAULT 0"),
                        ("provider_refresh_intents", "interactive", "INTEGER NOT NULL DEFAULT 0"),
                        ("lyric_scan_items", "busy_deferrals", "INTEGER NOT NULL DEFAULT 0"),
                    ):
                        if not any(
                            row[1] == column
                            for row in connection.execute(f"PRAGMA table_info({table})")
                        ):
                            connection.execute(  # nosec B608 -- fixed table and column names above
                                f"ALTER TABLE {table} ADD COLUMN {column} {declaration}"
                            )
                    # Manual and scan jobs may coexist for one track. Each queue
                    # deduplicates its own work while holding the writer lock.
                    connection.execute("DROP INDEX IF EXISTS lyric_lookup_active")
                    connection.execute(
                        "CREATE INDEX lyric_lookup_active ON lyric_lookup_jobs(track_id) "
                        "WHERE status IN ('queued','running')"
                    )
                    connection.execute(
                        "CREATE INDEX IF NOT EXISTS lyric_scan_active_track ON "
                        "lyric_scan_items(track_id) WHERE status='running'"
                    )
                    connection.execute("PRAGMA user_version = 55")
            if current < 56:
                with connection:
                    connection.execute("BEGIN IMMEDIATE")
                    for table in (
                        "lyric_lookup_jobs",
                        "provider_jobs",
                        "provider_refresh_intents",
                    ):
                        if not any(
                            row[1] == "options"
                            for row in connection.execute(f"PRAGMA table_info({table})")
                        ):
                            connection.execute(  # nosec B608 -- fixed table names above
                                f"ALTER TABLE {table} ADD COLUMN options TEXT"
                            )
                    connection.execute("PRAGMA user_version = 56")
            if current < 57:
                from wildstring.library.storage_modes_schema import migrate

                migrate(connection)
            if current < 58:
                from wildstring.library.music_sidecar_schema import migrate as migrate_music_sidecar

                migrate_music_sidecar(connection)
            if current < 59:
                connection.execute("BEGIN IMMEDIATE")
                if connection.execute("PRAGMA user_version").fetchone()[0] < 59:
                    if not any(
                        row[1] == "rebind_plan"
                        for row in connection.execute("PRAGMA table_info(library_migrations)")
                    ):
                        connection.execute(
                            "ALTER TABLE library_migrations ADD COLUMN rebind_plan TEXT"
                        )
                    connection.execute(
                        "CREATE TABLE IF NOT EXISTS audio_identities "
                        "(sha256 TEXT PRIMARY KEY, pcm_sha256 TEXT NOT NULL)"
                    )
                    connection.execute("PRAGMA user_version = 59")
                connection.commit()
            if current < 60:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    CREATE TABLE IF NOT EXISTS library_rebind_items (
                        migration_id TEXT NOT NULL REFERENCES library_migrations(id) ON DELETE CASCADE,
                        path TEXT NOT NULL,
                        state TEXT NOT NULL,
                        PRIMARY KEY (migration_id, path)
                    );
                    PRAGMA user_version = 60;
                    COMMIT;
                """)
            if current < 61:
                from wildstring.books.schema import ANNOTATION_INDEX, ANNOTATIONS

                connection.execute("BEGIN IMMEDIATE")
                if connection.execute("PRAGMA user_version").fetchone()[0] < 61:
                    connection.execute(
                        "ALTER TABLE book_annotations RENAME TO book_annotations_old"
                    )
                    connection.execute(ANNOTATIONS)
                    connection.execute(
                        "INSERT INTO book_annotations SELECT * FROM book_annotations_old"
                    )
                    connection.execute("DROP TABLE book_annotations_old")
                    connection.execute(ANNOTATION_INDEX)
                    connection.execute("PRAGMA user_version = 61")
                connection.commit()
            if current < 62:
                connection.execute("BEGIN IMMEDIATE")
                connection.execute(
                    "CREATE INDEX IF NOT EXISTS sessions_by_expiry ON sessions(expires_at)"
                )
                connection.execute("DROP TABLE IF EXISTS login_guard")
                connection.execute("PRAGMA user_version = 62")
                connection.commit()
            if current < 63:
                from wildstring.oauth_schema import migrate as migrate_oauth

                migrate_oauth(connection)
            if current < 64:
                from wildstring.storage.schema import migrate as migrate_remote_storage

                migrate_remote_storage(connection)
            if current < 65:
                from wildstring.books.schema import migrate_intake

                migrate_intake(connection)
            if current < 66:
                from wildstring.books.schema import migrate_audiobook_chapters

                migrate_audiobook_chapters(connection)
            if current < 67:
                from wildstring.books.schema import migrate_book_metadata_version

                migrate_book_metadata_version(connection)
            if current < 68:
                from wildstring.library.zero_default_schema import migrate as migrate_zero_default

                migrate_zero_default(connection)
            if current < 69:
                from wildstring.agent_schema import migrate_run_steps

                migrate_run_steps(connection)
                connection.execute("PRAGMA user_version = 69")
            if current < 70:
                from wildstring.books.schema import migrate_book_rules

                migrate_book_rules(connection)
            if current < 71:
                from wildstring.agent_schema import migrate_draft_revert

                migrate_draft_revert(connection)
            if current < 72:
                from wildstring.cast_schema import migrate as migrate_cast_nodes

                migrate_cast_nodes(connection)
            if current < 73:
                from wildstring.agent_schema import migrate_draft_creation_key

                migrate_draft_creation_key(connection)
            if current < 74:
                from wildstring.library.edits import effective_search_text
                from wildstring.library.tag_fields import DETAIL_DEFAULTS

                connection.execute("BEGIN IMMEDIATE")
                if connection.execute("PRAGMA user_version").fetchone()[0] < 74:
                    tagged = connection.execute(
                        """SELECT id, title, artists, album, album_artists, extra FROM tracks
                        WHERE json_array_length(extra, '$.tags') > 0"""
                    ).fetchall()
                    for row in tagged:
                        fields = (
                            DETAIL_DEFAULTS
                            | json.loads(row["extra"])
                            | {
                                "title": row["title"],
                                "artists": json.loads(row["artists"]),
                                "album": row["album"],
                                "album_artists": json.loads(row["album_artists"]),
                            }
                        )
                        connection.execute(
                            "UPDATE tracks SET search_text=? WHERE id=?",
                            (effective_search_text(fields), row["id"]),
                        )
                    connection.execute("PRAGMA user_version = 74")
                connection.commit()
            if current < 75:
                from wildstring.agent_schema import migrate_draft_creation_fingerprint

                migrate_draft_creation_fingerprint(connection)
            if current < 76:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    CREATE TABLE IF NOT EXISTS album_metadata (
                        library_id TEXT NOT NULL REFERENCES libraries(id),
                        album_id TEXT NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        version INTEGER NOT NULL DEFAULT 1,
                        updated_at TEXT NOT NULL,
                        PRIMARY KEY (library_id, album_id)
                    );
                    CREATE INDEX IF NOT EXISTS album_metadata_library
                        ON album_metadata(library_id, updated_at);
                    PRAGMA user_version = 76;
                    COMMIT;
                """)
            if current < 77:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    DROP TABLE IF EXISTS metadata_history;
                    CREATE INDEX IF NOT EXISTS suggestions_job ON metadata_suggestions(job_id);
                    CREATE TABLE IF NOT EXISTS edit_history (
                        id TEXT PRIMARY KEY,
                        library_id TEXT NOT NULL,
                        object_kind TEXT NOT NULL CHECK(object_kind IN ('track_metadata','track_lyrics','album_metadata','cover')),
                        object_id TEXT NOT NULL,
                        user_id TEXT NOT NULL,
                        source TEXT NOT NULL,
                        source_ref TEXT,
                        before_version INTEGER,
                        after_version INTEGER,
                        before_snapshot TEXT NOT NULL,
                        after_snapshot TEXT NOT NULL,
                        summary TEXT NOT NULL DEFAULT '{}',
                        created_at TEXT NOT NULL
                    );
                    CREATE INDEX IF NOT EXISTS edit_history_object
                        ON edit_history(library_id, object_kind, object_id, created_at DESC, id DESC);
                    CREATE INDEX IF NOT EXISTS edit_history_created
                        ON edit_history(created_at);
                    CREATE INDEX IF NOT EXISTS edit_history_library_kind
                        ON edit_history(library_id, object_kind, created_at);
                    PRAGMA user_version = 77;
                    COMMIT;
                """)
            if current < 78:
                connection.executescript("""
                    BEGIN IMMEDIATE;
                    CREATE TABLE IF NOT EXISTS long_form_pauses (
                        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
                        kind TEXT NOT NULL, content_id TEXT NOT NULL, device_id TEXT NOT NULL,
                        session_id TEXT NOT NULL, version INTEGER NOT NULL,
                        paused_at TEXT NOT NULL, source TEXT
                    );
                    PRAGMA user_version = 78;
                    COMMIT;
                """)
            if current < 79:
                from wildstring.books.schema import CHAPTER_HISTORY

                connection.executescript(CHAPTER_HISTORY)
            if current < 80:
                from wildstring import podcast_transcription_schema

                podcast_transcription_schema.migrate(connection)
            if current < 81:
                connection.execute("BEGIN IMMEDIATE")
                columns = {
                    row[1]
                    for row in connection.execute("PRAGMA table_info(podcast_episode_transcripts)")
                }
                if "transcript_version" not in columns:
                    connection.execute(
                        "ALTER TABLE podcast_episode_transcripts "
                        "ADD COLUMN transcript_version INTEGER NOT NULL DEFAULT 1"
                    )
                if "review_scope" not in columns:
                    connection.execute(
                        "ALTER TABLE podcast_episode_transcripts "
                        "ADD COLUMN review_scope TEXT NOT NULL DEFAULT 'none'"
                    )
                connection.execute(
                    "CREATE INDEX IF NOT EXISTS podcast_transcripts_pending "
                    "ON podcast_episode_transcripts(updated_at DESC,episode_id) "
                    "WHERE status='ready' AND review_scope!='complete'"
                )
                connection.execute("PRAGMA user_version = 81")
                connection.commit()
            if current < 82:
                from wildstring import compute_schema

                compute_schema.migrate(connection)
            if current < 83:
                from wildstring import worker_load

                connection.executescript(worker_load.SCHEMA)
            if current < 84:
                connection.execute("BEGIN IMMEDIATE")
                columns = connection.execute("PRAGMA table_info(podcast_episode_people)")
                if not any(row[1] == "auto_score" for row in columns):
                    connection.execute(
                        "ALTER TABLE podcast_episode_people ADD COLUMN auto_score REAL"
                    )
                connection.execute("PRAGMA user_version=84")
                connection.commit()
            if current < 85:
                from wildstring import compute_schema

                compute_schema.add_book_jobs(connection)
            if current < 86:
                from wildstring.books.schema import migrate_pdf

                migrate_pdf(connection)
            if current < 87:
                from wildstring.books.schema import migrate_pdf_ink_v2

                migrate_pdf_ink_v2(connection)
            if current < 88:
                connection.execute("BEGIN IMMEDIATE")
                columns = {
                    row[1] for row in connection.execute("PRAGMA table_info(agent_conversations)")
                }
                if "scope" not in columns:
                    connection.execute(
                        "ALTER TABLE agent_conversations ADD COLUMN scope TEXT NOT NULL "
                        "DEFAULT 'assistant' CHECK(scope IN ('assistant','book'))"
                    )
                if "book_id" not in columns:
                    connection.execute(
                        "ALTER TABLE agent_conversations ADD COLUMN book_id TEXT "
                        "REFERENCES books(id) ON DELETE CASCADE"
                    )
                connection.execute(
                    "CREATE INDEX IF NOT EXISTS agent_conversations_user_scope "
                    "ON agent_conversations(user_id, scope, book_id, updated_at DESC, id DESC)"
                )
                connection.execute(
                    """
                    UPDATE agent_conversations
                    SET scope='book',
                        book_id=(
                            SELECT json_extract(s.sources, '$[0].scope.book_id')
                            FROM agent_messages m
                            JOIN agent_message_sources s ON s.message_id=m.id
                            JOIN books b ON b.id=json_extract(s.sources, '$[0].scope.book_id')
                            WHERE m.conversation_id=agent_conversations.id
                              AND json_valid(s.sources)=1
                              AND json_extract(s.sources, '$[0].kind')='reader'
                            ORDER BY m.rowid ASC
                            LIMIT 1
                        )
                    WHERE scope='assistant'
                      AND EXISTS (
                          SELECT 1
                          FROM agent_messages m
                          JOIN agent_message_sources s ON s.message_id=m.id
                          JOIN books b ON b.id=json_extract(s.sources, '$[0].scope.book_id')
                          WHERE m.conversation_id=agent_conversations.id
                            AND json_valid(s.sources)=1
                            AND json_extract(s.sources, '$[0].kind')='reader'
                      )
                    """
                )
                connection.execute(
                    """
                    CREATE TABLE IF NOT EXISTS reader_fonts (
                        id TEXT PRIMARY KEY,
                        name TEXT NOT NULL,
                        family TEXT NOT NULL DEFAULT '',
                        format TEXT NOT NULL CHECK(format IN ('ttf','otf')),
                        filename TEXT NOT NULL,
                        sha256 TEXT NOT NULL UNIQUE,
                        file_size INTEGER NOT NULL,
                        uploaded_by TEXT REFERENCES users(id) ON DELETE SET NULL,
                        created_at REAL NOT NULL
                    )
                    """
                )
                connection.execute(
                    "CREATE INDEX IF NOT EXISTS reader_fonts_created "
                    "ON reader_fonts(created_at DESC, id DESC)"
                )
                connection.execute("PRAGMA user_version = 88")
                connection.commit()
            connection.execute(
                "CREATE INDEX IF NOT EXISTS tracks_by_album ON tracks(album_id, status)"
            )
            connection.execute(
                "CREATE INDEX IF NOT EXISTS agent_deliveries_due "
                "ON agent_deliveries(status, next_attempt_at)"
            )
            connection.execute("PRAGMA journal_mode = WAL")

    def check_ready(self) -> bool:
        with self.connect(scoped=False) as connection:
            if connection.execute("PRAGMA user_version").fetchone()[0] != SCHEMA_VERSION:
                return False
            connection.execute("SELECT id FROM tracks LIMIT 0")
        return True

"""Version 68 migration: decouple user playlists and playback state from libraries."""


def _deduplicate_favorites(connection) -> None:
    """Keep the oldest favorites playlist per user before adding the per-user unique index."""
    rows = connection.execute(
        "SELECT id, user_id FROM playlists WHERE kind='favorites' ORDER BY user_id, created_at ASC, id ASC"
    ).fetchall()
    kept_by_user: dict[str, str] = {}
    duplicates: list[tuple[str, str]] = []
    for row in rows:
        user_id = row["user_id"]
        if user_id not in kept_by_user:
            kept_by_user[user_id] = row["id"]
        else:
            duplicates.append((row["id"], kept_by_user[user_id]))

    for old_id, keep_id in duplicates:
        max_row = connection.execute(
            "SELECT COALESCE(MAX(position), -1) FROM playlist_tracks WHERE playlist_id=?",
            (keep_id,),
        ).fetchone()
        next_pos = int(max_row[0]) + 1
        extra_tracks = connection.execute(
            "SELECT track_id FROM playlist_tracks WHERE playlist_id=? ORDER BY position ASC",
            (old_id,),
        ).fetchall()
        for track in extra_tracks:
            inserted = connection.execute(
                "INSERT OR IGNORE INTO playlist_tracks(playlist_id, track_id, position) VALUES (?, ?, ?)",
                (keep_id, track["track_id"], next_pos),
            )
            if inserted.rowcount:
                next_pos += 1
        connection.execute("DELETE FROM playlist_tracks WHERE playlist_id=?", (old_id,))
        connection.execute("DELETE FROM playlists WHERE id=?", (old_id,))


def migrate(connection) -> None:
    """Rebuild playlists (nullable library_id) and playback_states (per-user primary key)."""
    if connection.in_transaction:
        connection.commit()
    prior_fk = bool(connection.execute("PRAGMA foreign_keys").fetchone()[0])
    connection.execute("PRAGMA foreign_keys = OFF")
    try:
        connection.execute("BEGIN IMMEDIATE")
        if connection.execute("PRAGMA user_version").fetchone()[0] < 68:
            _deduplicate_favorites(connection)
            connection.execute("""
                CREATE TABLE playlists_new (
                    id TEXT PRIMARY KEY,
                    library_id TEXT,
                    name TEXT NOT NULL,
                    kind TEXT NOT NULL CHECK(kind IN ('manual', 'smart', 'favorites')),
                    definition TEXT,
                    version INTEGER NOT NULL DEFAULT 1,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    user_id TEXT NOT NULL DEFAULT 'admin'
                )
            """)
            connection.execute("""
                INSERT INTO playlists_new
                    (id, library_id, name, kind, definition, version, created_at, updated_at, user_id)
                SELECT id, library_id, name, kind, definition, version, created_at, updated_at, user_id
                FROM playlists
            """)
            connection.execute("DROP TABLE playlists")
            connection.execute("ALTER TABLE playlists_new RENAME TO playlists")
            connection.execute(
                "CREATE UNIQUE INDEX one_favorites_playlist ON playlists(user_id) WHERE kind='favorites'"
            )
            connection.execute("CREATE INDEX playlists_owner ON playlists(user_id)")

            connection.execute("""
                CREATE TABLE playback_states_new (
                    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
                    version INTEGER NOT NULL,
                    device_id TEXT NOT NULL,
                    track_ids TEXT NOT NULL,
                    position_index INTEGER NOT NULL,
                    position_ms INTEGER NOT NULL,
                    mode TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    playback_state TEXT NOT NULL DEFAULT 'unknown',
                    paused_at TEXT
                )
            """)
            connection.execute("""
                INSERT INTO playback_states_new
                    (user_id, version, device_id, track_ids, position_index, position_ms, mode, updated_at, playback_state, paused_at)
                SELECT user_id, version, device_id, track_ids, position_index, position_ms, mode, updated_at, playback_state, paused_at
                FROM (
                    SELECT *,
                           ROW_NUMBER() OVER (
                               PARTITION BY user_id
                               ORDER BY updated_at DESC, version DESC, rowid DESC
                           ) AS rn
                    FROM playback_states
                )
                WHERE rn = 1
            """)
            connection.execute("DROP TABLE playback_states")
            connection.execute("ALTER TABLE playback_states_new RENAME TO playback_states")

            connection.execute("""
                CREATE TABLE agent_drafts_new (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL REFERENCES users(id),
                    library_id TEXT,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    payload TEXT NOT NULL,
                    evidence TEXT NOT NULL,
                    before_values TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    version INTEGER NOT NULL DEFAULT 1,
                    approved_version INTEGER,
                    approved_by TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    result TEXT,
                    idempotency_key TEXT,
                    trace_id TEXT NOT NULL
                )
            """)
            connection.execute("""
                INSERT INTO agent_drafts_new
                    (id, user_id, library_id, kind, title, payload, evidence, before_values, status, version, approved_version, approved_by, created_at, updated_at, result, idempotency_key, trace_id)
                SELECT id, user_id, library_id, kind, title, payload, evidence, before_values, status, version, approved_version, approved_by, created_at, updated_at, result, idempotency_key, trace_id
                FROM agent_drafts
            """)
            connection.execute("DROP TABLE agent_drafts")
            connection.execute("ALTER TABLE agent_drafts_new RENAME TO agent_drafts")
            connection.execute(
                "CREATE UNIQUE INDEX agent_application_key ON agent_drafts(user_id,idempotency_key) WHERE idempotency_key IS NOT NULL"
            )
            library_columns = {row[1] for row in connection.execute("PRAGMA table_info(libraries)")}
            if "is_default" in library_columns:
                connection.execute("ALTER TABLE libraries DROP COLUMN is_default")
            connection.execute("PRAGMA user_version = 68")
        connection.commit()
    except BaseException:
        if connection.in_transaction:
            connection.rollback()
        raise
    finally:
        if connection.in_transaction:
            connection.rollback()
        connection.execute("PRAGMA foreign_keys = ON" if prior_fk else "PRAGMA foreign_keys = OFF")

    if prior_fk:
        violations = connection.execute("PRAGMA foreign_key_check").fetchall()
        if violations:
            raise RuntimeError(
                f"Foreign key integrity error after schema 68 migration: {violations!r}"
            )

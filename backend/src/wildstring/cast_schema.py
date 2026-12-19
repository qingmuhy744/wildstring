"""SQLite schema migration for Cast Bridge nodes (`cast_nodes`)."""

import sqlite3

CAST_NODES_SQL = """
CREATE TABLE IF NOT EXISTS cast_nodes (
    id TEXT PRIMARY KEY,
    owner_user_id TEXT NOT NULL,
    name TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    lan_ip TEXT NOT NULL DEFAULT '',
    version TEXT NOT NULL DEFAULT '',
    protocols_json TEXT NOT NULL DEFAULT '[]',
    capabilities_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);
CREATE INDEX IF NOT EXISTS cast_nodes_by_owner
    ON cast_nodes(owner_user_id, revoked_at);
CREATE INDEX IF NOT EXISTS cast_nodes_by_hash
    ON cast_nodes(token_hash);
"""


def migrate(connection: sqlite3.Connection) -> None:
    """Create the cast_nodes table and advance SQLite schema version to 72."""
    if not connection.in_transaction:
        connection.execute("BEGIN IMMEDIATE")
    connection.executescript(CAST_NODES_SQL)
    connection.execute("PRAGMA user_version = 72")
    connection.commit()

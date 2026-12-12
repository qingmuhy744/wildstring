"""Versioned album descriptions, independent of file tags and track overrides."""

import json
import re
from collections import defaultdict
from datetime import UTC, datetime

from fastapi import HTTPException

MAX_DESCRIPTION = 8000


def normalize_description(value: str) -> str:
    value = value.replace("\r\n", "\n").replace("\r", "\n")
    value = re.sub(r"[\x00-\x08\x0b-\x1f\x7f-\x9f]", "", value).strip()
    if len(value) > MAX_DESCRIPTION:
        raise HTTPException(422, "album_description_too_long")
    return value


def read(connection, library_id, album_id):
    row = connection.execute(
        "SELECT description,version FROM album_metadata WHERE library_id=? AND album_id=?",
        (library_id, album_id),
    ).fetchone()
    return dict(row) if row else {"description": "", "version": 0}


def read_many(connection, library_id, album_ids):
    return {
        row["album_id"]: {"description": row["description"], "version": row["version"]}
        for row in connection.execute(
            """SELECT album_id,description,version FROM album_metadata
               WHERE library_id=? AND album_id IN (SELECT value FROM json_each(?))""",
            (library_id, json.dumps(list(album_ids))),
        )
    }


def track_ids(connection, library_id, album_id):
    return [
        row[0]
        for row in connection.execute(
            "SELECT id FROM tracks WHERE library_id=? AND album_id=? AND status='available'",
            (library_id, album_id),
        )
    ]


def available(connection, library_id, album_id):
    return (
        connection.execute(
            "SELECT 1 FROM tracks WHERE library_id=? AND album_id=? AND status='available' LIMIT 1",
            (library_id, album_id),
        ).fetchone()
        is not None
    )


def check(connection, library_id, album_id, expected_version):
    if not available(connection, library_id, album_id):
        raise HTTPException(404, "album_not_found")
    current = read(connection, library_id, album_id)
    if expected_version is not None and current["version"] != expected_version:
        raise HTTPException(409, "album_metadata_version_conflict")
    return current


def save(connection, library_id, album_id, description, expected_version=None):
    if not connection.in_transaction:
        connection.execute("BEGIN IMMEDIATE")
    current = check(connection, library_id, album_id, expected_version)
    description = normalize_description(description)
    version = current["version"] + 1
    connection.execute(
        """INSERT INTO album_metadata(library_id,album_id,description,version,updated_at)
           VALUES (?,?,?,?,?) ON CONFLICT(library_id,album_id) DO UPDATE SET
           description=excluded.description,version=excluded.version,updated_at=excluded.updated_at""",
        (library_id, album_id, description, version, datetime.now(UTC).isoformat()),
    )
    return {"description": description, "version": version}


def transfer(connection, library_id, old_album_id, new_album_id):
    if old_album_id == new_album_id or available(connection, library_id, old_album_id):
        return False
    source = read(connection, library_id, old_album_id)
    if not source["version"] or not available(connection, library_id, new_album_id):
        return False
    target = read(connection, library_id, new_album_id)
    if target["description"]:
        return False
    if target["version"]:
        connection.execute(
            "DELETE FROM album_metadata WHERE library_id=? AND album_id=?",
            (library_id, new_album_id),
        )
    connection.execute(
        """UPDATE album_metadata SET album_id=?,version=?,updated_at=?
           WHERE library_id=? AND album_id=?""",
        (
            new_album_id,
            max(source["version"], target["version"] + 1),
            datetime.now(UTC).isoformat(),
            library_id,
            old_album_id,
        ),
    )
    return True


def finish_moves(connection, library_id, origins):
    """Resolve final effective IDs after all edits, including any sidecar overrides."""
    if not origins:
        return set()
    targets = defaultdict(set)
    for row in connection.execute(
        """SELECT id,album_id FROM tracks WHERE library_id=? AND status='available'
           AND id IN (SELECT value FROM json_each(?))""",
        (library_id, json.dumps(list(origins))),
    ):
        targets[origins[row["id"]]].add(row["album_id"])
    moved = set()
    for old, destinations in targets.items():
        if len(destinations) == 1:
            new = next(iter(destinations))
            if transfer(connection, library_id, old, new):
                moved.add(new)
    return moved

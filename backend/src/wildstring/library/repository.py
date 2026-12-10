"""Parameterized library persistence and query operations."""

import json
from contextlib import nullcontext
from dataclasses import asdict
from datetime import UTC, datetime
from pathlib import Path
from uuid import uuid4

from wildstring.database import Database
from wildstring.library.albums import album_key
from wildstring.library.artists import ARTIST_CREDITS, ARTIST_SUMMARY, configure_artist_queries
from wildstring.library.browsing import BROWSE_KEYS, BrowseKind
from wildstring.library.edits import observe
from wildstring.library.metadata import Metadata, normalize
from wildstring.library.scope import current_library
from wildstring.library.sorting import album_order, track_order

COUNTERS = ("visited", "added", "updated", "unchanged", "errors", "missing", "skipped")

# Reuse each selection for both the paginated rows and the global letter index.
# This keeps literal search, contributor roles, availability and library scope equal.
TRACK_SELECTION = """SELECT * FROM personal_tracks
    WHERE library_selected(library_id, :library_id) AND track_available(status)
    AND (:query = '' OR search_text LIKE :pattern ESCAPE '\\')
    AND (:album_id IS NULL OR album_id = :album_id)
    AND (:played_only = 0 OR last_played_at IS NOT NULL)
    AND (:missing_cover IS NULL OR (has_cover = 0) = (:missing_cover != 0))
    AND (:missing_release_date IS NULL OR (NULLIF(json_extract(extra, '$.release_date'), '') IS NULL) = (:missing_release_date != 0))
    AND (:artist_id IS NULL OR id IN
        (SELECT track_id FROM artist_credits WHERE artist_id = :artist_id))"""
ALBUM_SELECTION = """SELECT album_id AS id,
    min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title,
    count(*) AS track_count, sum(duration_ms) AS duration_ms,
    min(added_at) AS added_at,
    min(NULLIF(json_extract(extra, '$.release_date'), '')) AS release_date,
    min(album_sort) AS album_sort, min(album_group) AS album_group,
    COALESCE(min(CASE WHEN album_artists != '[]' THEN album_artist_sort END),
        min(track_artist_sort)) AS sort_artist
    FROM tracks
    WHERE library_selected(library_id, :library_id) AND track_available(status)
    AND (:artist_id IS NULL OR id IN
        (SELECT track_id FROM artist_credits WHERE artist_id = :artist_id))
    GROUP BY album_id
    HAVING (:query = '' OR max(search_text LIKE :pattern ESCAPE '\\'))
    AND (:missing_cover IS NULL OR (max(has_cover) = 0) = (:missing_cover != 0))
    AND (:missing_release_date IS NULL OR (min(NULLIF(json_extract(extra, '$.release_date'), '')) IS NULL) = (:missing_release_date != 0))"""
ARTIST_SELECTION = (
    ARTIST_SUMMARY
    + """GROUP BY c.artist_id
    HAVING :query = '' OR max(normalized(c.name) LIKE :pattern ESCAPE '\\')"""
)


def now() -> str:
    return datetime.now(UTC).isoformat()


class LibraryRepository:
    def __init__(self, database: Database, root: Path, *, fixed=False):
        self.database = database
        self._root = root
        self.fixed = fixed
        self._library_id: str | None = None

    @property
    def root(self):
        if not self.fixed and self.database.path.is_file():
            identity = self.library_id()
            with self.database.connect() as db:
                row = db.execute("SELECT root FROM libraries WHERE id=?", (identity,)).fetchone()
                if row:
                    return Path(row[0])
        return self._root

    def for_user(self, user_id: str):
        return LibraryRepository(
            Database(self.database.path.parent, user_id), self._root, fixed=self.fixed
        )

    def for_track(self, track_id):
        from fastapi import HTTPException

        with self.database.connect() as db:
            row = db.execute(
                "SELECT l.root FROM tracks t JOIN libraries l ON l.id=t.library_id "
                "WHERE t.id=? AND library_visible(l.id)",
                (track_id,),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "track_not_found")
        return LibraryRepository(self.database, Path(row[0]), fixed=True)

    def library_id(self, *, create: bool = False) -> str | None:
        context = current_library.get()
        if not self.fixed and context:
            from fastapi import HTTPException

            from wildstring.library.scope import (
                allowed_ids,
                first_visible_library,
                library_for_root,
            )

            with self.database.connect() as db:
                visible = allowed_ids(db, context.user_id)
                original = library_for_root(db, self._root)
                fallback = first_visible_library(db, visible)
            identity = context.library_id or (
                original[0] if original and original[0] in visible else fallback
            )
            if identity not in visible:
                if create:
                    raise HTTPException(403, "library_access_required")
                return None
            return identity
        if self._library_id is not None:
            return self._library_id
        with self.database.connect(write=create) as connection:
            from wildstring.library.scope import library_for_root

            row = (
                library_for_root(connection, self._root)
                if not self.fixed
                else connection.execute(
                    "SELECT id FROM libraries WHERE root=?", (str(self._root),)
                ).fetchone()
            )
            if create and row is None:
                connection.execute(
                    "INSERT OR IGNORE INTO libraries(id, root) VALUES (?, ?)",
                    (uuid4().hex, str(self._root)),
                )
                row = connection.execute(
                    "SELECT id FROM libraries WHERE root=?", (str(self._root),)
                ).fetchone()
            self._library_id = row[0] if row else None
            return self._library_id

    def begin_scan(self) -> str:
        library_id = self.library_id(create=True)
        run_id = uuid4().hex
        with self.database.connect(write=True) as connection:
            # Caller owns the process lock, so leftover running rows cannot have a live scanner.
            connection.execute(
                "UPDATE scan_runs SET status = 'interrupted', finished_at = ? WHERE status = 'running' AND library_id=?",
                (now(), library_id),
            )
            connection.execute(
                "INSERT INTO scan_runs VALUES (?, ?, 'running', ?, NULL, ?)",
                (run_id, library_id, now(), json.dumps(dict.fromkeys(COUNTERS, 0))),
            )
        return run_id

    def progress(self, run_id: str, counts: dict[str, int], status: str = "running") -> None:
        with self.database.connect(write=True) as connection:
            connection.execute(
                "UPDATE scan_runs SET counts = ?, status = ?, finished_at = ? WHERE id = ?",
                (json.dumps(counts), status, None if status == "running" else now(), run_id),
            )

    def error(self, run_id: str, path: str, code: str) -> None:
        with self.database.connect(write=True) as connection:
            connection.execute(
                "INSERT INTO scan_errors(run_id, path, code) VALUES (?, ?, ?)", (run_id, path, code)
            )
            connection.execute(
                "UPDATE tracks SET seen_run = ?, status = 'unreadable' WHERE library_id = ? AND path = ?",
                (run_id, self.library_id(), path),
            )

    def existing(self, path: str) -> dict | None:
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT * FROM tracks WHERE library_id = ? AND path = ?", (self.library_id(), path)
            ).fetchone()
            return dict(row) if row else None

    def touch_many(self, track_ids: list[str], run_id: str) -> None:
        with self.database.connect(write=True) as connection:
            connection.executemany(
                "UPDATE tracks SET seen_run = ?, status = 'available' WHERE id = ?",
                ((run_id, track_id) for track_id in track_ids),
            )

    def save(
        self,
        path: str,
        metadata: Metadata,
        size: int,
        mtime: int,
        run_id: str,
        sha256: str | None = None,
        *,
        connection=None,
    ) -> str:
        fields = asdict(metadata)
        fields.update(
            id=uuid4().hex,
            library_id=self.library_id(),
            path=path,
            size_bytes=size,
            mtime_ns=mtime,
            added_at=now(),
            seen_run=run_id,
            search_text=normalize(
                " ".join(
                    [
                        metadata.title,
                        *metadata.artists,
                        metadata.album or "",
                        *metadata.album_artists,
                    ]
                )
            ),
        )
        fields["artists"] = json.dumps(metadata.artists, ensure_ascii=False)
        fields["album_artists"] = json.dumps(metadata.album_artists, ensure_ascii=False)
        fields["album_id"] = album_key(
            self.library_id(), path, metadata.album, metadata.album_artists
        )
        with (
            nullcontext(connection) if connection is not None else self.database.connect(write=True)
        ) as connection:
            resolved_sha = sha256
            if resolved_sha is None:
                imported = connection.execute(
                    """SELECT i.sha256 FROM imported_files i
                    JOIN libraries l ON l.id = ?
                    WHERE i.target_root = l.root
                      AND i.target_path = ?
                      AND i.source_size = ?
                      AND i.source_mtime = ?
                      AND i.link_mode IN ('copy', 'hardlink')
                    LIMIT 1""",
                    (fields["library_id"], path, size, mtime),
                ).fetchone()
                resolved_sha = imported[0] if imported else None
            fields["sha256"] = resolved_sha
            connection.execute(
                """INSERT INTO tracks (
                    id, library_id, path, title, title_source, artists, album, album_artists,
                    track_number, disc_number, duration_ms, format, sample_rate, channels,
                    has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id, added_at,
                    sha256
                ) VALUES (
                    :id, :library_id, :path, :title, :title_source, :artists, :album, :album_artists,
                    :track_number, :disc_number, :duration_ms, :format, :sample_rate, :channels,
                    :has_cover, :size_bytes, :mtime_ns, 'available', :seen_run, :search_text, :album_id, :added_at,
                    :sha256
                ) ON CONFLICT(library_id, path) DO UPDATE SET
                    title=excluded.title, title_source=excluded.title_source, artists=excluded.artists,
                    album=excluded.album, album_artists=excluded.album_artists,
                    track_number=excluded.track_number, disc_number=excluded.disc_number,
                    duration_ms=excluded.duration_ms, format=excluded.format,
                    sample_rate=excluded.sample_rate, channels=excluded.channels,
                    has_cover=excluded.has_cover, size_bytes=excluded.size_bytes,
                    mtime_ns=excluded.mtime_ns, status='available', seen_run=excluded.seen_run,
                    search_text=excluded.search_text, album_id=excluded.album_id,
                    sha256=CASE
                        WHEN excluded.sha256 IS NOT NULL THEN excluded.sha256
                        WHEN tracks.size_bytes = excluded.size_bytes AND tracks.mtime_ns = excluded.mtime_ns
                            THEN tracks.sha256
                        ELSE NULL
                    END""",
                fields,
            )
            track_id = connection.execute(
                "SELECT id FROM tracks WHERE library_id=? AND path=?",
                (self.library_id(), path),
            ).fetchone()[0]
            observe(connection, track_id, asdict(metadata))
            return track_id

    def mark_missing(self, run_id: str) -> int:
        with self.database.connect(write=True) as connection:
            return connection.execute(
                "UPDATE tracks SET status = 'missing' WHERE library_id = ? AND seen_run != ? AND status != 'missing'",
                (self.library_id(), run_id),
            ).rowcount

    @staticmethod
    def public_track(row: dict) -> dict:
        result = dict(row)
        from wildstring.library.tag_fields import DETAIL_DEFAULTS

        result.update(DETAIL_DEFAULTS | json.loads(result.pop("extra", "{}")))
        for key in ("seen_run", "search_text", "mtime_ns", "sha256", "title_sort", "title_group"):
            result.pop(key, None)
        for key in ("artists", "album_artists"):
            result[key] = json.loads(result[key])
        result["has_cover"] = bool(result["has_cover"])
        result["loved"] = bool(result["loved"])
        result.pop("loved_at", None)
        return result

    def tracks(
        self,
        q: str = "",
        limit: int = 50,
        offset: int = 0,
        *,
        album_id: str | None = None,
        artist_id: str | None = None,
        played_only: bool = False,
        sort: str = "title",
        order: str | None = None,
        role: str | None = None,
        include_unavailable: bool = False,
        missing_cover: bool | None = None,
        missing_release_date: bool | None = None,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        parameters = {
            "library_id": self.library_id(),
            "query": query,
            "pattern": f"%{query}%",
            "album_id": album_id,
            "artist_id": artist_id,
            "limit": limit,
            "offset": offset,
            "played_only": played_only,
            "missing_cover": missing_cover,
            "missing_release_date": missing_release_date,
            "sort": sort,
        }
        with self.database.connect() as connection:
            configure_artist_queries(connection, role, include_unavailable=include_unavailable)
            total = connection.execute(
                "".join((ARTIST_CREDITS, "SELECT count(*) FROM (", TRACK_SELECTION, ")")),
                parameters,
            ).fetchone()[0]
            rows = connection.execute(
                ARTIST_CREDITS
                + TRACK_SELECTION
                + " ORDER BY "
                + track_order(sort, order, album=album_id is not None)
                + " LIMIT :limit OFFSET :offset",
                parameters,
            ).fetchall()
            discs = []
            if album_id is not None:
                # All matching tracks, not just the loaded page; headers remain
                # accurate across page boundaries and contributor filters.
                summaries = connection.execute(
                    "".join(
                        (
                            ARTIST_CREDITS,
                            "SELECT COALESCE(disc_number, 1) AS number, "
                            "count(*) AS track_count, sum(duration_ms) AS duration_ms FROM (",
                            TRACK_SELECTION,
                            ") GROUP BY COALESCE(disc_number, 1) ORDER BY number",
                        )
                    ),
                    parameters,
                ).fetchall()
                ordered = list(reversed(summaries)) if order == "desc" else summaries
                cursor = 0
                for summary in ordered:
                    discs.append(dict(summary) | {"offset": cursor})
                    cursor += summary["track_count"]
        return {
            "discs": discs,
            "items": [self.public_track(dict(row)) for row in rows],
            "total": total,
            "limit": limit,
            "offset": offset,
        }

    def track(self, track_id: str) -> dict | None:
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT * FROM personal_tracks WHERE library_visible(library_id) AND id = ?",
                (track_id,),
            ).fetchone()
        return self.public_track(dict(row)) if row else None

    def source(self, track_id: str) -> dict | None:
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT t.path,t.format,t.size_bytes,t.mtime_ns,t.sha256,t.status,t.library_id,l.storage_backend,l.root AS library_root "
                "FROM tracks t JOIN libraries l ON l.id=t.library_id WHERE library_visible(t.library_id) AND t.id=?",
                (track_id,),
            ).fetchone()
        return dict(row) if row else None

    def _album(self, connection, row) -> dict:
        result = dict(row)
        for key in ("sort_artist", "album_sort", "album_group"):
            result.pop(key, None)
        members = connection.execute(
            """SELECT id, artists, album_artists,library_id FROM tracks
            WHERE library_visible(library_id) AND album_id = ? AND track_available(status)
            ORDER BY has_cover DESC, COALESCE(disc_number, 1), COALESCE(track_number, 2147483647), title, id""",
            (result["id"],),
        ).fetchall()
        explicit = next(
            (
                json.loads(member["album_artists"])
                for member in members
                if json.loads(member["album_artists"])
            ),
            [],
        )
        result["artists"] = explicit or list(
            dict.fromkeys(artist for member in members for artist in json.loads(member["artists"]))
        )
        result["cover_track_id"] = members[0]["id"]
        result["library_id"] = members[0]["library_id"]
        return result

    def albums(
        self,
        q: str = "",
        limit: int = 50,
        offset: int = 0,
        *,
        artist_id: str | None = None,
        role: str | None = None,
        sort: str = "title",
        order: str | None = None,
        include_unavailable: bool = False,
        missing_cover: bool | None = None,
        missing_release_date: bool | None = None,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        parameters = {
            "library_id": self.library_id(),
            "query": query,
            "pattern": f"%{query}%",
            "artist_id": artist_id,
            "missing_cover": missing_cover,
            "missing_release_date": missing_release_date,
            "limit": limit,
            "offset": offset,
        }
        with self.database.connect() as connection:
            configure_artist_queries(connection, role, include_unavailable=include_unavailable)
            total = connection.execute(
                "".join((ARTIST_CREDITS, "SELECT count(*) FROM (", ALBUM_SELECTION, ")")),
                parameters,
            ).fetchone()[0]
            rows = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        "SELECT * FROM (",
                        ALBUM_SELECTION,
                        ") ORDER BY " + album_order(sort, order) + " LIMIT :limit OFFSET :offset",
                    )
                ),
                parameters,
            ).fetchall()
            items = [self._album(connection, row) for row in rows]
        return {"items": items, "total": total, "limit": limit, "offset": offset}

    def artists(
        self,
        q: str = "",
        limit: int = 50,
        offset: int = 0,
        *,
        role: str | None = None,
        include_unavailable: bool = False,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        parameters = {
            "library_id": self.library_id(),
            "query": query,
            "pattern": f"%{query}%",
            "limit": limit,
            "offset": offset,
        }
        with self.database.connect() as connection:
            configure_artist_queries(connection, role, include_unavailable=include_unavailable)
            total = connection.execute(
                "".join((ARTIST_CREDITS, "SELECT count(*) FROM (", ARTIST_SELECTION, ")")),
                parameters,
            ).fetchone()[0]
            rows = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        "SELECT * FROM (",
                        ARTIST_SELECTION,
                        ") ORDER BY name_sort, id LIMIT :limit OFFSET :offset",
                    )
                ),
                parameters,
            ).fetchall()
        items = []
        for row in rows:
            item = dict(row)
            item.pop("name_sort", None)
            item.pop("name_group", None)
            items.append(item)
        return {
            "items": items,
            "total": total,
            "limit": limit,
            "offset": offset,
        }

    def browse_index(
        self,
        kind: BrowseKind,
        q: str = "",
        *,
        artist_id: str | None = None,
        role: str | None = None,
        include_unavailable: bool = False,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        parameters = {
            "library_id": self.library_id(),
            "query": query,
            "pattern": f"%{query}%",
            "artist_id": artist_id,
            "album_id": None,
            "played_only": False,
            "missing_cover": None,
            "missing_release_date": None,
        }
        selection = {
            "tracks": TRACK_SELECTION,
            "albums": ALBUM_SELECTION,
            "artists": ARTIST_SELECTION,
        }[kind]
        group_expression = {
            "artists": "name_group",
            "albums": "album_group",
            "tracks": "title_group",
        }[kind]
        with self.database.connect() as connection:
            configure_artist_queries(connection, role, include_unavailable=include_unavailable)
            rows = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        "SELECT ",
                        group_expression,
                        " AS key, count(*) AS count FROM (",
                        selection,
                        ") GROUP BY ",
                        group_expression,
                    )
                ),
                parameters,
            ).fetchall()
        counts = {row["key"]: row["count"] for row in rows}
        groups = []
        offset = 0
        for key in BROWSE_KEYS:
            count = counts.get(key, 0)
            groups.append({"key": key, "offset": offset if count else None, "count": count})
            offset += count
        return {"kind": kind, "total": offset, "groups": groups}

    def artist(self, artist_id: str, *, include_unavailable: bool = False) -> dict | None:
        with self.database.connect() as connection:
            configure_artist_queries(connection, include_unavailable=include_unavailable)
            row = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        ARTIST_SUMMARY,
                        """WHERE c.artist_id = :artist_id GROUP BY c.artist_id""",
                    )
                ),
                {"library_id": self.library_id(), "artist_id": artist_id},
            ).fetchone()
        if row is None:
            return None
        result = dict(row)
        result.pop("name_sort", None)
        result.pop("name_group", None)
        return result

    def album(self, album_id: str, *, include_unavailable: bool = False) -> dict | None:
        with self.database.connect() as connection:
            configure_artist_queries(connection, include_unavailable=include_unavailable)
            row = connection.execute(
                """SELECT album_id AS id, min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title,
                count(*) AS track_count, sum(duration_ms) AS duration_ms FROM tracks
                WHERE library_visible(library_id) AND album_id = ? AND track_available(status) GROUP BY album_id""",
                (album_id,),
            ).fetchone()
            return self._album(connection, row) if row else None

    def scan(self, run_id: str) -> dict | None:
        with self.database.connect() as connection:
            row = connection.execute(
                "SELECT id, status, started_at, finished_at, counts FROM scan_runs WHERE id = ? AND library_id = ?",
                (run_id, self.library_id()),
            ).fetchone()
            if row is None:
                return None
            errors = connection.execute(
                "SELECT path, code FROM scan_errors WHERE run_id = ? ORDER BY id LIMIT 100",
                (run_id,),
            ).fetchall()
        result = dict(row)
        result["counts"] = json.loads(result["counts"])
        result["errors"] = [dict(error) for error in errors]
        return result

    def scans(self, limit: int = 20) -> list[dict]:
        with self.database.connect() as connection:
            ids = connection.execute(
                "SELECT id FROM scan_runs WHERE library_id = ? ORDER BY started_at DESC LIMIT ?",
                (self.library_id(), limit),
            ).fetchall()
        return [self.scan(row[0]) for row in ids]

    def imports(self, limit: int = 20, *, global_history: bool = False) -> list[dict]:
        with self.database.connect() as connection:
            if global_history:
                rows = connection.execute(
                    "SELECT * FROM import_runs ORDER BY started_at DESC LIMIT ?", (limit,)
                ).fetchall()
            else:
                rows = connection.execute(
                    """SELECT r.* FROM import_runs r
                    WHERE EXISTS(
                        SELECT 1 FROM admin_jobs j
                        WHERE j.import_id=r.id AND j.library_id=?
                    )
                    ORDER BY r.started_at DESC LIMIT ?""",
                    (self.library_id(), limit),
                ).fetchall()
        result = []
        for row in rows:
            item = dict(row)
            item["counts"] = json.loads(item["counts"])
            item["errors"] = json.loads(item["errors"])
            result.append(item)
        return result

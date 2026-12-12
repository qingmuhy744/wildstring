"""Parameterized library persistence and query operations."""

import json
from contextlib import nullcontext
from dataclasses import asdict
from datetime import UTC, datetime
from pathlib import Path
from uuid import uuid4

from wildstring.database import Database
from wildstring.library import album_metadata
from wildstring.library.albums import album_key
from wildstring.library.artists import ARTIST_CREDITS, ARTIST_SUMMARY
from wildstring.library.browsing import BROWSE_KEYS, BrowseKind
from wildstring.library.edits import observe
from wildstring.library.metadata import Metadata, normalize
from wildstring.library.scope import (
    current_library,
    library_for_root,
    resolved_context,
    visible_libraries,
)
from wildstring.library.sorting import album_order, track_order

COUNTERS = ("visited", "added", "updated", "unchanged", "errors", "missing", "skipped")

# Reuse each selection for both the paginated rows and the global letter index.
# This keeps literal search, contributor roles, availability and library scope equal.
EFFECTIVE_HAS_COVER = """CASE WHEN t.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=t.id AND a.filename IS NOT NULL)
    OR EXISTS(SELECT 1 FROM tracks sibling WHERE sibling.album_id=t.album_id AND sibling.id<>t.id AND sibling.status='available'
        AND (sibling.has_cover OR EXISTS(SELECT 1 FROM artwork_choices a WHERE a.track_id=sibling.id AND a.filename IS NOT NULL)))
    THEN 1 ELSE 0 END"""
PERSONAL_TRACKS = "".join(
    (
        """SELECT t.id, t.library_id, t.path, t.title, t.title_sort, t.title_group, t.title_source, t.artists, t.album, t.album_artists,
    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
    """,
        EFFECTIVE_HAS_COVER,
        """ AS has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, t.search_text, t.album_id,
    t.extra, t.added_at, COALESCE(s.loved,0) AS loved, s.loved_at,
    COALESCE(s.play_count,0) AS play_count, COALESCE(s.listened_ms,0) AS listened_ms,
    s.last_played_at
FROM tracks t LEFT JOIN user_track_state s ON s.track_id=t.id AND s.user_id=:user_id""",
    )
)
TRACK_BASE_COLUMNS = """t.id, t.library_id, t.path, t.title, t.title_sort, t.title_group, t.title_source, t.artists, t.album, t.album_artists,
    t.track_number, t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels,
    t.has_cover AS raw_has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, t.search_text, t.album_id,
    t.extra, t.added_at"""
USER_STATE_JOIN = " LEFT JOIN user_track_state s ON s.track_id=t.id AND s.user_id=:user_id"
ARTIST_EXISTS_T = (
    " AND EXISTS(SELECT 1 FROM track_credits c JOIN people p ON p.id=c.person_id "
    "WHERE c.track_id=t.id AND p.id=:artist_id AND (:role IS NULL OR c.role=:role))"
)
ARTIST_EXISTS_TRACKS = (
    " AND EXISTS(SELECT 1 FROM track_credits c JOIN people p ON p.id=c.person_id "
    "WHERE c.track_id=tracks.id AND p.id=:artist_id AND (:role IS NULL OR c.role=:role))"
)
PLAYBACK_SORT_KEYS = frozenset({"play_count", "listened_ms", "last_played_at"})
TRACK_SELECTION = "".join(
    (
        "SELECT * FROM (",
        PERSONAL_TRACKS,
        """
    WHERE t.library_id IN (SELECT value FROM json_each(:selected_libraries))
    AND t.status IN (SELECT value FROM json_each(:statuses)))
    WHERE (:query = '' OR search_text LIKE :pattern ESCAPE '\\')
    AND (:album_id IS NULL OR album_id = :album_id)
    AND (:played_only = 0 OR last_played_at IS NOT NULL)
    AND (:missing_cover IS NULL OR (has_cover = 0) = (:missing_cover != 0))
    AND (:missing_release_date IS NULL OR (NULLIF(json_extract(extra, '$.release_date'), '') IS NULL) = (:missing_release_date != 0))
    AND (:artist_id IS NULL OR id IN
        (SELECT track_id FROM artist_credits WHERE artist_id = :artist_id))""",
    )
)
ALBUM_SELECTION = """SELECT album_id AS id,
    min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title,
    count(*) AS track_count, sum(duration_ms) AS duration_ms,
    min(added_at) AS added_at,
    min(NULLIF(json_extract(extra, '$.release_date'), '')) AS release_date,
    min(album_sort) AS album_sort, min(album_group) AS album_group,
    COALESCE(min(CASE WHEN album_artists != '[]' THEN album_artist_sort END),
        min(track_artist_sort)) AS sort_artist
    FROM tracks
    WHERE library_id IN (SELECT value FROM json_each(:selected_libraries))
    AND status IN (SELECT value FROM json_each(:statuses))
    AND (:artist_id IS NULL OR id IN
        (SELECT track_id FROM artist_credits WHERE artist_id = :artist_id))
    GROUP BY album_id
    HAVING (:query = '' OR max(search_text LIKE :pattern ESCAPE '\\'))
    AND (:missing_cover IS NULL OR (max(has_cover) = 0) = (:missing_cover != 0))
    AND (:missing_release_date IS NULL OR (min(NULLIF(json_extract(extra, '$.release_date'), '')) IS NULL) = (:missing_release_date != 0))"""
ARTIST_SELECTION = (
    ARTIST_SUMMARY
    + """GROUP BY c.artist_id
    HAVING :query = '' OR max(c.normalized LIKE :pattern ESCAPE '\\')"""
)


TRACK_SOURCE = """SELECT t.id,t.path,t.format,t.size_bytes,t.mtime_ns,t.sha256,t.status,t.library_id,
    t.album_id,l.storage_backend,l.root AS library_root,a.filename AS artwork_choice
    FROM tracks t JOIN libraries l ON l.id=t.library_id
    LEFT JOIN artwork_choices a ON a.track_id=t.id"""


def _track_where(
    *,
    query: str,
    album_id: str | None,
    artist_id: str | None,
    played_only: bool,
    missing_cover: bool | None,
    missing_release_date: bool | None,
    tag: str = "",
    genre: str = "",
    label: str = "",
    role: str | None = None,
) -> str:
    clauses = [
        "t.library_id IN (SELECT value FROM json_each(:selected_libraries))",
        "t.status IN (SELECT value FROM json_each(:statuses))",
    ]
    if query:
        clauses.append("t.search_text LIKE :pattern ESCAPE '\\'")
    if album_id is not None:
        clauses.append("t.album_id = :album_id")
    if played_only:
        clauses.append("s.last_played_at IS NOT NULL")
    if missing_cover is not None:
        clauses.append("(((" + EFFECTIVE_HAS_COVER + ") = 0) = (:missing_cover != 0))")
    if missing_release_date is not None:
        clauses.append(
            "(NULLIF(json_extract(t.extra, '$.release_date'), '') IS NULL) = (:missing_release_date != 0)"
        )
    if tag:
        clauses.append(
            "EXISTS (SELECT 1 FROM json_each(COALESCE(json_extract(t.extra, '$.tags'), '[]')) m "
            "WHERE normalized(m.value) = :tag_norm)"
        )
    if genre:
        clauses.append(
            "EXISTS (SELECT 1 FROM json_each(COALESCE(json_extract(t.extra, '$.genres'), '[]')) m "
            "WHERE normalized(m.value) = :genre_norm)"
        )
    if label:
        clauses.append("normalized(COALESCE(json_extract(t.extra, '$.label'), '')) = :label_norm")
    if role is not None and artist_id is None:
        clauses.append(
            "EXISTS (SELECT 1 FROM track_credits c WHERE c.track_id=t.id AND c.role=:role)"
        )
    where = " WHERE " + " AND ".join(clauses)
    if artist_id is not None:
        where += ARTIST_EXISTS_T
    return where


def _album_selection(
    *,
    query: str,
    artist_id: str | None,
    missing_cover: bool | None,
    missing_release_date: bool | None,
) -> str:
    parts = [
        """SELECT album_id AS id,
    min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title,
    count(*) AS track_count, sum(duration_ms) AS duration_ms,
    min(added_at) AS added_at,
    min(NULLIF(json_extract(extra, '$.release_date'), '')) AS release_date,
    min(album_sort) AS album_sort, min(album_group) AS album_group,
    COALESCE(min(CASE WHEN album_artists != '[]' THEN album_artist_sort END),
        min(track_artist_sort)) AS sort_artist
    FROM tracks
    WHERE library_id IN (SELECT value FROM json_each(:selected_libraries))
    AND status IN (SELECT value FROM json_each(:statuses))"""
    ]
    if artist_id is not None:
        parts.append(ARTIST_EXISTS_TRACKS)
    parts.append(" GROUP BY album_id")
    having = []
    if query:
        having.append("max(search_text LIKE :pattern ESCAPE '\\')")
    if missing_cover is not None:
        having.append("(max(has_cover) = 0) = (:missing_cover != 0)")
    if missing_release_date is not None:
        having.append(
            "(min(NULLIF(json_extract(extra, '$.release_date'), '')) IS NULL) = (:missing_release_date != 0)"
        )
    if having:
        parts.append(" HAVING " + " AND ".join(having))
    return "".join(parts)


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

    def library_id(self, *, create: bool = False, connection=None) -> str | None:
        context = current_library.get()
        if not self.fixed and context:
            from fastapi import HTTPException

            resolved = None if create else resolved_context(self.database.path)
            if resolved:
                return resolved.resolved_library_id
            with (
                nullcontext(connection) if connection is not None else self.database.connect() as db
            ):
                visible = visible_libraries(db, context.user_id)
                original = library_for_root(db, self._root) if not context.library_id else None
            identity = context.library_id or (
                original[0] if original and original[0] in visible else next(iter(visible), None)
            )
            if identity not in visible:
                if create:
                    raise HTTPException(403, "library_access_required")
                return None
            return identity
        if self._library_id is not None:
            return self._library_id
        with (
            nullcontext(connection)
            if connection is not None
            else self.database.connect(write=create) as db
        ):
            row = (
                library_for_root(db, self._root)
                if not self.fixed
                else db.execute(
                    "SELECT id FROM libraries WHERE root=?", (str(self._root),)
                ).fetchone()
            )
            if create and row is None:
                db.execute(
                    "INSERT OR IGNORE INTO libraries(id, root) VALUES (?, ?)",
                    (uuid4().hex, str(self._root)),
                )
                row = db.execute(
                    "SELECT id FROM libraries WHERE root=?", (str(self._root),)
                ).fetchone()
            self._library_id = row[0] if row else None
            return self._library_id

    def _query_scope(self, connection, *, role=None, include_unavailable=False):
        context = current_library.get()
        user_id = context.user_id if context else self.database.user_id
        resolved = resolved_context(self.database.path)
        visible = (
            resolved.visible_library_ids if resolved else visible_libraries(connection, user_id)
        )
        if context is None:
            selected = self.library_id(connection=connection)
            libraries = [selected] if selected in visible else []
        elif context.library_id is not None:
            libraries = [context.library_id] if context.library_id in visible else []
        else:
            libraries = list(visible)
        return {
            "visible_libraries": json.dumps(sorted(visible)),
            "selected_libraries": json.dumps(sorted(libraries)),
            "user_id": user_id,
            "role": role,
            "statuses": '["available","missing","unreadable"]'
            if include_unavailable
            else '["available"]',
        }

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
        with self.database.connect(scoped=False) as connection:
            row = connection.execute(
                "SELECT * FROM tracks WHERE library_id = ? AND path = ?",
                (self.library_id(connection=connection), path),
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
        origins=None,
    ) -> str:
        fields = asdict(metadata)
        fields.update(
            id=uuid4().hex,
            library_id=self.library_id(connection=connection),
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
            fields["library_id"], path, metadata.album, metadata.album_artists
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
            # Keep the previous identity through UPSERT until observe resolves overrides.
            if not connection.in_transaction:
                connection.execute("BEGIN IMMEDIATE")
            previous = connection.execute(
                "SELECT id,album_id FROM tracks WHERE library_id=? AND path=?",
                (fields["library_id"], path),
            ).fetchone()
            if previous:
                fields["id"] = previous["id"]
                fields["album_id"] = previous["album_id"]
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
            track_id = fields["id"]
            observe(connection, track_id, asdict(metadata), origins=origins)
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
        for key in ("label", "catalog_number"):
            result[key] = result[key] or ""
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
        tag: str | None = None,
        genre: str | None = None,
        label: str | None = None,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        tag, genre, label = (normalize(value or "") for value in (tag, genre, label))
        parameters = {
            "tag_norm": tag,
            "genre_norm": genre,
            "label_norm": label,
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
        where = _track_where(
            query=query,
            album_id=album_id,
            artist_id=artist_id,
            played_only=played_only,
            missing_cover=missing_cover,
            missing_release_date=missing_release_date,
            tag=tag,
            genre=genre,
            label=label,
            role=role,
        )
        order_sql = track_order(sort, order, album=album_id is not None)
        needs_state_before_page = played_only or sort in PLAYBACK_SORT_KEYS
        count_from = "FROM tracks t" + (USER_STATE_JOIN if played_only else "")
        with self.database.connect(scoped=False) as connection:
            if tag or genre or label:
                connection.create_function("normalized", 1, normalize, deterministic=True)
            parameters.update(
                self._query_scope(connection, role=role, include_unavailable=include_unavailable)
            )
            total = connection.execute(
                "".join(("SELECT count(*) ", count_from, where)),
                parameters,
            ).fetchone()[0]
            if needs_state_before_page:
                inner = "".join(
                    (
                        "SELECT * FROM (SELECT ",
                        TRACK_BASE_COLUMNS,
                        ", COALESCE(s.loved,0) AS loved, s.loved_at, "
                        "COALESCE(s.play_count,0) AS play_count, "
                        "COALESCE(s.listened_ms,0) AS listened_ms, s.last_played_at "
                        "FROM tracks t",
                        USER_STATE_JOIN,
                        where,
                        ") ORDER BY ",
                        order_sql,
                        " LIMIT :limit OFFSET :offset",
                    )
                )
                page_sql = "".join(
                    (
                        "SELECT t.id, t.library_id, t.path, t.title, t.title_sort, t.title_group, "
                        "t.title_source, t.artists, t.album, t.album_artists, t.track_number, "
                        "t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels, ",
                        EFFECTIVE_HAS_COVER.replace("t.has_cover", "t.raw_has_cover"),
                        " AS has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, "
                        "t.search_text, t.album_id, t.extra, t.added_at, t.loved, t.loved_at, "
                        "t.play_count, t.listened_ms, t.last_played_at FROM (",
                        inner,
                        ") t ORDER BY ",
                        order_sql,
                    )
                )
            else:
                inner = "".join(
                    (
                        "SELECT ",
                        TRACK_BASE_COLUMNS,
                        " FROM tracks t",
                        where,
                        " ORDER BY ",
                        order_sql,
                        " LIMIT :limit OFFSET :offset",
                    )
                )
                page_sql = "".join(
                    (
                        "SELECT t.id, t.library_id, t.path, t.title, t.title_sort, t.title_group, "
                        "t.title_source, t.artists, t.album, t.album_artists, t.track_number, "
                        "t.disc_number, t.duration_ms, t.format, t.sample_rate, t.channels, ",
                        EFFECTIVE_HAS_COVER.replace("t.has_cover", "t.raw_has_cover"),
                        " AS has_cover, t.size_bytes, t.mtime_ns, t.status, t.seen_run, "
                        "t.search_text, t.album_id, t.extra, t.added_at, "
                        "COALESCE(s.loved,0) AS loved, s.loved_at, "
                        "COALESCE(s.play_count,0) AS play_count, "
                        "COALESCE(s.listened_ms,0) AS listened_ms, s.last_played_at FROM (",
                        inner,
                        ") t",
                        USER_STATE_JOIN,
                        " ORDER BY ",
                        order_sql,
                    )
                )
            rows = connection.execute(page_sql, parameters).fetchall()
            discs = []
            if album_id is not None:
                # All matching tracks, not just the loaded page; headers remain
                # accurate across page boundaries and contributor filters.
                summaries = connection.execute(
                    "".join(
                        (
                            "SELECT COALESCE(t.disc_number, 1) AS number, "
                            "count(*) AS track_count, sum(t.duration_ms) AS duration_ms ",
                            count_from,
                            where,
                            " GROUP BY COALESCE(t.disc_number, 1) ORDER BY number",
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
        with self.database.connect(scoped=False) as connection:
            row = connection.execute(
                "".join(
                    (
                        PERSONAL_TRACKS,
                        " WHERE t.id = :track_id "
                        "AND t.library_id IN (SELECT value FROM json_each(:visible_libraries))",
                    )
                ),
                self._query_scope(connection) | {"track_id": track_id},
            ).fetchone()
        return self.public_track(dict(row)) if row else None

    def source(self, track_id: str) -> dict | None:
        with self.database.connect() as connection:
            row = connection.execute(
                TRACK_SOURCE + " WHERE library_visible(t.library_id) AND t.id=?",
                (track_id,),
            ).fetchone()
        return dict(row) if row else None

    @staticmethod
    def _album_from_members(row, members) -> dict:
        result = dict(row)
        for key in ("sort_artist", "album_sort", "album_group"):
            result.pop(key, None)
        explicit = []
        for member in members:
            raw = member["album_artists"]
            if raw and raw != "[]":
                parsed = json.loads(raw)
                if parsed:
                    explicit = parsed
                    break
        result["artists"] = explicit or list(
            dict.fromkeys(
                artist
                for member in members
                if member["artists"] and member["artists"] != "[]"
                for artist in json.loads(member["artists"])
            )
        )
        values = {"label": {}, "genres": {}, "tags": {}}
        dates = []
        for member in members:
            extra = json.loads(member["extra"])
            if date := extra.get("release_date"):
                dates.append(date)
            for key, names in values.items():
                items = [extra.get(key)] if key == "label" else extra.get(key)
                for item in items or []:
                    if item and (normalized := normalize(item)):
                        names.setdefault(normalized, item.strip())
        result["release_date"] = min(dates, default=None)
        labels = values["label"]
        result["label"] = next(iter(labels.values())) if len(labels) == 1 else ""
        for key in ("genres", "tags"):
            result[key] = [values[key][name] for name in sorted(values[key])]
        result["cover_track_id"] = members[0]["id"]
        result["library_id"] = members[0]["library_id"]
        return result

    def _hydrate_albums(self, connection, rows, parameters) -> list[dict]:
        if not rows:
            return []
        album_ids = [row["id"] for row in rows]
        members = connection.execute(
            """SELECT album_id, id, artists, album_artists, library_id, extra FROM tracks
            WHERE library_id IN (SELECT value FROM json_each(:visible_libraries))
            AND album_id IN (SELECT value FROM json_each(:album_ids))
            AND status IN (SELECT value FROM json_each(:statuses))
            ORDER BY album_id, has_cover DESC, COALESCE(disc_number, 1), COALESCE(track_number, 2147483647), title, id""",
            parameters | {"album_ids": json.dumps(album_ids)},
        ).fetchall()
        grouped: dict[str, list] = {}
        for member in members:
            grouped.setdefault(member["album_id"], []).append(member)
        return [self._album_from_members(row, grouped[row["id"]]) for row in rows]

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
            "query": query,
            "pattern": f"%{query}%",
            "artist_id": artist_id,
            "missing_cover": missing_cover,
            "missing_release_date": missing_release_date,
            "limit": limit,
            "offset": offset,
        }
        album_sql = _album_selection(
            query=query,
            artist_id=artist_id,
            missing_cover=missing_cover,
            missing_release_date=missing_release_date,
        )
        with self.database.connect(scoped=False) as connection:
            parameters.update(
                self._query_scope(connection, role=role, include_unavailable=include_unavailable)
            )
            total = connection.execute(
                "".join(("SELECT count(*) FROM (", album_sql, ")")),
                parameters,
            ).fetchone()[0]
            rows = connection.execute(
                "".join(
                    (
                        "SELECT * FROM (",
                        album_sql,
                        ") ORDER BY ",
                        album_order(sort, order),
                        " LIMIT :limit OFFSET :offset",
                    )
                ),
                parameters,
            ).fetchall()
            items = self._hydrate_albums(connection, rows, parameters)
        return {"items": items, "total": total, "limit": limit, "offset": offset}

    def artists(
        self,
        q: str = "",
        limit: int = 50,
        offset: int = 0,
        *,
        role: str | None = None,
        include_unavailable: bool = False,
        exact: bool = False,
    ) -> dict:
        normalized = normalize(q)
        if exact and not normalized:
            return {"items": [], "total": 0, "limit": limit, "offset": offset}
        selection = (
            ARTIST_SUMMARY + "WHERE c.normalized = :exact_norm GROUP BY c.artist_id"
            if exact
            else ARTIST_SELECTION
        )
        query = normalized.replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        parameters = {
            "query": query,
            "exact_norm": normalized,
            "pattern": f"%{query}%",
            "limit": limit,
            "offset": offset,
        }
        with self.database.connect(scoped=False) as connection:
            parameters.update(
                self._query_scope(connection, role=role, include_unavailable=include_unavailable)
            )
            total = connection.execute(
                "".join((ARTIST_CREDITS, "SELECT count(*) FROM (", selection, ")")),
                parameters,
            ).fetchone()[0]
            rows = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        "SELECT * FROM (",
                        selection,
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
        tag: str | None = None,
        genre: str | None = None,
        label: str | None = None,
    ) -> dict:
        query = normalize(q).replace("\\", "\\\\").replace("%", r"\%").replace("_", r"\_")
        tag, genre, label = (normalize(value or "") for value in (tag, genre, label))
        parameters = {
            "tag_norm": tag,
            "genre_norm": genre,
            "label_norm": label,
            "query": query,
            "pattern": f"%{query}%",
            "artist_id": artist_id,
            "album_id": None,
            "played_only": False,
            "missing_cover": None,
            "missing_release_date": None,
        }
        with self.database.connect(scoped=False) as connection:
            if tag or genre or label:
                connection.create_function("normalized", 1, normalize, deterministic=True)
            parameters.update(
                self._query_scope(connection, role=role, include_unavailable=include_unavailable)
            )
            if kind == "tracks":
                where = _track_where(
                    query=query,
                    album_id=None,
                    artist_id=artist_id,
                    played_only=False,
                    missing_cover=None,
                    missing_release_date=None,
                    tag=tag,
                    genre=genre,
                    label=label,
                    role=role,
                )
                browse_sql = "".join(
                    (
                        "SELECT t.title_group AS key, count(*) AS count FROM tracks t",
                        where,
                        " GROUP BY t.title_group",
                    )
                )
            elif kind == "albums":
                album_sql = _album_selection(
                    query=query,
                    artist_id=artist_id,
                    missing_cover=None,
                    missing_release_date=None,
                )
                browse_sql = "".join(
                    (
                        "SELECT album_group AS key, count(*) AS count FROM (",
                        album_sql,
                        ") GROUP BY album_group",
                    )
                )
            else:
                browse_sql = "".join(
                    (
                        ARTIST_CREDITS,
                        "SELECT name_group AS key, count(*) AS count FROM (",
                        ARTIST_SELECTION,
                        ") GROUP BY name_group",
                    )
                )
            rows = connection.execute(browse_sql, parameters).fetchall()
        counts = {row["key"]: row["count"] for row in rows}
        groups = []
        offset = 0
        for key in BROWSE_KEYS:
            count = counts.get(key, 0)
            groups.append({"key": key, "offset": offset if count else None, "count": count})
            offset += count
        return {"kind": kind, "total": offset, "groups": groups}

    def artist(self, artist_id: str, *, include_unavailable: bool = False) -> dict | None:
        with self.database.connect(scoped=False) as connection:
            parameters = self._query_scope(connection, include_unavailable=include_unavailable)
            row = connection.execute(
                "".join(
                    (
                        ARTIST_CREDITS,
                        ARTIST_SUMMARY,
                        """WHERE c.artist_id = :artist_id GROUP BY c.artist_id""",
                    )
                ),
                parameters | {"artist_id": artist_id},
            ).fetchone()
        if row is None:
            return None
        result = dict(row)
        result.pop("name_sort", None)
        result.pop("name_group", None)
        return result

    def album(self, album_id: str, *, include_unavailable: bool = False) -> dict | None:
        with self.database.connect(scoped=False) as connection:
            parameters = self._query_scope(connection, include_unavailable=include_unavailable)
            row = connection.execute(
                """SELECT album_id AS id, min(COALESCE(NULLIF(album, ''), '未命名专辑')) AS title,
                count(*) AS track_count, sum(duration_ms) AS duration_ms FROM tracks
                WHERE library_id IN (SELECT value FROM json_each(:visible_libraries)) AND album_id = :album_id
            AND status IN (SELECT value FROM json_each(:statuses)) GROUP BY album_id""",
                parameters | {"album_id": album_id},
            ).fetchone()
            if not row:
                return None
            album = self._hydrate_albums(connection, [row], parameters)[0]
            metadata = album_metadata.read(connection, album["library_id"], album_id)
            return album | {
                "description": metadata["description"],
                "metadata_version": metadata["version"],
            }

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

"""Exercise reader reuse, live external policy updates and opt-in timing."""

import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Barrier

import pytest
from fastapi.testclient import TestClient

from wildstring.database import Database
from wildstring.main import create_app
from wildstring.server_settings import ServerSettings
from wildstring.site_access import SiteAccess


def test_read_pool_exclusive_leases_and_database_replacement(tmp_path):
    database = Database(tmp_path)
    replacement = tmp_path / "replacement.sqlite3"
    for path, title in ((database.path, "first"), (replacement, "second")):
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE example (title TEXT)")
            db.executemany("INSERT INTO example VALUES (?)", [(title,), (title,)])

    try:
        with database.connect(scoped=False) as db:
            assert db.execute("PRAGMA foreign_keys").fetchone()[0] == 1
            assert db.in_transaction
            cursor = db.execute("SELECT title FROM example")
            assert cursor.fetchone()[0] == "first"
            with pytest.raises(sqlite3.OperationalError, match="readonly"):
                db.execute("DELETE FROM example")
        assert not db.in_transaction
        with pytest.raises(sqlite3.ProgrammingError, match="closed cursor"):
            cursor.fetchone()

        def borrow_on_thread():
            with Database(tmp_path).connect(scoped=False) as reused:
                assert reused is db
                assert reused.execute("SELECT count(*) FROM example").fetchone()[0] == 2

        with ThreadPoolExecutor(2) as pool:
            pool.submit(borrow_on_thread).result()
            barrier = Barrier(2, timeout=5)

            def simultaneous():
                with database.connect(scoped=False) as borrowed:
                    barrier.wait()
                    return id(borrowed)

            first, second = [pool.submit(simultaneous) for _ in range(2)]
            assert first.result() != second.result()

        replacement.replace(database.path)
        with database.connect(scoped=False) as new:
            assert new is not db
            assert new.execute("SELECT title FROM example").fetchone()[0] == "second"
        with pytest.raises(sqlite3.ProgrammingError, match="closed database"):
            db.execute("SELECT 1")
        database.path.unlink()
        with pytest.raises(sqlite3.OperationalError), database.connect(scoped=False):
            pytest.fail("A removed database must not serve a pooled reader")
    finally:
        database.close()


def test_policy_cache_refreshes_before_next_request_after_external_commit(settings):
    database = Database(settings.data_dir)
    access = SiteAccess(database)
    server = ServerSettings(database, settings)
    with TestClient(create_app(settings)) as client:
        assert not access.read()["enabled"]
        assert server.read()["connection_policy"] == "legacy"
        assert client.get("/api/v1/auth/status").status_code == 200

        with closing(sqlite3.connect(database.path)) as external, external:
            external.execute("UPDATE site_access SET enabled=1, hosts='[\"allowed.test\"]'")
            external.execute("UPDATE server_settings SET connection_policy='https_only'")
        assert access.read()["hosts"] == ["allowed.test"]
        assert server.read()["connection_policy"] == "https_only"
        assert client.get("/api/v1/auth/status").json()["detail"] == "host_not_allowed"
        headers = {"Host": "allowed.test"}
        assert (
            client.get("/api/v1/auth/status", headers=headers).json()["detail"] == "https_required"
        )
        assert client.get("https://allowed.test/api/v1/auth/status").status_code == 200


@pytest.mark.parametrize("enabled", [False, True])
def test_server_timing_header(settings, monkeypatch, enabled):
    monkeypatch.setenv("WILDSTRING_SERVER_TIMING", "1" if enabled else "0")
    with TestClient(create_app(settings)) as client:
        response = client.get("/api/v1/server")
    assert response.status_code == 200
    value = response.headers.get("server-timing")
    if not enabled:
        assert value is None
        return
    timing = {
        name: float(duration)
        for name, duration in (metric.split(";dur=") for metric in value.split(", "))
    }
    assert set(timing) == {"db", "app", "total"}
    assert timing["db"] > 0
    assert timing["app"] > 0
    assert timing["db"] + timing["app"] == pytest.approx(timing["total"], abs=0.002)


def test_hot_browse_query_plans_skip_unused_credits_and_n_plus_one(tmp_path):
    from wildstring.library.repository import (
        LibraryRepository,
        _album_selection,
        _track_where,
    )

    database = Database(tmp_path)
    database.initialize()
    params = {
        "pattern": "%query%",
        "selected_libraries": '["lib1"]',
        "visible_libraries": '["lib1"]',
        "statuses": '["available"]',
        "user_id": "admin",
        "role": None,
    }
    try:
        where = _track_where(
            query="",
            album_id=None,
            artist_id=None,
            played_only=False,
            missing_cover=None,
            missing_release_date=None,
        )
        album_sql = _album_selection(
            query="query",
            artist_id=None,
            missing_cover=None,
            missing_release_date=None,
        )
        with database.connect(scoped=False) as db:
            count_plan = "\n".join(
                row[3]
                for row in db.execute(
                    f"EXPLAIN QUERY PLAN SELECT count(*) FROM tracks t{where}", params
                )
            )
            browse_plan = "\n".join(
                row[3]
                for row in db.execute(
                    f"EXPLAIN QUERY PLAN SELECT t.title_group, count(*) FROM tracks t{where} GROUP BY t.title_group",
                    params,
                )
            )
            album_plan = "\n".join(
                row[3]
                for row in db.execute(
                    f"EXPLAIN QUERY PLAN SELECT * FROM ({album_sql}) ORDER BY album_sort, id LIMIT 50",
                    params,
                )
            )
        assert "COVERING INDEX tracks_library_status" in count_plan
        for plan in (count_plan, browse_plan, album_plan):
            assert "artist_credits" not in plan
            assert "CORRELATED SCALAR SUBQUERY" not in plan

        repo = LibraryRepository(database, tmp_path / "music")
        queries = []
        with database.connect(scoped=False) as db:
            db.set_trace_callback(queries.append)
            try:
                assert repo._hydrate_albums(db, [], params) == []
            finally:
                db.set_trace_callback(None)
        assert queries == []
    finally:
        database.close()


def test_initialize_serializes_concurrent_cold_start(tmp_path):
    barrier = Barrier(4, timeout=5)

    def init_once():
        barrier.wait()
        Database(tmp_path).initialize()

    with ThreadPoolExecutor(4) as pool:
        futures = [pool.submit(init_once) for _ in range(4)]
        for future in futures:
            future.result()

    db = Database(tmp_path)
    try:
        with db.connect(scoped=False) as conn:
            assert conn.execute("PRAGMA user_version").fetchone()[0] > 0
    finally:
        db.close()


def test_inspection_fingerprint_cache_and_singleflight(settings, monkeypatch):
    from wildstring.library import inspection
    from wildstring.library.repository import LibraryRepository

    database = Database(settings.data_dir)
    database.initialize()
    repo = LibraryRepository(database, settings.library_dir)
    repo.library_id(create=True)
    inspection.clear_inspection_cache()
    try:
        # Warm reader pool and verify second fingerprint call skips aggregate SQL via data_version.
        first = inspection.library_fingerprint(repo)
        statements: list[str] = []
        with database.connect(scoped=False) as conn:
            conn.set_trace_callback(statements.append)
            try:
                assert inspection.library_fingerprint(repo) == first
            finally:
                conn.set_trace_callback(None)
        # Reusing the same pooled reader on a subsequent call hits Reader.cached without scanning tracks.
        statements.clear()
        with database.connect(scoped=False) as conn:
            conn.set_trace_callback(statements.append)
            try:
                assert (
                    conn.cached(("library_fingerprint", repo.library_id()), lambda: first) == first
                )
            finally:
                conn.set_trace_callback(None)
        assert all("track_metadata" not in sql for sql in statements)

        # External write bumps data_version and refreshes fingerprint immediately.
        with closing(sqlite3.connect(database.path)) as external, external:
            external.execute(
                "INSERT INTO scan_runs VALUES ('run1', ?, 'completed', '2026-01-01', '2026-01-01', '{}')",
                (repo.library_id(),),
            )
            external.execute(
                "INSERT INTO tracks (id, library_id, path, title, title_source, artists, album, "
                "album_artists, track_number, disc_number, duration_ms, format, sample_rate, channels, "
                "has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id, added_at) "
                "VALUES ('t1', ?, 'a.mp3', 'A', 'tag', '[]', NULL, '[]', 1, 1, 1000, 'mp3', "
                "44100, 2, 0, 100, 1, 'available', 'run1', 'a', 'alb1', '2026-01-01')",
                (repo.library_id(),),
            )
            external.execute(
                "INSERT INTO track_metadata (track_id, observed, overrides, version) "
                "VALUES ('t1', '{}', '{}', 1)"
            )
        second = inspection.library_fingerprint(repo)
        assert second[0] == 1 and second != first

        # Singleflight coalesces concurrent cold InspectionIndex builds.
        builds = 0
        started = Barrier(2, timeout=5)
        original_init = inspection.InspectionIndex.__init__

        def slow_init(self, repository, *, full_library=False):
            nonlocal builds
            builds += 1
            original_init(self, repository, full_library=full_library)

        monkeypatch.setattr(inspection.InspectionIndex, "__init__", slow_init)
        inspection.clear_inspection_cache()

        def load():
            started.wait()
            return inspection.cached_inspection_index(repo)

        with ThreadPoolExecutor(2) as pool:
            a, b = pool.submit(load), pool.submit(load)
            idx_a, idx_b = a.result(), b.result()
        assert idx_a is idx_b
        assert builds == 1
    finally:
        inspection.clear_inspection_cache()
        database.close()


def test_library_fingerprint_handles_large_mtime_ns_without_overflow(settings):
    from wildstring.library import inspection
    from wildstring.library.repository import LibraryRepository

    database = Database(settings.data_dir)
    database.initialize()
    repo = LibraryRepository(database, settings.library_dir)
    library_id = repo.library_id(create=True)
    inspection.clear_inspection_cache()
    try:
        base_ns = 1_795_330_757_200_158_626
        with closing(sqlite3.connect(database.path)) as conn, conn:
            conn.execute(
                "INSERT INTO scan_runs VALUES ('run1', ?, 'completed', '2026-01-01', '2026-01-01', '{}')",
                (library_id,),
            )
            tracks = [
                (
                    f"t{i}",
                    library_id,
                    f"track-{i}.mp3",
                    f"Track {i}",
                    "tag",
                    "[]",
                    "Album",
                    "[]",
                    i + 1,
                    1,
                    180_000,
                    "mp3",
                    44100,
                    2,
                    1,
                    1000,
                    base_ns + i * 1_000_000_001,
                    "available",
                    "run1",
                    f"track {i}",
                    "alb1",
                    "2026-01-01",
                )
                for i in range(12)
            ]
            # Include a negative pre-1970 timestamp as well; 12 positive tracks alone already exceed INT64_MAX.
            tracks.append(
                (
                    "t_pre",
                    library_id,
                    "track-pre.mp3",
                    "Track Pre",
                    "tag",
                    "[]",
                    "Album",
                    "[]",
                    13,
                    1,
                    180_000,
                    "mp3",
                    44100,
                    2,
                    1,
                    1000,
                    -base_ns,
                    "available",
                    "run1",
                    "track pre",
                    "alb1",
                    "2026-01-01",
                )
            )
            conn.executemany(
                "INSERT INTO tracks (id, library_id, path, title, title_source, artists, album, "
                "album_artists, track_number, disc_number, duration_ms, format, sample_rate, channels, "
                "has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id, added_at) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                tracks,
            )
            conn.executemany(
                "INSERT INTO track_metadata (track_id, observed, overrides, version) "
                "VALUES (?, '{}', '{}', 1)",
                [(row[0],) for row in tracks],
            )

        fp0 = inspection.library_fingerprint(repo)
        assert fp0[0] == 13
        idx = inspection.cached_inspection_index(repo)
        assert len(idx.tracks) == 13

        # Mutate a middle track (neither min nor max) by +1 ns and then +1 s.
        with closing(sqlite3.connect(database.path)) as external, external:
            external.execute("UPDATE tracks SET mtime_ns = mtime_ns + 1 WHERE id = 't6'")
        fp1 = inspection.library_fingerprint(repo)
        assert fp1 != fp0

        with closing(sqlite3.connect(database.path)) as external, external:
            external.execute("UPDATE tracks SET mtime_ns = mtime_ns + 1000000000 WHERE id = 't6'")
        fp2 = inspection.library_fingerprint(repo)
        assert fp2 != fp1
    finally:
        inspection.clear_inspection_cache()
        database.close()


def test_cover_revert_helpers_deduplicate_shared_album_filename(monkeypatch):
    from types import SimpleNamespace

    from wildstring import agent_revert

    shared_sha = "a" * 64
    targets = [SimpleNamespace(track_id=f"t{i}", metadata_version=1) for i in range(5)]

    class FakeConn:
        def execute(self, sql, params):
            return SimpleNamespace(
                fetchone=lambda: {
                    "path": "Album/01.flac",
                    "has_cover": 1,
                    "version": 2,
                    "filename": shared_sha,
                    "source_url": None,
                    "mode": "chosen",
                    "status": "available",
                }
            )

    ensured: list[str] = []
    monkeypatch.setattr(
        agent_revert,
        "_ensure_cover_blob",
        lambda repo, selections, path, filename: ensured.append(filename),
    )
    snaps = agent_revert._capture_cover_targets(
        FakeConn(), SimpleNamespace(), SimpleNamespace(), "lib1", targets
    )
    assert len(snaps) == 5
    assert ensured == [shared_sha]

    checked: list[str] = []
    selections = SimpleNamespace(image=lambda filename: checked.append(filename))
    conflicts: list[dict] = []
    versions = agent_revert._validate_cover_targets(
        FakeConn(), selections, "lib1", snaps, {}, conflicts
    )
    assert conflicts == []
    assert len(versions) == 5
    assert checked == [shared_sha]


def test_playlist_patch_draft_does_not_hydrate_full_tracks(settings, monkeypatch):
    from fastapi.testclient import TestClient

    from wildstring.auth import Auth
    from wildstring.library.playlists import PlaylistCreate, PlaylistStore
    from wildstring.library.repository import LibraryRepository

    database = Database(settings.data_dir)
    database.initialize()
    Auth(database, settings).set_password("test-password-123")
    repo = LibraryRepository(database, settings.library_dir)
    lib_id = repo.library_id(create=True)
    with database.connect(write=True) as conn:
        conn.execute(
            "INSERT INTO scan_runs VALUES ('run1', ?, 'completed', '2026-01-01', '2026-01-01', '{}')",
            (lib_id,),
        )
        for tid in ("t1", "t2"):
            conn.execute(
                "INSERT INTO tracks (id, library_id, path, title, title_source, artists, album, "
                "album_artists, track_number, disc_number, duration_ms, format, sample_rate, channels, "
                "has_cover, size_bytes, mtime_ns, status, seen_run, search_text, album_id, added_at) "
                "VALUES (?, ?, ?, ?, 'tag', '[]', NULL, '[]', 1, 1, 1000, 'mp3', "
                "44100, 2, 0, 100, 1, 'available', 'run1', ?, 'alb1', '2026-01-01')",
                (tid, lib_id, f"{tid}.mp3", tid, tid),
            )
            conn.execute(
                "INSERT INTO track_metadata (track_id, observed, overrides, version) "
                "VALUES (?, '{}', '{}', 1)",
                (tid,),
            )

    def fail_tracks(*_args, **_kwargs):
        raise AssertionError("Playlist patch validation must not hydrate full tracks")

    with TestClient(create_app(settings)) as client:
        service = client.app.state.agent_platform
        actor = service.current_actor("admin")
        store = PlaylistStore(service.repository_for(actor))
        created = store.create(PlaylistCreate(name="Mix"))
        playlist = store.edit_tracks(created["id"], created["version"], append=["t1"])
        monkeypatch.setattr(PlaylistStore, "tracks", fail_tracks)
        payload, before = service.check_draft_payload(
            actor,
            "playlist",
            {
                "operation": "patch",
                "playlist_id": playlist["id"],
                "playlist_version": playlist["version"],
                "add_track_ids": ["t2"],
            },
        )
        assert payload["operation"] == "patch"
        assert before == {"name": "Mix", "track_count": 1, "operation": "patch"}

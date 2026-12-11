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

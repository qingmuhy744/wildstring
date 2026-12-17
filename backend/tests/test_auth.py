"""Authentication, revocation and migration are exercised against a real SQLite database."""

import sqlite3
import time

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient
from pydantic import SecretStr

from wildstring.auth import COOKIE, Auth, login_guard_key, password_hash, token_hash
from wildstring.database import SCHEMA, SCHEMA_VERSION, Database
from wildstring.main import create_app

PASSWORD = "fixture-admin-password"
CLIENT = {"X-Wildstring-Client": "web"}


def login(client, password=PASSWORD):
    return client.post(
        "/api/v1/auth/login", json={"username": "admin", "password": password}, headers=CLIENT
    )


def test_login_hash_allows_other_writers_and_rejects_a_replaced_password(settings, monkeypatch):
    # Only the login and the competing writer should hold connections during hashing.
    database = Database(settings.data_dir)
    database.initialize()
    auth = Auth(database, settings)
    auth.set_password(PASSWORD)
    replacement = password_hash("other-test-password")
    attempts = []

    def hash_during_write(password, salt):
        with database.connect(write=True) as db:
            db.execute("PRAGMA busy_timeout=0")
            db.execute("BEGIN IMMEDIATE")
            if attempts:
                db.execute("UPDATE users SET password_hash=? WHERE id='admin'", (replacement,))
        attempts.append(salt)
        return password_hash(password, salt)

    monkeypatch.setattr("wildstring.auth.password_hash", hash_during_write)
    auth.login("admin", PASSWORD)
    with pytest.raises(HTTPException) as denied:
        auth.login("admin", PASSWORD)
    assert denied.value.status_code == 401
    assert len(attempts) == 2
    with database.connect() as db:
        assert db.execute("SELECT count(*) FROM sessions").fetchone()[0] == 1
        assert db.execute("SELECT failures FROM login_attempts").fetchone()[0] == 1


def test_schema_62_preserves_sessions_and_removes_legacy_login_guard(settings):
    settings.admin_password = SecretStr(PASSWORD)
    with TestClient(create_app(settings)) as client:
        assert login(client).status_code == 200
        database = Database(settings.data_dir)
        with database.connect(write=True) as db:
            before = [tuple(row) for row in db.execute("SELECT * FROM sessions")]
            db.execute("DROP INDEX sessions_by_expiry")
            db.execute("CREATE TABLE login_guard(id INTEGER PRIMARY KEY, failures INTEGER)")
            db.execute("INSERT INTO login_guard VALUES (1, 3)")
            db.execute("PRAGMA user_version=61")
        database.initialize()
        with database.connect() as db:
            assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
            assert db.execute("PRAGMA index_info(sessions_by_expiry)").fetchone()[2] == "expires_at"
            assert not db.execute("SELECT 1 FROM sqlite_master WHERE name='login_guard'").fetchone()
            assert [tuple(row) for row in db.execute("SELECT * FROM sessions")] == before
        status_data = client.get("/api/v1/auth/status").json()
        assert status_data["authenticated"] is True
        assert status_data["capabilities"] == ["rich_metadata_filters"]


def test_no_default_admin_or_unauthenticated_library_access(settings):
    with TestClient(create_app(settings)) as client:
        status_data = client.get("/api/v1/auth/status").json()
        assert status_data["configured"] is False
        assert status_data["authenticated"] is False
        assert "capabilities" not in status_data
        assert isinstance(status_data["version"], str)
        assert set(status_data["build"]) == {"build_number", "commit_sha", "commit_time", "dirty"}
        for path in ("tracks", "scans", "tracks/not-a-track/stream"):
            assert client.get(f"/api/v1/{path}").status_code == 401
        assert login(client).status_code == 503
        assert client.get("/health/ready").status_code == 200


def test_persistent_sessions_logout_and_csrf_header(settings):
    settings.admin_password = SecretStr(PASSWORD)
    app = create_app(settings)
    with TestClient(app) as client:
        assert (
            client.post(
                "/api/v1/auth/login", json={"username": "admin", "password": PASSWORD}
            ).status_code
            == 403
        )
        response = login(client)
        assert response.status_code == 200
        cookie = response.headers["set-cookie"].lower()
        assert "httponly" in cookie and "samesite=strict" in cookie
        token = client.cookies[COOKIE]
        assert token not in response.text
        database = Database(settings.data_dir)
        with database.connect() as connection:
            assert connection.execute("SELECT token_hash FROM sessions").fetchone()[
                0
            ] == token_hash(token)
            assert (
                PASSWORD
                not in connection.execute(
                    "SELECT password_hash FROM users WHERE id='admin'"
                ).fetchone()[0]
            )
        assert client.get("/api/v1/tracks").status_code == 200
        assert client.post("/api/v1/auth/logout").status_code == 403
    with TestClient(create_app(settings)) as client:
        client.cookies.set(COOKIE, token)
        assert client.get("/api/v1/tracks").status_code == 200
        assert client.post("/api/v1/auth/logout", headers=CLIENT).status_code == 204
        client.cookies.set(COOKIE, token)
        assert client.get("/api/v1/tracks").status_code == 401


def test_expiration_reset_and_bootstrap_does_not_overwrite(settings):
    settings.admin_password = SecretStr(PASSWORD)
    with TestClient(create_app(settings)) as client:
        assert login(client).status_code == 200
        database = Database(settings.data_dir)
        with database.connect(write=True) as connection:
            connection.execute("UPDATE sessions SET expires_at = ?", (int(time.time()) - 1,))
        assert client.get("/api/v1/tracks").status_code == 401
        assert login(client).status_code == 200
        Auth(database, settings).set_password("a-new-admin-password")
        assert client.get("/api/v1/tracks").status_code == 401
    with TestClient(create_app(settings)) as client:
        assert login(client).status_code == 401
        assert login(client, "a-new-admin-password").status_code == 200


@pytest.mark.parametrize("client_header", ["android", "ios", "macos"])
def test_mobile_session_keeps_normal_authentication_and_client_validation(settings, client_header):
    settings.admin_password = SecretStr(PASSWORD)
    mobile = {"X-Wildstring-Client": client_header}
    with TestClient(create_app(settings)) as client:
        assert client.get("/api/v1/tracks").status_code == 401
        assert (
            client.post(
                "/api/v1/auth/login",
                json={"username": "admin", "password": PASSWORD},
                headers={"X-Wildstring-Client": "unknown"},
            ).status_code
            == 403
        )
        assert (
            client.post(
                "/api/v1/auth/login",
                json={"username": "admin", "password": PASSWORD},
                headers=mobile,
            ).status_code
            == 200
        )
        assert client.get("/api/v1/tracks").status_code == 200
        assert client.post("/api/v1/auth/logout").status_code == 403
        assert client.post("/api/v1/auth/logout", headers=mobile).status_code == 204
        assert client.get("/api/v1/tracks").status_code == 401


def test_wrong_password_throttling(settings):
    settings.admin_password = SecretStr(PASSWORD)
    with TestClient(create_app(settings)) as client:
        assert login(client).status_code == 200
        assert (
            client.post(
                "/api/v1/manage/users",
                headers=CLIENT,
                json={
                    "username": "other-user",
                    "password": "other-user-password",
                    "profile": "listener",
                },
            ).status_code
            == 201
        )
        assert client.post("/api/v1/auth/logout", headers=CLIENT).status_code == 204
        for _ in range(5):
            assert login(client, "incorrect-password").status_code == 401
        assert login(client).status_code == 429
        assert (
            client.post(
                "/api/v1/auth/login",
                headers=CLIENT,
                json={"username": "other-user", "password": "other-user-password"},
            ).status_code
            == 200
        )
        assert client.post("/api/v1/auth/logout", headers=CLIENT).status_code == 204
        database = Database(settings.data_dir)
        with database.connect(write=True) as connection:
            connection.execute(
                "UPDATE login_attempts SET blocked_until = ?", (int(time.time()) - 1,)
            )
        assert login(client).status_code == 200


def test_cookie_secure_and_short_password_rejected(settings):
    settings.admin_password = SecretStr(PASSWORD)
    settings.cookie_secure = True
    with TestClient(create_app(settings), base_url="https://testserver") as client:
        response = login(client)
        assert "; Secure" in response.headers["set-cookie"]
        assert client.get("/api/v1/tracks").status_code == 200
    with pytest.raises(ValueError):
        password_hash("short")
    assert password_hash(PASSWORD) != password_hash(PASSWORD)


def test_v1_database_migrates_without_losing_library(settings):
    settings.data_dir.mkdir()
    database = Database(settings.data_dir)
    with sqlite3.connect(database.path) as connection:
        connection.executescript(SCHEMA)
        connection.execute("INSERT INTO libraries(id,root) VALUES ('existing', '/old-library')")
    database.initialize()
    database.initialize()
    with database.connect() as connection:
        assert connection.execute("SELECT id FROM libraries").fetchone()[0] == "existing"
        assert connection.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
    assert database.check_ready()


@pytest.mark.parametrize("version", [42, 43, 44, 45, 46])
def test_legacy_login_attempts_gain_timestamp_without_losing_accounts_or_blocks(settings, version):
    database = Database(settings.data_dir)
    database.initialize()
    auth = Auth(database, settings)
    auth.set_password(PASSWORD)
    token, _ = auth.login("admin", PASSWORD)
    blocked_until = int(time.time()) + 60
    guard = login_guard_key("admin", "blocked-client")
    with database.connect(write=True) as connection:
        connection.execute("ALTER TABLE login_attempts DROP COLUMN last_attempt")
        connection.execute("INSERT INTO login_attempts VALUES (?,?,?)", (guard, 5, blocked_until))
        connection.execute(f"PRAGMA user_version={version}")

    database.initialize()
    with database.connect() as connection:
        row = connection.execute("SELECT * FROM login_attempts").fetchone()
        stamp = row["last_attempt"]
        assert (row["guard_key"], row["failures"], row["blocked_until"]) == (
            guard,
            5,
            blocked_until,
        )
        assert int(time.time()) - 5 <= stamp <= int(time.time())
        assert connection.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
    database.initialize()
    with database.connect() as connection:
        assert connection.execute("SELECT last_attempt FROM login_attempts").fetchone()[0] == stamp

    with TestClient(create_app(settings)) as client:
        client.cookies.set(COOKIE, token)
        assert client.get("/api/v1/auth/status").json()["authenticated"] is True
        assert login(client, "incorrect-password").status_code == 401
        assert login(client).status_code == 200
        assert (
            client.post(
                "/api/v1/auth/login",
                headers=CLIENT,
                json={"username": "admin", "password": PASSWORD},
            ).status_code
            == 200
        )
    with pytest.raises(HTTPException) as caught:
        auth.login("admin", PASSWORD, client_host="blocked-client")
    assert caught.value.status_code == 429


def test_login_timestamp_upgrade_preserves_existing_expiry(settings):
    database = Database(settings.data_dir)
    database.initialize()
    with database.connect(write=True) as connection:
        connection.execute("INSERT INTO login_attempts VALUES ('known-client',2,0,123)")
        connection.execute("PRAGMA user_version=46")
    database.initialize()
    with database.connect() as connection:
        assert tuple(connection.execute("SELECT * FROM login_attempts").fetchone()) == (
            "known-client",
            2,
            0,
            123,
        )

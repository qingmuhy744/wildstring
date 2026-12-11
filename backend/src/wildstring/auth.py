"""Local users, account profiles and revocable database-backed sessions."""

import hashlib
import hmac
import secrets
import sqlite3
import time
from collections.abc import Callable
from typing import Literal
from uuid import uuid4

import anyio
from fastapi import APIRouter, Body, Depends, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field, SecretStr, ValidationError, field_validator

from wildstring import get_app_version, get_build_info
from wildstring.config import Settings
from wildstring.database import Database
from wildstring.permissions import require_owner, require_scope
from wildstring.user_language_schema import resolve_language

COOKIE = "wildstring_session"
HTTPS_COOKIE = "wildstring_session_https"
HTTP_COOKIE = "wildstring_session_http"
SESSION_SECONDS = 7 * 24 * 60 * 60


def password_hash(password: str, salt: str | None = None) -> str:
    if not 12 <= len(password) <= 128 or len(password.encode()) > 512:
        raise ValueError("Password must contain 12–128 characters")
    salt = salt or secrets.token_hex(16)
    digest = hashlib.scrypt(password.encode(), salt=bytes.fromhex(salt), n=16384, r=8, p=1)
    return f"{salt}:{digest.hex()}"


DUMMY_HASH = password_hash("unknown-account-password")


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def login_guard_key(scope: str, client_host: str | None) -> str:
    value = f"{scope.casefold()}\0{client_host or ''}"
    return hashlib.sha256(value.encode()).hexdigest()


class Login(BaseModel):
    model_config = ConfigDict(extra="forbid")
    username: str = Field(min_length=1, max_length=128)
    password: SecretStr = Field(min_length=1, max_length=128)


class PasswordChange(BaseModel):
    model_config = ConfigDict(extra="forbid")
    current_password: SecretStr = Field(min_length=1, max_length=128)
    new_password: SecretStr = Field(min_length=12, max_length=128)


class ProfileUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    version: int = Field(ge=1, strict=True)
    username: str = Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$")
    display_name: str = Field(default="", max_length=80)
    email: str = Field(default="", max_length=254)

    @field_validator("email")
    @classmethod
    def validate_email(cls, value: str) -> str:
        if value and ("@" not in value or any(char.isspace() for char in value)):
            raise ValueError("invalid_email")
        return value


class PreferencesUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    language: Literal["auto", "zh", "en"]


class UserCreate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    username: str = Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$")
    password: SecretStr = Field(min_length=12, max_length=128)
    profile: Literal["owner", "librarian", "editor", "listener"] = "listener"
    library_ids: list[str] | None = Field(default=None, max_length=1000)


class UserUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    version: int = Field(ge=1, strict=True)
    profile: Literal["owner", "librarian", "editor", "listener"]
    enabled: bool = Field(strict=True)


class PasswordReset(BaseModel):
    model_config = ConfigDict(extra="forbid")
    version: int = Field(ge=1, strict=True)
    new_password: SecretStr = Field(min_length=12, max_length=128)


def validated(model, body):
    # Default validation errors include input values, including submitted secrets.
    try:
        return model.model_validate(body)
    except ValidationError:
        raise HTTPException(422, "invalid_account_input") from None


def public_user(row):
    return {
        key: row[key] for key in ("id", "username", "profile", "version", "display_name", "email")
    } | {
        "enabled": bool(row["enabled"]),
        "language": row["language"] if "language" in row.keys() else "auto",
    }


def secret_hash(value):
    try:
        return password_hash(value.get_secret_value())
    except (ValueError, UnicodeError):
        raise HTTPException(422, "invalid_account_input") from None


class Auth:
    def __init__(self, database: Database, settings: Settings):
        self.database, self.settings = database, settings
        self.on_sessions_changed: Callable[[str | None], None] | None = None

    def sessions_changed(self, user_id: str | None = None) -> None:
        if self.on_sessions_changed is not None:
            self.on_sessions_changed(user_id)

    def configured(self) -> bool:
        with self.database.connect(scoped=False) as connection:
            return (
                connection.execute(
                    "SELECT 1 FROM users WHERE profile='owner' AND enabled=1 AND password_hash IS NOT NULL"
                ).fetchone()
                is not None
            )

    def set_password(self, password: str, *, only_if_empty: bool = False) -> None:
        hashed = password_hash(password)
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            result = connection.execute(
                "UPDATE users SET password_hash=?,profile='owner',enabled=1,version=version+1 "
                "WHERE id='admin' AND (?=0 OR password_hash IS NULL)",
                (hashed, only_if_empty),
            )
            if result.rowcount:
                connection.execute("DELETE FROM sessions WHERE user_id='admin'")
                connection.execute("DELETE FROM login_attempts")
        if result.rowcount:
            self.sessions_changed("admin")

    def session_cookie(
        self, request: Request, *, connection: sqlite3.Connection | None = None
    ) -> str:
        policy = getattr(request.state, "connection_policy", None)
        if policy is None:
            from wildstring.server_settings import ServerSettings

            policy = ServerSettings(self.database, self.settings).read(connection=connection)[
                "connection_policy"
            ]
        if policy == "legacy":
            return COOKIE
        return HTTPS_COOKIE if request.url.scheme == "https" else HTTP_COOKIE

    def session_token(
        self, request: Request, *, connection: sqlite3.Connection | None = None
    ) -> str:
        token = request.cookies.get(self.session_cookie(request, connection=connection), "")
        # HTTPS legacy cookies may survive selecting a modern policy. HTTP legacy
        # sessions are revoked by that transition and cannot be reactivated.
        if not token and request.url.scheme == "https":
            token = request.cookies.get(COOKIE, "")
        return token

    def _lookup_session_row(self, connection: sqlite3.Connection, request: Request, token: str):
        return connection.execute(
            "SELECT u.* FROM sessions s JOIN users u ON u.id=s.user_id "
            "WHERE s.token_hash=? AND s.expires_at>? AND u.enabled=1 AND u.password_hash IS NOT NULL "
            "AND (s.transport=? OR (s.transport='' AND ?))",
            (
                token_hash(token),
                int(time.time()),
                request.url.scheme,
                self.session_cookie(request, connection=connection) == COOKIE,
            ),
        ).fetchone()

    def _require_session_with_connection(
        self, request: Request, connection: sqlite3.Connection | None = None
    ) -> dict:
        if getattr(request.state, "user", None) is None:
            token = self.session_token(request, connection=connection)
            if not token or len(token) > 128:
                raise HTTPException(401, "authentication_required")
            if connection is not None:
                row = self._lookup_session_row(connection, request, token)
            else:
                with self.database.connect(scoped=False) as db:
                    row = self._lookup_session_row(db, request, token)
            if row is None:
                raise HTTPException(401, "authentication_required")
            request.state.user = public_user(row)
        # This optional binding never grants access. It prevents an old Web tab
        # from writing to the new account when same-origin cookies have changed.
        expected = request.headers.get("X-Wildstring-Account")
        if expected is not None and expected != request.state.user["id"]:
            raise HTTPException(401, "account_session_changed")
        return request.state.user

    def require_session(self, request: Request) -> dict:
        return self._require_session_with_connection(request)

    def session_is_active(self, request: Request, user_id: str) -> bool:
        """Check the credentials of an open request without its cached user."""
        token = self.session_token(request)
        with self.database.connect(scoped=False) as db:
            row = self._lookup_session_row(db, request, token)
        return row is not None and row["id"] == user_id

    async def require_session_async(self, request: Request) -> dict:
        if getattr(request.state, "user", None) is not None:
            return self.require_session(request)
        return await anyio.to_thread.run_sync(self.require_session, request)

    def authenticated(self, request: Request) -> bool:
        try:
            self.require_session(request)
            return True
        except HTTPException:
            return False

    def require_owner(self, request: Request) -> dict:
        return require_owner(self.require_session(request))

    def require_permission(self, scope: str):
        def dependency(request: Request) -> dict:
            return require_scope(self.require_session(request), scope)

        return dependency

    @staticmethod
    def cast_node_bearer_token(request: Request) -> str:
        raw = request.headers.get("authorization", "").strip()
        scheme, _, token = raw.partition(" ")
        if scheme.lower() != "bearer":
            return ""
        return token.strip()

    def authenticate_cast_node_token(
        self, token: str, *, connection: sqlite3.Connection | None = None
    ) -> tuple[dict, dict] | None:
        if not token or len(token) > 128:
            return None
        digest = token_hash(token)

        def lookup(db: sqlite3.Connection):
            return db.execute(
                "SELECT cn.id AS node_id, cn.owner_user_id AS owner_user_id, "
                "cn.name AS node_name, u.* "
                "FROM cast_nodes cn JOIN users u ON u.id = cn.owner_user_id "
                "WHERE cn.token_hash=? AND cn.revoked_at IS NULL "
                "AND u.enabled=1 AND u.password_hash IS NOT NULL",
                (digest,),
            ).fetchone()

        if connection is not None:
            row = lookup(connection)
        else:
            with self.database.connect(scoped=False) as db:
                row = lookup(db)
        if row is None:
            return None
        node = {
            "id": row["node_id"],
            "owner_user_id": row["owner_user_id"],
            "name": row["node_name"],
        }
        return node, public_user(row)

    @staticmethod
    def require_client(request: Request) -> None:
        if request.headers.get("x-wildstring-client") not in {"web", "android", "ios", "macos"}:
            raise HTTPException(403, "client_header_required")

    @staticmethod
    def check_owner(connection, user):
        if (
            connection.execute(
                "SELECT 1 FROM users WHERE id=? AND profile='owner' AND enabled=1", (user["id"],)
            ).fetchone()
            is None
        ):
            raise HTTPException(403, "owner_required")

    @staticmethod
    def login_attempt(connection, guard_key, current):
        guard = connection.execute(
            "SELECT * FROM login_attempts WHERE guard_key=?", (guard_key,)
        ).fetchone()
        if guard and guard["blocked_until"] > current:
            raise HTTPException(429, "login_throttled", headers={"Retry-After": "60"})
        return guard

    @staticmethod
    def password_matches(hashed, password):
        expected = hashed or DUMMY_HASH
        try:
            return (
                hmac.compare_digest(password_hash(password, expected.split(":")[0]), expected)
                and hashed is not None
            )
        except (ValueError, UnicodeError):
            return False

    @staticmethod
    def record_login_attempt(connection, guard_key, guard, current, valid):
        connection.execute("DELETE FROM login_attempts WHERE last_attempt<?", (current - 86400,))
        if not valid:
            failures = (
                1
                if guard and (guard["blocked_until"] or guard["last_attempt"] < current - 86400)
                else (guard["failures"] if guard else 0) + 1
            )
            connection.execute(
                """INSERT INTO login_attempts(guard_key,failures,blocked_until,last_attempt)
                VALUES (?,?,?,?)
                ON CONFLICT(guard_key) DO UPDATE SET
                failures=excluded.failures,blocked_until=excluded.blocked_until,
                last_attempt=excluded.last_attempt""",
                (guard_key, failures, current + 60 if failures >= 5 else 0, current),
            )
            connection.commit()
            raise HTTPException(401, "invalid_credentials")
        connection.execute("DELETE FROM login_attempts WHERE guard_key=?", (guard_key,))

    def verify_password(self, connection, hashed, password, guard_key):
        current = int(time.time())
        guard = self.login_attempt(connection, guard_key, current)
        self.record_login_attempt(
            connection, guard_key, guard, current, self.password_matches(hashed, password)
        )

    @staticmethod
    def check_login_configured(connection):
        if (
            connection.execute(
                "SELECT 1 FROM users WHERE profile='owner' AND enabled=1 AND password_hash IS NOT NULL"
            ).fetchone()
            is None
        ):
            raise HTTPException(503, "owner_setup_required")

    def login(
        self, username: str, password: str, *, client_host: str | None = None, transport: str = ""
    ) -> tuple[str, dict]:
        guard_key = login_guard_key(username, client_host)
        lookup = "SELECT * FROM users WHERE username=? COLLATE NOCASE AND enabled=1"
        with self.database.connect() as connection:
            self.check_login_configured(connection)
            self.login_attempt(connection, guard_key, int(time.time()))
            before = connection.execute(lookup, (username,)).fetchone()
        hashed = before["password_hash"] if before else None
        valid = self.password_matches(hashed, password)
        with self.database.connect(write=True) as connection:
            connection.execute("BEGIN IMMEDIATE")
            self.check_login_configured(connection)
            current = int(time.time())
            guard = self.login_attempt(connection, guard_key, current)
            row = connection.execute(lookup, (username,)).fetchone()
            verified = (
                valid
                and before is not None
                and row is not None
                and row["id"] == before["id"]
                and row["password_hash"] == hashed
            )
            self.record_login_attempt(connection, guard_key, guard, current, verified)
            connection.execute("DELETE FROM sessions WHERE expires_at<=?", (current,))
            token = secrets.token_urlsafe(32)
            connection.execute(
                "INSERT INTO sessions(token_hash,expires_at,user_id,transport) VALUES (?,?,?,?)",
                (token_hash(token), current + SESSION_SECONDS, row["id"], transport),
            )
            return token, public_user(row)

    def logout_response(self, request: Request):
        response = Response(status_code=204, headers={"Cache-Control": "no-store"})
        for name in {self.session_cookie(request), COOKIE}:
            response.delete_cookie(
                name, path="/", secure=name == HTTPS_COOKIE, httponly=True, samesite="strict"
            )
        return response

    def router(self) -> APIRouter:
        router = APIRouter(prefix="/api/v1/auth", tags=["auth"])

        @router.get("/status")
        def status(request: Request, response: Response):
            response.headers["Cache-Control"] = "no-store"
            authenticated = self.authenticated(request)
            from wildstring.server_settings import ServerSettings

            result = {
                "server": ServerSettings(self.database, self.settings).public(),
                "configured": self.configured(),
                "authenticated": authenticated,
                "version": get_app_version(),
                "build": get_build_info(),
            }
            preference = None
            if authenticated:
                result["user"] = self.require_session(request)
                result["capabilities"] = ["rich_metadata_filters"]
                preference = result["user"]["language"]
            # Clients use this before login, when no account setting exists yet.
            result["language"] = resolve_language(
                preference, request.headers.get("Accept-Language")
            )
            return result

        @router.post("/login")
        def login(request: Request, response: Response, body: object = Body(...)):
            self.require_client(request)
            value = validated(Login, body)
            token, user = self.login(
                value.username,
                value.password.get_secret_value(),
                client_host=request.client.host if request.client else None,
                transport=request.url.scheme,
            )
            response.set_cookie(
                self.session_cookie(request),
                token,
                max_age=SESSION_SECONDS,
                httponly=True,
                secure=(
                    self.settings.cookie_secure
                    if self.session_cookie(request) == COOKIE
                    else request.url.scheme == "https"
                ),
                samesite="strict",
                path="/",
            )
            response.headers["Cache-Control"] = "no-store"
            return user

        @router.post("/password", status_code=204)
        def change_password(request: Request, body: object = Body(...)):
            self.require_client(request)
            user = self.require_session(request)
            value = validated(PasswordChange, body)
            hashed = secret_hash(value.new_password)
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                row = connection.execute(
                    "SELECT password_hash FROM users WHERE id=?", (user["id"],)
                ).fetchone()
                try:
                    self.verify_password(
                        connection,
                        row[0],
                        value.current_password.get_secret_value(),
                        login_guard_key(
                            f"self:{user['id']}",
                            request.client.host if request.client else None,
                        ),
                    )
                except HTTPException as error:
                    if error.status_code == 401:
                        raise HTTPException(400, "current_password_incorrect") from None
                    raise
                connection.execute(
                    "UPDATE users SET password_hash=?,version=version+1 WHERE id=?",
                    (hashed, user["id"]),
                )
                connection.execute("DELETE FROM sessions WHERE user_id=?", (user["id"],))
            self.sessions_changed(user["id"])
            return self.logout_response(request)

        @router.put("/profile")
        def update_profile(request: Request, body: object = Body(...)):
            self.require_client(request)
            actor = self.require_session(request)
            value = validated(ProfileUpdate, body)
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                row = connection.execute(
                    "SELECT * FROM users WHERE id=?", (actor["id"],)
                ).fetchone()
                if row is None or row["version"] != value.version:
                    raise HTTPException(409, "user_version_conflict")
                duplicate = connection.execute(
                    "SELECT 1 FROM users WHERE username=? COLLATE NOCASE AND id<>?",
                    (value.username, actor["id"]),
                ).fetchone()
                if duplicate:
                    raise HTTPException(409, "username_taken")
                connection.execute(
                    "UPDATE users SET username=?,display_name=?,email=?,version=version+1 WHERE id=?",
                    (value.username, value.display_name, value.email, actor["id"]),
                )
                updated = connection.execute(
                    "SELECT * FROM users WHERE id=?", (actor["id"],)
                ).fetchone()
                return public_user(updated)

        @router.put("/preferences")
        def update_preferences(request: Request, body: object = Body(...)):
            # Interface preferences do not bump the profile version, so an open
            # profile form on another device does not become a conflict.
            self.require_client(request)
            actor = self.require_session(request)
            value = validated(PreferencesUpdate, body)
            with self.database.connect(write=True) as connection:
                connection.execute(
                    "UPDATE users SET language=? WHERE id=?", (value.language, actor["id"])
                )
                updated = connection.execute(
                    "SELECT * FROM users WHERE id=?", (actor["id"],)
                ).fetchone()
            request.state.user = public_user(updated)
            return request.state.user

        @router.post("/logout", status_code=204)
        def logout(request: Request):
            self.require_client(request)
            with self.database.connect(write=True) as connection:
                revoked = connection.execute(
                    "DELETE FROM sessions WHERE token_hash=? RETURNING user_id",
                    (token_hash(self.session_token(request)),),
                ).fetchone()
            if revoked is not None:
                self.sessions_changed(revoked["user_id"])
            return self.logout_response(request)

        from wildstring.avatars import router as avatar_router

        router.include_router(avatar_router(self))
        return router

    def users_router(self):
        router = APIRouter(
            prefix="/api/v1/manage/users", dependencies=[Depends(self.require_owner)]
        )

        def target(connection, user_id, version):
            row = connection.execute("SELECT * FROM users WHERE id=?", (user_id,)).fetchone()
            if row is None:
                raise HTTPException(404, "user_not_found")
            if row["version"] != version:
                raise HTTPException(409, "user_version_conflict")
            return row

        @router.get("")
        def listing(response: Response):
            response.headers["Cache-Control"] = "no-store"
            with self.database.connect() as connection:
                return {
                    "items": [
                        public_user(row)
                        for row in connection.execute(
                            "SELECT * FROM users ORDER BY username COLLATE NOCASE"
                        )
                    ]
                }

        @router.post("", status_code=201, dependencies=[Depends(self.require_client)])
        def create(request: Request, body: object = Body(...)):
            actor, value = self.require_owner(request), validated(UserCreate, body)
            hashed = secret_hash(value.password)
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                self.check_owner(connection, actor)
                if connection.execute(
                    "SELECT 1 FROM users WHERE username=?", (value.username,)
                ).fetchone():
                    raise HTTPException(409, "username_taken")
                user_id = uuid4().hex
                connection.execute(
                    "INSERT INTO users(id,username,password_hash,profile) VALUES (?,?,?,?)",
                    (user_id, value.username, hashed, value.profile),
                )
                ids = (
                    set(value.library_ids)
                    if value.library_ids is not None
                    else {
                        row[0]
                        for row in connection.execute(
                            "SELECT id FROM libraries WHERE default_access=1 AND enabled=1"
                        )
                    }
                )
                available = {
                    row[0] for row in connection.execute("SELECT id FROM libraries WHERE enabled=1")
                }
                if not ids <= available:
                    raise HTTPException(404, "library_not_found")
                connection.executemany(
                    "INSERT INTO user_library_access VALUES (?,?)", [(user_id, i) for i in ids]
                )
                return public_user(
                    connection.execute("SELECT * FROM users WHERE id=?", (user_id,)).fetchone()
                )

        @router.put("/{user_id}", dependencies=[Depends(self.require_client)])
        def update(user_id: str, request: Request, body: UserUpdate):
            actor = self.require_owner(request)
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                self.check_owner(connection, actor)
                target(connection, user_id, body.version)
                if actor["id"] == user_id:
                    raise HTTPException(409, "cannot_change_self_profile")
                connection.execute(
                    "UPDATE users SET profile=?,enabled=?,version=version+1 WHERE id=?",
                    (body.profile, body.enabled, user_id),
                )
                connection.execute("DELETE FROM sessions WHERE user_id=?", (user_id,))
                user = public_user(
                    connection.execute("SELECT * FROM users WHERE id=?", (user_id,)).fetchone()
                )
            self.sessions_changed(user_id)
            return user

        @router.post(
            "/{user_id}/password", status_code=204, dependencies=[Depends(self.require_client)]
        )
        def reset(user_id: str, request: Request, body: object = Body(...)):
            actor, value = self.require_owner(request), validated(PasswordReset, body)
            if actor["id"] == user_id:
                raise HTTPException(409, "use_self_password_change")
            hashed = secret_hash(value.new_password)
            with self.database.connect(write=True) as connection:
                connection.execute("BEGIN IMMEDIATE")
                self.check_owner(connection, actor)
                target(connection, user_id, value.version)
                connection.execute(
                    "UPDATE users SET password_hash=?,version=version+1 WHERE id=?",
                    (hashed, user_id),
                )
                connection.execute("DELETE FROM sessions WHERE user_id=?", (user_id,))
            self.sessions_changed(user_id)

        return router

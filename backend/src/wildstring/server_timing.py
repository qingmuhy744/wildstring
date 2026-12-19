"""Opt-in SQLite wall time and time to response headers."""

import sqlite3
from contextvars import ContextVar
from dataclasses import dataclass
from functools import wraps
from time import perf_counter_ns

from wildstring.sqlite_reads import ConnectionWithCursor, Reader


@dataclass
class RequestTiming:
    db_ns: int = 0


current_timing: ContextVar[RequestTiming | None] = ContextVar("server_timing", default=None)


def measure_sqlite(operation):
    @wraps(operation)
    def timed(*args, **kwargs):
        timing = current_timing.get()
        if timing is None:
            return operation(*args, **kwargs)
        started = perf_counter_ns()
        try:
            return operation(*args, **kwargs)
        finally:
            timing.db_ns += perf_counter_ns() - started

    return timed


class TimedCursor(sqlite3.Cursor):
    execute = measure_sqlite(sqlite3.Cursor.execute)
    executemany = measure_sqlite(sqlite3.Cursor.executemany)
    executescript = measure_sqlite(sqlite3.Cursor.executescript)
    fetchone = measure_sqlite(sqlite3.Cursor.fetchone)
    fetchmany = measure_sqlite(sqlite3.Cursor.fetchmany)
    fetchall = measure_sqlite(sqlite3.Cursor.fetchall)
    __next__ = measure_sqlite(sqlite3.Cursor.__next__)


class TimedConnection(ConnectionWithCursor):
    def cursor(self, factory=TimedCursor):
        return super().cursor(factory)

    commit = measure_sqlite(sqlite3.Connection.commit)
    rollback = measure_sqlite(sqlite3.Connection.rollback)


class TimedReader(TimedConnection, Reader):
    pass


class ServerTiming:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        started = perf_counter_ns()
        timing = RequestTiming()
        token = current_timing.set(timing)

        async def timed_send(message):
            if message["type"] == "http.response.start":
                total = perf_counter_ns() - started
                db = min(timing.db_ns, total)
                app = total - db
                value = (
                    f"db;dur={db / 1e6:.3f}, app;dur={app / 1e6:.3f}, total;dur={total / 1e6:.3f}"
                ).encode("ascii")
                message = dict(
                    message, headers=[*message.get("headers", ()), (b"server-timing", value)]
                )
            await send(message)

        try:
            await self.app(scope, receive, timed_send)
        finally:
            current_timing.reset(token)

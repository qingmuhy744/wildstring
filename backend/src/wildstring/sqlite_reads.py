"""Bounded idle SQLite readers shared by Database instances in this process."""

import sqlite3
from collections import OrderedDict, defaultdict
from threading import Lock
from weakref import WeakSet

MAX_PATHS = 8
MAX_IDLE = 16


class ConnectionWithCursor(sqlite3.Connection):
    def execute(self, sql, parameters=()):
        return self.cursor().execute(sql, parameters)

    def executemany(self, sql, parameters):
        return self.cursor().executemany(sql, parameters)

    def executescript(self, sql):
        return self.cursor().executescript(sql)


class Reader(ConnectionWithCursor):
    scope_supported = False
    settings_version: int | None = None

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.cursors = WeakSet()

    def cursor(self, factory=sqlite3.Cursor):
        cursor = super().cursor(factory)
        self.cursors.add(cursor)
        return cursor

    def end_lease(self):
        for cursor in self.cursors:
            cursor.close()
        self.cursors.clear()
        if self.in_transaction:
            self.rollback()

    def setting(self, statement: str):
        return self.cached(("setting", statement), lambda: self.execute(statement).fetchone())

    def cached(self, key, loader):
        # data_version is comparable only within one SQLite connection.
        version = self.execute("PRAGMA data_version").fetchone()[0]
        if self.settings_version != version:
            self.settings_rows = {}
            self.settings_version = version
        if key not in self.settings_rows:
            self.settings_rows[key] = loader()
        return self.settings_rows[key]


class ReadPool:
    def __init__(self):
        self._lock = Lock()
        self._paths = OrderedDict()

    def take(self, path, mode):
        with self._lock:
            try:
                stat = path.stat()
            except FileNotFoundError:
                self._close(path)
                return None, None
            identity = stat.st_dev, stat.st_ino
            entry = self._paths.get(path)
            if entry is None or entry[0] != identity:
                self._close(path)
                entry = (identity, defaultdict(list))
                self._paths[path] = entry
                if len(self._paths) > MAX_PATHS:
                    self._close(next(iter(self._paths)))
            self._paths.move_to_end(path)
            idle = entry[1][mode]
            return entry, idle.pop() if idle else None

    def put(self, path, mode, entry, connection):
        with self._lock:
            idle = entry[1][mode]
            if self._paths.get(path) is entry and len(idle) < MAX_IDLE:
                idle.append(connection)
            else:
                connection.close()

    def _close(self, path):
        entry = self._paths.pop(path, None)
        if entry is not None:
            for idle in entry[1].values():
                for connection in idle:
                    connection.close()

    def close(self, path):
        with self._lock:
            self._close(path)


read_pool = ReadPool()

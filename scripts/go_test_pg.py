"""Run the Go test command against the same disposable database as the Web fixture."""

import os
import subprocess  # nosec B404
import sys

from serve_web_tests import test_postgres

if __name__ == "__main__":
    with test_postgres() as dsn:
        env = os.environ.copy()
        for key in (
            "WILDSTRING_TEST_POSTGRES_DSN",
            "WILDSTRING_BOOK_TEST_DSN",
            "WILDSTRING_DRIVE_TEST_DSN",
        ):
            env[key] = dsn
        sys.exit(subprocess.call(sys.argv[1:], env=env))  # nosec B603

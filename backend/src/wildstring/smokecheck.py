"""Exercise the built container rather than its deployment configuration."""

import argparse
import errno
import ipaddress
import json
import os
import sqlite3
import subprocess
from tempfile import TemporaryFile
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from wildstring.config import Settings
from wildstring.database import Database
from wildstring.site_access import SiteAccess


def _format_host_header(host: str) -> str:
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return host
    return f"[{address.compressed}]" if address.version == 6 else address.compressed


def _request_headers(settings: Settings, explicit_host: str | None = None) -> dict[str, str]:
    if explicit_host and explicit_host.strip():
        return {"Host": _format_host_header(explicit_host.strip())}
    try:
        access = SiteAccess(Database(settings.data_dir)).read()
    except (sqlite3.Error, OSError):
        return {}
    if access["enabled"] and access["hosts"]:
        return {"Host": _format_host_header(access["hosts"][0])}
    return {}


def _open(url: str, headers: dict[str, str]):
    return urlopen(Request(url, headers=headers), timeout=5)  # nosec B310


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host")
    arguments = parser.parse_args(argv)
    if os.getuid() == 0:
        raise SystemExit("Container must run as a non-root user")
    tmpdir = os.environ.get("TMPDIR")
    if tmpdir != "/data/.tmp":
        raise SystemExit("Set TMPDIR to /data/.tmp in the API container")
    with TemporaryFile(dir=tmpdir) as probe:
        probe.write(b"upload-temp-write-check")
    settings = Settings()
    with _open("http://127.0.0.1:8000/health/ready", {}) as response:
        if json.load(response).get("status") != "ok":
            raise SystemExit("Container is not ready")
    headers = _request_headers(settings, arguments.host)
    with _open("http://127.0.0.1:8000/", headers) as response:
        if b"<html" not in response.read():
            raise SystemExit("Packaged Web UI is missing")
    try:
        with _open("http://127.0.0.1:8000/api/v1/tracks?limit=1", headers):
            raise SystemExit("Library API must require authentication")
    except HTTPError as error:
        if error.code != 401:
            raise SystemExit("Library API did not return an authentication challenge") from error
    with _open("http://127.0.0.1:8000/api/v1/auth/status", headers) as response:
        status = json.load(response)
        if (
            not isinstance(status.get("configured"), bool)
            or status.get("authenticated") is not False
        ):
            raise SystemExit("Authentication API is unavailable")
    subprocess.run(["/usr/bin/ffmpeg", "-version"], check=True, capture_output=True)
    subprocess.run(["/usr/bin/fpcalc", "-version"], check=True, capture_output=True)
    from wildstring.library.scope import scoped_settings

    settings = scoped_settings(settings, Database(settings.data_dir))
    writable_dir = settings.library_dir if settings.library_dir.is_dir() else settings.data_dir
    with TemporaryFile(dir=writable_dir) as probe:
        probe.write(b"managed-library-write-check")
    try:
        with TemporaryFile(dir=settings.music_dir):
            pass
    except OSError as error:
        if error.errno not in {errno.EROFS, errno.EACCES, errno.EPERM}:
            raise
    else:
        raise SystemExit("Music directory must be read-only")
    print(
        "Container smoke passed: ready, protected library API, Web UI, FFmpeg, Chromaprint, non-root, read-only music"
    )


if __name__ == "__main__":
    main()

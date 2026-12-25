#!/usr/bin/env python3
"""Configure and launch an isolated local instance or seed a running WildString server."""

from __future__ import annotations

import argparse
import http.cookiejar
import ipaddress
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import tomllib
import urllib.error
import urllib.request
from contextlib import contextmanager, suppress
from dataclasses import dataclass, field
from getpass import getpass
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit
from zipfile import BadZipFile, ZipFile

from semver import Version

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_EXAMPLE = ROOT / ".env.test.example.toml"
DEFAULT_CONFIG = ROOT / ".env.test.toml"
DEFAULT_INSTANCE_DIR = "./runtime/local-test"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 18785
DEFAULT_SERVER = "http://127.0.0.1:18791"
DEFAULT_PLUGINS_DIR = "./artifacts/source-plugins"

ENV_PATTERN = re.compile(r"\$\{([A-Za-z_][A-Za-z0-9_]*)(?:(:?-)([^}]*))?\}")
TAILSCALE_V4 = ipaddress.ip_network("100.64.0.0/10")
TAILSCALE_V6 = ipaddress.ip_network("fd7a:115c:a1e0::/48")

PROVIDER_PUT_KEYS = (
    "version",
    "enabled",
    "auto_new",
    "musicbrainz",
    "lastfm",
    "caa",
    "acoustid",
    "priority",
    "public_url",
    "proxy_mode",
)


class LocalEnvError(RuntimeError):
    """Actionable failure that never exposes secret values."""


class ApiError(LocalEnvError):
    """HTTP error raised by a WildString endpoint."""

    def __init__(self, method: str, path: str, status: int, detail: str):
        self.method = method
        self.path = path
        self.status = status
        self.detail = detail
        super().__init__(f"{method} {path} failed with HTTP {status}: {detail}")


@dataclass
class CheckResult:
    """Result row returned by `verify_environment`."""

    name: str
    passed: bool
    detail: str


@dataclass
class SyncSummary:
    """High-level summary produced by `sync_environment`."""

    server: str
    music_libraries: dict[str, str] = field(default_factory=dict)
    book_libraries: dict[str, str] = field(default_factory=dict)
    ai_connections: dict[str, str] = field(default_factory=dict)
    source_plugins: list[str] = field(default_factory=list)
    podcasts_imported: int = 0
    users: dict[str, str] = field(default_factory=dict)


def interpolate_string(value: str) -> str:
    """Expand `${VAR}` and `${VAR:-default}` references inside a config string."""

    def replace(match: re.Match[str]) -> str:
        name, operator, default = match.group(1), match.group(2), match.group(3) or ""
        env_value = os.environ.get(name)
        if operator == ":-":
            return env_value if env_value else default
        if operator == "-":
            return env_value if env_value is not None else default
        if env_value is None:
            raise LocalEnvError(f"Missing required environment variable: {name}")
        return env_value

    return ENV_PATTERN.sub(replace, value)


def interpolate_env(node: Any) -> Any:
    """Recursively expand environment placeholders in parsed TOML structures."""
    if isinstance(node, str):
        return interpolate_string(node)
    if isinstance(node, dict):
        return {key: interpolate_env(item) for key, item in node.items()}
    if isinstance(node, list):
        return [interpolate_env(item) for item in node]
    return node


def load_config(path: Path) -> tuple[dict[str, Any], Path]:
    """Load, permission-check, and env-interpolate a TOML config file."""
    resolved = path.expanduser()
    if not resolved.is_file():
        raise LocalEnvError(
            f"Config file not found: {resolved}. Run `make local-env-init` to create one."
        )
    if os.name == "posix":
        mode = resolved.stat().st_mode & 0o777
        if mode & 0o077:
            print(
                f"Warning: {resolved} is readable by group/others (mode {oct(mode)}); "
                f"run `chmod 600 {resolved}`.",
                file=sys.stderr,
            )
    try:
        raw = tomllib.loads(resolved.read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as error:
        raise LocalEnvError(f"Failed to read TOML config {resolved}: {error}") from error
    expanded = interpolate_env(raw)
    if not isinstance(expanded, dict):
        raise LocalEnvError(f"Config root must be a TOML table: {resolved}")
    return expanded, resolved.resolve(strict=False).parent


def resolve_path(raw: str, base_dir: Path) -> Path:
    """Resolve `~` and relative paths against `base_dir` without failing on missing targets."""
    candidate = Path(raw).expanduser()
    if not candidate.is_absolute():
        candidate = base_dir / candidate
    return Path(os.path.normpath(str(candidate)))


def _is_allowed_local_or_tailscale_ip(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    if ip.is_unspecified:
        return False
    if ip.is_loopback or ip.is_private or ip.is_link_local:
        return True
    if isinstance(ip, ipaddress.IPv4Address):
        return ip in TAILSCALE_V4
    return ip in TAILSCALE_V6


def validate_target_server(url: str, *, allow_remote: bool = False) -> str:
    """Validate target server URL, allowing loopback, RFC1918 LAN, and Tailscale by default."""
    cleaned = url.strip().rstrip("/")
    parsed = urlsplit(cleaned)
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username
        or parsed.password
        or parsed.query
        or parsed.fragment
    ):
        raise LocalEnvError(f"Invalid target server URL: {cleaned!r}")
    if allow_remote:
        return cleaned

    host = parsed.hostname.lower().strip("[]")
    if host in {"localhost", "ip6-localhost"}:
        return cleaned

    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        try:
            infos = socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)
        except OSError as error:
            raise LocalEnvError(
                f"Cannot resolve target host '{host}'. Pass `--allow-remote` if intentional."
            ) from error
        resolved_ips = {info[4][0].split("%", 1)[0] for info in infos}
        if not resolved_ips:
            raise LocalEnvError(f"Target host '{host}' resolved to no addresses.") from None
        if not all(
            _is_allowed_local_or_tailscale_ip(ipaddress.ip_address(item)) for item in resolved_ips
        ):
            raise LocalEnvError(
                f"Refusing remote target '{cleaned}' without explicit opt-in; "
                "pass `--allow-remote` or set `[target].allow_remote = true`."
            ) from None
        return cleaned

    if not _is_allowed_local_or_tailscale_ip(ip):
        raise LocalEnvError(
            f"Refusing non-local/non-Tailscale IP '{host}' without explicit opt-in; "
            "pass `--allow-remote` or set `[target].allow_remote = true`."
        )
    return cleaned


def _http_url(base: str, path: str) -> str:
    full = path if path.startswith(("http://", "https://")) else f"{base}{path}"
    scheme = urlsplit(full).scheme
    if scheme not in {"http", "https"}:
        raise LocalEnvError(f"Unsupported URL scheme: {scheme!r}")
    return full


class ApiClient:
    """Minimal cookie-authenticated WildString HTTP client bypassing environment proxies."""

    def __init__(self, server: str):
        self.server = server.rstrip("/")
        self.cookies = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}),
            urllib.request.HTTPCookieProcessor(self.cookies),
        )

    def request(
        self,
        method: str,
        path: str,
        *,
        json_body: Any = None,
        raw_body: bytes | None = None,
        content_type: str | None = None,
        headers: dict[str, str] | None = None,
        timeout: float = 30.0,
    ) -> tuple[int, Any]:
        url = _http_url(self.server, path)
        body: bytes | None = raw_body
        req_headers = {"X-Wildstring-Client": "web", **(headers or {})}
        if json_body is not None:
            body = json.dumps(json_body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
        elif content_type:
            req_headers.setdefault("Content-Type", content_type)
        req = urllib.request.Request(url, data=body, headers=req_headers, method=method.upper())
        try:
            with self.opener.open(req, timeout=timeout) as response:
                payload = response.read()
                return response.status, _decode_json(payload)
        except urllib.error.HTTPError as error:
            raw_error = error.read().decode("utf-8", errors="replace")
            detail = _extract_detail(raw_error) or str(error.reason)
            raise ApiError(method.upper(), path, error.code, detail) from error
        except urllib.error.URLError as error:
            raise LocalEnvError(f"{method.upper()} {path} failed: {error.reason}") from error

    def get(
        self, path: str, *, headers: dict[str, str] | None = None, timeout: float = 30.0
    ) -> Any:
        return self.request("GET", path, headers=headers, timeout=timeout)[1]

    def post(
        self,
        path: str,
        *,
        json_body: Any = None,
        raw_body: bytes | None = None,
        content_type: str | None = None,
        headers: dict[str, str] | None = None,
        timeout: float = 30.0,
    ) -> Any:
        return self.request(
            "POST",
            path,
            json_body=json_body,
            raw_body=raw_body,
            content_type=content_type,
            headers=headers,
            timeout=timeout,
        )[1]

    def put(
        self,
        path: str,
        *,
        json_body: Any = None,
        headers: dict[str, str] | None = None,
        timeout: float = 30.0,
    ) -> Any:
        return self.request("PUT", path, json_body=json_body, headers=headers, timeout=timeout)[1]

    def patch(
        self,
        path: str,
        *,
        json_body: Any = None,
        headers: dict[str, str] | None = None,
        timeout: float = 30.0,
    ) -> Any:
        return self.request("PATCH", path, json_body=json_body, headers=headers, timeout=timeout)[1]

    def wait_ready(self, timeout: float = 60.0, process: subprocess.Popen | None = None) -> None:
        deadline = time.monotonic() + timeout
        last_error: str | None = None
        while time.monotonic() < deadline:
            if process is not None and process.poll() is not None:
                raise LocalEnvError(
                    f"Go server stopped during startup (exit {process.returncode})."
                )
            try:
                status, data = self.request("GET", "/health/ready", timeout=5.0)
                if status == 200 and isinstance(data, dict) and data.get("status") == "ok":
                    return
            except LocalEnvError as error:
                last_error = str(error)
            time.sleep(0.25)
        raise LocalEnvError(
            f"Server at {self.server} did not become ready within {timeout:.0f}s"
            + (f" ({last_error})" if last_error else "")
        )

    def login(self, username: str, password: str) -> dict[str, Any]:
        status = self.get("/api/v1/auth/status")
        if not status.get("configured"):
            raise LocalEnvError(
                f"Server at {self.server} has no administrator password configured yet. "
                "Set WILDSTRING_ADMIN_PASSWORD on first startup."
            )
        user = self.post(
            "/api/v1/auth/login", json_body={"username": username, "password": password}
        )
        if not isinstance(user, dict) or not user.get("username"):
            raise LocalEnvError("Unexpected response from /api/v1/auth/login")
        return user


def _decode_json(raw: bytes) -> Any:
    if not raw:
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return raw.decode("utf-8", errors="replace")


def _extract_detail(raw: str) -> str:
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        return raw.strip()
    if isinstance(parsed, dict) and "detail" in parsed:
        return str(parsed["detail"])
    return raw.strip()


def _prompt_existing_password(username: str) -> str:
    if not sys.stdin.isatty():
        raise LocalEnvError(
            f"Missing password for '{username}' in config and no interactive terminal is attached."
        )
    password = getpass(f"Password for {username}: ")
    if not password:
        raise LocalEnvError("Password cannot be empty.")
    return password


def _prompt_new_admin_password() -> str:
    if not sys.stdin.isatty():
        raise LocalEnvError(
            "Set `[instance].admin_password` (12-128 chars) for first isolated server initialization."
        )
    password = getpass("New local test admin password (12-128 characters): ")
    confirm = getpass("Confirm local test admin password: ")
    if password != confirm:
        raise LocalEnvError("Passwords do not match.")
    return password


def _ensure_owner(client: ApiClient, username: str, password: str | None) -> dict[str, Any]:
    secret = password if password else _prompt_existing_password(username)
    user = client.login(username, secret)
    if user.get("profile") != "owner":
        raise LocalEnvError(f"User '{username}' must have owner privileges to sync environment.")
    return user


def _sync_server(client: ApiClient, config: dict[str, Any]) -> None:
    section = config.get("server")
    if not isinstance(section, dict) or not section:
        return
    current = client.get("/api/v1/manage/server")
    payload: dict[str, Any] = {}
    if "name" in section and section["name"] != current.get("name"):
        payload["name"] = str(section["name"])
    if "connection_policy" in section and section["connection_policy"] != current.get(
        "connection_policy"
    ):
        payload["connection_policy"] = str(section["connection_policy"])
    if payload:
        client.patch("/api/v1/manage/server", json_body=payload)


def _sync_providers_and_network(client: ApiClient, config: dict[str, Any]) -> None:
    network = config.get("network")
    meta = config.get("metadata_providers")
    if not isinstance(network, dict) and not isinstance(meta, dict):
        return
    current = client.get("/api/v1/manage/providers")
    payload: dict[str, Any] = {key: current[key] for key in PROVIDER_PUT_KEYS if key in current}

    if isinstance(meta, dict):
        for flag in ("enabled", "auto_new", "musicbrainz", "lastfm", "caa", "acoustid"):
            if flag in meta:
                payload[flag] = bool(meta[flag])
        if "priority" in meta:
            payload["priority"] = list(meta["priority"])
        if "public_url" in meta:
            payload["public_url"] = str(meta["public_url"])
        clear = bool(meta.get("clear_credentials", False))
        for src_key, api_key in (
            ("lastfm_api_key", "api_key"),
            ("lastfm_api_secret", "api_secret"),
            ("acoustid_api_key", "acoustid_api_key"),
        ):
            raw = meta.get(src_key)
            if isinstance(raw, str) and raw:
                payload[api_key] = raw
            elif clear:
                payload[api_key] = ""

    if isinstance(network, dict) and network.get("proxy"):
        proxy_raw = str(network["proxy"]).strip()
        lowered = proxy_raw.lower()
        if lowered in {"direct", "environment"}:
            payload["proxy_mode"] = lowered
        else:
            payload["proxy_mode"] = "custom"
            payload["proxy_url"] = proxy_raw

    if payload.get("proxy_mode") == "custom" and not (
        payload.get("proxy_url") or current.get("proxy_configured")
    ):
        raise LocalEnvError(
            "`proxy_mode = custom` requires `[network].proxy` set to an http:// URL."
        )

    client.put("/api/v1/manage/providers", json_body=payload)


def _sync_ai_endpoint_policy(client: ApiClient, config: dict[str, Any]) -> None:
    policy = config.get("ai_endpoint_policy")
    if not isinstance(policy, dict) or not policy:
        return
    client.put(
        "/api/v1/agent/endpoint-policy",
        json_body={
            "allowed_hosts": [str(item) for item in policy.get("allowed_hosts", [])],
            "allow_private": bool(policy.get("allow_private", False)),
        },
    )


def _poll_music_job(
    client: ApiClient, library_id: str, job_id: str, timeout: float
) -> dict[str, Any]:
    deadline = time.monotonic() + timeout
    headers = {"X-Wildstring-Library": library_id}
    while time.monotonic() < deadline:
        job = client.get(f"/api/v1/manage/jobs/{job_id}", headers=headers)
        status = job.get("status")
        if status not in {"queued", "running"}:
            if status == "failed":
                raise LocalEnvError(
                    f"Music import job {job_id} for library {library_id} failed: "
                    f"{job.get('error') or 'task_failed'}"
                )
            return job
        time.sleep(0.25)
    raise LocalEnvError(f"Music import job {job_id} timed out after {timeout:.0f}s.")


def _prepare_library_inputs(
    kind: str, entry: dict[str, Any], target: dict[str, Any] | None, *, base_dir: Path
) -> tuple[str, list[str], list[str] | None, str | None]:
    name = str(entry.get("name") or "").strip()
    if not name:
        raise LocalEnvError(f"Every `[[{kind}_libraries]]` entry requires a non-empty `name`.")
    raw_roots = entry.get("source_roots") or []
    if not raw_roots:
        raise LocalEnvError(
            f"{kind.title()} library '{name}' requires at least one entry in `source_roots`."
        )
    source_roots = [str(resolve_path(str(p), base_dir)) for p in raw_roots]
    paused = (
        [str(resolve_path(str(p), base_dir)) for p in entry["paused_source_roots"]]
        if "paused_source_roots" in entry
        else None
    )
    managed_root = (
        str(resolve_path(str(entry["managed_root"]), base_dir))
        if entry.get("managed_root")
        else None
    )
    if target is not None:
        if entry.get("storage_mode") is not None and entry["storage_mode"] != target.get(
            "storage_mode"
        ):
            raise LocalEnvError(
                f"{kind.title()} library '{name}' uses storage_mode={target.get('storage_mode')!r}, "
                f"cannot change to {entry['storage_mode']!r} in place; run `reset` or migrate."
            )
        if managed_root is not None and Path(managed_root) != Path(target["managed_root"]):
            raise LocalEnvError(
                f"{kind.title()} library '{name}' managed_root differs from existing server path "
                f"({target['managed_root']}); run `reset` or migrate first."
            )
    return name, source_roots, paused, managed_root


def _sync_music_libraries(
    client: ApiClient, config: dict[str, Any], *, base_dir: Path, scan_timeout: float
) -> dict[str, str]:
    raw_libs = client.get("/api/v1/libraries?include_disabled=true")
    existing_items = raw_libs if isinstance(raw_libs, list) else raw_libs.get("items", [])
    by_name = {item["name"]: item for item in existing_items}
    id_map: dict[str, str] = {item["name"]: item["id"] for item in existing_items}

    entries = config.get("music_libraries") or []
    for entry in entries:
        if "default" in entry:
            raise LocalEnvError(
                "`default` in `[[music_libraries]]` is no longer supported; match music libraries by `name`."
            )
        entry_name = str(entry.get("name") or "").strip()
        target = by_name.get(entry_name)
        name, source_roots, paused, managed_root = _prepare_library_inputs(
            "music", entry, target, base_dir=base_dir
        )

        if target is not None:
            payload: dict[str, Any] = {
                "name": name,
                "source_roots": source_roots,
                "version": int(target["version"]),
                "enabled": bool(entry.get("enabled", True)),
            }
            if paused is not None:
                payload["paused_source_roots"] = paused
            if "default_access" in entry:
                payload["default_access"] = bool(entry["default_access"])
            saved = client.put(f"/api/v1/libraries/{target['id']}", json_body=payload)
        else:
            payload = {"name": name, "source_roots": source_roots}
            if paused is not None:
                payload["paused_source_roots"] = paused
            if managed_root is not None:
                payload["managed_root"] = managed_root
            if entry.get("storage_mode") is not None:
                payload["storage_mode"] = str(entry["storage_mode"])
            if "default_access" in entry:
                payload["default_access"] = bool(entry["default_access"])
            saved = client.post("/api/v1/libraries", json_body=payload)

        lib_id = str(saved["id"])
        if target is not None and target["name"] != saved["name"]:
            id_map.pop(target["name"], None)
        id_map[name] = lib_id
        id_map[saved["name"]] = lib_id

        if entry.get("import_on_sync", True):
            job = client.post(
                "/api/v1/manage/jobs",
                json_body={
                    "kind": "import",
                    "full": bool(entry.get("full_scan", False)),
                    "path": ".",
                },
                headers={"X-Wildstring-Library": lib_id},
            )
            result = _poll_music_job(client, lib_id, str(job["id"]), timeout=scan_timeout)
            if result.get("status") == "completed_with_errors":
                print(
                    f"Warning: music library '{name}' import finished with partial errors.",
                    file=sys.stderr,
                )
            review_count = int(((result.get("import") or {}).get("counts") or {}).get("review", 0))
            if review_count > 0:
                print(
                    f"Note: music library '{name}' staged {review_count} file(s) in Intake review "
                    "(missing title/artist/album tags).",
                    file=sys.stderr,
                )
    return id_map


def _sync_book_metadata(client: ApiClient, config: dict[str, Any]) -> None:
    section = config.get("book_metadata")
    if not isinstance(section, dict) or not section:
        return
    payload = {
        key: bool(section[key])
        for key in ("itunes", "openlibrary", "google_books")
        if key in section
    }
    if payload:
        client.put("/api/v1/books/metadata/sources", json_body=payload)


def _sync_book_libraries(
    client: ApiClient, config: dict[str, Any], *, base_dir: Path, scan_timeout: float
) -> dict[str, str]:
    existing_items = client.get("/api/v1/book-libraries").get("items", [])
    by_name = {item["name"]: item for item in existing_items}
    id_map: dict[str, str] = {item["name"]: item["id"] for item in existing_items}

    for entry in config.get("book_libraries") or []:
        target = by_name.get(str(entry.get("name") or "").strip())
        name, source_roots, paused, managed_root = _prepare_library_inputs(
            "book", entry, target, base_dir=base_dir
        )

        if target is not None:
            payload: dict[str, Any] = {
                "name": name,
                "source_roots": source_roots,
                "version": int(target["version"]),
            }
            if paused is not None:
                payload["paused_source_roots"] = paused
            if "default_access" in entry:
                payload["default_access"] = str(entry["default_access"])
            if "auto_pair" in entry:
                payload["auto_pair"] = bool(entry["auto_pair"])
            if "external_metadata_mode" in entry:
                payload["external_metadata_mode"] = str(entry["external_metadata_mode"])
            if "ignore_patterns" in entry:
                payload["ignore_patterns"] = [str(item) for item in entry["ignore_patterns"]]
            saved = client.put(f"/api/v1/book-libraries/{target['id']}", json_body=payload)
        else:
            payload = {
                "name": name,
                "source_roots": source_roots,
                "storage_mode": str(entry.get("storage_mode", "copy")),
                "default_access": str(entry.get("default_access", "restricted")),
                "auto_pair": bool(entry.get("auto_pair", True)),
                "external_metadata_mode": str(entry.get("external_metadata_mode", "sanitized")),
                "ignore_patterns": [str(item) for item in entry.get("ignore_patterns", [])],
            }
            if paused is not None:
                payload["paused_source_roots"] = paused
            if managed_root is not None:
                payload["managed_root"] = managed_root
            saved = client.post("/api/v1/book-libraries", json_body=payload)

        lib_id = str(saved["id"])
        if target is not None and target["name"] != saved["name"]:
            id_map.pop(target["name"], None)
        id_map[name] = lib_id
        if entry.get("scan_on_sync", True):
            client.post(f"/api/v1/book-libraries/{lib_id}/scan", timeout=scan_timeout)
    return id_map


def _sync_ai_connections(client: ApiClient, config: dict[str, Any]) -> dict[str, str]:
    entries = config.get("ai_connections") or []
    existing = client.get("/api/v1/agent/connections?limit=100").get("items", [])
    by_key = {(item.get("scope", "personal"), item["name"]): item for item in existing}
    result: dict[str, str] = {}

    for entry in entries:
        name = str(entry.get("name") or "").strip()
        if not name:
            raise LocalEnvError("Every `[[ai_connections]]` entry requires a non-empty `name`.")
        scope = str(entry.get("scope", "personal"))
        protocol = str(entry.get("protocol", "chat_completions"))
        default_provider = "gemini" if protocol == "gemini" else "generic"
        provider = str(entry.get("provider", default_provider))
        payload: dict[str, Any] = {
            "name": name,
            "scope": scope,
            "base_url": str(entry["base_url"]),
            "model": str(entry["model"]),
            "protocol": protocol,
            "provider": provider,
            "reasoning_effort": str(entry.get("reasoning_effort", "auto")),
            "native_search": bool(entry.get("native_search", False)),
            "timeout": int(entry.get("timeout", 90)),
            "shared": bool(entry.get("shared", False)),
            "background_allowed": bool(entry.get("background_allowed", False)),
            "daily_call_budget": int(entry.get("daily_call_budget", 100)),
            "enabled": bool(entry.get("enabled", True)),
            "max_output_tokens": int(entry.get("max_output_tokens", 8192)),
            "stream_output": bool(entry.get("stream_output", True)),
        }
        raw_key = entry.get("api_key")
        if isinstance(raw_key, str) and raw_key:
            payload["api_key"] = raw_key
        elif entry.get("clear_api_key"):
            payload["clear_api_key"] = True

        match = by_key.get((scope, name))
        if match is not None:
            payload["version"] = int(match["version"])
            saved = client.patch(f"/api/v1/agent/connections/{match['id']}", json_body=payload)
        else:
            saved = client.post("/api/v1/agent/connections", json_body=payload)
        result[f"{scope}:{name}"] = str(saved["id"])
    return result


def _sync_search(client: ApiClient, config: dict[str, Any]) -> None:
    section = config.get("search")
    if not isinstance(section, dict) or not section:
        return
    current = client.get("/api/v1/agent/search-settings")
    payload: dict[str, Any] = {
        "provider": str(section.get("provider", current.get("provider", "deepseek"))),
        "enabled": bool(section.get("enabled", current.get("enabled", False))),
        "daily_budget": int(section.get("daily_budget", current.get("daily_budget", 100))),
        "version": int(current.get("version", 0)),
    }
    raw_key = section.get("api_key")
    if isinstance(raw_key, str) and raw_key:
        payload["api_key"] = raw_key
    elif section.get("clear_api_key"):
        payload["clear_api_key"] = True
    client.put("/api/v1/agent/search-settings", json_body=payload)


def _normalize_plugin_entries(section: dict[str, Any]) -> list[dict[str, Any]]:
    entries: list[dict[str, Any]] = []
    for raw in section.get("items") or []:
        if isinstance(raw, str):
            entries.append({"id": raw.strip()})
        elif isinstance(raw, dict):
            entries.append(dict(raw))
        else:
            raise LocalEnvError("`[source_plugins].items` entries must be strings or tables.")
    for raw in section.get("entries") or []:
        if not isinstance(raw, dict):
            raise LocalEnvError("`[[source_plugins.entries]]` items must be tables.")
        entries.append(dict(raw))
    return entries


def _locate_plugin_zip(
    entry: dict[str, Any], plugins_dir: Path, base_dir: Path, api_version: int
) -> tuple[Path, str, Version]:
    explicit = entry.get("path")
    plugin_id = str(entry.get("id") or entry.get("name") or "").strip()
    if explicit:
        pattern = str(resolve_path(str(explicit), base_dir))
        candidates = [Path(pattern)]
    elif plugin_id:
        pattern = f"wildstring-{plugin_id}-*.zip"
        candidates = plugins_dir.glob(pattern)
    else:
        raise LocalEnvError("Source plugin entry must specify `id` or `path`.")
    compatible = []
    for path in candidates:
        if path.is_file():
            identity, version, api = _read_plugin_manifest(path)
            if api == api_version and (explicit or identity == plugin_id):
                compatible.append((path, identity, version))
    if compatible:
        return max(compatible, key=lambda item: item[2])
    raise LocalEnvError(
        f"No compatible API v{api_version} ZIP matching {pattern}. "
        "Check the source plugin archive or specify its `path`."
    )


def _read_plugin_manifest(zip_path: Path) -> tuple[str, Version, int]:
    try:
        with ZipFile(zip_path) as archive:
            manifest = json.loads(archive.read("manifest.json").decode("utf-8"))
    except (
        OSError,
        KeyError,
        BadZipFile,
        UnicodeDecodeError,
        json.JSONDecodeError,
    ) as error:
        raise LocalEnvError(f"Invalid source plugin archive {zip_path}: {error}") from error
    plugin_id = str(manifest.get("id") or "").strip()
    version = str(manifest.get("version") or "").strip()
    if not plugin_id or not version or not isinstance(manifest.get("api_version"), int):
        raise LocalEnvError(f"Plugin manifest missing id/version/api_version in {zip_path}")
    try:
        parsed_version = Version.parse(version)
    except ValueError as error:
        raise LocalEnvError(f"Invalid plugin version in {zip_path}") from error
    return plugin_id, parsed_version, manifest["api_version"]


def _sync_source_plugins(client: ApiClient, config: dict[str, Any], *, base_dir: Path) -> list[str]:
    section = config.get("source_plugins")
    if not isinstance(section, dict) or not section:
        return []
    entries = _normalize_plugin_entries(section)
    if not entries:
        return []
    plugins_dir = resolve_path(str(section.get("plugins_dir", DEFAULT_PLUGINS_DIR)), base_dir)
    installed_ids: list[str] = []

    response = client.get("/api/v1/manage/source-plugins")
    catalog = {item["id"]: item for item in response["items"]}

    for entry in entries:
        zip_path, plugin_id, manifest_version = _locate_plugin_zip(
            entry, plugins_dir, base_dir, response["api_version"]
        )
        configured_id = str(entry.get("id") or "").strip()
        if configured_id and configured_id != plugin_id:
            raise LocalEnvError(
                f"Source plugin archive {zip_path} has manifest id '{plugin_id}', "
                f"expected '{configured_id}'."
            )
        existing = catalog.get(plugin_id)
        if (
            existing is None
            or existing["api_version"] != response["api_version"]
            or manifest_version > Version.parse(existing["plugin_version"])
        ):
            url = "/api/v1/manage/source-plugins/import"
            if existing is not None:
                url += f"?expected_version={existing['version']}&expected_id={plugin_id}"
            existing = client.post(
                url,
                raw_body=zip_path.read_bytes(),
                content_type="application/zip",
                timeout=60.0,
            )
            catalog[plugin_id] = existing

        plugin_cfg = {str(k): str(v) for k, v in (entry.get("config") or {}).items()}
        payload = {
            "version": int(existing["version"]),
            "enabled": bool(entry.get("enabled", True)),
            "metadata_enabled": bool(
                entry.get("metadata_enabled", existing.get("metadata_enabled", True))
            ),
            "lyrics_enabled": bool(
                entry.get("lyrics_enabled", existing.get("lyrics_enabled", True))
            ),
            "priority": int(entry.get("priority", existing.get("priority", 50))),
            "config": plugin_cfg,
            "clear_secrets": [str(item) for item in (entry.get("clear_secrets") or [])],
        }
        catalog[plugin_id] = client.put(
            f"/api/v1/manage/source-plugins/{plugin_id}", json_body=payload
        )
        installed_ids.append(plugin_id)
    return installed_ids


def _sync_podcasts(client: ApiClient, config: dict[str, Any], *, base_dir: Path) -> int:
    section = config.get("podcasts")
    if not isinstance(section, dict) or not section:
        return 0
    feed_urls: list[str] = []
    seen: set[str] = set()

    for raw_file in section.get("opml_files") or []:
        opml_path = resolve_path(str(raw_file), base_dir)
        if not opml_path.is_file():
            raise LocalEnvError(f"OPML file not found: {opml_path}")
        parsed = client.post(
            "/api/v1/podcasts/opml/parse",
            json_body={"content": opml_path.read_text(encoding="utf-8")},
        )
        for item in parsed.get("feeds", []):
            url = str(item.get("feed_url") or "").strip()
            if url and url not in seen:
                seen.add(url)
                feed_urls.append(url)

    for raw_url in section.get("feed_urls") or []:
        url = str(raw_url).strip()
        if url and url not in seen:
            seen.add(url)
            feed_urls.append(url)

    if not feed_urls:
        return 0

    existing_shows = client.get("/api/v1/podcasts")
    subscribed = {item["feed_url"] for item in existing_shows if isinstance(item, dict)}
    pending = [url for url in feed_urls if url not in subscribed]
    imported = 0
    for start in range(0, len(pending), 10):
        batch = pending[start : start + 10]
        response = client.post(
            "/api/v1/podcasts/opml/import",
            json_body={"feeds": [{"feed_url": url} for url in batch]},
            timeout=60.0,
        )
        for item in response.get("results", []):
            if item.get("status") == "failed":
                raise LocalEnvError(
                    f"Podcast import failed for {item.get('feed_url')}: {item.get('code')}"
                )
            imported += 1
    return imported


def _resolve_library_ids(
    kind: str, names: list[str] | None, name_map: dict[str, str]
) -> list[str] | None:
    if names is None:
        return None
    resolved: list[str] = []
    for item in names:
        key = str(item).strip()
        if key not in name_map:
            raise LocalEnvError(f"Unknown {kind} library referenced in `[[users]]`: {key!r}")
        resolved.append(name_map[key])
    return list(dict.fromkeys(resolved))


def _sync_users(
    client: ApiClient,
    config: dict[str, Any],
    *,
    owner_username: str,
    music_map: dict[str, str],
    book_map: dict[str, str],
) -> dict[str, str]:
    entries = config.get("users") or []
    if not entries:
        return {}

    # Refresh complete server library maps so users can reference pre-existing libraries too.
    raw_libs = client.get("/api/v1/libraries?include_disabled=true")
    all_music = raw_libs if isinstance(raw_libs, list) else raw_libs.get("items", [])
    full_music_map = {item["name"]: str(item["id"]) for item in all_music} | music_map
    all_books = client.get("/api/v1/book-libraries").get("items", [])
    full_book_map = {item["name"]: str(item["id"]) for item in all_books} | book_map

    existing_users = {
        item["username"]: item for item in client.get("/api/v1/manage/users").get("items", [])
    }
    synced: dict[str, str] = {}

    for entry in entries:
        username = str(entry.get("username") or "").strip()
        if not username:
            raise LocalEnvError("Every `[[users]]` entry requires `username`.")
        profile = str(entry.get("profile", "listener"))
        enabled = bool(entry.get("enabled", True))
        music_ids = _resolve_library_ids("music", entry.get("music_libraries"), full_music_map)
        book_ids = _resolve_library_ids("book", entry.get("book_libraries"), full_book_map)

        existing = existing_users.get(username)
        if existing is None:
            password = str(entry.get("password") or "")
            if not password:
                raise LocalEnvError(f"New user '{username}' requires `password` (12-128 chars).")
            payload: dict[str, Any] = {
                "username": username,
                "password": password,
                "profile": profile,
            }
            if music_ids is not None and profile != "owner":
                payload["library_ids"] = music_ids
            user = client.post("/api/v1/manage/users", json_body=payload)
            if not enabled:
                user = client.put(
                    f"/api/v1/manage/users/{user['id']}",
                    json_body={
                        "version": int(user["version"]),
                        "profile": profile,
                        "enabled": False,
                    },
                )
        else:
            user = existing
            if username != owner_username and (
                existing.get("profile") != profile or bool(existing.get("enabled")) != enabled
            ):
                user = client.put(
                    f"/api/v1/manage/users/{existing['id']}",
                    json_body={
                        "version": int(existing["version"]),
                        "profile": profile,
                        "enabled": enabled,
                    },
                )
            if music_ids is not None and profile != "owner":
                access = client.get(f"/api/v1/libraries/access/{user['id']}")
                if sorted(access.get("library_ids", [])) != sorted(music_ids):
                    client.put(
                        f"/api/v1/libraries/access/{user['id']}",
                        json_body={
                            "version": int(access["version"]),
                            "library_ids": music_ids,
                        },
                    )

        if book_ids is not None and profile != "owner":
            for book_lib_id in book_ids:
                client.put(
                    f"/api/v1/book-libraries/{book_lib_id}/access/{user['id']}",
                    json_body={"granted": True},
                )
        synced[username] = str(user["id"])
    return synced


def sync_environment(
    client: ApiClient,
    config: dict[str, Any],
    *,
    base_dir: Path,
    owner_username: str = "admin",
    scan_timeout: float = 1800.0,
) -> SyncSummary:
    """Idempotently apply TOML configuration and import media via WildString HTTP APIs."""
    summary = SyncSummary(server=client.server)
    _sync_server(client, config)
    _sync_providers_and_network(client, config)
    _sync_ai_endpoint_policy(client, config)
    summary.music_libraries = _sync_music_libraries(
        client, config, base_dir=base_dir, scan_timeout=scan_timeout
    )
    _sync_book_metadata(client, config)
    summary.book_libraries = _sync_book_libraries(
        client, config, base_dir=base_dir, scan_timeout=scan_timeout
    )
    summary.ai_connections = _sync_ai_connections(client, config)
    _sync_search(client, config)
    summary.source_plugins = _sync_source_plugins(client, config, base_dir=base_dir)
    summary.podcasts_imported = _sync_podcasts(client, config, base_dir=base_dir)
    summary.users = _sync_users(
        client,
        config,
        owner_username=owner_username,
        music_map=summary.music_libraries,
        book_map=summary.book_libraries,
    )
    return summary


def verify_environment(
    client: ApiClient,
    config: dict[str, Any],
    *,
    base_dir: Path = ROOT,
    live: bool = False,
) -> list[CheckResult]:
    """Verify server state against TOML expectations; external probes run only if `live=True`."""
    results: list[CheckResult] = []
    ready = client.get("/health/ready")
    results.append(
        CheckResult(
            "health",
            ready.get("status") == "ok",
            f"status={ready.get('status')}",
        )
    )

    music_entries = config.get("music_libraries") or []
    if music_entries:
        raw_libs = client.get("/api/v1/libraries?include_disabled=true")
        items = raw_libs if isinstance(raw_libs, list) else raw_libs.get("items", [])
        by_name = {item["name"]: item for item in items}
        for entry in music_entries:
            name = str(entry["name"])
            lib = by_name.get(name)
            if lib is None:
                results.append(CheckResult(f"music:{name}", False, "library missing"))
                continue
            tracks = client.get(
                "/api/v1/tracks?limit=1", headers={"X-Wildstring-Library": str(lib["id"])}
            )
            total = int(tracks.get("total", 0))
            expect_non_empty = bool(
                entry.get("expect_non_empty", entry.get("import_on_sync", True))
            )
            ok = total > 0 if expect_non_empty else True
            results.append(CheckResult(f"music:{name}", ok, f"tracks={total}"))

    book_entries = config.get("book_libraries") or []
    if book_entries:
        by_name = {
            item["name"]: item for item in client.get("/api/v1/book-libraries").get("items", [])
        }
        for entry in book_entries:
            name = str(entry["name"])
            lib = by_name.get(name)
            if lib is None:
                results.append(CheckResult(f"books:{name}", False, "library missing"))
                continue
            books = client.get(f"/api/v1/books?library_id={lib['id']}&limit=1")
            skipped = client.get(f"/api/v1/book-libraries/{lib['id']}/skipped-files?limit=1")
            total = int(books.get("total", 0))
            pending = int(skipped.get("pending_count", 0))
            expect_non_empty = bool(entry.get("expect_non_empty", entry.get("scan_on_sync", True)))
            ok = total > 0 if expect_non_empty else True
            results.append(CheckResult(f"books:{name}", ok, f"books={total}, skipped={pending}"))

    conn_entries = config.get("ai_connections") or []
    if conn_entries:
        existing = client.get("/api/v1/agent/connections?limit=100").get("items", [])
        by_key = {(item.get("scope", "personal"), item["name"]): item for item in existing}
        for entry in conn_entries:
            scope = str(entry.get("scope", "personal"))
            name = str(entry["name"])
            conn = by_key.get((scope, name))
            if conn is None:
                results.append(CheckResult(f"ai:{name}", False, "connection missing"))
                continue
            if live and conn.get("enabled", True):
                probe = client.post(
                    f"/api/v1/agent/connections/{conn['id']}/test", json_body={}, timeout=90.0
                )
                ok = bool(probe.get("text"))
                detail = f"text={ok}, tools={bool(probe.get('tools'))}" + (
                    f", error={probe['error_code']}" if probe.get("error_code") else ""
                )
                results.append(CheckResult(f"ai:{name}", ok, detail))
            else:
                results.append(
                    CheckResult(
                        f"ai:{name}",
                        True,
                        f"configured model={conn.get('model')} (offline check)",
                    )
                )

    search_cfg = config.get("search")
    if isinstance(search_cfg, dict) and search_cfg:
        state = client.get("/api/v1/agent/search-settings")
        expected_provider = str(search_cfg.get("provider", state.get("provider")))
        expected_enabled = bool(search_cfg.get("enabled", False))
        ok = (
            state.get("provider") == expected_provider
            and bool(state.get("enabled")) == expected_enabled
        )
        detail = f"provider={state.get('provider')}, enabled={state.get('enabled')}"
        if live and ok and expected_enabled:
            test_res = client.post("/api/v1/agent/search-settings/test", json_body={}, timeout=45.0)
            ok = bool(test_res)
            detail += ", live_probe=pass"
        results.append(CheckResult("search", ok, detail))

    if live and (
        isinstance(config.get("network"), dict)
        or isinstance(config.get("metadata_providers"), dict)
    ):
        prov = client.get("/api/v1/manage/providers")
        net_res = client.post(
            "/api/v1/manage/providers/network-test",
            json_body={"proxy_mode": prov.get("proxy_mode", "environment")},
            timeout=45.0,
        )
        ok = bool(net_res)
        results.append(CheckResult("provider_network", ok, f"proxy_mode={prov.get('proxy_mode')}"))

    sp_cfg = config.get("source_plugins")
    if isinstance(sp_cfg, dict) and sp_cfg:
        entries = _normalize_plugin_entries(sp_cfg)
        catalog = {
            item["id"]: item
            for item in client.get("/api/v1/manage/source-plugins").get("items", [])
        }
        for entry in entries:
            pid = str(entry.get("id") or "").strip()
            if not pid and entry.get("path"):
                pid, _, _ = _read_plugin_manifest(resolve_path(str(entry["path"]), base_dir))
            plugin = catalog.get(pid)
            expected_enabled = bool(entry.get("enabled", True))
            if plugin is None:
                results.append(CheckResult(f"plugin:{pid}", False, "not installed"))
                continue
            ok = bool(plugin.get("enabled")) == expected_enabled
            detail = f"version={plugin.get('plugin_version')}, enabled={plugin.get('enabled')}"
            if live and ok and expected_enabled:
                probe = client.post(f"/api/v1/manage/source-plugins/{pid}/test", timeout=35.0)
                ok = bool(probe.get("ok"))
                detail += f", search_count={probe.get('count', 0)}"
            results.append(CheckResult(f"plugin:{pid}", ok, detail))

    for user_entry in config.get("users") or []:
        username = str(user_entry.get("username") or "").strip()
        if not username or not user_entry.get("enabled", True):
            continue
        user_pw = str(user_entry.get("password") or "")
        if not user_pw:
            results.append(
                CheckResult(f"user:{username}", False, "missing password to verify login")
            )
            continue
        try:
            probe_client = ApiClient(client.server)
            logged = probe_client.login(username, user_pw)
            results.append(
                CheckResult(f"user:{username}", True, f"profile={logged.get('profile')}")
            )
        except LocalEnvError as error:
            results.append(CheckResult(f"user:{username}", False, str(error)))

    return results


@dataclass
class IsolatedSettings:
    data_dir: Path
    host: str
    port: int
    web_dir: Path | None


def _docker(*args: str, **kwargs: Any) -> str:
    return subprocess.run(
        ["docker", *args], stdout=subprocess.PIPE, text=True, check=True, **kwargs
    ).stdout.strip()


@contextmanager
def _isolated_postgres(data_dir: Path):
    """Keep the database in this instance directory, never use the caller's DSN."""
    pg_data = data_dir / "postgres"
    pg_data.mkdir(mode=0o700, exist_ok=True)
    secret = data_dir / ".env.postgres"
    if not secret.exists():
        with secret.open("x", encoding="ascii") as output:
            os.chmod(secret, 0o600)
            output.write(secrets.token_hex(24))
    password = secret.read_text(encoding="ascii")
    container = _docker(
        "run",
        "--detach",
        "--rm",
        "--user",
        f"{os.getuid()}:{os.getgid()}",
        "--publish",
        "127.0.0.1::5432",
        "--env",
        "POSTGRES_PASSWORD",
        "--volume",
        f"{pg_data}:/var/lib/postgresql/data",
        os.environ.get("WILDSTRING_GO_PG_IMAGE", "postgres:16-alpine"),
        env={**os.environ, "POSTGRES_PASSWORD": password},
    )
    try:
        port = _docker("port", container, "5432/tcp").rsplit(":", 1)[1]
        deadline = time.monotonic() + 45
        while subprocess.run(
            ["docker", "exec", container, "pg_isready", "-q", "-U", "postgres", "-h", "127.0.0.1"],
        ).returncode:
            if time.monotonic() >= deadline:
                raise LocalEnvError("PostgreSQL did not start within 45 seconds.")
            time.sleep(0.25)
        yield f"postgres://postgres:{password}@127.0.0.1:{port}/postgres?sslmode=disable"
    finally:
        _docker("stop", container)


def _is_unspecified_host(host: str) -> bool:
    cleaned = host.strip().strip("[]")
    if not cleaned:
        return True
    try:
        return ipaddress.ip_address(cleaned).is_unspecified
    except ValueError:
        return False


def _client_url_for_bind(host: str, port: int) -> str:
    cleaned = host.strip().strip("[]")
    if _is_unspecified_host(cleaned):
        return f"http://127.0.0.1:{port}"
    if ":" in cleaned:
        return f"http://[{cleaned}]:{port}"
    return f"http://{cleaned}:{port}"


@contextmanager
def run_isolated_server(
    config: dict[str, Any], *, base_dir: Path, host: str | None = None, port: int | None = None
):
    """Run the local Go service and a dedicated, restartable PostgreSQL container."""
    inst = config.get("instance", {})
    data_dir = resolve_path(str(inst.get("data_dir") or DEFAULT_INSTANCE_DIR), base_dir)
    data_dir = validate_reset_dir(data_dir, config, base_dir=base_dir)
    data_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    host = (host or str(inst.get("host") or DEFAULT_HOST)).strip("[]")
    port = port or int(inst.get("port") or DEFAULT_PORT)
    web_dir = ROOT / "frontend/web/dist"
    serve_web = inst.get("serve_web", True) and (web_dir / "index.html").is_file()
    settings = IsolatedSettings(data_dir, host, port, web_dir if serve_web else None)
    password = str(inst.get("admin_password") or config.get("target", {}).get("password") or "")
    if not password:
        password = (
            _prompt_existing_password("admin")
            if (data_dir / "postgres/PG_VERSION").is_file()
            else _prompt_new_admin_password()
        )

    with tempfile.TemporaryDirectory(prefix="wildstring-local-") as tmp:
        binary = os.environ.get("WILDSTRING_GO_BIN")
        if not binary:
            binary = str(Path(tmp) / "wildstring-go")
            subprocess.run(["go", "build", "-o", binary, "."], cwd=ROOT / "backend-go", check=True)
        if not serve_web:
            # The Go static handler requires index.html even for an API-only instance.
            web_dir = Path(tmp) / "web"
            web_dir.mkdir()
            (web_dir / "index.html").write_text("WildString API", encoding="utf-8")

        with _isolated_postgres(data_dir) as dsn:
            env = {
                **os.environ,
                "WILDSTRING_ENVIRONMENT": "test",
                "WILDSTRING_POSTGRES_DSN": dsn,
                "WILDSTRING_GO_ADDR": f"[{host}]:{port}" if ":" in host else f"{host}:{port}",
                "WILDSTRING_DATA_DIR": str(data_dir),
                "WILDSTRING_GO_MEDIA_DIR": str(data_dir / "media"),
                "WILDSTRING_WEB_DIR": str(web_dir),
                "WILDSTRING_ADMIN_PASSWORD": password,
                "WILDSTRING_COOKIE_SECURE": "false",
                "WILDSTRING_CONNECTION_POLICY": "mixed",
                "WILDSTRING_PODCAST_SEARCH_REGIONS": str(
                    inst.get("podcast_search_regions") or "us,tw,cn"
                ),
                "WILDSTRING_PODCAST_IDENTITY_AUTO_BACKFILL": "false",
            }
            with subprocess.Popen([binary], env=env) as server:
                client = ApiClient(_client_url_for_bind(host, port))
                try:
                    client.wait_ready(timeout=45.0, process=server)
                    yield settings, client, password, server
                finally:
                    server.terminate()
                    try:
                        server.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        server.kill()


def _overlaps(a: Path, b: Path) -> bool:
    ra = Path(os.path.realpath(a))
    rb = Path(os.path.realpath(b))
    return ra == rb or ra.is_relative_to(rb) or rb.is_relative_to(ra)


def validate_reset_dir(data_dir: Path, config: dict[str, Any], *, base_dir: Path) -> Path:
    """Ensure `data_dir` is safe to wipe and never touches source roots, repo root, or `runtime/`."""
    target = Path(os.path.realpath(data_dir))
    protected = [
        Path("/"),
        Path.home().resolve(),
        ROOT.resolve(),
        (ROOT / "runtime").resolve(),
    ]
    for item in protected:
        if target == item:
            raise LocalEnvError(f"Refusing to delete protected directory: {target}")
    if ROOT.resolve().is_relative_to(target):
        raise LocalEnvError(f"Refusing to delete parent of repository root: {target}")

    for section_key in ("music_libraries", "book_libraries"):
        for lib in config.get(section_key) or []:
            for raw_root in lib.get("source_roots") or []:
                source_path = resolve_path(str(raw_root), base_dir)
                if _overlaps(target, source_path):
                    raise LocalEnvError(
                        f"Refusing to delete {target}: overlaps read-only source {source_path}"
                    )
    return target


def _print_checks(results: list[CheckResult]) -> int:
    failed = 0
    for item in results:
        tag = "PASS" if item.passed else "FAIL"
        if not item.passed:
            failed += 1
        print(f"[{tag}] {item.name}: {item.detail}")
    return 1 if failed else 0


def _print_sync_summary(summary: SyncSummary) -> None:
    print(
        f"Synced {summary.server}: "
        f"{len(summary.music_libraries)} music library(s), "
        f"{len(summary.book_libraries)} book library(s), "
        f"{len(summary.ai_connections)} AI connection(s), "
        f"{len(summary.source_plugins)} plugin(s), "
        f"{summary.podcasts_imported} podcast(s) added, "
        f"{len(summary.users)} user(s)."
    )


def cmd_init(args: argparse.Namespace) -> int:
    target = Path(args.config).expanduser()
    if not DEFAULT_EXAMPLE.is_file():
        raise LocalEnvError(f"Template not found: {DEFAULT_EXAMPLE}")
    if target.exists() and not args.force:
        print(f"Preserving existing config: {target}")
        return 0
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(DEFAULT_EXAMPLE, target)
    with suppress(OSError):
        os.chmod(target, 0o600)
    print(f"Created {target} from {DEFAULT_EXAMPLE.name} (chmod 600).")
    return 0


def _connect_target(args: argparse.Namespace, config: dict[str, Any]) -> tuple[ApiClient, str]:
    target = config.get("target") if isinstance(config.get("target"), dict) else {}
    raw_server = args.server or str(target.get("server") or DEFAULT_SERVER)
    allow_remote = bool(args.allow_remote or target.get("allow_remote", False))
    server_url = validate_target_server(raw_server, allow_remote=allow_remote)
    username = str(args.username or target.get("username") or "admin")
    password = args.password if args.password is not None else str(target.get("password") or "")
    client = ApiClient(server_url)
    client.wait_ready(timeout=30.0)
    _ensure_owner(client, username, password or None)
    return client, username


def cmd_apply(args: argparse.Namespace) -> int:
    config, base_dir = load_config(Path(args.config))
    client, username = _connect_target(args, config)
    summary = sync_environment(
        client,
        config,
        base_dir=base_dir,
        owner_username=username,
        scan_timeout=args.scan_timeout,
    )
    _print_sync_summary(summary)
    if args.verify:
        results = verify_environment(client, config, base_dir=base_dir, live=args.live)
        return _print_checks(results)
    return 0


def cmd_verify(args: argparse.Namespace) -> int:
    config, base_dir = load_config(Path(args.config))
    client, _ = _connect_target(args, config)
    results = verify_environment(client, config, base_dir=base_dir, live=args.live)
    return _print_checks(results)


def cmd_up(args: argparse.Namespace) -> int:
    config, base_dir = load_config(Path(args.config))
    with run_isolated_server(config, base_dir=base_dir, host=args.host, port=args.port) as (
        settings,
        client,
        admin_pw,
        server,
    ):
        client.login("admin", admin_pw)
        if not args.no_sync:
            summary = sync_environment(
                client,
                config,
                base_dir=base_dir,
                owner_username="admin",
                scan_timeout=args.scan_timeout,
            )
            _print_sync_summary(summary)
        if args.verify:
            code = _print_checks(
                verify_environment(client, config, base_dir=base_dir, live=args.live)
            )
            if code != 0 and args.once:
                return code
        if args.once:
            return 0
        bind_note = _client_url_for_bind(settings.host, settings.port)
        print(
            f"Isolated WildString test server listening on http://{settings.host}:{settings.port}"
        )
        if _is_unspecified_host(settings.host):
            print(f"Local URL: {bind_note}")
        if settings.web_dir is None:
            print(
                f"Web UI not built; run `WILDSTRING_PORT={settings.port} make dev-web` for dev server."
            )
        try:
            return server.wait()
        except KeyboardInterrupt:
            print("\nShutting down isolated WildString test server...")
    return 0


def cmd_reset(args: argparse.Namespace) -> int:
    config, base_dir = load_config(Path(args.config))
    inst = config.get("instance") if isinstance(config.get("instance"), dict) else {}
    raw_dir = str(inst.get("data_dir") or DEFAULT_INSTANCE_DIR)
    data_dir = resolve_path(raw_dir, base_dir)
    safe_dir = validate_reset_dir(data_dir, config, base_dir=base_dir)
    if safe_dir.exists():
        if not args.yes:
            if not sys.stdin.isatty():
                raise LocalEnvError(
                    f"Pass `--yes` to confirm removing isolated data dir: {safe_dir}"
                )
            answer = (
                input(f"Remove isolated test data directory '{safe_dir}'? [y/N]: ").strip().lower()
            )
            if answer not in {"y", "yes"}:
                print("Cancelled.")
                return 1
        shutil.rmtree(safe_dir)
        print(f"Removed isolated data directory: {safe_dir}")
    else:
        print(f"Isolated data directory does not exist yet: {safe_dir}")

    if args.no_sync and not args.serve and not args.verify:
        return 0

    up_args = argparse.Namespace(
        config=args.config,
        host=args.host,
        port=args.port,
        once=not args.serve,
        no_sync=args.no_sync,
        verify=args.verify,
        live=args.live,
        scan_timeout=args.scan_timeout,
    )
    return cmd_up(up_args)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_init = sub.add_parser("init", help="Create private 0600 TOML config from template.")
    p_init.add_argument("--config", default=str(DEFAULT_CONFIG))
    p_init.add_argument("--force", action="store_true")

    p_apply = sub.add_parser("apply", help="Idempotently apply config to a running server.")
    p_apply.add_argument("--config", default=str(DEFAULT_CONFIG))
    p_apply.add_argument("--server", default=None)
    p_apply.add_argument("--username", default=None)
    p_apply.add_argument("--password", default=None)
    p_apply.add_argument("--allow-remote", action="store_true")
    p_apply.add_argument("--verify", action="store_true")
    p_apply.add_argument("--live", action="store_true")
    p_apply.add_argument("--scan-timeout", type=float, default=1800.0)

    p_verify = sub.add_parser("verify", help="Verify running server against TOML config.")
    p_verify.add_argument("--config", default=str(DEFAULT_CONFIG))
    p_verify.add_argument("--server", default=None)
    p_verify.add_argument("--username", default=None)
    p_verify.add_argument("--password", default=None)
    p_verify.add_argument("--allow-remote", action="store_true")
    p_verify.add_argument("--live", action="store_true")

    p_up = sub.add_parser("up", help="Run an isolated local instance and sync config/media.")
    p_up.add_argument("--config", default=str(DEFAULT_CONFIG))
    p_up.add_argument("--host", default=None)
    p_up.add_argument("--port", type=int, default=None)
    p_up.add_argument("--once", action="store_true")
    p_up.add_argument("--no-sync", action="store_true")
    p_up.add_argument("--verify", action="store_true")
    p_up.add_argument("--live", action="store_true")
    p_up.add_argument("--scan-timeout", type=float, default=1800.0)

    p_reset = sub.add_parser(
        "reset", help="Reset isolated instance data_dir and optionally re-sync."
    )
    p_reset.add_argument("--config", default=str(DEFAULT_CONFIG))
    p_reset.add_argument("--host", default=None)
    p_reset.add_argument("--port", type=int, default=None)
    p_reset.add_argument("--yes", action="store_true")
    p_reset.add_argument("--serve", action="store_true")
    p_reset.add_argument("--no-sync", action="store_true")
    p_reset.add_argument("--verify", action="store_true")
    p_reset.add_argument("--live", action="store_true")
    p_reset.add_argument("--scan-timeout", type=float, default=1800.0)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    handlers = {
        "init": cmd_init,
        "apply": cmd_apply,
        "verify": cmd_verify,
        "up": cmd_up,
        "reset": cmd_reset,
    }
    try:
        return handlers[args.command](args)
    except (LocalEnvError, OSError, subprocess.CalledProcessError) as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

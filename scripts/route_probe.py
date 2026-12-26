#!/usr/bin/env python3
"""Probe every route in target_routes.json against a running WildString server.

Stdlib only. Reports any route returning 405 or a routing-level 404
("404 page not found" / detail="route_not_found" / detail="Not Found").
"""

from __future__ import annotations

import argparse
import http.cookiejar
import json
import re
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid

PLACEHOLDER_RE = re.compile(r"\{([^}]+)\}")

INT_PARAMS = {
    "page",
    "chapter_index",
    "chapter",
    "spine_index",
    "file_index",
    "file",
    "index",
}

DEFAULT_HEADERS = {
    "Accept": "application/json",
    "X-Wildstring-Client": "web",
}


class Client:
    def __init__(self, base_url: str, insecure: bool = False) -> None:
        self.base_url = base_url.rstrip("/")
        self.jar = http.cookiejar.CookieJar()
        handlers: list[urllib.request.BaseHandler] = [urllib.request.HTTPCookieProcessor(self.jar)]
        if insecure:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            handlers.append(urllib.request.HTTPSHandler(context=ctx))
        self.opener = urllib.request.build_opener(*handlers)
        self.csrf: str | None = None

    def request(
        self,
        method: str,
        path: str,
        body: object | None = None,
        timeout: float = 10.0,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, str, str]:
        url = self.base_url + path
        req_headers = dict(DEFAULT_HEADERS)
        if self.csrf:
            req_headers["X-CSRF-Token"] = self.csrf
        if headers:
            req_headers.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            req_headers["Content-Type"] = "application/json"
        elif method in ("POST", "PUT", "PATCH"):
            data = b"{}"
            req_headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
        try:
            with self.opener.open(req, timeout=timeout) as resp:
                ctype = resp.headers.get("Content-Type", "")
                if "text/event-stream" in ctype.lower():
                    return resp.status, ctype, ""
                raw = resp.read(8192).decode("utf-8", errors="replace")
                return resp.status, ctype, raw
        except urllib.error.HTTPError as err:
            raw = ""
            try:
                raw = err.read(8192).decode("utf-8", errors="replace")
            except OSError:
                raw = ""
            return (
                err.code,
                err.headers.get("Content-Type", "") if err.headers else "",
                raw,
            )
        except (urllib.error.URLError, OSError, TimeoutError) as err:
            return 0, "", str(err)

    def login(self, username: str, password: str) -> None:
        status, _, raw = self.request("GET", "/api/v1/auth/status")
        if status == 200:
            try:
                info = json.loads(raw)
            except ValueError:
                info = {}
            if info.get("setup_required") or info.get("initialized") is False:
                self.request(
                    "POST",
                    "/api/v1/auth/setup",
                    {
                        "username": username,
                        "password": password,
                        "display_name": username,
                    },
                )
        status, _, raw = self.request(
            "POST",
            "/api/v1/auth/login",
            {"username": username, "password": password},
        )
        if status not in (200, 204):
            raise RuntimeError(f"Login failed: HTTP {status} {raw[:300]}")
        for cookie in self.jar:
            if "csrf" in cookie.name.lower():
                self.csrf = cookie.value
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, dict) and parsed.get("csrf_token"):
                self.csrf = str(parsed["csrf_token"])
        except ValueError:
            # Binary and empty responses do not carry a new JSON CSRF token.
            return


def discover_ids(client: Client) -> dict[str, str]:
    ids: dict[str, str] = {
        "sha256": "0" * 64,
        "publisher": "probe-publisher",
        "key": "probe-key",
        "provider": "musicbrainz",
        "identity": "probe-identity",
    }

    def first_id(path: str, *keys: str) -> str | None:
        status, _, raw = client.request("GET", path)
        if status != 200:
            return None
        try:
            data = json.loads(raw)
        except ValueError:
            return None
        items = data
        if isinstance(data, dict):
            for k in (
                "items",
                "libraries",
                "books",
                "playlists",
                "podcasts",
                "workers",
                "devices",
                "connections",
            ):
                if isinstance(data.get(k), list):
                    items = data[k]
                    break
        if isinstance(items, list) and items:
            first = items[0]
            if isinstance(first, dict):
                for key in keys:
                    if first.get(key):
                        return str(first[key])
        return None

    for param, path in (
        ("library_id", "/api/v1/libraries"),
        ("track_id", "/api/v1/tracks?limit=1"),
        ("album_id", "/api/v1/albums?limit=1"),
        ("artist_id", "/api/v1/artists?limit=1"),
        ("playlist_id", "/api/v1/playlists"),
        ("book_library_id", "/api/v1/book-libraries"),
        ("book_id", "/api/v1/books?limit=1"),
        ("podcast_id", "/api/v1/podcasts"),
        ("connection_id", "/api/v1/agent/connections"),
    ):
        found = first_id(path, "id", param)
        if found:
            ids[param] = found
    return ids


def substitute_path(template: str, ids: dict[str, str]) -> str:
    def repl(match: re.Match[str]) -> str:
        name = match.group(1)
        if name in ids:
            return urllib.parse.quote(ids[name], safe="")
        if name in INT_PARAMS:
            return "0"
        if name == "sha256":
            return "0" * 64
        if name == "file_path" or name == "path":
            return "probe"
        return f"probe-{uuid.uuid4().hex[:12]}"

    path = PLACEHOLDER_RE.sub(repl, template)
    if path.endswith("/books/notes/search"):
        path += "?q=probe"
    elif path.endswith("/compute/workers"):
        path += "?track_id=" + urllib.parse.quote(ids.get("track_id", "probe-track"), safe="")
    elif path.endswith("/compute/batches"):
        path += "?podcast_id=" + urllib.parse.quote(ids.get("podcast_id", "probe-podcast"), safe="")
    elif path.endswith("/ebook/pdf/" + ids.get("sha256", "0" * 64) + "/search"):
        path += "?q=probe"
    elif path.endswith("/detail.png"):
        path += "?edge=512&left=0&top=0&right=1&bottom=1"
    return path


def is_missing_route(status: int, content_type: str, body: str) -> tuple[bool, str]:
    if status == 405:
        return True, "405_method_not_allowed"
    if status == 404:
        stripped = body.strip()
        if stripped == "404 page not found":
            return True, "404_page_not_found"
        try:
            data = json.loads(body)
        except ValueError:
            if "text/plain" in content_type.lower() and "not found" in stripped.lower():
                return True, f"404_plain:{stripped[:60]}"
            return False, ""
        if isinstance(data, dict):
            detail = data.get("detail")
            if detail in ("route_not_found", "Not Found"):
                return True, f"404_{detail}"
    return False, ""


def main() -> int:
    parser = argparse.ArgumentParser(description="Probe all target routes for 404/405.")
    parser.add_argument(
        "--base-url", required=True, help="Server base URL, e.g. http://127.0.0.1:8080"
    )
    parser.add_argument("--password", required=True, help="Admin password")
    parser.add_argument("--username", default="admin", help="Admin username (default: admin)")
    parser.add_argument("--routes", required=True, help="Path to target_routes.json")
    parser.add_argument("--insecure", action="store_true", help="Skip TLS verification")
    parser.add_argument("--json-out", help="Write full probe report JSON to this path")
    args = parser.parse_args()

    with open(args.routes, encoding="utf-8") as fh:
        routes = json.load(fh)

    client = Client(args.base_url, insecure=args.insecure)
    client.login(args.username, args.password)
    ids = discover_ids(client)

    missing: list[dict[str, object]] = []
    errors: list[dict[str, object]] = []
    results: list[dict[str, object]] = []

    # Probe logout/session-clearing routes last so the session stays valid for all other routes.
    def sort_key(entry: dict[str, object]) -> tuple[int, str, str]:
        p = str(entry["path"])
        tail = 1 if ("/auth/logout" in p or "/auth/password" in p or "/auth/sessions" in p) else 0
        return (tail, p, str(entry["method"]))

    for entry in sorted(routes, key=sort_key):
        method = str(entry["method"]).upper()
        template = str(entry["path"])
        path = substitute_path(template, ids)
        if method == "WS":
            status, ctype, body = client.request(
                "GET",
                path,
                headers={
                    "Connection": "Upgrade",
                    "Upgrade": "websocket",
                    "Sec-WebSocket-Version": "13",
                    "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ==",
                },
            )
        else:
            status, ctype, body = client.request(method, path)
        is_miss, reason = is_missing_route(status, ctype, body)
        row = {
            "method": method,
            "path": template,
            "probed": path,
            "status": status,
            "missing": is_miss,
            "reason": reason,
        }
        results.append(row)
        if is_miss:
            missing.append(row)
        elif status == 0:
            errors.append(row | {"body": body[:200]})

    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            json.dump(
                {
                    "total": len(routes),
                    "missing_count": len(missing),
                    "error_count": len(errors),
                    "missing": missing,
                    "errors": errors,
                    "results": results,
                },
                fh,
                indent=2,
            )

    print(f"Probed {len(routes)} routes: missing={len(missing)}, network_errors={len(errors)}")
    for item in missing:
        print(
            f"  MISSING [{item['reason']}] {item['method']} {item['path']} (status={item['status']})"
        )
    for item in errors:
        print(f"  ERROR {item['method']} {item['path']}: {item['body']}")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())

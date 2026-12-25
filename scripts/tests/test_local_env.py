"""Offline tests for scripts/local_env.py using isolated local storage and loopback stubs."""

from __future__ import annotations

import io
import json
import os
import socket
import subprocess
import sys
import threading
import tomllib
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from zipfile import ZipFile

import pytest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import local_env  # noqa: E402

MANIFEST = {
    "id": "fixture-source",
    "name": "测试插件来源",
    "version": "1.0.0",
    "api_version": 3,
    "runtime": "wasm",
    "entrypoint": "plugin.wasm",
    "capabilities": ["metadata", "lyrics"],
    "license": "GPL-3.0-only",
    "upstream": "https://example.com/fixture",
    "request_pacing": True,
    "settings": [],
}
GUEST = """
package main
import "os"

//go:wasmexport ws_alloc
func alloc(size uint32) uint32 { return 0 }

func main() {
    os.Stdout.WriteString(`{"value":[{"id":"fixture-song","title":"测试样本","artists":["测试艺人"]}]}`)
}
"""


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _write_plugin_zip(path: Path, *, manifest=MANIFEST, wasm: bytes = b"") -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(path, "w") as archive:
        archive.writestr("manifest.json", json.dumps(manifest))
        archive.writestr("plugin.wasm", wasm)
    return path


def _write_tagged_mp3(dest: Path, *, title: str, artist: str, album: str) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            "ffmpeg",
            "-loglevel",
            "error",
            "-i",
            ROOT / "tests/fixtures/audio/playback.mp3",
            "-codec",
            "copy",
            "-metadata",
            f"title={title}",
            "-metadata",
            f"artist={artist}",
            "-metadata",
            f"album={album}",
            dest,
        ],
        check=True,
    )


def _write_minimal_epub(path: Path, *, title: str = "测试电子书", author: str = "测试作者") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    buf = io.BytesIO()
    with ZipFile(buf, "w") as archive:
        archive.writestr("mimetype", "application/epub+zip")
        archive.writestr(
            "META-INF/container.xml",
            '<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>',
        )
        archive.writestr(
            "OEBPS/ch1.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml"><body>'
            "<h1>第一章</h1><p>这是一段用于本地配置导入冒烟测试的电子书正文。</p>"
            "</body></html>",
        )
        archive.writestr(
            "OEBPS/nav.xhtml",
            '<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">'
            '<body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">第一章</a></li></ol></nav></body>'
            "</html>",
        )
        archive.writestr(
            "OEBPS/book.opf",
            f"<package><metadata><title>{title}</title><creator>{author}</creator></metadata>"
            '<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>'
            '<item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>'
            '<spine><itemref idref="c1"/></spine></package>',
        )
    path.write_bytes(buf.getvalue())


@contextmanager
def _fake_gemini_server():
    calls: list[str] = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            return

        def do_POST(self):  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            calls.append(self.path)
            contents = body.get("contents") or []
            last_parts = contents[-1].get("parts") or [] if contents else []
            has_tool_response = any(
                isinstance(part, dict) and "functionResponse" in part for part in last_parts
            )
            if has_tool_response:
                parts = [{"text": "Returned wildstring-probe."}]
            elif (
                body.get("tools")
                and ((body.get("toolConfig") or {}).get("functionCallingConfig") or {}).get("mode")
                != "NONE"
            ):
                parts = [
                    {
                        "functionCall": {
                            "name": "probe_connection",
                            "args": {"marker": "wildstring-probe"},
                        },
                        "thoughtSignature": "sig-local-env-1",
                    }
                ]
            else:
                parts = [{"text": "OK"}]
            raw = json.dumps(
                {
                    "candidates": [
                        {"content": {"role": "model", "parts": parts}, "finishReason": "STOP"}
                    ],
                    "usageMetadata": {"totalTokenCount": 8},
                }
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}/v1beta", calls
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def test_example_toml_parses_and_init_preserves_existing(tmp_path):
    raw = tomllib.loads(local_env.DEFAULT_EXAMPLE.read_text(encoding="utf-8"))
    assert raw["instance"]["port"] == 18785
    assert raw["target"]["allow_remote"] is False

    cfg_path = tmp_path / "custom.toml"
    assert local_env.main(["init", "--config", str(cfg_path)]) == 0
    assert cfg_path.is_file()
    if os.name == "posix":
        assert (cfg_path.stat().st_mode & 0o777) == 0o600

    cfg_path.write_text('custom = "keep"\n', encoding="utf-8")
    assert local_env.main(["init", "--config", str(cfg_path)]) == 0
    assert 'custom = "keep"' in cfg_path.read_text(encoding="utf-8")


def test_env_interpolation_and_missing_var(monkeypatch):
    monkeypatch.setenv("WILDSTRING_TEST_TOKEN", "secret-val-123")
    monkeypatch.delenv("WILDSTRING_MISSING_VAR", raising=False)
    monkeypatch.delenv("WILDSTRING_EMPTY_VAR", raising=False)

    expanded = local_env.interpolate_env(
        {
            "key": "${WILDSTRING_TEST_TOKEN}",
            "fallback": "${WILDSTRING_MISSING_VAR:-fallback-ok}",
            "items": ["${WILDSTRING_EMPTY_VAR:-}"],
        }
    )
    assert expanded == {"key": "secret-val-123", "fallback": "fallback-ok", "items": [""]}

    with pytest.raises(local_env.LocalEnvError, match="WILDSTRING_MISSING_VAR"):
        local_env.interpolate_env({"key": "${WILDSTRING_MISSING_VAR}"})


def test_validate_target_server_allows_loopback_lan_and_tailscale(monkeypatch):
    assert local_env.validate_target_server("http://127.0.0.1:18780/") == "http://127.0.0.1:18780"
    assert local_env.validate_target_server("http://localhost:18780") == "http://localhost:18780"
    assert (
        local_env.validate_target_server("http://192.168.10.20:18780")
        == "http://192.168.10.20:18780"
    )
    assert (
        local_env.validate_target_server("http://100.101.102.103:18780")
        == "http://100.101.102.103:18780"
    )
    assert (
        local_env.validate_target_server("http://[fd7a:115c:a1e0::1]:18780")
        == "http://[fd7a:115c:a1e0::1]:18780"
    )

    monkeypatch.setattr(
        local_env.socket,
        "getaddrinfo",
        lambda host, port, type=0: [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("100.88.1.5", 0))],
    )
    assert (
        local_env.validate_target_server("https://music-box.tailnet.ts.net")
        == "https://music-box.tailnet.ts.net"
    )

    monkeypatch.setattr(
        local_env.socket,
        "getaddrinfo",
        lambda host, port, type=0: [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("8.8.8.8", 0))],
    )
    with pytest.raises(local_env.LocalEnvError, match="--allow-remote"):
        local_env.validate_target_server("https://public.example.com")

    assert (
        local_env.validate_target_server("https://public.example.com", allow_remote=True)
        == "https://public.example.com"
    )


def test_validate_reset_dir_protects_sources_and_repo_roots(tmp_path):
    source_dir = tmp_path / "media-source"
    source_dir.mkdir()
    cfg = {"music_libraries": [{"name": "music", "source_roots": [str(source_dir)]}]}

    for protected in (
        ROOT,
        ROOT / "runtime",
        Path.home().resolve(),
        source_dir,
        source_dir / "sub",
    ):
        with pytest.raises(local_env.LocalEnvError):
            local_env.validate_reset_dir(protected, cfg, base_dir=tmp_path)

    safe_target = tmp_path / "isolated-runtime"
    assert (
        local_env.validate_reset_dir(safe_target, cfg, base_dir=tmp_path) == safe_target.resolve()
    )


@pytest.mark.parametrize(
    ("entry", "missing"),
    [
        ({"id": "fixture-source"}, "wildstring-fixture-source-*.zip"),
        ({"path": "imports/custom.zip"}, "custom.zip"),
    ],
)
def test_missing_source_plugin_identifies_expected_zip(tmp_path, entry, missing):
    with pytest.raises(local_env.LocalEnvError, match="API v3 ZIP") as failure:
        local_env._locate_plugin_zip(entry, tmp_path / "empty-plugins", tmp_path, 3)
    assert missing in str(failure.value)


def test_source_plugin_selection_compares_manifest_api_and_semver(tmp_path):
    incompatible = _write_plugin_zip(
        tmp_path / "wildstring-fixture-source-latest.zip",
        manifest=MANIFEST | {"api_version": 2, "version": "99.0.0"},
    )
    for version in ["1.9.0", "1.10.0-rc.1", "1.10.0", "1.10.0-rc.10"]:
        _write_plugin_zip(
            tmp_path / f"wildstring-fixture-source-api3-{version}.zip",
            manifest=MANIFEST | {"version": version},
        )
    path, _, _ = local_env._locate_plugin_zip({"id": "fixture-source"}, tmp_path, tmp_path, 3)
    assert path.name == "wildstring-fixture-source-api3-1.10.0.zip"
    with pytest.raises(local_env.LocalEnvError, match="API v3 ZIP"):
        local_env._locate_plugin_zip({"path": incompatible.name}, tmp_path, tmp_path, 3)


@pytest.mark.parametrize("old_version", ["1.0.0", "2.0.2"])
def test_plugin_migration_replaces_disabled_previous_api_even_without_version_bump(
    tmp_path, old_version
):
    archive = _write_plugin_zip(tmp_path / "wildstring-fixture-source-api3-1.0.0.zip")
    current = {"id": MANIFEST["id"], "api_version": 2, "plugin_version": old_version, "version": 4}
    calls = []

    class Client:
        def get(self, _):
            return {"api_version": 3, "items": [current]}

        def post(self, path, *, raw_body, **kwargs):
            assert path.endswith("/import?expected_version=4&expected_id=fixture-source")
            assert raw_body == archive.read_bytes()
            calls.append("import")
            current.update(api_version=3, version=5, plugin_version="1.0.0")
            return current

        def put(self, path, *, json_body):
            assert json_body["version"] == 5 and json_body["enabled"]
            calls.append("configure")
            return current

    config = {"source_plugins": {"items": [MANIFEST["id"]], "plugins_dir": "."}}
    for _ in range(2):
        local_env._sync_source_plugins(Client(), config, base_dir=tmp_path)
    assert calls == ["import", "configure", "configure"]


def test_extract_detail_handles_json_and_plain_text():
    assert local_env._extract_detail('{"detail": "boom"}') == "boom"
    assert local_env._extract_detail('{"other": 1}') == '{"other": 1}'
    assert local_env._extract_detail("  plain error \n") == "plain error"


def test_end_to_end_isolated_up_apply_verify_and_reset(tmp_path, monkeypatch):
    music_default_src = tmp_path / "sources/music-default"
    music_extra_src = tmp_path / "sources/music-extra"
    books_src = tmp_path / "sources/books"
    _write_tagged_mp3(
        music_default_src / "default-track.mp3",
        title="默认测试曲",
        artist="撒野测试",
        album="默认测试专辑",
    )
    _write_tagged_mp3(
        music_extra_src / "extra-track.mp3",
        title="独立测试曲",
        artist="撒野测试",
        album="独立测试专辑",
    )
    _write_minimal_epub(books_src / "portable-test/portable.epub")

    plugins_dir = tmp_path / "plugins"
    guest = tmp_path / "guest.go"
    guest.write_text(GUEST, encoding="utf-8")
    wasm = tmp_path / "guest.wasm"
    subprocess.run(
        ["go", "build", "-ldflags=-s -w", "-o", wasm, guest],
        env={**os.environ, "GOOS": "wasip1", "GOARCH": "wasm", "CGO_ENABLED": "0"},
        check=True,
    )
    _write_plugin_zip(
        plugins_dir / "wildstring-fixture-source-api3-1.0.0.zip", wasm=wasm.read_bytes()
    )

    data_dir = tmp_path / "isolated-data"
    port = _free_port()
    config_path = tmp_path / "local-env.toml"

    with _fake_gemini_server() as (gemini_url, gemini_calls):
        monkeypatch.setenv("TEST_ADMIN_PW", "local-env-admin-1234")
        monkeypatch.setenv("TEST_GEMINI_KEY", "test-gemini-key-secret")
        monkeypatch.setenv("TEST_TAVILY_KEY", "test-tavily-key-secret")
        monkeypatch.setenv("TEST_LISTENER_PW", "local-env-listener-1234")

        config_path.write_text(
            f"""
[target]
server = "http://127.0.0.1:{port}"
username = "admin"
password = "${{TEST_ADMIN_PW}}"

[instance]
data_dir = {json.dumps(str(data_dir))}
host = "127.0.0.1"
port = {port}
admin_password = "${{TEST_ADMIN_PW}}"
serve_web = false

[server]
name = "可配置测试服务"
connection_policy = "mixed"

[network]
proxy = "direct"

[ai_endpoint_policy]
allow_private = true
allowed_hosts = ["127.0.0.1"]

[[music_libraries]]
name = "真实默认音乐库"
source_roots = [{json.dumps(str(music_default_src))}]
storage_mode = "hardlink"

[[music_libraries]]
name = "真实独立音乐库"
source_roots = [{json.dumps(str(music_extra_src))}]
storage_mode = "copy"
default_access = false

[[book_libraries]]
name = "真实测试书库"
source_roots = [{json.dumps(str(books_src))}]
storage_mode = "copy"
default_access = "restricted"

[book_metadata]
itunes = true
openlibrary = false
google_books = false

[metadata_providers]
enabled = false
musicbrainz = true
lastfm = false
caa = true
acoustid = false

[[ai_connections]]
name = "Loopback Gemini"
scope = "personal"
protocol = "gemini"
provider = "gemini"
base_url = {json.dumps(gemini_url)}
model = "gemini-2.5-flash"
api_key = "${{TEST_GEMINI_KEY}}"
reasoning_effort = "auto"
native_search = true

[search]
provider = "tavily"
enabled = true
daily_budget = 50
api_key = "${{TEST_TAVILY_KEY}}"

[source_plugins]
plugins_dir = {json.dumps(str(plugins_dir))}
items = ["fixture-source"]

[[users]]
username = "listener1"
password = "${{TEST_LISTENER_PW}}"
profile = "listener"
music_libraries = ["真实默认音乐库"]
book_libraries = ["真实测试书库"]
""",
            encoding="utf-8",
        )
        os.chmod(config_path, 0o600)

        # 1. Start isolated server once + sync + offline verify (zero AI calls expected)
        assert local_env.main(["up", "--config", str(config_path), "--once", "--verify"]) == 0
        assert gemini_calls == []

        # 2. Keep server running, apply idempotently a second time, verify offline & live
        loaded_cfg, base_dir = local_env.load_config(config_path)
        with local_env.run_isolated_server(loaded_cfg, base_dir=base_dir) as (
            _,
            client,
            admin_pw,
            _,
        ):
            assert local_env.main(["verify", "--config", str(config_path)]) == 0
            assert local_env.main(["apply", "--config", str(config_path), "--verify"]) == 0
            client.login("admin", admin_pw)
            summary = local_env.sync_environment(client, loaded_cfg, base_dir=base_dir)
            assert len(summary.music_libraries) == 2
            assert len(summary.book_libraries) == 1
            assert len(summary.ai_connections) == 1
            assert summary.source_plugins == ["fixture-source"]
            assert "listener1" in summary.users
            assert gemini_calls == []

            # No duplicate libraries/connections/users after idempotent re-apply
            libs = client.get("/api/v1/libraries?include_disabled=true")
            assert len(libs) == 2
            assert len(client.get("/api/v1/book-libraries")["items"]) == 1
            assert len(client.get("/api/v1/agent/connections?limit=100")["items"]) == 1
            assert {u["username"] for u in client.get("/api/v1/manage/users")["items"]} == {
                "admin",
                "listener1",
            }

            # Verify grants enforced on listener1
            listener = local_env.ApiClient(client.server)
            listener.login("listener1", "local-env-listener-1234")
            assert [item["name"] for item in listener.get("/api/v1/libraries")] == [
                "真实默认音乐库"
            ]
            assert [item["name"] for item in listener.get("/api/v1/book-libraries")["items"]] == [
                "真实测试书库"
            ]

            offline_checks = local_env.verify_environment(
                client, loaded_cfg, base_dir=base_dir, live=False
            )
            assert all(check.passed for check in offline_checks), offline_checks
            assert gemini_calls == []

            live_subset = {
                "ai_connections": loaded_cfg["ai_connections"],
                "source_plugins": loaded_cfg["source_plugins"],
            }
            live_checks = local_env.verify_environment(
                client, live_subset, base_dir=base_dir, live=True
            )
            assert all(check.passed for check in live_checks), live_checks
            assert any(
                c.name == "ai:Loopback Gemini" and "text=True" in c.detail for c in live_checks
            )
            assert any(
                c.name == "plugin:fixture-source" and "search_count=1" in c.detail
                for c in live_checks
            )
            assert len(gemini_calls) >= 1

        # 3. Reset cleans isolated data_dir while preserving all read-only sources
        assert local_env.main(["reset", "--config", str(config_path), "--yes", "--no-sync"]) == 0
        assert not data_dir.exists()
        assert (music_default_src / "default-track.mp3").is_file()
        assert (music_extra_src / "extra-track.mp3").is_file()
        assert (books_src / "portable-test/portable.epub").is_file()


def test_music_default_flag_and_alias_are_rejected(tmp_path):
    with pytest.raises(local_env.LocalEnvError, match="no longer supported"):
        local_env._sync_music_libraries(
            type("Client", (), {"get": lambda self, _: []})(),
            {
                "music_libraries": [
                    {"name": "Music", "default": True, "source_roots": [str(tmp_path)]}
                ]
            },
            base_dir=tmp_path,
            scan_timeout=1.0,
        )

    with pytest.raises(local_env.LocalEnvError, match="Unknown music library"):
        local_env._resolve_library_ids("music", ["default"], {"Music": "lib-1"})


@pytest.mark.parametrize("kind", ["music", "book"])
def test_resolve_library_grants(kind):
    resolve = local_env._resolve_library_ids
    libraries = {"A": "1", "B": "2"}
    assert resolve(kind, None, libraries) is None
    assert resolve(kind, [], libraries) == []
    assert resolve(kind, [" B ", "A", "B"], libraries) == ["2", "1"]
    with pytest.raises(local_env.LocalEnvError, match=f"Unknown {kind} library"):
        resolve(kind, ["missing"], libraries)

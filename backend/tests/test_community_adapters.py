"""Built-in adapter summaries and batched detail requests use synthetic responses."""

import ast
import importlib.util
import json
import subprocess
import sys
import time
from pathlib import Path

import pytest

from wildstring.plugin_archives import inspect_package
from wildstring.source_plugins import InstalledPlugin

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location(
    "community_adapters", ROOT / "plugins/community_adapters.py"
)
adapters = importlib.util.module_from_spec(spec)
spec.loader.exec_module(adapters)

qq_spec = importlib.util.spec_from_file_location(
    "qqmusic_client", ROOT / "plugins/qqmusic_client.py"
)
qqmusic_client = importlib.util.module_from_spec(qq_spec)
sys.modules["qqmusic_client"] = qqmusic_client
qq_spec.loader.exec_module(qqmusic_client)


def test_qq_gather_combines_song_requests_and_propagates_failure(tmp_path):
    class Context:
        directory = tmp_path
        requests = []

        def http(self, url, **kwargs):
            self.requests.append(kwargs["payload"])
            raise adapters.PluginError("source_plugin_rate_limited", upstream_429=True)

    context = Context()
    with pytest.raises(adapters.PluginError) as error:
        adapters.QQPlugin().call(context, "song", ["first", "second"])
    assert error.value.upstream_429
    assert len(context.requests) == 1
    assert [context.requests[0][key]["param"]["song_mid"] for key in ("req_0", "req_1")] == [
        "first",
        "second",
    ]


def test_qq_metadata_batches_and_deduplicates_albums(monkeypatch):
    plugin = adapters.QQPlugin()
    calls = []
    candidates = [
        {"id": identity, "source_url": "https://example.com/song"} for identity in ("a", "b", "c")
    ]

    def call(context, operation, value):
        calls.append((operation, value))
        if operation == "song":
            return [
                {
                    "track": {
                        "mid": "a",
                        "title": "A",
                        "singer": [{"name": "Artist"}],
                        "interval": 10,
                        "album": {"mid": "release"},
                    }
                },
                None,
                {
                    "track": {
                        "mid": "c",
                        "title": "C",
                        "singer": [{"name": "Artist"}],
                        "interval": 12,
                        "album": {"mid": "release"},
                    }
                },
            ]
        return [{"album": {"name": "Album", "time_public": "2020-01-01"}}]

    monkeypatch.setattr(plugin, "call", call)
    shallow = plugin.metadata(None, {"candidates": candidates, "include_release": False})
    assert [item["id"] for item in shallow] == ["a", "c"]
    assert calls == [("song", ["a", "b", "c"])]
    calls.clear()
    full = plugin.metadata(None, {"candidates": candidates, "include_release": True})
    assert calls == [("song", ["a", "b", "c"]), ("album", ["release"])]
    assert all(item["fields"]["release_date"] == "2020-01-01" for item in full)


def test_netease_summary_and_batched_metadata(monkeypatch):
    calls = []
    songs = [
        {
            "id": 2,
            "name": "<b>Second</b>",
            "ar": [{"name": "Artist"}],
            "dt": 2000,
            "al": {"id": 7, "name": "Album"},
        },
        {
            "id": 1,
            "name": "First",
            "ar": [{"name": "Artist"}],
            "dt": 1000,
            "al": {"id": 7, "name": "Album"},
        },
    ]

    def bridge(context, path, params):
        calls.append((path, params))
        if path == "/cloudsearch":
            return {"result": {"songs": songs}}
        if path == "/song/detail":
            return {"songs": songs}
        return {
            "album": {
                "name": "Album",
                "publishTime": 1577836800000,
                "picUrl": "https://p.music.126.net/a",
            }
        }

    monkeypatch.setattr(adapters, "bridge", bridge)
    plugin = adapters.NeteasePlugin()
    candidates = plugin.search(None, "query")
    assert candidates[0]["title"] == "Second" and candidates[0]["duration_ms"] == 2000
    calls.clear()
    result = plugin.metadata(
        None, {"candidates": candidates + [{"id": "missing"}], "include_release": False}
    )
    assert [item["id"] for item in result] == ["2", "1"]
    assert calls == [("/song/detail", {"ids": "2,1,missing"})]
    calls.clear()
    result = plugin.metadata(None, {"candidates": candidates, "include_release": True})
    assert [path for path, _ in calls] == ["/song/detail", "/album"]
    assert result[0]["fields"]["release_date"] == "2020-01-01"


def test_kugou_batch_aligns_reordered_results_and_lyrics_hash(monkeypatch):
    calls = []

    def bridge(context, path, params):
        calls.append((path, params))
        if path == "/search":
            return {
                "data": {
                    "lists": [
                        {
                            "MixSongID": 1,
                            "SongName": "First",
                            "SingerName": "Artist",
                            "Duration": 5,
                            "FileHash": "hash1",
                        },
                        {
                            "MixSongID": 2,
                            "SongName": "Second",
                            "SingerName": "Artist",
                            "Duration": 6,
                            "FileHash": "hash2",
                        },
                    ]
                }
            }
        if path == "/krm/audio":
            return {
                "data": [
                    {
                        "entity_id": 2,
                        "base": {"audio_name": "Second detail"},
                        "album_info": {
                            "album_name": "Album",
                            "sizable_cover": "https://img.kugou.com/{size}/cover",
                        },
                    },
                    {
                        "entity_id": 1,
                        "base": {"audio_name": "First detail"},
                        "album_info": {"album_name": "Album"},
                    },
                ]
            }
        if path == "/search/lyric":
            return {"candidates": [{"id": 99, "accesskey": "key"}]}
        return {"decodeContent": "words"}

    monkeypatch.setattr(adapters, "bridge", bridge)
    plugin = adapters.KuGouPlugin()
    candidates = plugin.search(None, "query")
    calls.clear()
    result = plugin.metadata(None, {"candidates": candidates, "include_release": True})
    assert [item["id"] for item in result] == ["2", "1"]
    assert result[0]["cover_url"] == "https://img.kugou.com/500/cover"
    assert calls[0][1]["album_audio_id"] == "1,2"
    plugin.lyrics(None, result[0])
    assert calls[1][1]["hash"] == "hash2"


def test_netease_album_failure_keeps_other_details(monkeypatch):
    def bridge(context, path, params):
        if path == "/song/detail":
            return {
                "songs": [
                    {"id": 1, "name": "One", "al": {"id": 10}},
                    {"id": 2, "name": "Two", "al": {"id": 20}},
                ]
            }
        if params["id"] == 10:
            raise adapters.PluginError("source_plugin_unavailable")
        return {"album": {"name": "Release"}}

    monkeypatch.setattr(adapters, "bridge", bridge)
    candidates = [{"id": "1"}, {"id": "2"}]
    details = adapters.NeteasePlugin().metadata(
        None, {"candidates": candidates, "include_release": True}
    )
    assert [item["id"] for item in details] == ["2"]


def test_bridge_preserves_structured_rate_error(monkeypatch, tmp_path):
    from types import SimpleNamespace

    context = SimpleNamespace(
        directory=tmp_path,
        data={"config": {}, "proxy_mode": "environment", "secrets": {}},
    )
    monkeypatch.setattr(
        adapters.subprocess,
        "run",
        lambda *args, **kwargs: SimpleNamespace(
            returncode=0,
            stdout=b'{"wildstring_error":"source_plugin_rate_limited","upstream_429":true,"retry_after":12}',
        ),
    )
    with pytest.raises(adapters.PluginError) as error:
        adapters.bridge(context, "/song/detail", {})
    assert error.value.upstream_429 is True
    assert error.value.retry_after == 12


def test_kugou_combined_lyrics_uses_single_bridge_call_and_respects_base_url(monkeypatch):
    from types import SimpleNamespace

    calls = []

    def fake_bridge(_context, path, params):
        calls.append((path, params))
        if path == "/lyric/combined":
            return {"decodeContent": "[00:01]combined", "lyric_id": "88"}
        if path == "/search/lyric":
            return {"candidates": [{"id": 77, "accesskey": "k"}]}
        return {"decodeContent": "[00:01]fallback"}

    monkeypatch.setattr(adapters, "bridge", fake_bridge)
    plugin = adapters.KuGouPlugin()
    candidate = {
        "id": "1",
        "title": "Song",
        "artists": ["Artist"],
        "duration_ms": 180000,
        "token": {"hash": "abc"},
    }

    # With context and empty base_url: uses single /lyric/combined call.
    calls.clear()
    ctx_builtin = SimpleNamespace(data={"config": {}})
    result = plugin.lyrics(ctx_builtin, candidate)
    assert calls == [
        (
            "/lyric/combined",
            {"keywords": "Song Artist", "hash": "abc", "duration": 180000, "man": "yes"},
        )
    ]
    assert result["lyric_id"] == "88"
    assert result["original"] == "[00:01]combined"

    # With custom base_url configured: keeps two-step /search/lyric + /lyric fallback.
    calls.clear()
    ctx_custom = SimpleNamespace(data={"config": {"base_url": "https://api.example.com"}})
    fallback = plugin.lyrics(ctx_custom, candidate)
    assert [path for path, _ in calls] == ["/search/lyric", "/lyric"]
    assert fallback["original"] == "[00:01]fallback"


def test_bridge_classifies_truncated_json_vs_rejected_provider_code(monkeypatch, tmp_path):
    from types import SimpleNamespace

    context = SimpleNamespace(
        directory=tmp_path,
        data={"config": {}, "proxy_mode": "environment", "secrets": {}},
    )
    monkeypatch.setattr(
        adapters.subprocess,
        "run",
        lambda *args, **kwargs: SimpleNamespace(returncode=0, stdout=b'{"code":200,"data":"abc'),
    )
    with pytest.raises(adapters.PluginError) as truncated:
        adapters.bridge(context, "/song/detail", {})
    assert truncated.value.code == "source_plugin_invalid_response"

    monkeypatch.setattr(
        adapters.subprocess,
        "run",
        lambda *args, **kwargs: SimpleNamespace(returncode=0, stdout=b'{"code":401}'),
    )
    with pytest.raises(adapters.PluginError) as rejected:
        adapters.bridge(context, "/song/detail", {})
    assert rejected.value.code == "source_plugin_auth_or_rejected"


def test_qqmusic_crypto_parity_vectors():
    nist_key = bytes.fromhex("2b7e151628aed2a6abf7158809cf4f3c")
    nist_pt = bytes.fromhex("3243f6a8885a308d313198a2e0370734")
    assert (
        qqmusic_client.aes_128_cbc_encrypt(nist_key, nist_pt, bytes(16))[:16].hex()
        == "3925841d02dc09fbdc118597196a0b32"
    )
    assert (
        qqmusic_client.calc_device_oz("0123456789abcdef")
        == "/w1tPVVy2whJu5ENwJZ5zJ/ZXgDcfz+zz2skdwKg2gw="
    )
    assert qqmusic_client.calc_device_oo("V2408A") == "AB3Bkaa2vuN47x/MquvfUw=="
    assert (
        qqmusic_client.aes_128_cbc_encrypt(b"0123456789abcdef", b"hello world 1234567890").hex()
        == "f5f7f98eb6941bd8ecfaa1a3e9ad9e31253fc8f77ae65cbcf2dea0a309844f4c"
    )

    first = qqmusic_client.rsa_pkcs1v15_encrypt(b"0123456789abcdef")
    second = qqmusic_client.rsa_pkcs1v15_encrypt(b"0123456789abcdef")
    assert len(first) == 128 and len(second) == 128 and first != second
    with pytest.raises(ValueError):
        qqmusic_client.rsa_pkcs1v15_encrypt(b"x" * 118)

    qrc_hex = (
        "c90db2e3f6940a43538b45865eb6753863c981f936a71a093b450246d48b65f0"
        "0e18c3f4862a65a8d6fd4bc07938ed7dde3bb5f18761ff4a8c0b1597f6809227"
        "10000edc8dade2d0"
    )
    assert (
        qqmusic_client.qrc_decrypt(qrc_hex)
        == '<Lyric_1 LyricType="1" LyricContent="[1000,2000]测(1000,500)试(1500,1500)"/>'
    )
    assert qqmusic_client.qrc_decrypt("") == ""
    with pytest.raises(ValueError):
        qqmusic_client.qrc_decrypt("not-hex")
    with pytest.raises(ValueError):
        qqmusic_client.qrc_decrypt(b"short")


def test_qqmusic_client_search_metadata_and_lyrics_normalization(tmp_path):
    qrc_hex = (
        "c90db2e3f6940a43538b45865eb6753863c981f936a71a093b450246d48b65f0"
        "0e18c3f4862a65a8d6fd4bc07938ed7dde3bb5f18761ff4a8c0b1597f6809227"
        "10000edc8dade2d0"
    )

    class Context:
        directory = tmp_path

        def __init__(self):
            self.calls = []
            self.lyric_mode = "qrc"
            self.fail_all_songs = False

        def http(self, url, *, payload=None, headers=None, rate_codes=(429,)):
            assert rate_codes == (429, 2001)
            self.calls.append((url, payload, headers))
            if url == qqmusic_client.QIMEI_URL:
                return {"data": json.dumps({"data": {"q16": "q16val", "q36": "q36val"}})}
            req0 = payload["req_0"]
            method = req0["method"]
            if method == "GetSession":
                return {
                    "code": 0,
                    "req_0": {"code": 0, "data": {"session": {"uid": 12345, "sid": "sid-ok"}}},
                }
            if method == "DoSearchForQQMusicMobile":
                return {
                    "code": 0,
                    "req_0": {
                        "code": 0,
                        "data": {
                            "body": {
                                "item_song": [
                                    {
                                        "mid": "s1",
                                        "title": "<b>Song One</b>",
                                        "singer": [{"singerName": "Artist A"}],
                                        "album": {"albumMid": "alb1", "albumName": "Album One"},
                                        "interval": 200,
                                    }
                                ]
                            }
                        },
                    },
                }
            if method == "get_song_detail_yqq":
                if self.fail_all_songs:
                    return {"code": 0, "req_0": {"code": 500}, "req_1": {"code": 500}}
                return {
                    "code": 0,
                    "req_0": {
                        "code": 0,
                        "data": {
                            "track_info": {
                                "mid": "s1",
                                "title": "Song One",
                                "singer": [{"singerName": "Artist A"}],
                                "album": {"albumMid": "alb1", "albumName": "Album One"},
                                "interval": 200,
                                "index_album": 2,
                                "index_cd": 1,
                            }
                        },
                    },
                    "req_1": {"code": 404},
                }
            if method == "GetAlbumDetail":
                return {
                    "code": 0,
                    "req_0": {
                        "code": 0,
                        "data": {
                            "basicInfo": {
                                "albumMid": "alb1",
                                "albumName": "Full Album",
                                "publishDate": "2024-05-06",
                                "genre": "Pop",
                            },
                            "company": {"ID": 1, "name": "Label"},
                            "singer": {"singerList": [{"name": "Artist A"}]},
                        },
                    },
                }
            if method == "GetPlayLyricInfo":
                if self.lyric_mode == "qrc":
                    return {
                        "code": 0,
                        "req_0": {"code": 0, "data": {"lyric": qrc_hex, "trans": "", "roma": ""}},
                    }
                return {
                    "code": 0,
                    "req_0": {
                        "code": 0,
                        "data": {"lyric": "[00:01.00]Plain line", "trans": "", "roma": ""},
                    },
                }
            raise AssertionError(f"unexpected method: {method}")

    ctx = Context()
    plugin = adapters.QQPlugin()
    assert plugin.available() is True

    hits = plugin.search(ctx, "Song One")
    assert hits == [
        {
            "id": "s1",
            "title": "Song One",
            "artists": ["Artist A"],
            "album": "Album One",
            "duration_ms": 200000,
            "release_id": "alb1",
            "source_url": "https://y.qq.com/n/ryqq/songDetail/s1",
        }
    ]
    assert len(ctx.calls) == 3

    details = plugin.metadata(
        ctx, {"candidates": [{"id": "s1"}, {"id": "missing"}], "include_release": True}
    )
    assert len(details) == 1
    assert details[0]["fields"] == {
        "title": "Song One",
        "artists": ["Artist A"],
        "album": "Full Album",
        "release_date": "2024-05-06",
        "genres": ["Pop"],
        "track_number": 2,
        "disc_number": 1,
    }

    qrc_lyrics = plugin.lyrics(ctx, {"id": "s1"})
    assert "测(1000,500)试(1500,1500)" in qrc_lyrics["original"]

    ctx.lyric_mode = "lrc"
    lrc_lyrics = plugin.lyrics(ctx, {"id": "s1"})
    assert lrc_lyrics["original"] == "[00:01.00]Plain line"

    ctx.fail_all_songs = True
    with pytest.raises(adapters.PluginError) as failed:
        plugin.call(ctx, "song", ["a", "b"])
    assert failed.value.code == "source_plugin_invalid_response"


def test_qqmusic_client_caches_and_migrates_device_state(tmp_path):
    class Context:
        def __init__(self, directory):
            self.directory = directory
            self.urls = []

        def http(self, url, *, payload=None, headers=None, rate_codes=(429,)):
            self.urls.append(url)
            if url == qqmusic_client.QIMEI_URL:
                return {"data": json.dumps({"data": {"q16": "q16", "q36": "q36"}})}
            if payload["req_0"]["method"] == "GetSession":
                return {
                    "code": 0,
                    "req_0": {"code": 0, "data": {"session": {"uid": "u1", "sid": "s1"}}},
                }
            return {"code": 0, "req_0": {"code": 0, "data": {"body": {"item_song": []}}}}

    fresh = tmp_path / "fresh"
    first_ctx = Context(fresh)
    qqmusic_client.call(first_ctx, "search", "one")
    assert len(first_ctx.urls) == 3
    assert (fresh / "qqmusic-device.json").is_file()
    assert (fresh / "qqmusic-device.cache.json").is_file()

    second_ctx = Context(fresh)
    qqmusic_client.call(second_ctx, "search", "two")
    assert second_ctx.urls == [qqmusic_client.MUSICU_URL]

    legacy = tmp_path / "legacy"
    legacy.mkdir()
    now_ts = int(time.time())
    (legacy / "qqmusic-device.json").write_text(
        json.dumps(
            {
                "qimei": "legacy-q16",
                "qimei36": "legacy-q36",
                "qimei_save_time": now_ts,
                "session_uid": "legacy-uid",
                "session_sid": "legacy-sid",
                "session_save_time": now_ts,
            }
        ),
        encoding="utf-8",
    )
    legacy_ctx = Context(legacy)
    qqmusic_client.call(legacy_ctx, "search", "three")
    assert legacy_ctx.urls == [qqmusic_client.MUSICU_URL]
    migrated_cache = json.loads((legacy / "qqmusic-device.cache.json").read_text(encoding="utf-8"))
    assert migrated_cache["qimei"]["q36"] == "legacy-q36"
    assert migrated_cache["session"]["uid"] == "legacy-uid"
    cleaned_device = json.loads((legacy / "qqmusic-device.json").read_text(encoding="utf-8"))
    assert "qimei36" not in cleaned_device and "session_sid" not in cleaned_device


def test_qqmusic_client_rejects_disallowed_host(tmp_path):
    class Context:
        directory = tmp_path

        def http(self, *_args, **_kwargs):
            raise AssertionError("http must not be called for disallowed host")

    with pytest.raises(adapters.PluginError) as error:
        qqmusic_client._post_json(Context(), "https://example.com/evil", {}, {})
    assert error.value.code == "source_plugin_endpoint_rejected"


def test_qqmusic_packaged_zip_is_self_contained_in_isolated_python(tmp_path):
    packager_spec = importlib.util.spec_from_file_location(
        "package_source_plugins", ROOT / "scripts/package_source_plugins.py"
    )
    packager = importlib.util.module_from_spec(packager_spec)
    packager_spec.loader.exec_module(packager)

    tree = ast.parse((ROOT / "plugins/community_adapters.py").read_text(encoding="utf-8"))
    out_dir = tmp_path / "dist"
    out_dir.mkdir()
    zip_path = packager.package_plugin(adapters, tree, "QQPlugin", out_dir)
    assert zip_path.name == "wildstring-qqmusic-2.0.2.zip"

    manifest, archive = inspect_package(zip_path.read_bytes())
    with archive:
        assert manifest.requires_modules == []
        extract_dir = tmp_path / "extracted"
        archive.extractall(extract_dir)
    assert InstalledPlugin(manifest, extract_dir, "digest").available() is True

    script = (
        "import importlib.util, sys, types\n"
        f"root = {str(extract_dir)!r}\n"
        "sys.path.insert(0, root)\n"
        "api = types.ModuleType('wildstring.plugin_api')\n"
        "class Manifest:\n"
        "    def __init__(self, *args, **kwargs): pass\n"
        "class PluginError(Exception): pass\n"
        "api.Manifest = Manifest\n"
        "api.PluginError = PluginError\n"
        "api.MAX_LINES = 5000\n"
        "api.MAX_TEXT_BYTES = 524288\n"
        "api.parse_lyrics = lambda text, source: {'kind': 'plain', 'source': source, 'lines': []}\n"
        "pkg = types.ModuleType('wildstring')\n"
        "pkg.plugin_api = api\n"
        "sys.modules['wildstring'] = pkg\n"
        "sys.modules['wildstring.plugin_api'] = api\n"
        "import adapter\n"
        "plugin = adapter.Plugin()\n"
        "assert plugin.available() is True\n"
    )
    result = subprocess.run(
        [sys.executable, "-I", "-S", "-c", script],
        capture_output=True,
        text=True,
        check=False,
        timeout=10,
    )
    assert result.returncode == 0, result.stderr

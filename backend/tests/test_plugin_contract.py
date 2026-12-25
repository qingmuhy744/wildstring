"""Malformed extensions stop at the contract boundary; codecs ship in plugin packages."""

import pytest
from fastapi import HTTPException
from test_source_plugins import MANIFEST, package

from wildstring.library.online_lyrics import normalize_bundle
from wildstring.plugin_archives import inspect_package


def test_archive_rejects_file_directory_collisions_and_invalid_manifest():
    for extra, manifest in [
        ({"lib": "file", "lib/module.py": "child"}, None),
        ({"C:/escape.py": "bad"}, None),
        ({"Adapter.py": "case collision"}, None),
        ({"sub//alias.py": "bad"}, None),
        ({}, MANIFEST | {"api_version": True}),
        ({}, MANIFEST | {"upstream": "javascript:alert(1)"}),
        (
            {},
            MANIFEST
            | {"settings": [{"key": "secret", "label": "x", "type": "secret", "required": "true"}]},
        ),
    ]:
        with pytest.raises(HTTPException):
            inspect_package(package(extra, manifest))


@pytest.mark.parametrize(
    "line,layers",
    [
        ({"time_ms": None, "text": "missing time"}, {}),
        ({"time_ms": 0, "end_ms": "bad", "text": "bad end"}, {}),
        ({"time_ms": 0, "text": "bad word", "words": [None]}, {}),
        ({"time_ms": 0, "text": "bad layer"}, {"translation": [{"time_ms": -1, "text": "bad"}]}),
    ],
)
def test_malformed_normalized_lyrics_do_not_reach_playback(line, layers):
    with pytest.raises(ValueError):
        normalize_bundle(
            {"normalized": {"kind": "synced", "lines": [line], "layers": layers}}, "fixture"
        )

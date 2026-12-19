"""Effective metadata lookup, schema 74, and rich smart playlist rules."""

import json

import pytest
from conftest import seed_test_music_library
from fastapi.testclient import TestClient
from test_mcp_http import rpc
from test_mcp_music import create_token, result, tool
from test_personal_library import HEADERS, create_playlist, get_tracks, music

from wildstring.database import SCHEMA_VERSION, Database
from wildstring.library.scanner import scan_library
from wildstring.library.smart_playlists import SmartDefinition

RICH = {
    "tags": ["伤感", "Ａmbient"],
    "genres": ["Ｐop"],
    "label": "North  Records",
    "catalog_number": "NR-01",
    "lyricists": ["Writer"],
    "composers": ["Composer"],
    "arrangers": ["Arranger"],
    "vocalists": ["Singer"],
    "release_date": "2024-02-01",
    "original_date": "1999",
}


def edit(api, track, overrides):
    endpoint = f"/api/v1/manage/tracks/{track['id']}/metadata"
    response = api.put(
        endpoint,
        headers=HEADERS,
        json={"version": api.get(endpoint).json()["version"], "overrides": overrides},
    )
    assert response.is_success, response.text


@pytest.fixture
def rich_library(settings, authenticated_client):
    library = seed_test_music_library(settings)
    music(settings, "rich.flac", ["Performer"], ["Band"])
    music(settings, "other.flac", ["Writer"], ["Band"], number=2)
    scan_library(settings)
    with authenticated_client(settings) as api:
        items = get_tracks(api)
        track = items["rich.flac"]
        edit(api, track, RICH)
        yield api, library, track, items["other.flac"]


def test_schema_74_backfills_only_tagged_tracks(settings, rich_library):
    api, _, rich, other = rich_library
    by_tag = api.get("/api/v1/tracks", params={"q": "伤感 ａｍｂｉｅｎｔ"}).json()
    assert [track["id"] for track in by_tag["items"]] == [rich["id"]]
    database = Database(settings.data_dir)
    with database.connect(write=True) as connection:
        connection.execute("UPDATE tracks SET search_text='v73'")
        connection.execute("PRAGMA user_version=73")
    database.initialize()
    database.initialize()
    with database.connect() as connection:
        assert connection.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        values = dict(connection.execute("SELECT id, search_text FROM tracks"))
        assert values == {
            rich[
                "id"
            ]: "rich.flac performer 共同专辑 band composer writer arranger singer pop 伤感 ambient",
            other["id"]: "v73",
        }
    assert api.get("/api/v1/tracks", params={"q": "伤感"}).json()["total"] == 1


def test_http_rich_filters_keep_track_page_and_index_in_scope(settings, rich_library, tmp_path):
    api, visible, track, other = rich_library
    private_settings = settings.model_copy(update={"library_dir": tmp_path / "private"})
    private = seed_test_music_library(private_settings, default_access=False)
    music(private_settings, "private.flac", ["Performer"], ["Band"])
    scan_library(private_settings)
    headers = HEADERS | {"X-Wildstring-Library": private}
    secret = api.get("/api/v1/tracks", headers=headers).json()["items"][0]
    edit(api, secret, RICH)
    assert (
        api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={
                "username": "rich-listener",
                "password": "disposable-listener-password",
                "profile": "listener",
                "library_ids": [visible],
            },
        ).status_code
        == 201
    )
    with TestClient(api.app) as listener:
        assert listener.post(
            "/api/v1/auth/login",
            headers=HEADERS,
            json={"username": "rich-listener", "password": "disposable-listener-password"},
        ).is_success
        for filters, expected in [
            ({"tag": " ＡＭＢＩＥＮＴ "}, [track["id"]]),
            ({"genre": "pop"}, [track["id"]]),
            ({"label": " NORTH Records "}, [track["id"]]),
            ({"tag": "伤感", "genre": "p"}, []),
            ({"tag": "伤", "label": "records"}, []),
            ({"tag": "伤感", "played_only": True}, []),
        ]:
            tracks = listener.get("/api/v1/tracks", params=filters).json()
            assert [item["id"] for item in tracks["items"]] == expected
            if "played_only" not in filters:
                index = listener.get("/api/v1/browse-index", params={"kind": "tracks", **filters})
                assert index.json()["total"] == len(expected)
                assert sum(group["count"] for group in index.json()["groups"]) == len(expected)
        assert listener.get("/api/v1/tracks", params={"tag": "  "}).json()["total"] == 2
        assert listener.get("/api/v1/tracks", params={"tag": "x" * 129}).status_code == 422
        item = listener.get("/api/v1/tracks", params={"tag": "伤感", "genre": "pop"}).json()[
            "items"
        ][0]
        assert item["label"] == "North  Records" and item["catalog_number"] == "NR-01"
        assert listener.get(f"/api/v1/tracks/{secret['id']}").status_code == 404
        artist = listener.get("/api/v1/artists", params={"role": "lyricist", "q": "Writer"}).json()[
            "items"
        ][0]
        params = {"role": "lyricist", "tag": "伤感", "album_id": track["album_id"]}
        works = listener.get(f"/api/v1/artists/{artist['id']}/tracks", params=params).json()
        assert [item["id"] for item in works["items"]] == [track["id"]]
        assert listener.get(f"/api/v1/tracks/{other['id']}").json()["label"] == ""
        token = create_token(listener, ["library:read"])
        assert result(listener, token, "search_tracks", {"tag": "伤感"})["total"] == 1
        hidden = tool(listener, token, "search_tracks", {"library_id": private, "tag": "伤感"})
        assert hidden.status_code == 404


def test_exact_contributor_lookup_before_pagination_and_in_library_scope(
    settings, rich_library, tmp_path
):
    api, visible, track, other = rich_library
    long_name = "A contributor " + "名" * 260
    edit(api, track, {"lyricists": ["Writer", long_name]})
    edit(api, other, {"lyricists": [f"{i:02d} Writer" for i in range(25)]})
    private_settings = settings.model_copy(update={"library_dir": tmp_path / "other"})
    private = seed_test_music_library(private_settings, default_access=False)
    music(private_settings, "private.flac", ["Writer"], ["Band"])
    scan_library(private_settings)
    headers = {"X-Wildstring-Library": visible}
    params = {"role": "lyricist", "limit": 20}
    endpoint = "/api/v1/artists"
    partial = api.get(endpoint, headers=headers, params=params | {"q": "Writer"}).json()
    assert partial["total"] == 26
    assert "Writer" not in {item["name"] for item in partial["items"]}

    params["exact"] = True
    for query, expected in [(" ＷＲＩＴＥＲ ", "Writer"), (long_name.upper(), long_name)]:
        response = api.get(endpoint, headers=headers, params=params | {"q": query})
        assert response.is_success, response.text
        page = response.json()
        assert page["total"] == 1
        assert [item["name"] for item in page["items"]] == [expected]
        scoped_out = api.get(
            endpoint, headers={"X-Wildstring-Library": private}, params=params | {"q": query}
        ).json()
        assert scoped_out["total"] == 0
    for query in ("", "  "):
        assert api.get(endpoint, headers=headers, params=params | {"q": query}).json()["total"] == 0
    assert api.get(endpoint, headers=headers, params=params | {"q": "x" * 1025}).status_code == 422


def test_mcp_rich_metadata_filters_and_structured_errors(rich_library):
    api, _, track, other = rich_library
    token = create_token(api, ["library:read"])
    raw = token["Authorization"].removeprefix("Bearer ")
    catalog = rpc(api, raw, "tools/list").json()["result"]["tools"]
    schema = next(item for item in catalog if item["name"] == "search_tracks")
    props = schema["inputSchema"]["properties"]
    assert {key: props[key]["maxLength"] for key in ("tag", "genre", "label")} == {
        "tag": 128,
        "genre": 128,
        "label": 256,
    }
    assert schema["annotations"]["readOnlyHint"] is True
    assert "lyricist" in props["role"]["enum"]
    artist = api.get("/api/v1/artists", params={"q": "Writer"}).json()["items"][0]
    filters = {"tag": "伤感", "genre": "pop", "label": "north records", "role": "lyricist"}
    response = rpc(
        api,
        raw,
        "tools/call",
        {"name": "search_tracks", "arguments": filters | {"artist_id": artist["id"]}},
    ).json()["result"]["structuredContent"]["result"]
    assert [item["id"] for item in response["items"]] == [track["id"]]
    for key in (
        "tags",
        "genres",
        "label",
        "catalog_number",
        "composers",
        "lyricists",
        "arrangers",
        "vocalists",
    ):
        assert response["items"][0][key] == RICH[key]
    as_artist = result(api, token, "search_tracks", {"artist_id": artist["id"], "role": "artist"})
    assert [item["id"] for item in as_artist["items"]] == [other["id"]]
    for key, invalid in [("tag", 42), ("genre", "x" * 129), ("label", "x" * 257), ("role", [])]:
        response = tool(api, token, "search_tracks", {key: invalid})
        assert response.status_code == 422
        issues = json.loads(response.headers["X-Wildstring-Input-Issues"])
        assert issues[0]["field"] == key
        response = rpc(
            api, raw, "tools/call", {"name": "search_tracks", "arguments": {key: invalid}}
        ).json()["result"]
        assert response["structuredContent"]["issues"][0]["field"] == key


def test_smart_rich_text_and_credit_rules(rich_library):
    api, _, track, _ = rich_library
    rules = [
        {"is": {field: value}}
        for field, value in {
            "tag": "ambient",
            "genre": "pop",
            "label": "north records",
            "composer": "COMPOSER",
            "lyricist": "WRITER",
            "arranger": "ARRANGER",
            "vocalist": "SINGER",
        }.items()
    ]
    playlist = create_playlist(api, definition={"all": rules})
    items = api.get(f"/api/v1/playlists/{playlist['id']}/tracks").json()["items"]
    assert [item["id"] for item in items] == [track["id"]]


@pytest.mark.parametrize(
    "field,column", [("releaseYear", "release_date"), ("originalYear", "original_date")]
)
def test_smart_year_rules_guard_old_values(settings, rich_library, field, column):
    api, _, track, other = rich_library
    database = Database(settings.data_dir)
    with database.connect(write=True) as connection:
        connection.execute(
            "UPDATE tracks SET extra=json_set(extra, ?, '2000-12') WHERE id=?",
            (f"$.{column}", track["id"]),
        )
        invalid_dates = (
            None,
            "",
            "text",
            "202",
            "2000oops",
            "0000",
            "2000-XX",
            "2023-02-29",
            "2024-13",
            2024,
        )
        for index, bad in enumerate(invalid_dates):
            title = f"invalid-{index}"
            connection.execute(
                """INSERT INTO tracks (
                    id, library_id, path, title, title_source, artists, album, album_artists,
                    duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run,
                    search_text, extra, added_at, album_id
                )
                SELECT ?, library_id, ?, ?, title_source, artists, album, album_artists,
                    duration_ms, format, has_cover, size_bytes, mtime_ns, status, seen_run,
                    ?, json_set(extra, ?, ?), added_at, album_id FROM tracks WHERE id=?""",
                (title, title, title, title, f"$.{column}", bad, other["id"]),
            )
    for operator, value, count in [
        ("lt", 2001, 1),
        ("is", 2000, 1),
        ("gt", 2000, 0),
        ("is", 2023, 0),
        ("is", 2024, 0),
        ("isNot", 2000, 11),
        ("isNot", 2023, 12),
        ("isNot", 2024, 12),
        ("inTheRange", [1, 9999], 1),
    ]:
        playlist = create_playlist(api, operator, {"all": [{operator: {field: value}}]})
        assert playlist["track_count"] == count
    for value in (True, 0, 10000, 2000.0, "2000"):
        with pytest.raises(ValueError, match="Year must be an integer"):
            SmartDefinition.model_validate({"all": [{"is": {field: value}}]})

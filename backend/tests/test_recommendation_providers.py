"""Public chart and artist lookups use synthetic libraries, never live accounts."""

import json
from uuid import uuid4

import pytest
from test_mobile_experience import BASE, seed, tracks
from test_personal_library import HEADERS
from test_recommendation_connections import chart, save

from wildstring.providers import APPLE_MUSIC, FM, LB_SIMILAR, MB, ProviderError, Providers
from wildstring.recommendation_sources import LB_ALGORITHM

APPLE = "apple_music_charts"
LISTENBRAINZ = "listenbrainz_artists"


def public_sources(monkeypatch, respond, **settings):
    config = {
        "enabled": True,
        "musicbrainz": True,
        "lastfm": False,
        "lastfm_configured": False,
    } | settings
    monkeypatch.setattr(Providers, "settings", lambda self: config)
    calls = []

    def request(self, url, parameters, *, timeout_limit):
        assert 0 < timeout_limit <= 5
        calls.append((url, parameters))
        return respond(url, parameters)

    monkeypatch.setattr(Providers, "request", request)
    return calls


def apple_chart(region):
    return {
        "feed": {
            "results": [
                {
                    "name": "跨区新歌",
                    "artistName": "合成艺人",
                    "url": f"https://music.apple.com/{region}/album/synthetic/1?i=2&tracking=ignored",
                },
                {
                    "name": f"{region} 新歌",
                    "artistName": "合成艺人",
                    "url": "https://music.apple.com.invalid/hk/album/123",
                },
                {"name": "曲目01.flac", "artistName": "艺人1"},
                {"name": "缺少艺人"},
            ]
        }
    }


def status(batch, source):
    return next(row for row in batch["source_status"] if row["id"] == source)


def refresh(client, endpoint="daily", **options):
    result = client.post(
        BASE + f"/recommendations/{endpoint}/refresh", headers=HEADERS, json=options
    )
    assert result.status_code == 200, result.text
    return result.json()


def test_regional_charts_opt_in_merge_cache_local_matches_and_feedback(
    settings, authenticated_client, monkeypatch
):
    seed(settings, 3)
    calls = public_sources(monkeypatch, lambda url, params: apple_chart(url.split("/")[5]))
    with authenticated_client(settings) as client:
        assert not refresh(client)["degraded"]
        prefs = save(client, sources=[APPLE], external_enabled=True, external_sources=[APPLE])
        assert not calls and not prefs["use_lastfm"]
        daily = refresh(client)
        assert calls == [
            (f"{APPLE_MUSIC}{region}/music/most-played/100/songs.json", {})
            for region in ("cn", "hk", "tw")
        ]
        assert daily["engine"] == "local+apple_music"
        assert status(daily, APPLE)["matched"] == 1
        assert [row["track"]["title"] for row in daily["items"] if APPLE in row["source_ids"]] == [
            "曲目01.flac"
        ]
        external = refresh(client, "external")
        assert len(calls) == 3 and status(external, APPLE)["cached"]
        assert (
            status(external, APPLE)["candidate_count"] == 5
            and status(external, APPLE)["matched"] == 1
        )
        assert [row["name"] for row in external["items"]] == [
            "跨区新歌",
            "cn 新歌",
            "hk 新歌",
            "tw 新歌",
        ]
        shared = external["items"][0]
        assert shared["source_url"] == "https://music.apple.com/cn/album/synthetic/1?i=2"
        assert len(shared["evidence"]) == 3 and external["items"][1]["source_url"] is None
        assert shared["external_id"].startswith("apple_music:")
        assert client.post(
            BASE + "/recommendations/external/feedback",
            headers=HEADERS,
            json={"external_id": shared["external_id"], "action": "want"},
        ).is_success
        assert (
            refresh(client, "external")["wanted_items"][0]["external_id"] == shared["external_id"]
        )


def test_regional_partial_outage_and_call_limit_keep_actual_results(
    settings, authenticated_client, monkeypatch
):
    seed(settings, 2)

    def respond(url, params):
        if "/hk/" in url:
            raise ProviderError("provider_request_timeout")
        return apple_chart("cn")

    calls = public_sources(monkeypatch, respond)
    with authenticated_client(settings) as client:
        save(client, external_enabled=True, external_sources=[APPLE], external_call_limit=2)
        ext = refresh(client, "external")
        assert len(calls) == 2 and ext["items"] and ext["degraded"]
        assert {w["code"] for w in ext["warnings"]} == {
            "provider_request_timeout",
            "source_call_budget_exhausted",
        }


def test_chart_feedback_persists_across_lastfm_and_apple(
    settings, authenticated_client, monkeypatch
):
    seed(settings, 2)
    public_sources(
        monkeypatch,
        lambda url, params: chart("跨区新歌", "合成艺人") if url == FM else apple_chart("cn"),
        lastfm=True,
        lastfm_configured=True,
    )
    with authenticated_client(settings) as client:
        save(client, external_enabled=True, external_sources=["lastfm_charts"])
        first = refresh(client, "external")["items"][0]
        assert client.post(
            BASE + "/recommendations/external/feedback",
            headers=HEADERS,
            json={"external_id": first["external_id"], "action": "dismiss"},
        ).is_success
        save(client, external_sources=[APPLE])
        assert [row["name"] for row in refresh(client, "external")["items"]] == ["cn 新歌"]


def favorite(client):
    track = next(row for row in tracks(client) if row["artists"] == ["艺人0"])
    assert client.put(
        BASE + f"/tracks/{track['id']}/favorite", headers=HEADERS, json={"loved": True}
    ).is_success
    return track["id"]


@pytest.mark.parametrize("tagged", [False, True])
def test_similar_artists_exact_id_or_unique_alias_then_local_credit(
    settings, authenticated_client, monkeypatch, tagged
):
    seed(settings, 4)
    seed_id, related_id = str(uuid4()), str(uuid4())

    def respond(url, params):
        if url == MB + "artist":
            return {
                "artists": [
                    {"name": "另一艺人", "id": str(uuid4())},
                    {"name": "合成本名", "aliases": [{"name": "艺人0"}], "id": seed_id},
                ]
            }
        assert url == LB_SIMILAR
        return [
            {"reference_mbid": seed_id, "artist_mbid": related_id, "name": "艺人1"},
            {"reference_mbid": str(uuid4()), "artist_mbid": str(uuid4()), "name": "艺人3"},
        ]

    calls = public_sources(monkeypatch, respond, musicbrainz=not tagged)
    with authenticated_client(settings) as client:
        identity = favorite(client)
        with client.app.state.providers.database.connect(write=True) as db:
            if tagged:
                db.execute(
                    "UPDATE tracks SET extra=? WHERE id=?",
                    (json.dumps({"external_ids": {"artists": [seed_id]}}), identity),
                )
            db.execute(
                "UPDATE tracks SET extra=? WHERE title='曲目02.flac'",
                (json.dumps({"external_ids": {"artists": [related_id]}}),),
            )
        batch = refresh(client, sources=[LISTENBRAINZ])
        expected = [(LB_SIMILAR, {"artist_mbids": seed_id, "algorithm": LB_ALGORITHM})]
        if not tagged:
            expected.insert(
                0, (MB + "artist", {"query": 'artist:"艺人0"', "fmt": "json", "limit": 5})
            )
        assert calls == expected
        assert batch["engine"] == "local+listenbrainz"
        assert status(batch, LISTENBRAINZ)["matched"] == 2
        assert {
            row["track"]["title"] for row in batch["items"] if LISTENBRAINZ in row["source_ids"]
        } == {"曲目01.flac", "曲目02.flac"}
        assert status(refresh(client, sources=[LISTENBRAINZ]), LISTENBRAINZ)["cached"]
        assert calls == expected
        assert (
            LISTENBRAINZ not in client.get(BASE + "/recommendations/preferences").json()["sources"]
        )


@pytest.mark.parametrize(
    "failure",
    [
        "provider_disabled",
        "musicbrainz_disabled",
        "musicbrainz_no_match",
        "listenbrainz_empty_seed",
    ],
)
def test_no_unauthorized_or_ambiguous_artist_requests_and_local_fallback(
    settings, authenticated_client, monkeypatch, failure
):
    seed(settings, 2)
    calls = public_sources(
        monkeypatch,
        lambda url, params: {"artists": [{"id": str(uuid4()), "name": "艺人0"} for _ in range(2)]},
        enabled=failure != "provider_disabled",
        musicbrainz=failure != "musicbrainz_disabled",
    )
    with authenticated_client(settings) as client:
        if failure != "listenbrainz_empty_seed":
            favorite(client)
        batch = refresh(client, sources=[LISTENBRAINZ])
        assert batch["items"] and batch["engine"] == "local" and batch["degraded"]
        assert batch["warnings"] == [{"source": LISTENBRAINZ, "code": failure}]
        assert len(calls) == int(failure == "musicbrainz_no_match")
        assert (
            client.put(
                BASE + "/recommendations/preferences",
                headers=HEADERS,
                json={"version": 1, "external_sources": [LISTENBRAINZ]},
            ).status_code
            == 422
        )


def test_apple_storefront_spellings_share_an_identity_and_rematch_from_cache(
    settings, authenticated_client, monkeypatch
):
    seed(settings, 2)

    def respond(url, params):
        name, artist = ("曲目01.flac", "艺人1") if "/tw/" in url else ("另一名稱", "藝人1")
        return {"feed": {"results": [{"id": "115", "name": name, "artistName": artist}]}}

    calls = public_sources(monkeypatch, respond)
    with authenticated_client(settings) as client:
        save(client, sources=[APPLE], external_enabled=True, external_sources=[APPLE])
        batch = refresh(client)
        assert status(batch, APPLE)["matched"] == status(batch, APPLE)["candidate_count"] == 1
        result = refresh(client, "external")
        assert result["items"] == [] and status(result, APPLE)["matched"] == 1
        cached = client.get(BASE + "/recommendations/external").json()
        assert status(cached, APPLE)["matched"] == 1 and not cached["items"]
        assert len(calls) == 3

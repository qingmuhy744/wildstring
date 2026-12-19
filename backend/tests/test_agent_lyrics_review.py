"""Lyrics review uses an explicit grant and always ends in a human decision."""

import asyncio

import pytest
from mcp import Client
from test_mcp_bridge import backend_bridge
from test_mcp_http import credential, rpc
from test_mcp_music import BASE, create_token, result, tool
from test_personal_library import HEADERS, music

from wildstring.agent_common import encoded
from wildstring.database import Database
from wildstring.library.lyrics import lyric_text
from wildstring.library.scanner import scan_library

GET = "get_lyrics_for_review"
KIND = "lyrics_revision"
SCOPES = ["lyrics:review", "drafts:write", "drafts:apply", "notifications:read"]
DRAFTS = BASE + "/drafts/"


def song(settings):
    music(settings, "review.flac", ["Artist"], ["Artist"])
    scan_library(settings)
    with Database(settings.data_dir).connect(write=True) as db:
        track = db.execute("SELECT id FROM tracks").fetchone()[0]
        lines = [
            {"text": "作词：甲", "time_ms": 0},
            *[
                {
                    "text": "雨落\nRain falls",
                    "time_ms": i * 1000,
                    "words": [{"text": "雨落", "start_ms": i * 1000, "end_ms": i * 1000 + 500}],
                }
                for i in range(1, 104)
            ],
            {"text": "长" * 513, "time_ms": 104000},
        ]
        bundle = {
            "kind": "synced",
            "source": "test",
            "lines": lines,
            "layers": {
                "translation": [{"text": "Rain", "time_ms": 2000}],
                "romanization": [{"text": "yu luo", "time_ms": 2000}],
            },
        }
        db.execute(
            "INSERT INTO track_lyrics(track_id,text,version,portable_bundle) VALUES(?,?,1,?)",
            (track, "[ar:Artist]\n" + lyric_text(bundle), encoded(bundle)),
        )
    return {"track_id": track}


def proposal(page):
    return {
        "kind": KIND,
        "title": "修订第二句",
        "payload": {
            **{k: page[k] for k in ("track_id", "version", "file_version", "source_digest")},
            "patches": [
                {
                    "line_id": page["items"][2]["line_id"],
                    "before": "雨落",
                    "after": "雨落下",
                    "reason": "与原唱一致",
                }
            ],
        },
        "evidence": [{"source": "人工听写", "summary": "第二句有三个字"}],
        "idempotency_key": "lyrics-revision-test",
    }


@pytest.mark.parametrize("transport", ["http", "stdio"])
def test_review_ui_and_both_transports(settings, authenticated_client, transport):
    track = song(settings)
    with authenticated_client(settings) as api:
        token = credential(api, SCOPES)["token"]
        basic = create_token(api, ["library:read", "drafts:write", "notifications:read"])
        assert GET not in {
            t["name"] for t in api.get(BASE + "/tools", headers=basic).json()["tools"]
        }
        assert tool(api, basic, GET, track).status_code == 403
        assert result(api, basic, "get_lyrics_quality", track)["omitted_middle_lines"] == 95
        assert api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": ["lyrics"], "version": 1},
        ).is_success
        url = f"/api/v1/manage/tracks/{track['track_id']}/lyrics"
        original = api.get(url).json()["effective"]

        async def exercise(client=None):
            async def call(name, args, error=None):
                if client:
                    reply = await client.call_tool(name, args)
                    failed, value, text = (
                        reply.is_error,
                        reply.structured_content,
                        reply.content[0].text,
                    )
                else:
                    reply = rpc(api, token, "tools/call", {"name": name, "arguments": args}).json()[
                        "result"
                    ]
                    failed, value, text = (
                        reply.get("isError"),
                        reply.get("structuredContent"),
                        reply["content"][0]["text"],
                    )
                if error:
                    assert failed and error in text, text
                    return value
                assert not failed, text
                return value["result"]

            page = await call(GET, track)
            assert len(page["items"]) == 30 and page["total"] == 105 and page["has_more"]
            assert "Rain" not in encoded(page)
            assert page["items"][0]["sung"] is False
            assert page["items"][1]["line_id"] != page["items"][2]["line_id"]
            last = await call(
                GET, track | {"offset": 100, "limit": 100, "source_digest": page["source_digest"]}
            )
            assert last["items"][-1]["text_truncated"] and not last["has_more"]
            await call(GET, track | {"library_id": "wrong-library"}, "track_not_found")
            await call(GET, track | {"version": 12}, "lyrics_version_conflict")
            invalid = await call(GET, track | {"limit": 101}, "agent_invalid_input")
            assert invalid["issues"][0]["field"] == "limit"
            request = proposal(page)
            payload = request["payload"]
            patch = payload["patches"][0]
            for fields in [
                {"before": "wrong"},
                {"before": " 雨落"},
                {"after": "[00:00]changed"},
                {"after": "two\nlines"},
                {"line_id": page["items"][0]["line_id"]},
                {"line_id": last["items"][-1]["line_id"], "before": "长" * 512},
            ]:
                invalid = await call(
                    "create_draft",
                    request | {"payload": payload | {"patches": [patch | fields]}},
                    "agent_invalid_input",
                )
                assert invalid["issues"][0]["field"].startswith("patches.0.")
            await call(
                "create_draft",
                request | {"payload": payload | {"file_version": "0" * 64}},
                "lyrics_version_conflict",
            )
            draft = await call("create_draft", request)
            assert (
                draft["status"] == "pending"
                and draft["patch_count"] == 1
                and "payload" not in draft
            )
            assert draft == await call("create_draft", request)
            keys = {"draft_id": draft["id"]}
            details = await call("get_draft", keys)
            assert details["before"]["patches"][0]["word_timed"]
            assert "revert_values" not in details
            assert tool(api, basic, "get_draft", keys).status_code == 403
            assert result(api, basic, "list_drafts", {"summary": False})["total"] == 0
            assert draft["id"] not in encoded(result(api, basic, "list_notifications"))
            draft_url = DRAFTS + draft["id"]
            body = {"version": 1, "preview_digest": draft["preview_digest"]}
            assert (
                api.post(draft_url + "/approve", headers=HEADERS, json={"version": 1}).status_code
                == 409
            )
            assert api.post(draft_url + "/approve", headers=HEADERS, json=body).is_success
            await call(
                "apply_draft",
                keys | {"version": 1, "idempotency_key": "mcp-apply"},
                "draft_apply_session_required",
            )
            assert api.get(url).json()["effective"] == original
            apply = body | {"idempotency_key": "human-applied"}
            saved = api.post(draft_url + "/accept", headers=HEADERS, json=apply)
            assert saved.is_success, saved.text
            applied = saved.json()
            assert applied["revertible"] and not applied["mcp_revertible"]
            assert api.post(draft_url + "/accept", headers=HEADERS, json=apply).json() == applied
            current = api.get(url).json()
            assert current["text"].startswith("[ar:Artist]\n")
            line = current["effective"]["lines"][2]
            assert line["text"] == "雨落下\nRain falls" and line["time_ms"] == 2000
            assert (
                "words" not in line
                and line["romanization"] == "yu luo"
                and line["translation"] == "Rain"
            )
            assert current["effective"]["lines"][1] == original["lines"][1]
            await call("revert_draft", keys | {"version": 1}, "draft_revert_session_required")
            assert api.post(draft_url + "/revert", headers=HEADERS, json={"version": 1}).is_success
            restored = api.get(url).json()
            assert restored["effective"] == original and restored["version"] == 3
            await call(
                "create_draft",
                request | {"idempotency_key": "new-proposal"},
                "lyrics_version_conflict",
            )

        async def run_stdio(params):
            async with Client(params) as client:
                assert GET in {t.name for t in (await client.list_tools()).tools}
                await exercise(client)

        if transport == "stdio":
            with backend_bridge(api, token) as params:
                asyncio.run(run_stdio(params))
        else:
            asyncio.run(exercise())


def test_draft_and_alignment_bind_approved_target(settings, authenticated_client):
    from test_lyrics_alignment import aligned, apply_payload, base, setup_song

    _, manage = setup_song(settings)
    lyrics = manage + "/lyrics"
    endpoint = lyrics + "/alignments"
    with authenticated_client(settings) as api:
        token = create_token(api, SCOPES)
        original = api.get(lyrics).json()
        page = result(api, token, GET, {"track_id": original["track_id"]})
        draft = result(api, token, "create_draft", proposal(page))
        draft_url = DRAFTS + draft["id"]
        revision = {
            "draft_id": draft["id"],
            "draft_version": 1,
            "preview_digest": draft["preview_digest"],
        }
        body = {**base(original), "mode": "calibrate", "revision": revision}
        assert (
            api.post(endpoint, headers=HEADERS, json=body).json()["detail"]
            == "draft_approval_required"
        )
        approved = {"version": 1, "preview_digest": draft["preview_digest"]}
        assert api.post(draft_url + "/approve", headers=HEADERS, json=approved).is_success
        workers = "/api/v1/podcasts/transcription-workers"
        jobs = "/api/v1/podcasts/transcription-jobs"
        worker = api.post(workers, headers=HEADERS, json={"name": "lyric-node"}).json()
        grants = {"library_ids": [api.get("/api/v1/libraries").json()[0]["id"]]}
        assert api.put(
            f"{workers}/{worker['worker']['id']}/libraries", headers=HEADERS, json=grants
        ).is_success
        worker_headers = {
            "Authorization": "Bearer " + worker["token"],
            "X-WildString-Worker-Protocol": "1",
        }
        claim = {"capabilities": {"job_types": ["lyrics_align"]}}
        assert api.post(jobs + "/claim", headers=worker_headers, json=claim).status_code == 204
        queued = api.post(endpoint, headers=HEADERS, json=body)
        assert queued.status_code == 202, queued.text
        job = queued.json()["job_id"]
        claimed = api.post(jobs + "/claim", headers=worker_headers, json=claim).json()
        assert claimed["job_id"] == job
        assert claimed["lyrics_text"] == "[00:01.000]雨落\n[00:02.000]雨落下"
        assert "snapshot" not in claimed and "Rain" not in encoded(claimed)
        timing = aligned(claimed["lyrics_line_ids"])
        timing["bundle"]["lines"][1]["text"] = "雨落下"
        complete = api.post(
            f"{jobs}/{job}/complete",
            headers=worker_headers,
            json={
                "job_type": "lyrics_align",
                "lyrics_result": timing,
            },
        )
        assert complete.is_success, complete.text
        assert api.get(lyrics).json() == original
        assert api.get(draft_url).json()["status"] == "approved"
        preview = api.get(f"{endpoint}/{job}").json()
        line = preview["lines"][2]
        assert line["text"] == "雨落下" and line["before_text"] == "雨落"
        assert line["new_time_ms"] == 2470
        apply = f"{endpoint}/{job}/apply"
        wrong = apply_payload(preview) | {"preview_digest": draft["preview_digest"]}
        assert api.post(apply, headers=HEADERS, json=wrong).status_code == 409
        assert api.get(lyrics).json() == original
        for _ in range(2):
            saved = api.post(apply, headers=HEADERS, json=apply_payload(preview))
            assert saved.is_success, saved.text
        applied = api.get(draft_url).json()
        assert applied["result"]["realigned"] and applied["revertible"]
        assert api.get(lyrics).json()["effective"]["lines"][2]["text"] == "雨落下"
        assert api.post(draft_url + "/revert", headers=HEADERS, json={"version": 1}).is_success
        assert api.get(lyrics).json()["effective"] == original["effective"]


def test_editor_visibility_and_revocation(settings, authenticated_client):
    track = song(settings)
    with authenticated_client(settings) as api:
        account = {"username": "lyric-editor", "password": "test-editor-123"}
        user = api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json=account
            | {"profile": "editor", "library_ids": [api.get("/api/v1/libraries").json()[0]["id"]]},
        ).json()
        assert api.post("/api/v1/auth/login", headers=HEADERS, json=account).is_success
        token = create_token(api, SCOPES)
        page = result(api, token, GET, track)
        args = proposal(page)
        draft = result(api, token, "create_draft", args)
        endpoint = DRAFTS + draft["id"]
        applied = api.post(
            endpoint + "/accept",
            headers=HEADERS,
            json={
                "version": 1,
                "preview_digest": draft["preview_digest"],
                "idempotency_key": "editor-revision",
            },
        )
        assert applied.is_success, applied.text
        assert api.post(endpoint + "/revert", headers=HEADERS, json={"version": 1}).is_success
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("DELETE FROM user_library_access WHERE user_id=?", (user["id"],))
        assert tool(api, token, GET, track).status_code == 404
        assert result(api, token, "list_drafts")["total"] == 0
        assert tool(api, token, "get_draft", {"draft_id": draft["id"]}).status_code == 404
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("UPDATE users SET profile='listener' WHERE id=?", (user["id"],))
        assert GET not in {
            t["name"] for t in api.get(BASE + "/tools", headers=token).json()["tools"]
        }
        assert (
            api.post(
                BASE + "/credentials",
                headers=HEADERS,
                json={"name": "insufficient", "scopes": SCOPES},
            ).status_code
            == 403
        )

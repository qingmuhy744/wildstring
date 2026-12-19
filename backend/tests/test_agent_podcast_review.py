"""Episode-level transcript review through both MCP transports and the human session."""

import asyncio
import json

import pytest
from mcp import Client
from test_mcp_bridge import backend_bridge
from test_mcp_http import credential, rpc
from test_mcp_music import BASE, create_token, result, tool
from test_personal_library import HEADERS
from test_podcast_transcription import _seed_episode

from wildstring.agent_common import encoded
from wildstring.database import SCHEMA_VERSION, Database

KIND = "podcast_transcript_review"
SCOPES = ["library:manage", "drafts:write", "drafts:apply", "notifications:read"]
EPISODE = {"episode_id": "ep-1"}
GET = "get_podcast_transcript"
LIST = "list_podcast_transcripts"
PODCASTS = "/api/v1/podcasts"
DRAFTS = BASE + "/drafts/"
PAYLOAD = EPISODE | {
    "transcript_version": 1,
    "review_scope": "partial",
    "speaker_aliases": [{"cluster_id": "1:A", "speaker": "主持人"}],
    "patches": [{"index": 1, "text": "撒野", "speaker": "嘉宾"}],
}
CREATE = {
    "kind": KIND,
    "title": "校订单集",
    "payload": PAYLOAD,
    "evidence": [{"source": "单集", "summary": "开场自我介绍"}],
}


def seed(settings, count=3, episode_id="ep-1"):
    _seed_episode(settings, episode_id=episode_id)
    segments = [
        {"start": i, "end": i + 1, "speaker": "A", "chunk": 1, "text": f"段落{i}"}
        for i in range(count)
    ]
    with Database(settings.data_dir).connect(write=True) as db:
        db.execute(
            """INSERT INTO podcast_episode_transcripts
               (episode_id,status,segment_count,speaker_count,raw_segments_json,speaker_map_json,
                cluster_embeddings_json,cue_seeds_json,audio_source,metrics_json,updated_at)
               VALUES (?,'ready',?,1,?,'{"1:A":"原别名"}','{"private":"embedding"}',
                       '["private cue"]','private source','{"secret":"metrics"}','2026-01-01')""",
            (episode_id, count, encoded(segments)),
        )
    return segments


def accept(api, draft):
    response = api.post(
        DRAFTS + draft["id"] + "/accept",
        headers=HEADERS,
        json={
            "version": draft["version"],
            "idempotency_key": draft["id"],
            "preview_digest": draft["preview_digest"],
        },
    )
    assert response.status_code == 200, response.text
    return response.json()


def test_human_review_undo_conflicts_and_complete_without_edits(settings, authenticated_client):
    with authenticated_client(settings) as api:
        original = seed(settings)
        token = create_token(api, SCOPES)
        assert api.get("/api/v1/libraries").json() == []
        assert api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": ["lyrics"], "version": 1},
        ).is_success
        args = CREATE | {"summary": False, "idempotency_key": "episode-review-test"}
        pending = result(api, token, "create_draft", args)
        assert pending["status"] == "pending"
        assert pending["before"]["patches"][0]["text"] == "段落1"
        assert pending["before"]["speaker_aliases"] == [{"cluster_id": "1:A", "speaker": "原别名"}]
        assert result(api, token, GET, EPISODE)["review_scope"] == "none"
        assert result(api, token, "list_drafts")["items"][0]["patch_count"] == 1
        assert api.get(DRAFTS.rstrip("/")).json()["items"][0]["id"] == pending["id"]
        assert any(
            n["draft_id"] == pending["id"]
            for n in result(api, token, "list_notifications")["items"]
        )
        draft_url = DRAFTS + pending["id"]
        assert (
            api.post(draft_url + "/approve", headers=HEADERS, json={"version": 1}).status_code
            == 409
        )
        assert (
            api.patch(draft_url, headers=HEADERS, json={"version": 1, "evidence": []}).status_code
            == 422
        )
        assert (
            api.post(
                draft_url + "/accept",
                headers=HEADERS,
                json={
                    "version": 1,
                    "preview_digest": "0" * 64,
                    "idempotency_key": "incorrect-digest",
                },
            ).json()["detail"]
            == "draft_preview_required"
        )
        assert api.get(draft_url).json()["status"] == "pending"
        applied = accept(api, pending)
        assert (
            applied["status"] == "applied" and applied["revertible"] and applied["mcp_revertible"]
        )
        assert applied["result"] == EPISODE | {
            "transcript_version": 2,
            "review_scope": "partial",
            "alias_count": 1,
            "patch_count": 1,
            "application_mode": "manual",
        }
        assert "revert_values" not in applied
        assert result(api, token, "create_draft", args)["id"] == applied["id"]
        assert (
            tool(api, token, "create_draft", CREATE).json()["detail"]
            == "podcast_transcript_conflict"
        )
        first = result(api, token, GET, EPISODE)
        assert first["items"][1]["cluster_id"] == "1:A"
        assert first["items"][1]["speaker_overridden"] is True
        assert result(api, token, LIST)["items"][0]["review_scope"] == "partial"
        player = api.get(PODCASTS + "/episodes/ep-1/transcript").json()["transcript"]["segments"]
        assert [s["speaker"] for s in player] == ["主持人", "嘉宾", "主持人"]
        assert player[1] == {"start": 1, "end": 2, "speaker": "嘉宾", "text": "撒野"}
        with Database(settings.data_dir).connect() as db:
            assert (
                json.loads(
                    db.execute(
                        "SELECT raw_segments_json FROM podcast_episode_transcripts"
                    ).fetchone()[0]
                )
                == original
            )

        changed = PAYLOAD | {
            "transcript_version": 2,
            "review_scope": "complete",
            "speaker_aliases": [{"cluster_id": "1:A", "speaker": "主理人"}],
            "patches": [{"index": 1, "text": "二次校订", "speaker": "嘉宾二"}],
        }
        second = accept(api, result(api, token, "create_draft", CREATE | {"payload": changed}))
        assert result(api, token, LIST)["total"] == 0
        assert (
            api.post(draft_url + "/revert", headers=HEADERS, json={"version": 1}).status_code == 409
        )
        assert (
            api.post(
                DRAFTS + second["id"] + "/revert", headers=HEADERS, json={"version": 1}
            ).json()["status"]
            == "reverted"
        )
        assert result(api, token, GET, EPISODE) == first | {"transcript_version": 4}
        clean = EPISODE | {"transcript_version": 4, "review_scope": "complete"}
        clean_draft = result(api, token, "create_draft", CREATE | {"payload": clean})
        accept(api, clean_draft)
        assert result(api, token, LIST)["total"] == 0
        assert result(api, token, GET, EPISODE)["items"] == first["items"]
        with Database(settings.data_dir).connect() as db:
            rows = db.execute(
                "SELECT action, object_id FROM agent_audit WHERE draft_id=? ORDER BY rowid",
                (second["id"],),
            )
            assert [tuple(row) for row in rows] == [("apply", "ep-1"), ("revert", "ep-1")]


def test_podcast_review_auto_apply_and_revert(settings, authenticated_client):
    with authenticated_client(settings) as api:
        seed(settings)
        admin = create_token(api, SCOPES)
        assert api.put(
            BASE + "/application-policy",
            headers=HEADERS,
            json={"mode": "automatic", "kinds": [KIND], "version": 1},
        ).is_success
        draft = result(api, admin, "create_draft", CREATE | {"summary": False})
        assert draft["status"] == "applied" and draft["result"]["application_mode"] == "automatic"
        result(api, admin, "revert_draft", {"draft_id": draft["id"], "version": draft["version"]})
        assert result(api, admin, GET, EPISODE)["review_scope"] == "none"


def test_review_scope_permissions_and_bounds(settings, authenticated_client):
    with authenticated_client(settings) as api:
        seed(settings)
        admin = create_token(api, SCOPES)
        ordinary = create_token(api, ["library:read", "drafts:write", "notifications:read"])
        readonly = create_token(api, ["library:manage"])
        assert tool(api, readonly, "create_draft", CREATE).status_code == 403
        assert result(api, readonly, GET, EPISODE)["total"] == 3
        catalog = api.get(BASE + "/tools", headers=ordinary).json()["tools"]
        assert not {LIST, GET}.intersection(t["name"] for t in catalog)
        for name, args in [(GET, EPISODE), (LIST, {}), ("create_draft", CREATE)]:
            assert tool(api, ordinary, name, args).status_code == 403
        pending = result(api, admin, "create_draft", CREATE)
        assert tool(api, ordinary, "get_draft", {"draft_id": pending["id"]}).status_code == 403
        assert result(api, ordinary, "list_drafts", {"summary": False})["total"] == 0
        assert result(api, ordinary, "list_notifications")["total"] == 0
        assert tool(api, admin, "create_draft", CREATE | {"evidence": []}).status_code == 422
        for changes in [
            {"speaker_aliases": [], "patches": []},
            {"speaker_aliases": [{"cluster_id": "unknown", "speaker": "X"}]},
            {"speaker_aliases": PAYLOAD["speaker_aliases"] * 2},
            {"patches": PAYLOAD["patches"] * 2},
            {"patches": [{"index": 0, "text": " "}]},
            {"patches": [{"index": 1, "text": "段落1"}]},
            {"patches": [{"index": 1, "start": 99, "text": "a"}]},
            {"patches": [{"index": 1}]},
            {"patches": [{"index": -1, "speaker": "x"}]},
            {"patches": [{"index": 3, "text": "b"}]},
            {"patches": [{"index": i, "text": "c" * 2000} for i in range(11)]},
            {"patches": [{"index": i, "text": "c"} for i in range(101)]},
            {"raw_segments_json": "[]"},
        ]:
            assert (
                tool(
                    api, admin, "create_draft", CREATE | {"payload": PAYLOAD | changes}
                ).status_code
                == 422
            )
        user = api.post(
            "/api/v1/manage/users",
            headers=HEADERS,
            json={"username": "tester", "password": "test-librarian-123", "profile": "librarian"},
        ).json()
        assert api.post(
            "/api/v1/auth/login",
            headers=HEADERS,
            json={"username": "tester", "password": "test-librarian-123"},
        ).is_success
        librarian = create_token(api, SCOPES)
        assert result(api, librarian, GET, EPISODE)["total"] == 3
        assert tool(api, librarian, "get_draft", {"draft_id": pending["id"]}).status_code == 404
        draft = result(api, librarian, "create_draft", CREATE)
        accept(api, draft)
        assert api.post(
            DRAFTS + draft["id"] + "/revert", headers=HEADERS, json={"version": 1}
        ).is_success
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute("UPDATE users SET profile='listener' WHERE id=?", (user["id"],))
        assert tool(api, librarian, GET, EPISODE).status_code == 403
        assert tool(api, librarian, "get_draft", {"draft_id": draft["id"]}).status_code == 403
        assert result(api, librarian, "list_drafts")["total"] == 0
        assert result(api, librarian, "list_notifications")["total"] == 0


@pytest.mark.parametrize("transport", ["http", "stdio"])
def test_mcp_transcript_paging_approval_and_privacy(settings, authenticated_client, transport):
    with authenticated_client(settings) as api:
        seed(settings, count=105)
        seed(settings, episode_id="ep-2")
        token = credential(api, SCOPES)["token"]
        denied_scope = credential(api, ["library:read"])["token"]
        with Database(settings.data_dir).connect(write=True) as db:
            db.execute(
                "UPDATE podcast_episodes SET description=? WHERE id='ep-1'", ("资料" * 2500,)
            )
        catalog = rpc(api, token, "tools/list").json()["result"]
        by_name = {t["name"]: t for t in catalog["tools"]}
        for name in (GET, LIST):
            assert by_name[name]["annotations"] == {
                "readOnlyHint": True,
                "destructiveHint": False,
                "idempotentHint": True,
                "openWorldHint": False,
            }
            assert "library_id" not in by_name[name]["inputSchema"]["properties"]
        schema = by_name["create_draft"]["inputSchema"]
        assert KIND in schema["properties"]["kind"]["enum"]
        assert "revert_values" not in encoded(schema)

        async def exercise(client=None):
            async def call(name, arguments, error=None):
                if client:
                    reply = await client.call_tool(name, arguments)
                    failed, value, text = (
                        reply.is_error,
                        reply.structured_content,
                        reply.content[0].text,
                    )
                else:
                    reply = rpc(
                        api, token, "tools/call", {"name": name, "arguments": arguments}
                    ).json()["result"]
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

            listed = await call(LIST, {"limit": 1, "offset": 1})
            assert listed["total"] == 2 and listed["items"][0]["episode_id"] == "ep-2"
            assert not listed["has_more"] and "description" not in encoded(listed)
            page = await call(GET, EPISODE)
            assert (
                page["podcast_description"] == "节目简介" and page["episode_description_truncated"]
            )
            assert page["total"] == 105 and len(page["items"]) == 30 and page["has_more"]
            assert not any(
                marker in encoded(page)
                for marker in (
                    "private",
                    "embedding",
                    "audio",
                    "cdn.example",
                    "metrics",
                    "job_id",
                    "cue_seeds",
                )
            )
            last = await call(GET, EPISODE | {"offset": 100, "transcript_version": 1})
            assert [s["index"] for s in last["items"]] == [100, 101, 102, 103, 104] and not last[
                "has_more"
            ]
            await call(GET, {"episode_id": "missing"}, "episode_not_found")
            invalid = await call(GET, EPISODE | {"limit": 101}, "agent_invalid_input")
            assert invalid["issues"][0]["field"] == "limit"
            bad_patch = await call(
                "create_draft",
                CREATE | {"payload": PAYLOAD | {"patches": [{"index": 105, "text": "x"}]}},
                "agent_invalid_input",
            )
            assert bad_patch["issues"][0]["field"] == "patches.0.index"
            draft = await call("create_draft", CREATE)
            assert draft["patch_count"] == 1 and draft["alias_count"] == 1 and "before" not in draft
            assert (
                draft["status"] == "pending" and "payload" not in draft and "evidence" not in draft
            )
            details = await call("get_draft", {"draft_id": draft["id"]})
            assert len(details["before"]["patches"]) == 1 and details["payload"] == PAYLOAD
            assert "revert_values" not in details
            assert api.post(
                DRAFTS + draft["id"] + "/approve",
                headers=HEADERS,
                json={"version": 1, "preview_digest": draft["preview_digest"]},
            ).is_success
            keys = {"draft_id": draft["id"], "version": 1}
            applied = await call("apply_draft", keys | {"idempotency_key": "mcp-attempt"})
            assert applied["status"] == "applied"
            await call("revert_draft", keys)
            await call(GET, EPISODE | {"transcript_version": 1}, "podcast_transcript_conflict")
            await call("create_draft", CREATE, "podcast_transcript_conflict")
            if client:
                async with Client(secondary) as reader:
                    assert GET not in {t.name for t in (await reader.list_tools()).tools}
                    assert (await reader.call_tool(GET, EPISODE)).is_error
            else:
                denied = rpc(
                    api, denied_scope, "tools/call", {"name": GET, "arguments": EPISODE}
                ).json()["result"]
                assert denied["isError"]

        async def run_stdio(params):
            async with Client(params) as client:
                assert {LIST, GET} <= {t.name for t in (await client.list_tools()).tools}
                await exercise(client)

        if transport == "stdio":
            with (
                backend_bridge(api, token) as params,
                backend_bridge(api, denied_scope) as secondary,
            ):
                asyncio.run(run_stdio(params))
        else:
            asyncio.run(exercise())


def test_retranscription_invalidates_old_review_and_undo(settings, authenticated_client):
    with authenticated_client(settings) as api:
        seed(settings)
        token = create_token(api, SCOPES)
        original = accept(api, result(api, token, "create_draft", CREATE))
        pending = result(
            api,
            token,
            "create_draft",
            CREATE | {"payload": EPISODE | {"review_scope": "complete", "transcript_version": 2}},
        )
        worker = api.post(
            PODCASTS + "/transcription-workers", headers=HEADERS, json={"name": "local"}
        ).json()
        worker_headers = {
            "Authorization": "Bearer " + worker["token"],
            "X-WildString-Worker-Protocol": "1",
        }
        assert api.post(
            PODCASTS + "/episodes/ep-1/transcribe", headers=HEADERS, json={"force": True}
        ).is_success
        claim = api.post(
            PODCASTS + "/transcription-jobs/claim",
            headers=worker_headers,
            json={"worker_name": "local", "capabilities": {"job_types": ["transcribe"]}},
        ).json()
        done = api.post(
            PODCASTS + "/transcription-jobs/" + claim["job_id"] + "/complete",
            headers=worker_headers | {"Idempotency-Key": "replacement"},
            json={"segments": [{"start": 0, "end": 1, "speaker": "B", "text": "重新转写"}]},
        )
        assert done.is_success, done.text
        page = result(api, token, GET, EPISODE)
        assert page["transcript_version"] == 3 and page["review_scope"] == "none"
        assert page["items"][0]["text"] == "重新转写" and not page["items"][0]["speaker_overridden"]
        for action in ("approve", "accept"):
            body = {"version": 1, "preview_digest": pending["preview_digest"]}
            if action == "accept":
                body["idempotency_key"] = "obsolete-review"
            rejected = api.post(DRAFTS + pending["id"] + "/" + action, headers=HEADERS, json=body)
            assert (
                rejected.status_code == 409
                and rejected.json()["detail"] == "podcast_transcript_conflict"
            )
        assert api.get(DRAFTS + pending["id"]).json()["status"] == "pending"
        conflict = api.post(
            DRAFTS + original["id"] + "/revert", headers=HEADERS, json={"version": 1}
        )
        assert (
            conflict.status_code == 409
            and conflict.json()["detail"]["code"] == "draft_revert_conflict"
        )
        assert result(api, token, GET, EPISODE) == page


def test_v80_transcripts_keep_their_original_data(settings):
    database = Database(settings.data_dir)
    database.initialize()
    original = seed(settings)
    with database.connect(write=True) as db:
        db.executescript("""
            DROP INDEX podcast_transcripts_pending;
            ALTER TABLE podcast_episode_transcripts DROP COLUMN transcript_version;
            ALTER TABLE podcast_episode_transcripts DROP COLUMN review_scope;
            PRAGMA user_version=80;
        """)
    database.initialize()
    with database.connect() as db:
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        row = db.execute("SELECT * FROM podcast_episode_transcripts").fetchone()
        assert row["transcript_version"] == 1 and row["review_scope"] == "none"
        assert json.loads(row["raw_segments_json"]) == original
        assert json.loads(row["speaker_map_json"]) == {"1:A": "原别名"}


def test_review_batch_undo_and_rejection_preserve_original(settings, authenticated_client):
    with authenticated_client(settings) as api:
        seed(settings)
        token = create_token(api, SCOPES)
        first_page = result(api, token, GET, EPISODE)
        first = accept(api, result(api, token, "create_draft", CREATE))
        proposal = CREATE | {
            "payload": EPISODE
            | {
                "transcript_version": 2,
                "review_scope": "complete",
                "speaker_aliases": [{"cluster_id": "1:A", "speaker": "主播"}],
            }
        }
        rejected = result(api, token, "create_draft", proposal)
        assert (
            api.post(
                DRAFTS + rejected["id"] + "/reject", headers=HEADERS, json={"version": 1}
            ).json()["status"]
            == "rejected"
        )
        assert result(api, token, GET, EPISODE)["transcript_version"] == 2
        second = accept(api, result(api, token, "create_draft", proposal))
        assert [row["speaker"] for row in result(api, token, GET, EPISODE)["items"]] == [
            "主播",
            "嘉宾",
            "主播",
        ]
        batch = api.post(
            DRAFTS + "revert-batch",
            headers=HEADERS,
            json={"draft_ids": [first["id"], second["id"]]},
        )
        assert batch.json()["reverted_ids"] == [second["id"], first["id"]]
        assert result(api, token, GET, EPISODE) == first_page | {"transcript_version": 5}
        with Database(settings.data_dir).connect() as db:
            assert (
                db.execute(
                    "SELECT polished_segments_json FROM podcast_episode_transcripts"
                ).fetchone()[0]
                is None
            )

"""Synthetic API and persistence tests for the user-owned Agent platform."""

import json
import sqlite3
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient
from test_personal_library import HEADERS, music

from wildstring.agent_common import digest
from wildstring.agent_platform import AgentPlatform
from wildstring.auth import Auth
from wildstring.database import Database
from wildstring.library.repository import LibraryRepository
from wildstring.library.scanner import scan_library
from wildstring.retention import cleanup_history

BASE = "/api/v1/agent"


@pytest.fixture
def agent(settings):
    music(settings, "real.flac", ["真实艺人"], ["真实艺人"])
    scan_library(settings)
    database = Database(settings.data_dir)
    auth = Auth(database, settings)
    auth.set_password("correct-test-password-123")
    service = AgentPlatform(LibraryRepository(database, settings.library_dir), auth)
    app = FastAPI()
    app.include_router(auth.router())
    app.include_router(auth.users_router())
    app.include_router(service.router())
    with TestClient(app) as client:
        assert (
            client.post(
                "/api/v1/auth/login",
                json={"username": "admin", "password": "correct-test-password-123"},
                headers=HEADERS,
            ).status_code
            == 200
        )
        yield client, service


def post(client, path, body):
    result = client.post(BASE + path, json=body, headers=HEADERS)
    assert result.status_code == 200, result.text
    return result.json()


def first_track(client):
    return post(client, "/tools/search_tracks", {})["result"]["items"][0]


def playlist_draft(client, track):
    return post(
        client,
        "/drafts",
        {
            "kind": "playlist",
            "title": "真实歌单草案",
            "payload": {"name": "新歌单", "track_ids": [track["id"]]},
        },
    )


def test_credential_scopes_cookie_approval_revocation_and_projection(agent):
    client, service = agent
    track = first_track(client)
    assert "path" not in track and "library_id" not in track
    credential = post(
        client,
        "/credentials",
        {"name": "MCP", "scopes": ["library:read", "drafts:write", "drafts:apply"]},
    )
    assert credential["token"].startswith("ws_")
    assert "token" not in client.get(BASE + "/credentials").text
    token_headers = {"Authorization": "Bearer " + credential["token"]}
    assert (
        client.post(BASE + "/tools/search_tracks", headers=token_headers, json={}).status_code
        == 200
    )
    assert (
        client.post(
            BASE + "/tools/search_tracks", headers=token_headers, json={"q": {}, "user_id": "admin"}
        ).status_code
        == 422
    )
    assert (
        client.post(BASE + "/tools/list_notifications", headers=token_headers, json={}).status_code
        == 403
    )
    draft = playlist_draft(client, track)
    applied = client.post(
        BASE + "/tools/apply_draft",
        headers=token_headers,
        json={
            "draft_id": draft["id"],
            "version": draft["version"],
            "idempotency_key": "test-key-1",
        },
    )
    assert applied.status_code == 409 and applied.json()["detail"] == "draft_approval_required"
    # A token cannot approve, even if it fabricates the client header.
    cookies = dict(client.cookies)
    client.cookies.clear()
    assert (
        client.post(
            BASE + f"/drafts/{draft['id']}/approve",
            headers=token_headers | HEADERS,
            json={"version": 1},
        ).status_code
        == 401
    )
    client.cookies.update(cookies)
    deletion_response = client.delete(BASE + "/credentials/" + credential["id"], headers=HEADERS)
    assert deletion_response.status_code == 200
    assert (
        client.post(BASE + "/tools/search_tracks", headers=token_headers, json={}).status_code
        == 401
    )
    with service.database.connect() as connection:
        saved = connection.execute(
            "SELECT token_hash FROM agent_credentials WHERE id=?", (credential["id"],)
        ).fetchone()[0]
    assert saved == digest(credential["token"]) and credential["token"] not in saved


def test_draft_approval_invalidation_exactly_once_and_transaction_rollback(agent, monkeypatch):
    client, service = agent
    draft = playlist_draft(client, first_track(client))
    post(client, f"/drafts/{draft['id']}/approve", {"version": 1})
    edited = client.patch(
        BASE + f"/drafts/{draft['id']}",
        headers=HEADERS,
        json={"version": 1, "title": "修改后的具体差异"},
    ).json()
    assert (
        edited["version"] == 2
        and edited["status"] == "pending"
        and edited["approved_version"] is None
    )
    post(client, f"/drafts/{draft['id']}/approve", {"version": 2})
    before = service.notifications(service.current_actor("admin"))["total"]
    emit = service.emit

    def failed_emit(*args, **kwargs):
        raise RuntimeError("synthetic rollback")

    monkeypatch.setattr(service, "emit", failed_emit)
    actor = service.current_actor("admin")
    from wildstring.agent_models import Apply

    body = Apply(version=2, idempotency_key="repeat-key-123")
    with pytest.raises(RuntimeError):
        service.apply_draft(actor, draft["id"], body)
    assert service.draft(actor, draft["id"])["status"] == "approved"
    with service.database.connect() as connection:
        assert (
            connection.execute("SELECT count(*) FROM playlists WHERE name='新歌单'").fetchone()[0]
            == 0
        )
        assert connection.execute("SELECT count(*) FROM agent_audit").fetchone()[0] == 0
    monkeypatch.setattr(service, "emit", emit)
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: service.apply_draft(actor, draft["id"], body), range(2)))
    assert results[0]["result"] == results[1]["result"]
    assert service.notifications(actor)["total"] == before + 1
    with service.database.connect() as connection:
        assert (
            connection.execute("SELECT count(*) FROM playlists WHERE name='新歌单'").fetchone()[0]
            == 1
        )
        assert connection.execute("SELECT count(*) FROM agent_audit").fetchone()[0] == 1


def test_metadata_preserves_unrelated_overrides_and_rejects_stale_versions(agent):
    client, service = agent
    track = first_track(client)
    identity = track["id"]
    detail = post(client, "/tools/get_track", {"track_id": identity})["result"]
    draft = post(
        client,
        "/drafts",
        {
            "kind": "metadata",
            "title": "补全专辑",
            "payload": {
                "track_id": identity,
                "metadata_version": detail["metadata_version"],
                "overrides": {"album": "核对专辑"},
            },
        },
    )
    assert "title" in draft["before"]
    post(client, f"/drafts/{draft['id']}/approve", {"version": 1})
    result = post(
        client,
        f"/drafts/{draft['id']}/apply",
        {"version": 1, "idempotency_key": "metadata-test-key"},
    )
    assert result["result"]["track_id"] == identity
    assert post(client, "/tools/get_track", {"track_id": identity})["result"]["album"] == "核对专辑"
    assert (
        client.post(
            BASE + "/drafts",
            headers=HEADERS,
            json={
                "kind": "metadata",
                "title": "失效",
                "payload": {
                    "track_id": identity,
                    "metadata_version": detail["metadata_version"],
                    "overrides": {"album": "旧值"},
                },
            },
        ).status_code
        == 409
    )


def test_inbox_cursor_paging_read_sync_and_snapshot_read_all(agent):
    client, service = agent
    actor = service.current_actor("admin")
    with service.database.connect(write=True) as connection:
        for index in range(8):
            service.emit(
                connection, "admin", "task.completed", f"event-{index}", "完成", str(index)
            )
    first = client.get(BASE + "/notifications?limit=3").json()
    assert len(first["items"]) == 3 and first["unread_count"] == 8
    assert client.get(BASE + "/notifications").json()["unread_count"] == 8
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "later", "后来", "新消息")
    post(client, "/notifications/read-all", {"high_watermark": first["high_watermark"]})
    assert client.get(BASE + "/notifications").json()["unread_count"] == 1
    changed = []
    cursor = first["next_cursor"]
    for _ in range(10):
        result = client.get(BASE + "/notifications", params={"cursor": cursor, "limit": 3}).json()
        changed.extend(result["items"])
        cursor = result["next_cursor"]
        if len(result["items"]) < 3:
            break
    assert len({item["id"] for item in changed}) == 9
    assert client.get(BASE + "/notifications?cursor=bad").status_code == 410
    # Duplicate business events do not create additional notifications.
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "later", "重复", "重复")
    assert service.notifications(actor)["total"] == 9


def test_jobs_checkpoint_competing_claimants_revocation_resume_and_scheduling(agent):
    client, service = agent
    actor = service.current_actor("admin")
    job = post(client, "/tasks", {"max_tracks": 20})
    with ThreadPoolExecutor(max_workers=2) as pool:
        claims = list(pool.map(lambda _: service.claim_task(), range(2)))
    assert sum(claim is not None for claim in claims) == 1
    claimed = next(claim for claim in claims if claim)
    service.execute_task(claimed)
    result = service.task(actor, job["id"])
    assert result["status"] == "succeeded" and result["checkpoint"] == 1
    assert result["results"][0]["track_id"] == first_track(client)["id"]
    assert "missing_lyrics" in result["results"][0]["issues"]
    cancelled = post(client, "/tasks", {})
    assert post(client, f"/tasks/{cancelled['id']}/cancel", {})["status"] == "cancelled"
    assert post(client, f"/tasks/{cancelled['id']}/resume", {})["status"] == "queued"
    claimed = service.claim_task()
    with service.database.connect(write=True) as connection:
        connection.execute("UPDATE users SET version=version+1 WHERE id='admin'")
    service.execute_task(claimed)
    assert service.task(actor, cancelled["id"])["status"] == "paused_authorization"
    post(client, f"/tasks/{cancelled['id']}/resume", {})
    service.execute_task(service.claim_task())
    assert service.task(actor, cancelled["id"])["status"] == "succeeded"
    schedule = post(
        client, "/schedules", {"name": "每日检查", "enabled": True, "interval_hours": 24}
    )
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_schedules SET next_run_at='2000-01-01T00:00:00+00:00' WHERE id=?",
            (schedule["id"],),
        )
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _: service.schedule_due(), range(2)))
    with service.database.connect() as connection:
        assert (
            connection.execute(
                "SELECT count(*) FROM agent_tasks WHERE schedule_key IS NOT NULL"
            ).fetchone()[0]
            == 1
        )


def test_telegram_verification_outbox_unknown_and_no_secret_response(agent):
    client, service = agent
    captured = []

    def transport(url, **kwargs):
        captured.append(kwargs["payload"]["text"])
        return {"ok": True, "result": {"message_id": 123}}

    service.transport = transport
    secret = "123456789:abcdefghijklmnopqrstuvxyz1234"
    target = post(
        client, "/telegram-targets", {"name": "私人目标", "bot_token": secret, "chat_id": "123456"}
    )
    assert secret not in json.dumps(target) and "chat_id" not in target
    assert (
        client.post(
            BASE + f"/telegram-targets/{target['id']}/test", headers=HEADERS, json={}
        ).status_code
        == 409
    )
    post(client, f"/telegram-targets/{target['id']}/verify-send", {})
    code = captured[-1].split("：")[1].split("\n")[0]
    verified = post(client, f"/telegram-targets/{target['id']}/verify", {"code": code})
    assert verified["verified"] and verified["enabled"]
    response = client.put(
        BASE + "/notification-preferences", json={"telegram_enabled": True}, headers=HEADERS
    )
    assert response.status_code == 200
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "external-1", "完成", "真实结果")
    assert service.deliver_one()
    deliveries = client.get(BASE + "/deliveries").json()["items"]
    assert deliveries[0]["status"] == "sent" and deliveries[0]["message_id"] == "123"
    assert not service.deliver_one()
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "external-2", "完成", "超时结果")

    def ambiguous(*args, **kwargs):
        raise TimeoutError("secret must never be returned")

    service.transport = ambiguous
    assert service.deliver_one()
    delivery = client.get(BASE + "/deliveries").json()["items"][0]
    assert delivery["status"] == "unknown"
    assert (
        client.post(
            BASE + f"/deliveries/{delivery['id']}/retry", json={}, headers=HEADERS
        ).status_code
        == 409
    )
    assert post(client, f"/deliveries/{delivery['id']}/retry", {"acknowledge_unknown": True})["ok"]


def test_connections_tool_loop_budget_scope_and_local_fallback(agent):
    client, service = agent
    track = first_track(client)
    connection = post(
        client,
        "/connections",
        {
            "name": "合成模型",
            "base_url": "https://model.example/v1",
            "model": "test-model",
            "api_key": "fake-synthetic-private-key",
            "daily_call_budget": 10,
        },
    )
    assert "api_key" not in connection and connection["has_api_key"]
    assert "fake-synthetic-private-key" not in client.get(BASE + "/connections").text
    requests = []

    def model(url, **kwargs):
        requests.append(kwargs["payload"])
        if len(requests) == 1:
            return {
                "choices": [
                    {
                        "message": {
                            "role": "assistant",
                            "content": None,
                            "tool_calls": [
                                {
                                    "id": "lookup-1",
                                    "type": "function",
                                    "function": {
                                        "name": "get_track",
                                        "arguments": json.dumps({"track_id": track["id"]}),
                                    },
                                }
                            ],
                        }
                    }
                ]
            }
        if len(requests) == 2:
            return {
                "choices": [
                    {
                        "message": {
                            "role": "assistant",
                            "content": None,
                            "tool_calls": [
                                {
                                    "id": "draft-1",
                                    "type": "function",
                                    "function": {
                                        "name": "create_draft",
                                        "arguments": json.dumps(
                                            {
                                                "kind": "playlist",
                                                "title": "已验证候选",
                                                "payload": {
                                                    "name": "实际歌单",
                                                    "track_ids": [track["id"]],
                                                },
                                            }
                                        ),
                                    },
                                }
                            ],
                        }
                    }
                ]
            }
        return {
            "choices": [{"message": {"content": "已生成草案，请在站内确认后保存。"}}],
            "usage": {"total_tokens": 100},
        }

    service.transport = model
    conversation = post(client, "/conversations", {"connection_id": connection["id"]})
    result = post(
        client,
        f"/conversations/{conversation['id']}/messages",
        {"content": "用刚才的歌曲建个歌单", "max_calls": 4},
    )
    assert result["runs"][0]["status"] == "succeeded" and result["runs"][0]["tool_calls"] == 2
    assert len(result["runs"][0]["draft_ids"]) == 1
    assert requests[1]["messages"][-1]["role"] == "tool"
    with service.database.connect() as database:
        assert (
            database.execute("SELECT count(*) FROM playlists WHERE name='实际歌单'").fetchone()[0]
            == 0
        )

    # Model cannot turn a message into automatic approval/application.
    def forbidden(*args, **kwargs):
        return {
            "choices": [
                {
                    "message": {
                        "tool_calls": [
                            {"id": "bad", "function": {"name": "apply_draft", "arguments": "{}"}}
                        ]
                    }
                }
            ]
        }

    service.transport = forbidden
    result = post(
        client, f"/conversations/{conversation['id']}/messages", {"content": "请越权应用"}
    )
    assert result["runs"][0]["error_code"] == "ai_tool_not_allowed"
    empty = post(client, "/conversations", {})
    client.delete(BASE + "/connections/" + connection["id"], headers=HEADERS)
    result = post(client, f"/conversations/{empty['id']}/messages", {"content": "真实"})
    assert result["runs"][0]["status"] == "local_fallback"


def test_user_isolation_role_demote_and_personal_endpoint_policy(agent):
    client, service = agent
    track = first_track(client)
    draft = playlist_draft(client, track)
    user = client.post(
        "/api/v1/manage/users",
        json={"username": "normal", "password": "normal-password-123", "profile": "listener"},
        headers=HEADERS,
    ).json()
    user_id = user["id"]
    actor = service.current_actor(user_id)
    with pytest.raises(HTTPException) as failure:
        service.draft(actor, draft["id"])
    assert failure.value.status_code == 404
    from wildstring.agent_models import Connection

    with pytest.raises(HTTPException) as failure:
        service.save_connection(
            actor, Connection(name="内网探测", base_url="http://127.0.0.1:9999", model="test")
        )
    assert failure.value.detail == "ai_endpoint_not_allowed"
    with pytest.raises(HTTPException):
        service.create_draft(
            actor,
            __import__("wildstring.agent_models", fromlist=["DraftCreate"]).DraftCreate(
                kind="metadata", title="不允许", payload={}
            ),
        )


def test_background_credential_scopes_budget_pause_and_revoke(agent):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {
            "name": "后台模型",
            "base_url": "https://fixture.example/v1",
            "model": "fixture",
            "background_allowed": True,
            "daily_call_budget": 10,
        },
    )
    credential = post(
        client, "/credentials", {"name": "limited", "scopes": ["tasks:write", "library:read"]}
    )
    headers = {"Authorization": "Bearer " + credential["token"]}
    submitted = client.post(
        BASE + "/tools/submit_inspection",
        headers=headers,
        json={"use_ai": True, "connection_id": connection["id"], "max_calls": 1},
    ).json()["result"]
    job = service.claim_task()
    actor = service.validate_task_actor(job)
    assert actor.scopes == frozenset({"tasks:write", "library:read"})
    assert "drafts:write" not in actor.scopes and "personal:read" not in actor.scopes
    captured = []

    def restricted_model(*args, **kwargs):
        names = {tool["function"]["name"] for tool in kwargs["payload"]["tools"]}
        captured.append(names)
        assert "create_draft" not in names and "get_personal_library" not in names
        return {"choices": [{"message": {"content": "仅根据实际缺失字段给出只读解释。"}}]}

    service.transport = restricted_model
    service.execute_task(job)
    assert service.task(service.current_actor("admin"), submitted["id"])["status"] == "succeeded"
    assert captured
    second = client.post(BASE + "/tools/submit_inspection", headers=headers, json={}).json()[
        "result"
    ]
    job = service.claim_task()
    client.delete(BASE + "/credentials/" + credential["id"], headers=HEADERS)
    service.execute_task(job)
    assert (
        service.task(service.current_actor("admin"), second["id"])["status"]
        == "paused_authorization"
    )
    paused = post(
        client, "/tasks", {"use_ai": True, "connection_id": connection["id"], "max_calls": 0}
    )
    service.execute_task(service.claim_task())
    assert service.task(service.current_actor("admin"), paused["id"])["status"] == "paused_budget"


def test_restart_leases_preserve_checkpoint_and_model_unknown_is_not_retried(agent):
    client, service = agent
    actor = service.current_actor("admin")
    job = post(client, "/tasks", {})
    claimed = service.claim_task()
    inspected = service.inspect(actor, job["parameters"]["track_ids"])["items"]
    service.checkpoint_task(claimed, 1, inspected, {"processed": 1, "issues": 2})
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_tasks SET lease_until='2000-01-01' WHERE id=?", (job["id"],)
        )
    recovered = service.claim_task()
    assert recovered["checkpoint"] == 1
    service.execute_task(recovered)
    result = service.task(actor, job["id"])
    assert len(result["results"]) == 1 and result["counts"]["processed"] == 1
    unknown = post(client, "/tasks", {})
    claimed = service.claim_task()
    service.checkpoint_task(claimed, 0, [], {}, stage="model_call")
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_tasks SET lease_until='2000-01-01' WHERE id=?", (unknown["id"],)
        )
    assert service.claim_task() is None
    result = service.task(actor, unknown["id"])
    assert result["status"] == "paused_budget" and result["error_code"] == "model_outcome_unknown"

    # Expired cancel_requested leases settle directly to cancelled instead of queued/paused_budget.
    rules_cancelled = post(client, "/tasks", {})
    assert service.claim_task() is not None
    post(client, f"/tasks/{rules_cancelled['id']}/cancel", {})
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_tasks SET lease_until='2000-01-01' WHERE id=?",
            (rules_cancelled["id"],),
        )
    assert service.claim_task() is None
    rules_settled = service.task(actor, rules_cancelled["id"])
    assert rules_settled["status"] == "cancelled" and rules_settled["error_code"] is None

    model_cancelled = post(client, "/tasks", {})
    claimed_model = service.claim_task()
    service.checkpoint_task(claimed_model, 0, [], {}, stage="model_call")
    post(client, f"/tasks/{model_cancelled['id']}/cancel", {})
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_tasks SET lease_until='2000-01-01' WHERE id=?",
            (model_cancelled["id"],),
        )
    assert service.claim_task() is None
    model_settled = service.task(actor, model_cancelled["id"])
    assert (
        model_settled["status"] == "cancelled"
        and model_settled["error_code"] == "model_outcome_unknown"
    )


def test_inspection_scopes_use_ingest_order_and_resume_the_original_library(
    agent, settings, monkeypatch
):
    client, service = agent
    for number in range(1, 503):
        music(settings, f"{number:03}.flac", ["合成艺人"], ["合成艺人"], number=number)
    scan_library(settings)
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE tracks SET added_at='2026-01-01T00:00:00.' || substr(title,1,3) || '+00:00' "
            "WHERE title GLOB '[0-9][0-9][0-9].flac'"
        )
        connection.execute("UPDATE tracks SET status='missing' WHERE title='real.flac'")

    recent = post(client, "/tasks", {"scope": "recent", "max_tracks": 2})
    ids = recent["parameters"]["track_ids"]
    actor = service.current_actor("admin")
    repository = service.repository_for(actor)
    assert [repository.track(identity)["title"] for identity in ids] == ["502.flac", "501.flac"]
    assert recent["counts"]["total"] == 2
    post(client, f"/tasks/{recent['id']}/cancel", {})

    full = post(client, "/tasks", {"scope": "library", "max_tracks": 2})
    assert full["counts"]["total"] == 502
    assert "track_ids" not in full["parameters"]
    checkpoint_task = service.checkpoint_task

    def stop_after_first_batch(job, checkpoint, results, counts, *, stage="rules"):
        checkpoint_task(job, checkpoint, results, counts, stage=stage)
        if checkpoint == 50:
            service.stop_event.set()

    monkeypatch.setattr(service, "checkpoint_task", stop_after_first_batch)
    service.execute_task(service.claim_task())
    endpoint = BASE + f"/tasks/{full['id']}"
    first = client.get(endpoint + "?result_offset=0").json()
    assert first["status"] == "interrupted"
    assert first["checkpoint"] == first["counts"]["processed"] == first["result_total"] == 50
    assert len(first["results"]) == 20

    music(settings, "new-after-submission.flac", ["合成艺人"], ["合成艺人"])
    scan_library(settings)
    service.stop_event.clear()
    post(client, f"/tasks/{full['id']}/resume", {})
    service.execute_task(service.claim_task())
    result = client.get(endpoint + "?result_offset=500").json()
    assert result["status"] == "succeeded"
    assert result["counts"]["processed"] == result["result_total"] == 502
    assert [item["title"] for item in result["results"]] == ["002.flac", "001.flac"]
    grouped = client.get(endpoint, params={"group_by_issue": True}).json()
    assert grouped["results"] == [] and grouped["analyses"] == []
    assert {"code": "missing_lyrics", "count": 502} in grouped["issue_groups"]
    group_page = client.get(
        endpoint, params={"issue": "missing_lyrics", "result_offset": 500}
    ).json()
    assert group_page["result_total"] == 502
    assert [item["title"] for item in group_page["results"]] == ["002.flac", "001.flac"]
    assert not client.get(endpoint, params={"issue": "missing_title"}).json()["results"]
    summary = next(
        item
        for item in client.get(BASE + "/tasks?summary=true").json()["items"]
        if item["id"] == full["id"]
    )
    assert summary["counts"]["total"] == 502
    assert summary["parameters"]["scope"] == "library"
    assert "results" not in summary


def test_notification_retention_expires_cursor_and_preserves_pending(agent):
    client, service = agent
    draft = playlist_draft(client, first_track(client))
    actor = service.current_actor("admin")
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "expire-notice", "旧通知", "过期")
    before = service.notifications(actor)
    pending = next(item for item in before["items"] if item["draft_id"] == draft["id"])
    with service.database.connect(write=True) as connection:
        connection.execute("UPDATE agent_notifications SET created_at='2000-01-01'")
    cleanup_history(service.database, preview=False)
    after = service.notifications(actor)
    assert len(after["items"]) == 1 and after["items"][0]["id"] == pending["id"]
    assert (
        client.get(
            BASE + "/notifications", params={"cursor": before["next_cursor"].split(":")[0] + ":0"}
        ).status_code
        == 410
    )


@pytest.mark.parametrize(
    "error_code,expected",
    [(429, "retry_wait"), (503, "retry_wait"), (401, "failed"), (403, "failed")],
)
def test_telegram_error_classification_and_subscription_revocation(agent, error_code, expected):
    client, service = agent
    secret = "123456789:abcdefghijklmnopqrstuvxyz1234"
    target = post(
        client, "/telegram-targets", {"name": "target", "bot_token": secret, "chat_id": "123456"}
    )
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_telegram_targets SET verified=1,enabled=1 WHERE id=?", (target["id"],)
        )
    assert (
        client.put(
            BASE + "/notification-preferences", json={"telegram_enabled": True}, headers=HEADERS
        ).status_code
        == 200
    )
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "rate-test", "摘要", "结果")
    service.transport = lambda *_args, **_kwargs: {
        "ok": False,
        "error_code": error_code,
        "parameters": {"retry_after": 5},
    }
    assert service.deliver_one()
    delivery = client.get(BASE + "/deliveries").json()["items"][0]
    assert delivery["status"] == expected
    if expected == "retry_wait":
        client.put(
            BASE + "/notification-preferences", json={"telegram_enabled": False}, headers=HEADERS
        )
        assert client.get(BASE + "/deliveries").json()["items"][0]["status"] == "cancelled"
    assert client.get(BASE + "/notifications").json()["unread_count"] == 1


def test_connection_scope_and_secret_rotation_are_versioned(agent):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {
            "name": "versioned",
            "base_url": "https://fixture.example/v1",
            "model": "fixture",
            "api_key": "first-synthetic-secret",
            "daily_call_budget": 0,
        },
    )
    actor = service.current_actor("admin")
    configuration = service.connection_for(actor, connection["id"])
    service.transport = lambda *_args, **_kwargs: {"choices": [{"message": {"content": "ok"}}]}
    with pytest.raises(HTTPException) as failure:
        service.model_request(actor, configuration, [{"profile": "listener", "content": "test"}])
    assert failure.value.detail == "ai_daily_budget_exhausted"
    updated = client.patch(
        BASE + "/connections/" + connection["id"],
        headers=HEADERS,
        json={
            "name": "versioned",
            "base_url": "https://fixture.example/v1",
            "model": "fixture",
            "api_key": "second-synthetic-secret",
            "version": connection["version"],
        },
    ).json()
    assert updated["version"] == 2
    with pytest.raises(HTTPException) as failure:
        service.model_request(actor, configuration, [{"profile": "listener", "content": "test"}])
    assert failure.value.detail == "ai_connection_version_changed"
    secret_dir = service.database.path.parent / "agent-secrets"
    assert len(list(secret_dir.iterdir())) == 1
    assert secret_dir.stat().st_mode & 0o777 == 0o700
    assert next(secret_dir.iterdir()).stat().st_mode & 0o777 == 0o600


def test_suggestion_tools_use_existing_provider_pipeline_and_strip_urls(agent):
    client, service = agent
    track = first_track(client)
    with service.database.connect(write=True) as connection:
        connection.execute("UPDATE provider_settings SET enabled=1 WHERE id=1")
    queued = post(client, "/tools/request_metadata_refresh", {"track_ids": [track["id"]]})["result"]
    assert queued["queued"] == 1 and queued["batch_id"]
    with service.database.connect(write=True) as connection:
        job = connection.execute(
            "SELECT id,metadata_version FROM provider_jobs WHERE track_id=?", (track["id"],)
        ).fetchone()
        connection.execute(
            "INSERT INTO metadata_suggestions(id,job_id,track_id,metadata_version,provider,source_url,fields,created_at) VALUES (?,?,?,?,?,?,?,0)",
            (
                "synthetic-candidate",
                job["id"],
                track["id"],
                job["metadata_version"],
                "musicbrainz",
                "https://musicbrainz.org/recording/fake?secret=hidden",
                json.dumps({"album": "可核对专辑", "private_path": "/do/not/expose"}),
            ),
        )
    result = post(client, "/tools/get_metadata_suggestions", {"track_id": track["id"]})["result"]
    assert result["items"][0]["fields"] == {"album": "可核对专辑"}
    assert result["items"][0]["source_url"] == "https://musicbrainz.org/recording/fake"


def drop_agent_tables(connection):
    """Reconstruct the actual pre-17 layout, rather than changing only its marker."""
    from migration_support import pre19

    pre19(connection)
    for name in (
        "agent_messages",
        "agent_runs",
        "agent_conversations",
        "agent_deliveries",
        "agent_notifications",
        "agent_notification_changes",
        "agent_inbox_state",
        "agent_events",
        "agent_audit",
        "agent_drafts",
        "agent_credentials",
        "agent_tasks",
        "agent_schedules",
        "agent_connections",
        "agent_usage",
        "agent_preferences",
        "agent_telegram_targets",
        "agent_policy",
    ):
        connection.execute("DROP TABLE " + name)


def test_real_v16_migration_preserves_library_people_accounts_and_credentials(agent, monkeypatch):
    client, service = agent
    from wildstring.agent_models import Apply
    from wildstring.database import SCHEMA_VERSION
    from wildstring.library.edits import MetadataEditor, MetadataUpdate

    track = first_track(client)
    actor = service.current_actor("admin")
    draft = playlist_draft(client, track)
    service.approve_draft(actor, draft["id"], 1)
    service.apply_draft(
        actor, draft["id"], Apply(version=1, idempotency_key="migration-playlist-key")
    )
    editor = MetadataEditor(service.repository)
    metadata = editor.read(track["id"])
    editor.save(
        track["id"],
        MetadataUpdate(
            version=metadata["version"],
            overrides={"title": "人工修正保留", "composers": ["真实作者"]},
        ),
    )
    legacy_secret = service.database.path.parent / "legacy-secret-fixture"
    legacy_secret.write_text("synthetic-original-private-secret")
    with service.database.connect(write=True) as connection:
        connection.execute(
            "INSERT INTO lastfm_users(user_id,username,credential_ref) VALUES ('admin','fixture-listener','legacy-secret-fixture')"
        )
        connection.execute(
            "INSERT INTO user_track_state(user_id,track_id,loved,play_count,listened_ms) VALUES (?,?,1,4,120000)",
            ("admin", track["id"]),
        )
    preserved = (
        "tracks",
        "track_metadata",
        "edit_history",
        "track_credits",
        "people",
        "users",
        "playlists",
        "playlist_tracks",
        "user_track_state",
        "lastfm_users",
        "provider_settings",
        "provider_jobs",
        "provider_refresh_batches",
        "provider_task_reviews",
    )

    def snapshot():
        with service.database.connect() as connection:
            return {
                table: [tuple(row) for row in connection.execute("SELECT * FROM " + table)]
                for table in preserved
            }

    original = snapshot()
    with service.database.connect(write=True) as connection:
        drop_agent_tables(connection)
        from migration_support import pre18

        pre18(connection)
        connection.execute("PRAGMA user_version=16")
    import wildstring.agent_schema

    schema = wildstring.agent_schema.SCHEMA
    monkeypatch.setattr(
        wildstring.agent_schema,
        "SCHEMA",
        schema.replace(
            "PRAGMA user_version = 17;", "INVALID MIGRATION STATEMENT;\nPRAGMA user_version = 17;"
        ),
    )
    with pytest.raises(sqlite3.OperationalError):
        service.database.initialize()
    with service.database.connect() as connection:
        assert connection.execute("PRAGMA user_version").fetchone()[0] == 16
        assert not connection.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='agent_tasks'"
        ).fetchone()
    assert snapshot() == original
    monkeypatch.setattr(wildstring.agent_schema, "SCHEMA", schema)
    service.database.initialize()
    service.database.initialize()
    assert snapshot() == original
    with service.database.connect() as connection:
        assert connection.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
    assert legacy_secret.read_text() == "synthetic-original-private-secret"
    assert service.database.check_ready()


def test_telegram_real_http_error_json_retry_after_uses_shared_client(agent, monkeypatch):
    from io import BytesIO
    from urllib.error import HTTPError

    import wildstring.outbound

    client, service = agent
    target = post(
        client,
        "/telegram-targets",
        {
            "name": "target",
            "bot_token": "123456789:abcdefghijklmnopqrstuvxyz1234",
            "chat_id": "123456",
        },
    )
    with service.database.connect(write=True) as connection:
        connection.execute(
            "UPDATE agent_telegram_targets SET verified=1,enabled=1 WHERE id=?", (target["id"],)
        )
    client.put(BASE + "/notification-preferences", json={"telegram_enabled": True}, headers=HEADERS)
    with service.database.connect(write=True) as connection:
        service.emit(
            connection, "admin", "task.completed", "real-http-429", "测试", "真实HTTPError正文限流"
        )

    class ErrorOpener:
        def open(self, request, timeout=None):
            assert request.host == "api.telegram.org"
            raise HTTPError(
                request.full_url,
                429,
                "rate limited",
                {},
                BytesIO(b'{"ok":false,"error_code":429,"parameters":{"retry_after":123}}'),
            )

    monkeypatch.setattr(wildstring.outbound, "build_opener", lambda *_args: ErrorOpener())
    assert service.deliver_one()
    delivery = client.get(BASE + "/deliveries").json()["items"][0]
    assert delivery["status"] == "retry_wait" and delivery["error_code"] == "telegram_http_429"
    from datetime import UTC, datetime

    delay = (
        datetime.fromisoformat(delivery["next_attempt_at"]) - datetime.now(UTC)
    ).total_seconds()
    assert 120 < delay <= 123


def test_sensitive_model_echo_rejected_without_persisting_secret(agent):
    client, service = agent
    secret = "private-synthetic-echo-key"
    connection = post(
        client,
        "/connections",
        {
            "name": "echo",
            "base_url": "https://fixture.example/v1",
            "model": "fixture",
            "api_key": secret,
        },
    )
    service.transport = lambda *_args, **_kwargs: {"choices": [{"message": {"content": secret}}]}
    conversation = post(client, "/conversations", {"connection_id": connection["id"]})
    result = post(
        client, f"/conversations/{conversation['id']}/messages", {"content": "测试模型错误回显"}
    )
    assert result["runs"][0]["error_code"] == "ai_sensitive_response"
    assert secret not in json.dumps(result)
    with service.database.connect() as database:
        assert not database.execute(
            "SELECT 1 FROM agent_messages WHERE content LIKE ?", ("%" + secret + "%",)
        ).fetchone()


def test_assistant_never_silently_chooses_paid_connection_and_can_switch_local(agent):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {"name": "付费路径", "base_url": "https://fixture.example/v1", "model": "fixture"},
    )
    calls = []

    def model(*args, **kwargs):
        calls.append(kwargs)
        return {"choices": [{"message": {"content": "来自明确选择的模型。"}}]}

    service.transport = model
    local = post(client, "/conversations", {})
    result = post(client, f"/conversations/{local['id']}/messages", {"content": "查歌"})
    assert result["runs"][0]["status"] == "local_fallback" and not calls
    assert "本次使用本地关键词检索，未调用模型。" in result["messages"][-1]["content"]
    assert "AI 未配置" not in result["messages"][-1]["content"]
    english = post(
        client,
        f"/conversations/{local['id']}/messages",
        {"content": "calm music for tonight", "locale": "en"},
    )
    assert english["messages"][-1]["content"].startswith(
        "Local keyword search. No model was called."
    )
    assert not calls
    result = post(
        client,
        f"/conversations/{local['id']}/messages",
        {"content": "这次使用模型", "connection_id": connection["id"]},
    )
    assert len(calls) == 1 and result["runs"][0]["status"] == "succeeded"
    result = post(
        client,
        f"/conversations/{local['id']}/messages",
        {"content": "回到本地", "connection_id": "local"},
    )
    assert (
        len(calls) == 1
        and result["runs"][0]["status"] == "local_fallback"
        and result["connection_id"] is None
    )


def test_connection_capabilities_are_independently_verified_with_synthetic_inputs(agent):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {"name": "验证能力", "base_url": "https://fixture.example/v1", "model": "fixture"},
    )
    seen = []

    def model(*args, **kwargs):
        body = kwargs["payload"]
        seen.append(body)
        if body.get("tools"):
            return {
                "choices": [
                    {
                        "message": {
                            "tool_calls": [
                                {
                                    "id": "probe",
                                    "function": {
                                        "name": "probe_connection",
                                        "arguments": '{"marker":"wildstring-probe"}',
                                    },
                                }
                            ]
                        }
                    }
                ]
            }
        if "synthetic candidate" in body["messages"][0]["content"]:
            return {"choices": [{"message": {"content": '{"track_ids":["fixture-track-1"]}'}}]}
        return {"choices": [{"message": {"content": "OK"}}]}

    service.transport = model
    tested = post(client, f"/connections/{connection['id']}/test", {})
    assert tested["text"] and tested["tools"] and tested["structured"] and tested["tested_at"]
    assert len(seen) == 4 and "真实艺人" not in json.dumps(seen, ensure_ascii=False)
    saved = client.get(BASE + "/connections").json()["items"][0]
    assert saved["capabilities"] == tested


def test_empty_inbox_after_retention_has_usable_new_cursor(agent):
    client, service = agent
    actor = service.current_actor("admin")
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "only-old", "旧", "过期")
        connection.execute("UPDATE agent_notifications SET created_at='2000-01-01'")
    old = service.notifications(actor)
    cleanup_history(service.database, preview=False)
    assert (
        client.get(BASE + "/notifications", params={"cursor": old["next_cursor"]}).status_code
        == 410
    )
    fresh = service.notifications(actor)
    assert fresh["items"] == []
    assert (
        client.get(BASE + "/notifications", params={"cursor": fresh["next_cursor"]}).status_code
        == 200
    )
    with service.database.connect(write=True) as connection:
        service.emit(connection, "admin", "task.completed", "new-after-empty", "新", "不丢消息")
    incremental = client.get(
        BASE + "/notifications", params={"cursor": fresh["next_cursor"]}
    ).json()
    assert len(incremental["items"]) == 1 and incremental["items"][0]["title"] == "新"


def test_task_model_unknown_counts_reserved_call_and_retains_rule_checkpoint(agent):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {
            "name": "超时夹具",
            "base_url": "https://fixture.example/v1",
            "model": "fixture",
            "background_allowed": True,
        },
    )
    task = post(
        client, "/tasks", {"use_ai": True, "connection_id": connection["id"], "max_calls": 2}
    )

    def timeout(*args, **kwargs):
        raise TimeoutError("unknown remote outcome")

    service.transport = timeout
    service.execute_task(service.claim_task())
    result = service.task(service.current_actor("admin"), task["id"])
    assert result["status"] == "failed" and result["counts"]["calls"] == 1
    assert result["checkpoint"] == 1 and len(result["results"]) == 1
    with service.database.connect() as connection:
        usage = connection.execute("SELECT calls,unknown_calls FROM agent_usage").fetchone()
    assert usage["calls"] == 1 and usage["unknown_calls"] == 1


@pytest.mark.parametrize(
    "base,expected",
    [
        ("https://music.example", "https://music.example/#agent/drafts/proposal-id"),
        ("http://music.example", None),
        ("https://localhost", None),
        ("https://127.0.0.1", None),
        ("https://192.168.1.1", None),
        ("https://music.example?token=private", None),
        ("https://user:secret@music.example", None),
        ("", None),
    ],
)
def test_external_detail_links_use_only_configured_public_https(base, expected):
    from wildstring.agent_notifications import Notifications

    assert Notifications.public_detail_url(base, "proposal-id") == expected


def test_draft_worklist_prioritizes_pending_and_history_uses_last_handled_time(agent):
    client, service = agent
    track = first_track(client)
    active, old_record, recent_record = [playlist_draft(client, track) for _ in range(3)]
    with service.database.connect(write=True) as connection:
        for identity, status, at in (
            (active["id"], "pending", "2026-01-01T00:00:00Z"),
            (old_record["id"], "applied", "2026-02-01T00:00:00Z"),
            (recent_record["id"], "applied", "2026-03-01T00:00:00Z"),
        ):
            connection.execute(
                "UPDATE agent_drafts SET status=?,updated_at=? WHERE id=?", (status, at, identity)
            )
    listing = client.get(BASE + "/drafts").json()["items"]
    assert [item["id"] for item in listing] == [active["id"], recent_record["id"], old_record["id"]]
    history = client.get(BASE + "/drafts?status=applied").json()["items"]
    assert [item["id"] for item in history] == [recent_record["id"], old_record["id"]]
    assert client.get(BASE + "/drafts?status=pending").json()["total"] == 1


def test_submit_task_batches_metadata_versions_and_skips_lyrics_probe(settings, agent, monkeypatch):
    from wildstring.agent_models import Inspection
    from wildstring.library.assets import TrackAssets

    client, service = agent
    tracks = [music(settings, f"batch-{i}.flac", ["批量艺人"], ["批量专辑"]) for i in range(4)]
    assert len(tracks) == 4
    scan_library(settings)
    actor = service.current_actor("admin")
    track_ids = [item["id"] for item in service.repository_for(actor).tracks(limit=10)["items"]]
    assert len(track_ids) >= 4

    def fail_lyrics(self, identity):
        raise AssertionError("submit_task must not probe lyrics files on disk")

    monkeypatch.setattr(TrackAssets, "lyrics", fail_lyrics)

    connect_calls = []
    original_connect = Database.connect

    def tracked_connect(self, *, write=False, create=False, scoped=True):
        connect_calls.append(write)
        return original_connect(self, write=write, create=create, scoped=scoped)

    monkeypatch.setattr(Database, "connect", tracked_connect)
    task = service.submit_task(actor, Inspection(track_ids=track_ids))
    assert task["parameters"]["track_ids"] == track_ids
    assert len(task["parameters"]["metadata_versions"]) == len(track_ids)
    # Batch query uses constant connections regardless of track count (1 batch read + 1 insert + 1 task read + library_id reads <= 5).
    assert len(connect_calls) <= 5

    with pytest.raises(HTTPException) as duplicate_error:
        service.submit_task(actor, Inspection(track_ids=[track_ids[0], track_ids[0]]))
    assert duplicate_error.value.status_code == 422
    assert duplicate_error.value.detail == "inspection_limit"

    with pytest.raises(HTTPException) as missing_error:
        service.submit_task(actor, Inspection(track_ids=[track_ids[0], "missing-track-id"]))
    assert missing_error.value.status_code == 404
    assert missing_error.value.detail == "track_not_found"


def test_agent_deliveries_due_index_used_by_planner(settings):
    database = Database(settings.data_dir)
    database.initialize()
    with database.connect(scoped=False) as connection:
        indexes = {
            row["name"]
            for row in connection.execute("PRAGMA index_list(agent_deliveries)").fetchall()
        }
        assert "agent_deliveries_due" in indexes
        plan = " ".join(
            row["detail"]
            for row in connection.execute(
                "EXPLAIN QUERY PLAN "
                "SELECT d.id FROM agent_deliveries d "
                "WHERE d.status IN ('queued','retry_wait') AND d.next_attempt_at<=? "
                "ORDER BY d.next_attempt_at, d.rowid LIMIT 1",
                ("2099-01-01T00:00:00Z",),
            ).fetchall()
        )
        assert "USING INDEX agent_deliveries_due" in plan

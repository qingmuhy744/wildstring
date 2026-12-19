"""Conversation management is account-scoped and leaves independent drafts intact."""

import json

from fastapi import HTTPException
from test_agent_platform import BASE, HEADERS, first_track, playlist_draft, post
from test_agent_platform import agent as agent


def chat(agent, title="新对话"):
    client, service = agent
    connection = post(
        client,
        "/connections",
        {"name": "history", "base_url": "https://fixture.invalid", "model": "mock"},
    )
    service.transport = lambda *a, **kw: {"choices": [{"message": {"content": "合成回答"}}]}
    return post(client, "/conversations", {"title": title, "connection_id": connection["id"]})


def test_rename_history_preserves_messages_and_only_accepts_valid_title(agent):
    client, _ = agent
    conversation = chat(agent, "旧标题")
    path = "/conversations/" + conversation["id"]
    original = post(client, path + "/messages", {"content": "真实"})
    renamed = client.patch(BASE + path, headers=HEADERS, json={"title": "  许嵩收藏  "})
    assert renamed.status_code == 200
    result = renamed.json()
    assert result["title"] == "许嵩收藏"
    assert result["messages"] == original["messages"]
    assert result["runs"] == original["runs"]
    assert result["connection_id"] == original["connection_id"]
    assert client.get(BASE + "/conversations").json()["items"][0]["title"] == "许嵩收藏"
    for invalid in [
        {"title": "   "},
        {"title": "a" * 201},
        {"title": "别名", "connection_id": "legacy"},
    ]:
        assert client.patch(BASE + path, headers=HEADERS, json=invalid).status_code == 422
    assert client.get(BASE + path).json()["title"] == "许嵩收藏"


def test_delete_history_blocks_running_reply_and_keeps_other_history_and_drafts(agent):
    client, service = agent
    draft = playlist_draft(client, first_track(client))
    conversation = chat(agent, "待删除")
    other = post(client, "/conversations", {"title": "保留"})
    path = "/conversations/" + conversation["id"]
    result = post(client, path + "/messages", {"content": "真实"})
    run = result["runs"][0]
    with service.database.connect(write=True) as db:
        db.execute(
            "UPDATE agent_runs SET status='running',draft_ids=? WHERE id=?",
            (json.dumps([draft["id"]]), run["id"]),
        )
    running = client.get(BASE + path).json()["messages"]
    assert running[-1]["partial"]
    denied = client.delete(BASE + path, headers=HEADERS)
    assert denied.status_code == 409 and denied.json()["detail"] == "conversation_busy"
    assert client.get(BASE + path).json()["messages"] == running
    with service.database.connect(write=True) as db:
        db.execute("UPDATE agent_runs SET status='succeeded' WHERE id=?", (run["id"],))
    deletion_response = client.delete(BASE + path, headers=HEADERS)
    assert deletion_response.status_code == 200
    assert client.get(BASE + path).status_code == 404
    assert client.get(BASE + "/conversations/" + other["id"]).status_code == 200
    assert client.get(BASE + "/drafts/" + draft["id"]).json()["status"] == "pending"
    with service.database.connect() as db:
        assert (
            db.execute(
                "SELECT count(*) FROM agent_messages WHERE conversation_id=?", (conversation["id"],)
            ).fetchone()[0]
            == 0
        )
        assert (
            db.execute(
                "SELECT count(*) FROM agent_runs WHERE conversation_id=?", (conversation["id"],)
            ).fetchone()[0]
            == 0
        )


def test_user_cannot_rename_or_delete_another_users_history(agent):
    client, service = agent
    conversation = post(client, "/conversations", {"title": "管理员历史"})
    path = BASE + "/conversations/" + conversation["id"]
    user = client.post(
        "/api/v1/manage/users",
        headers=HEADERS,
        json={"username": "reader", "password": "reader-password-123", "profile": "listener"},
    )
    assert user.status_code == 201
    client.cookies.clear()
    assert (
        client.post(
            "/api/v1/auth/login",
            headers=HEADERS,
            json={"username": "reader", "password": "reader-password-123"},
        ).status_code
        == 200
    )
    assert client.patch(path, headers=HEADERS, json={"title": "不应改名"}).status_code == 404
    client.delete(path, headers=HEADERS)
    assert (
        service.conversation(service.current_actor("admin"), conversation["id"])["title"]
        == "管理员历史"
    )
    own = post(client, "/conversations", {"title": "本人历史"})
    assert (
        client.patch(
            BASE + "/conversations/" + own["id"], headers=HEADERS, json={"title": "本人的新标题"}
        ).status_code
        == 200
    )


def test_first_message_summarizes_title_once_and_preserves_it_until_manual_rename(agent):
    client, _ = agent
    conversation = chat(agent)
    assert conversation["title"] == "新对话"
    path = "/conversations/" + conversation["id"]

    first_turn = post(
        client,
        path + "/messages",
        {"content": "帮我查漏补缺：许嵩全网热门 Top 10 我缺了哪几首？"},
    )
    assert first_turn["title"] == "许嵩全网热门 Top 10 查漏补缺"

    second_turn = post(
        client,
        path + "/messages",
        {"content": "再帮我推荐几首适合夜晚听的摇滚歌曲"},
    )
    assert second_turn["title"] == "许嵩全网热门 Top 10 查漏补缺"

    renamed = client.patch(BASE + path, headers=HEADERS, json={"title": "许嵩与夜晚摇滚"})
    assert renamed.status_code == 200
    assert renamed.json()["title"] == "许嵩与夜晚摇滚"

    third_turn = post(client, path + "/messages", {"content": "继续查找更多专辑"})
    assert third_turn["title"] == "许嵩与夜晚摇滚"


def test_retry_replaces_older_failure_in_place_and_preserves_drafts(agent, monkeypatch):
    client, service = agent
    draft = playlist_draft(client, first_track(client))
    path = "/conversations/" + chat(agent, "历史重试")["id"]
    first = post(client, path + "/messages", {"content": "原提问"})
    latest = post(client, path + "/messages", {"content": "后续提问"})
    original, failed = first["messages"]
    run = first["runs"][0]["id"]
    with service.database.connect(write=True) as db:
        db.execute(
            "UPDATE agent_runs SET status='failed',draft_ids=? WHERE id=?",
            (json.dumps([draft["id"]]), run),
        )
        db.execute("UPDATE agent_messages SET content='旧失败正文' WHERE id=?", (failed["id"],))
        db.execute("INSERT INTO agent_message_sources VALUES (?, '[]')", (failed["id"],))
        db.execute(
            "INSERT INTO agent_web_sources VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (
                "old-source",
                service.current_actor("admin").user_id,
                run,
                "Source",
                "https://example.com/",
                "",
                None,
                failed["created_at"],
            ),
        )
    monkeypatch.setattr(service, "connection_for", lambda *args: {"version": 1, "timeout": 1})
    calls = []

    def answer(actor, configuration, messages, **kwargs):
        calls.extend(messages)
        kwargs["on_text"]({"content": "新回复草稿"})
        return {"content": "新回复", "tool_calls": 0, "draft_ids": []}

    def fail(*args, **kwargs):
        raise HTTPException(502, "ai_connection_failed")

    monkeypatch.setattr(service, "model_loop", fail)
    repeated = post(client, path + f"/runs/{run}/retry", {"connection_id": "test-model"})
    attempt = repeated["runs"][0]
    assert attempt["status"] == "failed"
    assert attempt["draft_ids"] == [draft["id"]]
    assert repeated["messages"][0]["id"] == original["id"]
    assert repeated["messages"][2:] == latest["messages"][2:]

    monkeypatch.setattr(service, "model_loop", answer)
    result = post(client, path + f"/runs/{attempt['id']}/retry", {"connection_id": "test-model"})
    user, assistant, *later = result["messages"]
    assert assistant["content"] == "新回复"
    assert assistant["id"] != failed["id"]
    assert user == {**original, "run_id": assistant["run_id"]}
    assert later == latest["messages"][2:]
    assert result["runs"][0]["draft_ids"] == [draft["id"]]
    assert {item["id"] for item in result["runs"]} == {assistant["run_id"], latest["runs"][0]["id"]}
    assert calls[-1] == {"role": "user", "content": "原提问"}
    assert sum(message["content"] == "原提问" for message in calls) == 1
    assert all("旧失败正文" not in message["content"] for message in calls)
    assert client.get(BASE + "/drafts/" + draft["id"]).json()["status"] == "pending"
    with service.database.connect() as db:
        assert (
            db.execute(
                "SELECT * FROM agent_message_sources WHERE message_id=?", (failed["id"],)
            ).fetchone()
            is None
        )
        assert (
            db.execute("SELECT * FROM agent_web_sources WHERE run_id=?", (run,)).fetchone() is None
        )


def test_retry_rejects_missing_busy_and_ineligible_runs_then_accepts_interrupted(agent):
    client, service = agent
    path = "/conversations/" + chat(agent)["id"]
    original = post(client, path + "/messages", {"content": "待恢复"})
    run_id = original["runs"][0]["id"]
    url = BASE + path + f"/runs/{run_id}/retry"

    def rejected(target, code, detail):
        response = client.post(target, headers=HEADERS, json={})
        assert (response.status_code, response.json()["detail"]) == (code, detail)

    rejected(url, 409, "ai_run_not_retryable")
    rejected(BASE + path + "/runs/missing/retry", 404, "ai_run_not_found")
    rejected(BASE + f"/conversations/missing/runs/{run_id}/retry", 404, "conversation_not_found")
    with service.database.connect(write=True) as db:
        db.execute("UPDATE agent_runs SET status='running' WHERE id=?", (run_id,))
    rejected(url, 409, "conversation_busy")
    with service.database.connect(write=True) as db:
        db.execute("UPDATE agent_runs SET status='interrupted' WHERE id=?", (run_id,))
    assert client.post(url, headers=HEADERS, json={"max_calls": 25}).status_code == 422
    result = post(client, path + f"/runs/{run_id}/retry", {})
    assert result["runs"][0]["status"] == "succeeded"
    assert result["messages"][0]["id"] == original["messages"][0]["id"]
    rejected(url, 404, "ai_run_not_found")
    new_id = result["runs"][0]["id"]
    with service.database.connect(write=True) as db:
        db.execute("UPDATE agent_runs SET status='failed' WHERE id=?", (new_id,))
        db.execute("DELETE FROM agent_messages WHERE id=?", (result["messages"][0]["id"],))
    rejected(BASE + path + f"/runs/{new_id}/retry", 409, "ai_run_not_retryable")

"""Assistant run SSE, replay, and persisted timeline regressions."""

import json
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import pytest
from test_agent_platform import BASE, HEADERS, post
from test_agent_platform import agent as agent
from test_assistant_call_budget import search_message, setup_chat
from test_model_stream import chunk, stream

from wildstring.agent_schema import migrate_run_steps
from wildstring.agent_stream import RunEventBroker, RunTimeline
from wildstring.database import SCHEMA_VERSION
from wildstring.model_protocol import request
from wildstring.outbound import OutboundError


def events(text):
    return [
        (block.splitlines()[0][7:], json.loads(block.splitlines()[1][6:]))
        for block in text.strip().split("\n\n")
        if block.startswith("event: ")
    ]


def test_schema_68_upgrades_existing_run_without_losing_data(agent):
    client, service = agent
    identity, _ = setup_chat(client)
    service.transport = lambda *a, **kw: {"choices": [{"message": {"content": "合成回答"}}]}
    path = f"/conversations/{identity}"
    run = post(client, path + "/messages", {"content": "真实"})["runs"][0]
    run["steps"] = []
    with service.database.connect(write=True) as db:
        db.execute("ALTER TABLE agent_runs DROP COLUMN steps")
        db.execute("PRAGMA user_version = 68")
    service.database.initialize()
    with service.database.connect(write=True) as db:
        migrate_run_steps(db)
        assert db.execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION
        assert (
            db.execute("SELECT steps FROM agent_runs WHERE id=?", (run["id"],)).fetchone()[0]
            == "[]"
        )
    assert client.get(BASE + path).json()["runs"][0] == run


@pytest.mark.parametrize(
    ("effort", "budget", "enabled"),
    [
        ("none", 4096, False),
        ("auto", 2047, False),
        ("auto", 2048, True),
        ("high", 4096, True),
    ],
)
def test_include_thoughts_gate(effort, budget, enabled):
    _, payload = request(
        {
            "model": "gemini-4-hydrogen",
            "options": {
                "protocol": "gemini",
                "reasoning_effort": effort,
                "max_output_tokens": budget,
            },
        },
        [{"role": "user", "content": "Hello"}],
    )
    config = payload["generationConfig"]
    assert config["maxOutputTokens"] == budget
    assert config.get("thinkingConfig", {}).get("includeThoughts", False) is enabled


def test_event_broker_disconnect_heartbeat_and_bounds():
    broker = RunEventBroker(heartbeat=0.001, retention=0)
    run = broker.start("run")
    run.publish("run.started")
    listener = run.frames()
    assert events(next(listener))[0][1]["seq"] == 1
    listener.close()
    timeline = RunTimeline(run)
    for _ in range(60):
        step = timeline.start("thought")
        timeline.finish(step, summary="摘要" * 600)
    assert len(run.snapshot()) <= 48
    assert len(json.dumps(run.snapshot(), ensure_ascii=False).encode()) <= 16384
    listener = run.frames(run.seq)
    assert next(listener) == ": ping\n\n"
    run.publish("run.finished", status="succeeded")
    assert events("".join(listener))[0][0] == "run.finished"
    assert broker.get("run") is None


def test_sse_preflight_replay_and_persisted_steps(agent, monkeypatch):
    client, service = agent
    identity, _ = setup_chat(client)
    path = BASE + f"/conversations/{identity}"
    service.run_events = RunEventBroker(heartbeat=0.01)
    ready, release = threading.Event(), threading.Event()
    headers = HEADERS | {"Accept": "text/event-stream"}

    def transport(*args, on_text, on_thought, **kwargs):
        if kwargs["payload"]["tool_choice"] == "auto":
            on_thought("Considering library results and checking available recordings. ")
            ready.set()
            assert release.wait(5)
            return search_message("find")
        on_thought("Private path /home/fixture/music.flac ")
        on_text("Visible answer")
        return {"choices": [{"message": {"content": "Visible answer"}}]}

    monkeypatch.setattr("wildstring.model_stream.stream_request", transport)
    with ThreadPoolExecutor(max_workers=1) as pool:
        future = pool.submit(
            client.post,
            path + "/messages",
            json={"content": "Find music", "max_calls": 2},
            headers=headers,
        )
        try:
            assert ready.wait(5)
            busy = client.post(path + "/messages", json={"content": "Duplicate"}, headers=headers)
            assert busy.status_code == 409 and busy.json()["detail"] == "conversation_busy"
            running = client.get(path).json()
            assert running["messages"][-1]["content"] == ""
            assert any(step.get("summary") for step in running["runs"][0]["steps"])
            time.sleep(0.03)
        finally:
            release.set()
        result = future.result(timeout=5)
    assert result.headers["content-type"].startswith("text/event-stream")
    assert result.headers["x-accel-buffering"] == "no"
    assert ": ping\n\n" in result.text
    assert "/home/fixture" not in result.text
    frames = events(result.text)
    assert [name for name, _ in frames][0] == "run.started"
    assert {"step", "thought", "delta"} <= {name for name, _ in frames}
    assert frames[-1][0] == "run.finished"
    assert frames[-1][1]["conversation"] == client.get(path).json()
    run_id = frames[0][1]["run_id"]
    url = path + f"/runs/{run_id}/events"
    assert events(client.get(url, params={"after_seq": 2}).text) == frames[2:]
    service.run_events.retention = 0
    assert events(client.get(url).text)[0][0] == "run.finished"
    assert client.get(path + "/runs/missing/events").status_code == 404
    missing = client.post(
        BASE + "/conversations/missing/messages", headers=headers, json={"content": "hi"}
    )
    assert missing.status_code == 404 and missing.json()["detail"] == "conversation_not_found"
    assert client.post(path + "/messages", headers=headers, json={"content": ""}).status_code == 422
    assert client.post(path + "/messages", json={"content": "x"}).status_code == 403


@pytest.mark.parametrize("key", ["fixture-value-123456789", "K3x9!"])
def test_thought_only_does_not_prevent_retry_and_split_secret_is_withheld(agent, monkeypatch, key):
    client, service = agent
    split = len(key) // 2
    connection = post(
        client,
        "/connections",
        {
            "name": "Model",
            "base_url": "https://model.example",
            "model": "synthetic",
            "api_key": key,
        },
    )
    identity = post(client, "/conversations", {"connection_id": connection["id"]})["id"]
    path = BASE + f"/conversations/{identity}"
    attempts = []

    def request_bytes(_request, *, consume, **kwargs):
        attempts.append(1)
        if len(attempts) == 1:
            consume(
                stream(chunk({"reasoning_content": "First attempt compares recordings. "}, "stop")),
                65536,
            )
            raise OutboundError("rate_limited", 429)
        return (
            200,
            {},
            consume(
                stream(
                    chunk(
                        {"reasoning_content": "Second attempt compares recordings. " + key[:split]}
                    ),
                    chunk({"reasoning_content": key[split:]}, "stop"),
                ),
                65536,
            ),
        )

    monkeypatch.setattr(service, "_retry_sleep", lambda seconds: None)
    monkeypatch.setattr("wildstring.model_stream.request_bytes", request_bytes)
    result = client.post(path + "/messages?stream=1", headers=HEADERS, json={"content": "Compare"})
    result_frames = events(result.text)
    final = result_frames[-1][1]["conversation"]
    run = final["runs"][0]
    assert run["error_code"] == "ai_sensitive_response"
    assert any(step["kind"] == "retry" for step in run["steps"])
    assert len(attempts) == 2
    assert key[:split] not in result.text
    assert "compares recordings" not in final["messages"][-1]["content"]
    service.transport = lambda *args, **kwargs: {"choices": [{"message": {"content": "Recovered"}}]}
    retry = client.post(path + f"/runs/{run['id']}/retry", headers=HEADERS, json={})
    assert retry.headers["content-type"].startswith("application/json")
    assert retry.json()["messages"][-1]["content"] == "Recovered"


def test_closing_post_stream_does_not_cancel_background_run(agent):
    from wildstring.agent_models import MessageCreate

    client, service = agent
    identity, _ = setup_chat(client)
    path = BASE + f"/conversations/{identity}"
    ready, release = threading.Event(), threading.Event()

    def model(*args, **kwargs):
        ready.set()
        assert release.wait(10)
        return {"choices": [{"message": {"content": "Saved after disconnect"}}]}

    service.transport = model
    response = service.send_message(
        service.current_actor("admin"),
        identity,
        MessageCreate(content="Test disconnect"),
        stream=True,
    )

    async def disconnect():
        first = await anext(response.body_iterator)
        await response.body_iterator.aclose()
        return events(first)[0][1]["run_id"]

    try:
        run_id = client.portal.call(disconnect)
        assert ready.wait(5)
        assert client.get(path).json()["runs"][0]["status"] == "running"
    finally:
        release.set()
    replay = client.get(f"{path}/runs/{run_id}/events", params={"after_seq": 1})
    replayed = events(replay.text)
    assert not any(name == "run.started" for name, _ in replayed)
    assert replayed[-1][0] == "run.finished"
    assert client.get(path).json()["messages"][-1]["content"] == "Saved after disconnect"

"""Chat reserves a final answer within the selected budget, without live APIs."""

import json

import pytest
from test_agent_platform import BASE, HEADERS, post
from test_agent_platform import agent as agent

from wildstring.outbound import OutboundError


def setup_chat(client, *, timeout=90):
    model = post(
        client,
        "/connections",
        {
            "name": "合成模型",
            "base_url": "https://model.example/v1",
            "model": "synthetic",
            "timeout": timeout,
        },
    )
    chat = post(client, "/conversations", {"connection_id": model["id"]})
    return chat["id"], model["id"]


def search_message(identity):
    return {
        "choices": [
            {
                "message": {
                    "tool_calls": [
                        {
                            "id": identity,
                            "function": {
                                "name": "search_tracks",
                                "arguments": json.dumps({"q": "真实"}),
                            },
                        }
                    ]
                }
            }
        ]
    }


def test_chat_reserves_last_call_for_answer_without_exceeding_budget(agent):
    client, service = agent
    identity, connection = setup_chat(client)
    requests = []

    def model(*args, **kwargs):
        payload = kwargs["payload"]
        requests.append(payload)
        if payload["tool_choice"] == "auto":
            return search_message(f"search-{len(requests)}")
        assert payload["tool_choice"] == "none"
        assert "最后一次" in payload["messages"][-1]["content"]
        assert len([item for item in payload["messages"] if item["role"] == "tool"]) == 3
        return {"choices": [{"message": {"content": "已查询本地曲库，无法核实库外最新发行。"}}]}

    service.transport = model
    result = post(
        client,
        f"/conversations/{identity}/messages",
        {"content": "有哪些曲库外最新发行？", "max_calls": 4},
    )
    assert result["runs"][0]["status"] == "succeeded"
    assert result["runs"][0]["tool_calls"] == 3
    assert result["messages"][-1]["content"] == "已查询本地曲库，无法核实库外最新发行。"
    assert len(requests) == 4
    assert "没有实时网页搜索" in requests[0]["messages"][0]["content"]
    with service.database.connect() as database:
        assert (
            database.execute(
                "SELECT sum(calls) FROM agent_usage WHERE connection_id=?", (connection,)
            ).fetchone()[0]
            == 4
        )


@pytest.mark.parametrize("content", [None, " \n", "x" * 16001, "x" * 16000])
def test_provider_ignoring_final_tool_choice_does_not_execute_more_tools(agent, content):
    client, service = agent
    identity, _ = setup_chat(client)
    requests = []

    def model(*args, **kwargs):
        requests.append(kwargs["payload"])
        response = search_message("ignored-final-choice")
        response["choices"][0]["message"]["content"] = content
        return response

    service.transport = model
    result = post(
        client, f"/conversations/{identity}/messages", {"content": "找歌", "max_calls": 1}
    )
    run = result["runs"][0]
    if content and len(content) == 16000:
        assert run["status"] == "succeeded"
        assert result["messages"][-1]["content"] == content
    else:
        assert run["status"] == "failed" and run["error_code"] == "ai_run_budget_exhausted"
        assert "模型调用次数上限" in result["messages"][-1]["content"]
        assert "ai_run_budget_exhausted" not in result["messages"][-1]["content"]
    assert run["tool_calls"] == 0 and len(requests) == 1
    assert requests[0]["tool_choice"] == "none"
    assert client.get(BASE + "/drafts").json()["total"] == 0


def test_saved_chat_max_calls_preference_is_used_when_message_omits_max_calls(agent):
    client, service = agent
    identity, _ = setup_chat(client)
    pref_res = client.put(
        BASE + "/assistant-preferences",
        headers=HEADERS,
        json={"retention_days": 30, "chat_max_calls": 24},
    )
    assert pref_res.status_code == 200
    assert pref_res.json()["chat_max_calls"] == 24
    requests = []

    def model(*args, **kwargs):
        payload = kwargs["payload"]
        requests.append(payload)
        if payload["tool_choice"] == "auto":
            return search_message(f"search-{len(requests)}")
        return {"choices": [{"message": {"content": "已完成 24 轮预算内的多步整理。"}}]}

    service.transport = model
    result = post(
        client,
        f"/conversations/{identity}/messages",
        {"content": "先搜专辑再拉曲目再生成批量风格草案"},
    )
    assert result["runs"][0]["status"] == "succeeded"
    assert result["runs"][0]["tool_calls"] == 23
    assert len(requests) == 24


def test_chat_default_max_calls_is_twelve(agent):
    client, _ = agent
    from wildstring.agent_models import AssistantPreferences, MessageCreate, RetryRunInput

    assert AssistantPreferences().chat_max_calls == 12
    assert MessageCreate(content="找歌").max_calls == 12
    assert RetryRunInput().max_calls == 12
    assert RetryRunInput(max_calls=24).max_calls == 24
    assert client.get(BASE + "/assistant-preferences").json()["chat_max_calls"] == 12


@pytest.mark.parametrize(("timeout", "budget"), [(30, 180), (120, 240)])
@pytest.mark.parametrize("via_message", [True, False])
def test_chat_deadline_tracks_connection_timeout(agent, monkeypatch, timeout, budget, via_message):
    client, service = agent
    identity, _ = setup_chat(client, timeout=timeout)
    limits = []

    def model(_actor, _configuration, _context, *, timeout_limit, **_kwargs):
        limits.append(timeout_limit)
        return {"content": "已找到。"}

    monkeypatch.setattr(service, "model_request", model)
    if via_message:
        response = post(client, f"/conversations/{identity}/messages", {"content": "找歌"})
        assert response["runs"][0]["status"] == "succeeded"
    else:
        from types import SimpleNamespace

        result = service.model_loop(
            SimpleNamespace(scopes=()),
            {"timeout": timeout},
            [{"role": "user", "content": "找歌"}],
            max_calls=2,
            finalize=True,
            allowed_tools=set(),
        )
        assert result["content"] == "已找到。"
    assert limits == [pytest.approx(budget, abs=1)]


@pytest.mark.parametrize(
    ("status", "code", "guidance"),
    [
        (429, "rate_limited", "模型服务请求过于频繁"),
        (503, "http_error", "模型服务未能处理请求"),
    ],
)
@pytest.mark.parametrize("outcome", ["recovered", "failed", "partial"])
def test_chat_retries_transient_failure_only_before_output(
    agent, monkeypatch, status, code, guidance, outcome
):
    client, service = agent
    identity, connection = setup_chat(client)
    attempts, delays = [], []
    monkeypatch.setattr(service, "_retry_sleep", delays.append)

    def stream(_url, *, on_text, **_kwargs):
        attempts.append(status)
        if outcome == "partial":
            on_text("已收到的内容")
        if len(attempts) == 1 or outcome != "recovered":
            raise OutboundError(code, http_status=status, retry_after=9)
        return {"choices": [{"message": {"content": "模型已恢复"}}]}

    monkeypatch.setattr("wildstring.model_stream.stream_request", stream)
    result = post(client, f"/conversations/{identity}/messages", {"content": "找歌"})
    run = result["runs"][0]
    reply = result["messages"][-1]["content"]
    assert len(attempts) == (1 if outcome == "partial" else 2)
    assert delays == ([] if outcome == "partial" else [2.0])
    if outcome == "recovered":
        assert run["status"] == "succeeded"
        assert reply == "模型已恢复"
    else:
        assert run["status"] == "failed" and run["error_code"] == code and run["trace_id"]
        assert guidance in reply and "请" in reply
        assert ("已收到的内容" in reply) == (outcome == "partial")
    with service.database.connect() as database:
        assert database.execute(
            "SELECT sum(calls), sum(unknown_calls) FROM agent_usage WHERE connection_id=?",
            (connection,),
        ).fetchone()[:] == (1, int(outcome != "recovered"))

"""S3 接口测试：鉴权、错误信封、JSONL 帧序、traceId。

测试边界：
    - 不联网、不建真图（stub 图替代 LangGraph），只验证"接口契约"；
    - 演示模式（无 Key）走真实路由，因为它是本地默认状态，必须可用。
"""

from __future__ import annotations

import asyncio
import json

import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AIMessageChunk, ToolMessage

from agents import config as cfg
from agents.app import create_app
from agents.routes.feynman import stream_frames

TOKEN = "test-internal-token"


@pytest.fixture()
def client(monkeypatch, tmp_path):
    """每个用例一个干净应用：内部 token 固定，模型配置清空（走演示模式）。"""
    monkeypatch.chdir(tmp_path)
    for key in ("LLM_MODEL", "LLM_API_KEY", "INTERNAL_TOKEN", "SENTRY_DSN"):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.setenv("INTERNAL_TOKEN", TOKEN)
    cfg.reset_settings()
    yield TestClient(create_app())
    cfg.reset_settings()


def auth_headers(extra: dict | None = None) -> dict:
    headers = {"X-Internal-Token": TOKEN}
    if extra:
        headers.update(extra)
    return headers


def test_missing_internal_token_returns_403_envelope(client):
    """无 token 必须在最外层被挡住，且返回统一信封而不是 FastAPI 默认 detail。"""
    resp = client.post("/internal/v1/feynman/chat", json={"message": "hi"})

    assert resp.status_code == 403
    body = resp.json()
    assert body["ok"] is False
    assert body["error"]["code"] == "FORBIDDEN"
    assert body["error"]["traceId"]


def test_wrong_internal_token_returns_403(client):
    resp = client.post(
        "/internal/v1/feynman/chat",
        json={"message": "hi"},
        headers={"X-Internal-Token": "wrong"},
    )
    assert resp.status_code == 403


def test_health_is_open_and_reports_capabilities(client):
    """健康检查不挂 token（探活需要），但只暴露布尔与版本，不泄露配置内容。"""
    resp = client.get("/internal/v1/health")

    assert resp.status_code == 200
    data = resp.json()["data"]
    assert data["status"] == "ok"
    assert data["llmConfigured"] is False
    assert data["internalTokenConfigured"] is True
    assert "version" in data


def test_chat_without_llm_returns_demo_stream(client):
    """无 Key 时：200 + 正常文本 + LLM_NOT_CONFIGURED 标记 + 必有 done。"""
    resp = client.post(
        "/internal/v1/feynman/chat",
        json={"message": "什么是可逆矩阵", "mode": "freechat"},
        headers=auth_headers(),
    )

    assert resp.status_code == 200
    assert resp.headers["content-type"].startswith("application/x-ndjson")

    frames = [json.loads(line) for line in resp.text.splitlines() if line.strip()]
    types = [f["type"] for f in frames]

    assert types[0] == "start"
    assert types[-1] == "done"
    assert "token" in types
    error = next(f for f in frames if f["type"] == "error")
    assert error["code"] == "LLM_NOT_CONFIGURED"
    assert frames[0]["threadId"] == "feynman:0:1"


def test_thread_id_is_derived_from_source_and_page(client):
    resp = client.post(
        "/internal/v1/feynman/chat",
        json={"message": "看这页", "mode": "document", "sourceIds": [12], "page": 42},
        headers=auth_headers(),
    )
    first = json.loads(resp.text.splitlines()[0])
    assert first["threadId"] == "feynman:12:42"


def test_invalid_thread_id_is_rejected(client):
    """格式错必须 422，而不是悄悄用随机值导致"聊两句就失忆"。"""
    resp = client.post(
        "/internal/v1/feynman/chat",
        json={"message": "hi", "threadId": "随便写的"},
        headers=auth_headers(),
    )

    assert resp.status_code == 422
    assert resp.json()["error"]["code"] == "VALIDATION_FAILED"


def test_empty_message_returns_validation_envelope(client):
    resp = client.post(
        "/internal/v1/feynman/chat", json={"message": ""}, headers=auth_headers()
    )

    assert resp.status_code == 422
    body = resp.json()
    assert body["ok"] is False
    assert body["error"]["code"] == "VALIDATION_FAILED"
    assert "message" in body["error"]["message"]


def test_chat_sync_demo_returns_error_envelope(client):
    resp = client.post(
        "/internal/v1/feynman/chat-sync",
        json={"message": "hi"},
        headers=auth_headers(),
    )

    body = resp.json()
    assert resp.status_code == 200
    assert body["ok"] is False
    assert body["error"]["code"] == "LLM_NOT_CONFIGURED"


def test_trace_id_header_is_echoed(client):
    """跨服务链路：上游传入的 traceId 必须原样回写，日志才能串起来。"""
    resp = client.get(
        "/internal/v1/health", headers={"X-Trace-Id": "trace-abc-123"}
    )

    assert resp.headers["X-Trace-Id"] == "trace-abc-123"
    assert resp.json()["traceId"] == "trace-abc-123"


# ── 帧翻译的纯函数测试（stub 图，不依赖 LangGraph 内部行为）──────────────


class StubGraph:
    """最小图替身：按预设事件序列产出 astream 的 (mode, chunk)。"""

    def __init__(self, events, fail: bool = False):
        self._events = events
        self._fail = fail

    async def astream(self, payload, config=None, stream_mode=None):
        for event in self._events:
            yield event
        if self._fail:
            raise RuntimeError("boom")


async def collect(graph, capture=None) -> list[dict]:
    frames = []
    async for frame in stream_frames(graph, {}, "feynman:1:1", capture=capture):
        frames.append(frame)
    return frames


def test_stream_translates_tokens_and_tool_frames():
    ai_with_call = AIMessage(
        content="",
        tool_calls=[
            {
                "name": "read_source_page",
                "args": {"source_id": 12, "page": 42},
                "id": "c1",
                "type": "tool_call",
            }
        ],
    )
    tool_result = ToolMessage(
        content='{"ok": true, "count": 2}', name="search_cards", tool_call_id="c2"
    )
    graph = StubGraph(
        [
            ("messages", (AIMessageChunk(content="你"), {})),
            ("messages", (AIMessageChunk(content="好"), {})),
            ("updates", {"feynman_reply": {"messages": [ai_with_call]}}),
            ("updates", {"tools": {"messages": [tool_result]}}),
        ]
    )

    frames = asyncio.run(collect(graph))
    types = [f["type"] for f in frames]

    assert types[0] == "start" and types[-1] == "done"
    assert [f["text"] for f in frames if f["type"] == "token"] == ["你", "好"]

    call = next(f for f in frames if f["type"] == "tool" and f["status"] == "call")
    assert call["summary"] == "source=12 page=42"

    result = next(f for f in frames if f["type"] == "tool" and f["status"] == "result")
    assert result["summary"] == "ok 2 条"


def test_stream_turns_exception_into_error_then_done():
    """图抛异常时不能断流：必须 error + done，前端才能落回可重试状态。"""
    frames = asyncio.run(collect(StubGraph([], fail=True)))
    types = [f["type"] for f in frames]

    assert types == ["start", "error", "done"]
    assert frames[1]["code"] == "INTERNAL"


def test_stream_does_not_leak_tool_arguments():
    """tool/call 帧的 summary 不能带参数原文（用户原文会进日志与前端）。"""
    ai_with_call = AIMessage(
        content="",
        tool_calls=[
            {
                "name": "search_cards",
                "args": {"q": "我的私密笔记内容"},
                "id": "c3",
                "type": "tool_call",
            }
        ],
    )
    frames = asyncio.run(
        collect(StubGraph([("updates", {"feynman_reply": {"messages": [ai_with_call]}})]))
    )

    summary = next(f for f in frames if f["type"] == "tool")["summary"]
    assert "私密" not in summary
    assert summary == "q_len=8"


# ── 落轮旁路（T10）：capture 记账 + 失败降级 ─────────────────────────────


def _collect_with_capture(graph) -> dict:
    capture = {"answer": "", "completed": False, "failed": False}
    asyncio.run(collect(graph, capture))
    return capture


def test_stream_capture_accumulates_answer_and_completion():
    graph = StubGraph(
        [
            ("messages", (AIMessageChunk(content="可逆"), {})),
            ("messages", (AIMessageChunk(content="矩阵"), {})),
        ]
    )

    capture = _collect_with_capture(graph)

    assert capture["answer"] == "可逆矩阵"
    assert capture["completed"] is True
    assert capture["failed"] is False


def test_stream_capture_marks_failed_so_half_answer_is_not_persisted():
    capture = _collect_with_capture(StubGraph([], fail=True))

    assert capture["completed"] is True  # done 仍要发，前端才能收尾
    assert capture["failed"] is True


def test_persist_turn_uses_next_seq_and_swallows_failure(monkeypatch):
    """落轮从 Java 已存轮次取 seq；写失败只能记日志，绝不能抛出。"""
    from agents.routes import feynman as module

    seen: dict = {}
    monkeypatch.setattr(
        module.app_client, "get_json",
        lambda path, params=None, timeout=None: {"data": {"turns": [{"seq": 1}, {"seq": 2}]}},
    )

    def fake_post(path, payload, extra_headers=None, timeout=None):
        seen.update(payload)
        return {"data": {"turnCount": 3}}

    monkeypatch.setattr(module.app_client, "post_json", fake_post)
    module._persist_turn("feynman:1:2", 1, 2, "问", "答")

    assert seen["seq"] == 3
    assert seen["threadId"] == "feynman:1:2"
    assert seen["sourceId"] == 1 and seen["page"] == 2

    # Java 不可达：只吞掉异常，调用方不感知
    def boom(*args, **kwargs):
        raise module.app_client.AppClientError("down")

    monkeypatch.setattr(module.app_client, "post_json", boom)
    module._persist_turn("feynman:1:2", 1, 2, "问", "答")


# ── 冷启动回填（T12）：检查点为空时从 Java 恢复上下文 ─────────────────────


def test_persisted_turns_degrades_to_empty_on_failure(monkeypatch):
    """读历史失败只能降级：返回空列表，绝不把对话拦在入口。"""
    from agents.routes import feynman as module

    def boom(*args, **kwargs):
        raise module.app_client.AppClientError("down")

    monkeypatch.setattr(module.app_client, "get_json", boom)
    assert module._persisted_turns("feynman:1:2") == []


def test_persisted_turns_ignores_malformed_rows(monkeypatch):
    from agents.routes import feynman as module

    monkeypatch.setattr(
        module.app_client, "get_json",
        lambda *a, **k: {"data": {"turns": [{"seq": 1, "question": "问", "answer": "答"}, "坏行", None]}},
    )
    turns = module._persisted_turns("feynman:1:2")
    assert len(turns) == 1 and turns[0]["seq"] == 1


def test_replay_messages_alternates_and_ends_with_current_question():
    from agents.routes import feynman as module

    messages = module._replay_messages(
        [
            {"seq": 1, "question": "第一问", "answer": "第一答"},
            {"seq": 2, "question": "第二问", "answer": "第二答"},
        ],
        "第三问",
    )

    assert [type(m).__name__ for m in messages] == [
        "HumanMessage", "AIMessage", "HumanMessage", "AIMessage", "HumanMessage",
    ]
    assert [m.content for m in messages] == ["第一问", "第一答", "第二问", "第二答", "第三问"]


def test_checkpoint_empty_reads_snapshot_values():
    from types import SimpleNamespace

    from agents.routes import feynman as module

    class Empty:
        async def aget_state(self, config):
            return SimpleNamespace(values={})

    class Filled:
        async def aget_state(self, config):
            return SimpleNamespace(values={"messages": [AIMessage(content="旧")]})

    class Broken:
        async def aget_state(self, config):
            raise RuntimeError("no checkpoint")

    assert asyncio.run(module._checkpoint_empty(Empty(), "t")) is True
    assert asyncio.run(module._checkpoint_empty(Filled(), "t")) is False
    # 读检查点失败按「空」处理：最多多回填一次，也不会让对话失败
    assert asyncio.run(module._checkpoint_empty(Broken(), "t")) is True


def _chat_with_graph(client, monkeypatch, graph, message="第三问"):
    """用 stub 图跑真实 chat 路由（非演示模式），返回 stub 收到的 payload。"""
    from types import SimpleNamespace

    from agents.routes import feynman as module

    seen: dict = {}
    monkeypatch.setattr(module, "get_settings", lambda: SimpleNamespace(llm_configured=True))
    monkeypatch.setattr(module, "get_compiled_graph", lambda: graph)
    monkeypatch.setattr(module, "_schedule_turn_persist", lambda *args: seen.update(persisted=args))

    resp = client.post(
        "/internal/v1/feynman/chat",
        json={
            "message": message, "mode": "document",
            "sourceIds": [3], "page": 2, "threadId": "feynman:3:2",
        },
        headers=auth_headers(),
    )
    assert resp.status_code == 200
    return graph, seen


class _BackfillGraph:
    """检查点为空 → 应当被回填；同时记录收到的 payload。"""

    def __init__(self):
        self.payload = None

    async def aget_state(self, config):
        from types import SimpleNamespace
        return SimpleNamespace(values={})

    async def astream(self, payload, config=None, stream_mode=None):
        self.payload = payload
        yield ("messages", (AIMessageChunk(content="继续"), {}))


class _WarmGraph:
    """检查点已有消息 → 不应重复回填。"""

    def __init__(self):
        self.payload = None

    async def aget_state(self, config):
        from types import SimpleNamespace
        return SimpleNamespace(values={"messages": [AIMessage(content="旧")]})

    async def astream(self, payload, config=None, stream_mode=None):
        self.payload = payload
        yield ("messages", (AIMessageChunk(content="继续"), {}))


def test_chat_backfills_history_into_empty_checkpoint(client, monkeypatch):
    from agents.routes import feynman as module

    monkeypatch.setattr(module, "_persisted_turns", lambda tid: [
        {"seq": 1, "question": "第一问", "answer": "第一答"},
        {"seq": 2, "question": "第二问", "answer": "第二答"},
    ])

    graph = _BackfillGraph()
    _, seen = _chat_with_graph(client, monkeypatch, graph)

    assert [m.content for m in graph.payload["messages"]] == [
        "第一问", "第一答", "第二问", "第二答", "第三问",
    ]
    # 落轮沿用同一 threadId/source/page，seq 由 Java 侧续增
    assert seen["persisted"][0] == "feynman:3:2"
    assert seen["persisted"][1:3] == (3, 2)


def test_chat_does_not_backfill_when_checkpoint_has_messages(client, monkeypatch):
    from agents.routes import feynman as module

    called = {"n": 0}

    def fake_turns(tid):
        called["n"] += 1
        return [{"seq": 1, "question": "旧问", "answer": "旧答"}]

    monkeypatch.setattr(module, "_persisted_turns", fake_turns)

    graph = _WarmGraph()
    _chat_with_graph(client, monkeypatch, graph)

    assert [m.content for m in graph.payload["messages"]] == ["第三问"]
    assert called["n"] == 0


def test_demo_mode_does_not_persist_turns(client, monkeypatch):
    """演示模式没有真实问答：不应产生任何会话轮次（REQ-R-03）。"""
    from agents.routes import feynman as module

    called = {"n": 0}
    monkeypatch.setattr(module, "_schedule_turn_persist", lambda *args: called.update(n=called["n"] + 1))

    resp = client.post(
        "/internal/v1/feynman/chat",
        json={"message": "演示问题", "mode": "freechat"},
        headers=auth_headers(),
    )

    assert resp.status_code == 200
    assert called["n"] == 0


"""S5 保存卡片测试：轮次切分、降级草稿、幂等键、两段式 HITL。

重点验证"人确认之后才落库"：
    - 第一次 invoke 必须停在 interrupt，且此时**没有**调用 Java；
    - 用户取消时同样不落库；
    - 只有 resume confirmed=True 才发出一次带幂等键的 POST。
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, HumanMessage, ToolMessage
from langgraph.types import Command

from agents import config as cfg
from agents import save_card_graph as scg
from agents.app import create_app
from agents.cards import build_draft, extract_rounds
from agents.clients.app_client import AppClientError

TOKEN = "test-internal-token"


# ── 纯函数 ────────────────────────────────────────────────────────────────


def test_extract_rounds_skips_tool_only_ai_message():
    messages = [
        HumanMessage(content="什么是可逆矩阵"),
        AIMessage(content="", tool_calls=[{"name": "search_cards", "args": {}, "id": "c1"}]),
        ToolMessage(content='{"ok":true}', name="search_cards", tool_call_id="c1"),
        AIMessage(content="先说说你的理解"),
        HumanMessage(content="那行列式呢"),
        AIMessage(content="你先讲"),
    ]

    rounds = extract_rounds(messages)

    assert [r["index"] for r in rounds] == [1, 2]
    assert rounds[0]["question"] == "什么是可逆矩阵"
    assert rounds[0]["answer"] == "先说说你的理解"


def test_fallback_draft_is_deterministic_without_model():
    draft = build_draft("什么是可逆矩阵？顺便说说行列式。", "存在 B 使 AB=BA=I。", model=None)

    assert draft.front == "什么是可逆矩阵"
    assert draft.back.startswith("存在 B")
    assert draft.chapter == "费曼对话"


def test_idempotency_key_is_stable_and_selection_sensitive():
    k1 = scg.compute_idempotency_key("feynman:1:2", [1, 2], "问题")
    k2 = scg.compute_idempotency_key("feynman:1:2", [2, 1], "问题")  # 顺序无关
    k3 = scg.compute_idempotency_key("feynman:1:2", [2], "问题")

    assert k1 == k2
    assert k1 != k3


# ── 图：两段式 ────────────────────────────────────────────────────────────


def sample_state(thread_id: str) -> dict:
    return {
        "thread_id": thread_id,
        "source_id": 12,
        "page": 42,
        "round_indices": [1],
        "rounds": [
            {"index": 1, "question": "什么是可逆矩阵", "answer": "存在 B 使 AB=BA=I"}
        ],
    }


def test_interrupt_before_persist(monkeypatch):
    calls = []

    def fake_post(path, payload, extra_headers=None):
        calls.append((path, payload, extra_headers))
        return {"ok": True, "data": {"id": 99}}

    monkeypatch.setattr(scg.app_client, "post_json", fake_post)

    graph = scg.build_save_graph()
    config = {"configurable": {"thread_id": "save-test-1"}}

    out = graph.invoke(sample_state("feynman:12:42"), config=config)

    interrupts = out.get("__interrupt__")
    assert interrupts, "第一次调用必须停在 interrupt"
    assert interrupts[0].value["preview"]["front"] == "什么是可逆矩阵"
    assert calls == [], "未确认前绝不能落库"


def test_confirm_resume_persists_once_with_idempotency_key(monkeypatch):
    calls = []

    def fake_post(path, payload, extra_headers=None):
        calls.append((path, payload, extra_headers))
        return {"ok": True, "data": {"id": 99}}

    monkeypatch.setattr(scg.app_client, "post_json", fake_post)

    graph = scg.build_save_graph()
    config = {"configurable": {"thread_id": "save-test-2"}}

    graph.invoke(sample_state("feynman:12:42"), config=config)
    out = graph.invoke(Command(resume={"confirmed": True}), config=config)

    assert out["card_id"] == 99
    assert len(calls) == 1
    path, payload, headers = calls[0]
    assert path == "/internal/v1/cards"
    # 字段名与 contracts/openapi-app.yaml · CreateCardRequest 一致。
    # 回归背景：曾用 pageNumber/type + 请求头幂等键，Java 400 被笼统转成 503。
    assert set(payload) == {
        "front", "back", "chapter", "sourceId", "page", "cardType", "idempotencyKey"
    }
    assert payload["sourceId"] == 12
    assert payload["page"] == 42
    assert payload["cardType"] == "feynman"
    assert payload["idempotencyKey"] == out["idempotency_key"]
    assert headers is None, "幂等键走请求体，不再额外加请求头"


def test_cancel_does_not_persist(monkeypatch):
    calls = []
    monkeypatch.setattr(
        scg.app_client,
        "post_json",
        lambda *a, **k: calls.append(1) or {"ok": True, "data": {"id": 1}},
    )

    graph = scg.build_save_graph()
    config = {"configurable": {"thread_id": "save-test-3"}}

    graph.invoke(sample_state("feynman:12:42"), config=config)
    out = graph.invoke(Command(resume={"confirmed": False}), config=config)

    # 取消后直接结束：既没有 card_id，也没有调用 Java
    assert out.get("card_id") is None
    assert calls == []


def test_upstream_failure_is_structured(monkeypatch):
    def boom(*args, **kwargs):
        raise AppClientError("连接失败")

    monkeypatch.setattr(scg.app_client, "post_json", boom)

    graph = scg.build_save_graph()
    config = {"configurable": {"thread_id": "save-test-4"}}

    graph.invoke(sample_state("feynman:12:42"), config=config)
    out = graph.invoke(Command(resume={"confirmed": True}), config=config)

    assert out.get("error") == "UPSTREAM_FAILED"
    assert out.get("card_id") is None


# ── 接口 ──────────────────────────────────────────────────────────────────


@pytest.fixture()
def client(monkeypatch, tmp_path):
    monkeypatch.chdir(tmp_path)
    for key in ("LLM_MODEL", "LLM_API_KEY", "INTERNAL_TOKEN"):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.setenv("INTERNAL_TOKEN", TOKEN)
    cfg.reset_settings()
    scg.reset_save_graph()
    yield TestClient(create_app())
    cfg.reset_settings()
    scg.reset_save_graph()


def headers() -> dict:
    return {"X-Internal-Token": TOKEN}


def test_save_rejects_source_id_zero(client):
    resp = client.post(
        "/internal/v1/feynman/save-card",
        json={"threadId": "feynman:1:1", "sourceId": 0},
        headers=headers(),
    )

    assert resp.status_code == 422
    assert resp.json()["error"]["code"] == "VALIDATION_FAILED"


def test_save_without_rounds_returns_422(client):
    """没有历史对话（未配置模型/没聊过）时，不能凭空造卡片。"""
    resp = client.post(
        "/internal/v1/feynman/save-card",
        json={"threadId": "feynman:1:1", "sourceId": 3},
        headers=headers(),
    )

    assert resp.status_code == 422
    assert "没有可保存" in resp.json()["error"]["message"]


def test_confirm_without_pending_returns_409(client):
    resp = client.post(
        "/internal/v1/feynman/save-card",
        json={"threadId": "feynman:1:1", "sourceId": 3, "confirm": True},
        headers=headers(),
    )

    assert resp.status_code == 409
    assert resp.json()["error"]["code"] == "CONFLICT"


def test_history_rejects_bad_thread_id(client):
    resp = client.get(
        "/internal/v1/feynman/history", params={"threadId": "х"}, headers=headers()
    )

    assert resp.status_code == 422


def test_save_rejects_bad_thread_id(client):
    """reverse review 修复：save-card 与 history 必须用同一套 threadId 规则。

    之前 save-card 只校验 min_length，任意字符串都会创建一个 checkpoint 线程；
    现在由 Pydantic pattern 在入口拦成 422。
    """
    resp = client.post(
        "/internal/v1/feynman/save-card",
        json={"threadId": "not-a-thread", "sourceId": 3},
        headers=headers(),
    )

    assert resp.status_code == 422
    assert resp.json()["error"]["code"] == "VALIDATION_FAILED"


def test_cards_endpoint_degrades_when_java_unavailable(client, monkeypatch):
    def boom(*args, **kwargs):
        raise AppClientError("down")

    monkeypatch.setattr("agents.routes.feynman.app_client.get_json", boom)

    resp = client.get(
        "/internal/v1/feynman/cards", params={"sourceId": 3}, headers=headers()
    )

    assert resp.status_code == 503
    assert resp.json()["error"]["code"] == "AI_UNAVAILABLE"

"""S1 图测试：不联网、不读密钥，用 Fake 模型验证编排正确。

为什么用 FakeMessagesListChatModel？
    它按顺序循环返回预设 AIMessage。这样断言的是"图有没有把状态接对"，
    而不是"模型答得好不好"——后者属于提示词评估（S9 再做），两件事不能混。

为什么每个用例都新 build_graph？
    checkpointer 在编译产物里。共用图会共享内存历史，
    用例之间就会互相污染（"为什么我的用例多了一条消息"）。
"""

from __future__ import annotations

import pytest
from langchain_core.language_models.fake_chat_models import FakeMessagesListChatModel
from langchain_core.messages import AIMessage, HumanMessage

from agents.feynman_graph import build_graph


def make_model(*replies: str) -> FakeMessagesListChatModel:
    return FakeMessagesListChatModel(
        responses=[AIMessage(content=text) for text in replies]
    )


def base_input(text: str) -> dict:
    """模拟前端一轮输入：只发新消息 + 本轮参数，历史由图负责续接。"""
    return {
        "messages": [HumanMessage(content=text)],
        "mode": "freechat",
        "source_ids": [],
        "page": 1,
        "retrieved_chunks": [],
        "iterations": 0,
    }


def test_single_turn_appends_ai_message_and_counts_iteration():
    graph = build_graph(model=make_model("你先用自己的话解释一下可逆矩阵的定义。"))

    out = graph.invoke(base_input("什么是可逆矩阵？"), config={"configurable": {"thread_id": "t-single"}})

    assert out["iterations"] == 1
    assert isinstance(out["messages"][-1], AIMessage)
    # 一条人类消息 + 一条 AI 消息；若 reducer 写错，这里会只剩 AI 消息
    assert len(out["messages"]) == 2


def test_history_accumulates_across_invocations_same_thread():
    """同一 thread_id 第二次调用必须看到第一轮历史——这是"不失忆"的证据。"""
    graph = build_graph(model=make_model("第一轮回复", "第二轮回复"))
    config = {"configurable": {"thread_id": "t-history"}}

    graph.invoke(base_input("第一问"), config=config)
    out = graph.invoke(base_input("第二问"), config=config)

    human_messages = [m for m in out["messages"] if isinstance(m, HumanMessage)]
    ai_messages = [m for m in out["messages"] if isinstance(m, AIMessage)]
    assert len(human_messages) == 2
    assert len(ai_messages) == 2


def test_different_threads_are_isolated():
    """不同 thread_id 不能串历史——checkpoint 按 thread 隔离。"""
    graph = build_graph(model=make_model("回复A", "回复B"))

    graph.invoke(base_input("会话一的问题"), config={"configurable": {"thread_id": "thread-a"}})
    out = graph.invoke(base_input("会话二的问题"), config={"configurable": {"thread_id": "thread-b"}})

    assert len(out["messages"]) == 2  # 只有本会话的一问一答


def test_document_mode_context_stub_is_empty():
    """S1：检索节点是 stub，document 模式也应返回空片段而不是报错。"""
    graph = build_graph(model=make_model("好的"))
    payload = base_input("解释这一页")
    payload["mode"] = "document"
    payload["source_ids"] = [12]

    out = graph.invoke(payload, config={"configurable": {"thread_id": "t-doc"}})

    assert out["retrieved_chunks"] == []


def test_graph_contains_expected_nodes():
    """结构断言：节点名是契约的一部分，S3 的流式事件会用到。"""
    graph = build_graph(model=make_model("x"))
    nodes = set(graph.get_graph().nodes)

    assert {"load_context", "feynman_reply"} <= nodes


def test_invalid_thread_id_without_checkpointer_config_raises():
    """不传 thread_id 应报错，而不是静默不存历史。

    这是刻意的"快速失败"：少传配置比多存一份历史更难排查。
    """
    graph = build_graph(model=make_model("x"))
    with pytest.raises(Exception):
        graph.invoke(base_input("没有 thread_id"))

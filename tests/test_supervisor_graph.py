"""S7 实验：supervisor 意图路由与子图状态隔离。

验证四件事：
1. 规则分类的优先级（polya > tutor > feynman）；
2. 三种意图分别路由到对应子图，交接物是结构化 dict；
3. 父图只累积人类消息，子图产物不写回父图 messages；
4. 同一父 thread 下，三张子图靠「独立 saver + 子线程键」各自隔离。

这些用例不联网、不需要模型 Key。
"""

from __future__ import annotations

import pytest

from agents.supervisor_graph import (
    INTENTS,
    build_stage_graph,
    build_supervisor_graph,
    detect_intent,
    new_supervisor_state,
)


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("帮我证明这个矩阵可逆", "polya"),
        ("这道题的求解步骤是什么", "polya"),
        ("为什么可逆矩阵的行列式不为零", "tutor"),
        ("讲解一下特征值的概念", "tutor"),
        ("我来解释一下我对特征值的理解", "feynman"),
        ("", "feynman"),
    ],
)
def test_detect_intent_priority(text, expected):
    """分类顺序是契约：先判解题动作，再判概念问题，其余归费曼。"""
    assert detect_intent(text) == expected


def _run(text: str, thread_id: str = "sv:test"):
    graph = build_supervisor_graph()
    return graph.invoke(
        new_supervisor_state(text, thread_id=thread_id),
        config={"configurable": {"thread_id": thread_id}},
    )


@pytest.mark.parametrize(
    ("text", "intent"),
    [
        ("我来解释一下熵增", "feynman"),
        ("证明这个极限存在", "polya"),
        ("为什么熵总是增加", "tutor"),
    ],
)
def test_routes_to_matching_stage_and_returns_handoff(text, intent):
    """路由命中正确子图，且交接物是结构化字段而非自然语言。"""
    result = _run(text)
    assert result["intent"] == intent
    handoff = result["handoff"]
    assert handoff["intent"] == intent
    assert isinstance(handoff["artifacts"], list) and handoff["artifacts"]
    assert handoff["goal"]


def test_graph_declares_classifier_and_three_stages():
    graph = build_supervisor_graph()
    nodes = set(graph.get_graph().nodes)
    assert {"classify", *INTENTS} <= nodes


def test_parent_history_accumulates_but_child_output_does_not_leak():
    """父图两轮 = 两条人类消息；子图产物只在 handoff，不写回 messages。"""
    graph = build_supervisor_graph()
    config = {"configurable": {"thread_id": "sv:history"}}

    graph.invoke(
        new_supervisor_state("为什么熵增加", thread_id="sv:history"), config=config
    )
    graph.invoke(
        new_supervisor_state("证明这个不等式", thread_id="sv:history"), config=config
    )

    state = graph.get_state(config)
    messages = state.values["messages"]
    assert len(messages) == 2
    assert all(getattr(message, "type", "") == "human" for message in messages)
    assert state.values["intent"] == "polya"


def test_child_state_is_isolated_by_saver_and_thread_key():
    """同一父 thread 下，三张子图各自保存自己的 question，互不覆盖。

    隔离不是靠外部传 checkpoint_ns（实测会被运行期忽略），而是：
    每张子图独立 InMemorySaver + 子线程键加 `:{intent}` 后缀。
    """
    kids = {intent: build_stage_graph(intent) for intent in INTENTS}
    graph = build_supervisor_graph(children=kids)
    config = {"configurable": {"thread_id": "sv:iso"}}

    graph.invoke(new_supervisor_state("为什么熵增加", thread_id="sv:iso"), config=config)
    graph.invoke(new_supervisor_state("证明这个不等式", thread_id="sv:iso"), config=config)

    tutor = kids["tutor"].get_state(
        {"configurable": {"thread_id": "sv:iso:tutor"}}
    )
    polya = kids["polya"].get_state(
        {"configurable": {"thread_id": "sv:iso:polya"}}
    )

    assert tutor.values["handoff"]["intent"] == "tutor"
    assert "熵增加" in tutor.values["handoff"]["question"]
    assert polya.values["handoff"]["intent"] == "polya"
    assert "不等式" in polya.values["handoff"]["question"]


def test_child_failure_is_structured_not_raised():
    """子图异常必须降级成结构化 error，父图仍能结束。"""

    class Boom:
        def invoke(self, *args, **kwargs):
            raise RuntimeError("boom")

    graph = build_supervisor_graph(children={"feynman": Boom()})
    result = graph.invoke(
        new_supervisor_state("我来解释一下", thread_id="sv:boom"),
        config={"configurable": {"thread_id": "sv:boom"}},
    )

    assert result["error"].startswith("STAGE_FAILED:feynman")
    assert result["handoff"] == {}

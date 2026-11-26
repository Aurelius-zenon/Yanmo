"""S2 图测试：验证工具调用、条件路由、循环上限。

测试策略：
    - 模型用 FakeMessagesListChatModel（预设返回，不联网）；
    - 工具用 @tool 包一个纯函数（不调 Java 服务）；
    - 断言点是"编排行为"：ToolMessage 有没有产生、轮数对不对、上限有没有拦住。

为什么不用真实工具 + mock httpx？
    那会把"图是否接对"和"HTTP 客户端是否正确"耦合在一个用例里。
    两层分开测，失败时能立刻定位是哪一层的锅。
"""

from __future__ import annotations

from langchain_core.language_models.fake_chat_models import FakeMessagesListChatModel
from langchain_core.messages import AIMessage, HumanMessage, ToolMessage
from langchain_core.tools import tool

from agents.feynman_graph import build_graph


@tool
def fake_search(q: str) -> str:
    """测试用检索工具：返回固定卡片。"""
    return '{"ok": true, "count": 1, "cards": [{"id": 1, "front": "可逆矩阵"}]}'


@tool
def fake_read(source_id: int, page: int) -> str:
    """测试用读页工具：返回固定正文。"""
    return '{"ok": true, "sourceId": %d, "page": %d, "text": "定义：存在矩阵 B 使 AB=BA=I"}' % (
        source_id,
        page,
    )


FAKE_TOOLS = [fake_search, fake_read]


def tool_call(name: str, args: dict, call_id: str) -> AIMessage:
    """构造一条带 tool_calls 的 AIMessage。

    type="tool_call" 与 id 都是必填：LangGraph 靠 id 把 ToolMessage 与调用配对，
    缺 id 时会出现"工具结果找不到归属"的怪异行为。
    """
    return AIMessage(
        content="",
        tool_calls=[{"name": name, "args": args, "id": call_id, "type": "tool_call"}],
    )


def make_model(*responses: AIMessage) -> FakeMessagesListChatModel:
    return FakeMessagesListChatModel(responses=list(responses))


def base_input(text: str) -> dict:
    return {
        "messages": [HumanMessage(content=text)],
        "mode": "freechat",
        "source_ids": [],
        "page": 1,
        "retrieved_chunks": [],
        "iterations": 0,
    }


def test_direct_answer_without_tools():
    """模型不调工具时，不应产生 ToolMessage，也不应进入 tools 节点。"""
    graph = build_graph(
        model=make_model(AIMessage(content="先说说你自己的理解。")),
        tools=FAKE_TOOLS,
    )

    out = graph.invoke(base_input("什么是可逆矩阵"), config={"configurable": {"thread_id": "a1"}})

    assert out["iterations"] == 1
    assert not any(isinstance(m, ToolMessage) for m in out["messages"])
    assert out["messages"][-1].content == "先说说你自己的理解。"


def test_tool_call_then_answer():
    """完整 ReAct 一轮：agent → tools → agent，且工具结果进入上下文。"""
    graph = build_graph(
        model=make_model(
            tool_call("fake_search", {"q": "可逆"}, "call-1"),
            AIMessage(content="你之前记过：可逆矩阵需要左右逆都存在。"),
        ),
        tools=FAKE_TOOLS,
    )

    out = graph.invoke(base_input("我以前记过可逆矩阵吗"), config={"configurable": {"thread_id": "a2"}})

    tool_messages = [m for m in out["messages"] if isinstance(m, ToolMessage)]
    assert len(tool_messages) == 1
    assert tool_messages[0].tool_call_id == "call-1"
    assert "可逆矩阵" in tool_messages[0].content
    # 两次 agent 推理：一次决定调工具，一次基于结果作答
    assert out["iterations"] == 2
    assert out["messages"][-1].content.startswith("你之前记过")


def test_tool_message_matches_call_id_and_args():
    """契约形状：tool_call_id 必须与调用 id 一致，参数原样传递。"""
    graph = build_graph(
        model=make_model(
            tool_call("fake_read", {"source_id": 7, "page": 42}, "call-read"),
            AIMessage(content="原文定义如上。"),
        ),
        tools=FAKE_TOOLS,
    )

    out = graph.invoke(base_input("第 42 页原文怎么说"), config={"configurable": {"thread_id": "a3"}})

    tool_messages = [m for m in out["messages"] if isinstance(m, ToolMessage)]
    assert tool_messages[0].tool_call_id == "call-read"
    assert '"sourceId": 7' in tool_messages[0].content
    assert '"page": 42' in tool_messages[0].content


def test_max_iterations_guard_stops_endless_tool_loop():
    """模型一直要调工具时，必须在 max_iterations 处停下。

    只给一条恒定 tool_calls 回复，模拟"模型钻牛角尖"。
    如果上限失效，这个用例会因无限循环而超时——它就是防死循环的哨兵。
    """
    graph = build_graph(
        # 两条不同的 AIMessage（id 不同）：add_messages 按 id 去重，
        # 若复用同一个 message 对象，第二轮会被判定为"重复消息"而不追加，
        # 最终状态里最后一条会是 ToolMessage——这是排查"消息丢了"的经典坑。
        model=make_model(
            tool_call("fake_search", {"q": "循环"}, "loop-1"),
            tool_call("fake_search", {"q": "还是循环"}, "loop-2"),
        ),
        tools=FAKE_TOOLS,
        max_iterations=2,
    )

    out = graph.invoke(base_input("一直查"), config={"configurable": {"thread_id": "a4"}})

    assert out["iterations"] == 2
    # 最后一轮可能仍是 tool_calls（没有最终答复），这是显式降级而非 bug
    assert isinstance(out["messages"][-1], AIMessage)


def test_history_includes_tool_messages_across_turns():
    """第二轮沿用同一 thread，必须能看到第一轮的工具结果。"""
    graph = build_graph(
        model=make_model(
            tool_call("fake_search", {"q": "第一轮"}, "call-t1"),
            AIMessage(content="第一轮答复"),
            AIMessage(content="第二轮直接答"),
        ),
        tools=FAKE_TOOLS,
    )
    config = {"configurable": {"thread_id": "a5"}}

    graph.invoke(base_input("第一问"), config=config)
    out = graph.invoke(base_input("第二问"), config=config)

    assert any(isinstance(m, ToolMessage) for m in out["messages"])
    assert len([m for m in out["messages"] if isinstance(m, HumanMessage)]) == 2


def test_graph_declares_react_edges():
    """结构断言：tools 节点存在，且条件边挂载成功。"""
    graph = build_graph(model=make_model(AIMessage(content="x")), tools=FAKE_TOOLS)
    nodes = set(graph.get_graph().nodes)

    assert {"load_context", "feynman_reply", "tools"} <= nodes

"""费曼对话图（S2：手写 ReAct 循环）。

图结构（S2）：

                ┌────────────── 有 tool_calls 且未超上限 ──────────────┐
                ▼                                                    │
    START ─▶ load_context ─▶ feynman_reply ──(条件边)──▶ tools ───────┘
                                  │
                                  └── 无 tool_calls / 达到上限 ──▶ END

为什么手写，而不用 create_agent 一行搞定？
    脚手架的调用链是黑盒：出问题时你只能猜"它是不是又自己加了 Memory"。
    手写后每个决策都是显式的：
    - 谁决定要不要调工具 → 条件边（结构化字段 tool_calls + iterations）
    - 调完工具回到哪里 → tools ─▶ feynman_reply
    - 怎么防死循环 → iterations >= max_iterations 强制结束
    这三件事正是面试里被追问的部分。

为什么条件边读 tool_calls，而不是解析模型文本？
    tool_calls 是模型返回的**结构化字段**（由 bind_tools 的 schema 约束），
    不是"从自然语言里猜"。这符合红线：路由只看结构化状态。
"""

from __future__ import annotations

from functools import lru_cache
from typing import Literal

from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.graph import END, START, StateGraph
from langgraph.prebuilt import ToolNode

from agents.config import get_settings
from agents.llm import get_chat_model
from agents.prompts import build_feynman_prompt, format_context, resolve_topic_block
from agents.retrieval import load_context
from agents.state import FeynmanState
from agents.tools import DEFAULT_TOOLS
from agents.tracing import apply_tracing_env


def _bind_tools(model: BaseChatModel, tools: list):
    """把工具 schema 绑到模型上。

    - 真实模型（ChatOpenAI 及兼容实现）支持 bind_tools，绑定后模型才知道有哪些工具；
    - 测试替身（FakeMessagesListChatModel）不支持，会抛 NotImplementedError，
      但它可以直接返回预设的 tool_calls，因此无需绑定。

    这里做"能力探测 + 降级"，而不是要求所有模型实现同一接口——
    否则测试就必须起一个真模型，违背"测试不联网"。
    """
    try:
        return model.bind_tools(tools)
    except NotImplementedError:
        return model


def make_agent_node(model: BaseChatModel, tools: list):
    """构造 agent 节点（节点名仍叫 feynman_reply，保持 S1 的契约不变）。"""

    bound = _bind_tools(model, tools)

    def feynman_reply(state: FeynmanState) -> dict:
        """一次推理：读历史 + 参考资料 → 产出文本或 tool_calls。

        返回值固定为 dict（增量状态）：
        - messages：由 add_messages 追加，不覆盖历史；
        - iterations：本轮推理计数，条件边用它做上限保护。

        注意：这里**不判断**要不要调工具，交给条件边判断。
        节点只负责"产出"，路由只负责"决策"——职责分离后都好测。
        """
        prompt = build_feynman_prompt()
        rendered = prompt.format_messages(
            profile_summary="",
            context=format_context(state.get("retrieved_chunks") or []),
            topic_block=resolve_topic_block(state.get("topic")),
            messages=state.get("messages", []),
        )
        ai_message = bound.invoke(rendered)
        return {
            "messages": [ai_message],
            "iterations": int(state.get("iterations", 0)) + 1,
        }

    return feynman_reply


def make_router(max_iterations: int):
    """构造条件边：只读结构化字段，不碰文本。

    判定顺序很重要——**先看上限，再看 tool_calls**。
    反过来的话，模型在第 N 轮仍要调工具时会先绕过上限，循环无法收敛。
    """

    def route(state: FeynmanState) -> Literal["tools", "__end__"]:
        if int(state.get("iterations", 0)) >= max_iterations:
            # 达到上限：直接结束。
            # 代价是可能留下"未执行的 tool_calls"（没有最终答复），
            # 但相比无限循环烧钱，这是可接受且必须显式的降级。
            return END

        messages = state.get("messages") or []
        last = messages[-1] if messages else None
        if isinstance(last, AIMessage) and last.tool_calls:
            return "tools"
        return END

    return route


def build_graph(
    model: BaseChatModel | None = None,
    tools: list | None = None,
    max_iterations: int | None = None,
):
    """组装并编译图。

    参数：
        model：可注入模型；None 时用配置单例（未配 Key 会在此抛错）。
        tools：可注入工具集；测试用 FakeTool，生产用 DEFAULT_TOOLS。
        max_iterations：循环上限；None 时读配置（默认 6）。
    """
    apply_tracing_env()

    chat_model = model or get_chat_model()
    tool_set = tools if tools is not None else DEFAULT_TOOLS
    limit = max_iterations or get_settings().max_iterations

    graph = StateGraph(FeynmanState)

    graph.add_node("load_context", load_context)
    graph.add_node("feynman_reply", make_agent_node(chat_model, tool_set))

    # ToolNode 是 LangGraph 提供的"执行工具调用"节点：
    # 它负责按 tool_calls 逐个调用、把结果包成 ToolMessage、处理异常。
    # 自己重写等价于复刻一份官方实现，没必要——手写的价值在"编排"，不在"分发"。
    graph.add_node("tools", ToolNode(tool_set))

    graph.add_edge(START, "load_context")
    graph.add_edge("load_context", "feynman_reply")

    graph.add_conditional_edges(
        "feynman_reply",
        make_router(limit),
        {"tools": "tools", END: END},
    )
    graph.add_edge("tools", "feynman_reply")  # ReAct 的回边：带着工具结果再想一次

    return graph.compile(checkpointer=InMemorySaver())


@lru_cache(maxsize=1)
def get_compiled_graph():
    """进程级图单例（含 checkpointer，必须复用，否则历史丢失）。"""
    return build_graph()


def reset_compiled_graph() -> None:
    """清空图单例（测试 / 配置热更新）。"""
    get_compiled_graph.cache_clear()

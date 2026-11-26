"""S7 实验：supervisor 意图路由（仅实验课验收，无阶段评估）。

──────────────────────────────── 定位 ────────────────────────────────
这是一张**实验性**的父图，不挂在 `/internal/v1` 路由上，也不影响 S0-S6 的
生产链路。它的价值是演示两件面试常问的事：

  1. **意图路由**：父图只决定"这轮交给哪张子图"，不自己生成回答；
  2. **状态隔离**：每张子图独立 checkpointer + 子线程键（`:intent` 后缀），
     父图的 messages 与子图的中间状态互不污染。

图结构：

                    ┌─ polya  ─┐
    START ─▶ classify ─▶ tutor  ─┼─▶ END
                    └─ feynman ┘

为什么分类先用规则、不直接上模型？
    实验课要验收的是"路由与隔离"这条骨架，不是分类准确率。
    规则版确定性、零依赖、可离线测试；接模型是后续替换
    `detect_intent` 的单点改动，不影响图结构（保持依赖倒置）。

为什么子图不读父图的 messages？
    子图只需要"这一轮的问题"这一份最小输入。把整段历史传下去会让
    子图的状态与父图强耦合，一旦子图改写 messages 就会反向污染父图——
    这正是 S7 Task 45 要验证的隔离点。
──────────────────────────────────────────────────────────────────────
"""

from __future__ import annotations

from functools import lru_cache
from typing import Annotated, Literal, TypedDict

from langchain_core.messages import AnyMessage, HumanMessage
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.graph import END, START, StateGraph
from langgraph.graph.message import add_messages

# 三种意图；顺序即测试参数化顺序。
INTENTS: tuple[str, ...] = ("feynman", "polya", "tutor")

# 规则分类的关键词。先判解题类，再判概念类，其余归费曼。
# 注意：这是"规则"，不是"理解"；命中顺序会在测试里固化，避免以后误调。
_POLYA_HINTS = ("证明", "求解", "怎么算", "怎么证", "步骤", "推导", "计算")
_TUTOR_HINTS = ("为什么", "区别", "本质", "概念", "讲解", "是什么")

# 每个子图的职责与结构化交接产物（handoff）。
# 交接物是"下一跳能直接用的数据"，不是一段自然语言——这样父图不需要解析文本。
_STAGE_TEMPLATES: dict[str, dict] = {
    "feynman": {
        "goal": "让学生先复述，再指出漏洞，最后给一个可验证的小问题",
        "artifacts": ["复述要求", "漏洞点", "可验证小问题"],
    },
    "polya": {
        "goal": "按四步法拆解题意与计划（仅实验课验收，不做阶段评估）",
        "artifacts": ["理解题意", "拟定计划", "执行要点", "回顾检查"],
    },
    "tutor": {
        "goal": "给出概念定义、适用边界与一个反例",
        "artifacts": ["一句话定义", "适用边界", "一个反例"],
    },
}


class SupervisorState(TypedDict, total=False):
    """父图状态：只保留"路由决策 + 本轮交接物"。"""

    # 对话历史（reducer 追加；子图产物不会写回这里）
    messages: Annotated[list[AnyMessage], add_messages]
    # 本轮意图（由 classify 写入，条件边只读它）
    intent: Literal["feynman", "polya", "tutor"]
    # 子图返回的结构化交接物（dict，不解析自然语言）
    handoff: dict
    # 会话标识：父图与子图共用同一个 thread_id，靠 checkpoint_ns 区分
    thread_id: str
    # 结构化错误：子图失败时写这里，不把异常抛给调用方
    error: str | None


class StageState(TypedDict, total=False):
    """子图状态：最小输入 + 最小输出。

    刻意**不含** messages：子图不接触历史，从结构上杜绝反向污染。
    """

    question: str
    intent: str
    handoff: dict


def detect_intent(text: str) -> str:
    """按关键词判定意图。

    判定顺序：polya → tutor → feynman。
    "为什么要证明" 会落到 polya，因为"证明"是更具体的动作意图；
    这类优先级冲突在测试里显式覆盖，避免以后悄悄改变。
    """
    question = (text or "").strip()
    if any(hint in question for hint in _POLYA_HINTS):
        return "polya"
    if any(hint in question for hint in _TUTOR_HINTS):
        return "tutor"
    return "feynman"


def _last_human_text(state: SupervisorState) -> str:
    """取最后一条人类消息作为本轮问题。

    只认 human：AI 回复或工具消息都不是"用户想问什么"。
    """
    for message in reversed(state.get("messages") or []):
        if isinstance(message, HumanMessage):
            return str(message.content)
        if getattr(message, "type", "") == "human":
            return str(getattr(message, "content", ""))
    return ""


def classify_node(state: SupervisorState) -> dict:
    """父图唯一的决策点：产出 intent，不生成回答。"""
    question = _last_human_text(state)
    return {"intent": detect_intent(question), "error": None}


def make_stage_node(intent: str):
    """构造子图的执行节点（确定性，不调用模型）。"""

    def plan(state: StageState) -> dict:
        template = _STAGE_TEMPLATES[intent]
        question = (state.get("question") or "").strip()
        return {
            "handoff": {
                "intent": intent,
                "goal": template["goal"],
                "artifacts": template["artifacts"],
                # 截断问题：交接物是"可定位信息"，不是把用户原话整段搬运
                "question": question[:200],
            }
        }

    return plan


def build_stage_graph(intent: str):
    """编译一张子图。

    每张子图**独立** checkpointer：即使同一父 thread 下三张子图轮换执行，
    它们也各自记账，不会互相覆盖（见 make_child_node 的隔离说明）。
    """
    if intent not in _STAGE_TEMPLATES:
        raise ValueError(f"未知意图：{intent}")
    graph = StateGraph(StageState)
    graph.add_node("plan", make_stage_node(intent))
    graph.add_edge(START, "plan")
    graph.add_edge("plan", END)
    return graph.compile(checkpointer=InMemorySaver())


def make_child_node(intent: str, child):
    """把子图包成父图节点。

    隔离机制（实测结论，不是理论推演）：
    - LangGraph 只有在"把编译图 add_node 成原生子图"时才接管 checkpoint_ns；
      这里是普通函数调用，外部传入的 `checkpoint_ns` 会被运行期忽略；
    - 因此隔离由两道构造性保证：① 每张子图各自 compile 时带独立 InMemorySaver；
      ② 子线程键加 `:{intent}` 后缀，同一父 thread 下三张子图也不会互相覆盖。

    其余两点：
    - 只传 question，不传 messages（结构隔离，子图无法读到历史）；
    - 子图异常不抛出，转成结构化 error，父图仍能正常结束。
    """

    def run_child(state: SupervisorState) -> dict:
        parent_thread = state.get("thread_id", "")
        config = {"configurable": {"thread_id": f"{parent_thread}:{intent}"}}
        try:
            result = child.invoke(
                {"question": _last_human_text(state), "intent": intent},
                config=config,
            )
        except Exception as exc:  # noqa: BLE001 — 实验图：失败降级为结构化错误
            return {"error": f"STAGE_FAILED:{intent}:{type(exc).__name__}", "handoff": {}}
        return {"handoff": result.get("handoff") or {}, "intent": intent}

    return run_child


def build_supervisor_graph(children: dict | None = None):
    """组装父图。

    参数 children 可注入（测试用它拿到子图实例去做状态断言）；
    None 时按 INTENTS 各建一张。
    """
    kids = children or {intent: build_stage_graph(intent) for intent in INTENTS}

    graph = StateGraph(SupervisorState)
    graph.add_node("classify", classify_node)
    for intent, child in kids.items():
        graph.add_node(intent, make_child_node(intent, child))

    graph.add_edge(START, "classify")
    # 路由函数只读结构化字段 intent，不做任何文本解析。
    graph.add_conditional_edges(
        "classify",
        lambda state: state.get("intent") or "feynman",
        {intent: intent for intent in kids},
    )
    for intent in kids:
        graph.add_edge(intent, END)

    return graph.compile(checkpointer=InMemorySaver())


def new_supervisor_state(message: str, *, thread_id: str = "") -> SupervisorState:
    """构造一轮输入。父图只需要一条人类消息 + 会话标识。"""
    return SupervisorState(
        messages=[HumanMessage(content=message)],
        thread_id=thread_id,
        error=None,
    )


@lru_cache(maxsize=1)
def get_supervisor_graph():
    """进程级单例（实验用；不挂路由，避免影响生产链路）。"""
    return build_supervisor_graph()


def reset_supervisor_graph() -> None:
    get_supervisor_graph.cache_clear()

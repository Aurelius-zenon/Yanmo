"""保存卡片图（S5）：interrupt 人工确认 + 幂等落库。

为什么把"确认"做成图里的节点，而不是路由里写个 if？
    1. 确认前后的状态（草稿、选中的轮次）需要**跨请求**保存；
       LangGraph 的 checkpointer 正好按 thread_id 存，第二次请求 resume 即可；
    2. interrupt 是"暂停并等待外部输入"的语义，天然对应 HITL，
       比"前端先预览、再发第二次请求"多一层服务端一致性保证；
    3. 对齐 OWASP LLM06（过度代理）：模型生成的卡片不能未经人确认就写库。

流程：
    START → prepare（取轮次 + 生成草稿）
          → confirm（interrupt，把草稿交给用户确认）
          → persist（调 Java 落库，带幂等键） → END

两段式调用：
    第一次 invoke         → 停在 confirm，返回 __interrupt__ 里的预览
    第二次 Command(resume) → 携带 {"confirmed": true} 继续到 persist
"""

from __future__ import annotations

import hashlib
from functools import lru_cache
from typing import TypedDict

from langgraph.checkpoint.memory import InMemorySaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import interrupt

from agents.cards import build_dialogue_draft, build_draft
from agents.clients import app_client


class SaveState(TypedDict, total=False):
    thread_id: str
    source_id: int
    page: int
    round_indices: list[int]
    rounds: list[dict]          # 路由层算好后传入：只放正文，不放整段消息流
    draft: dict
    idempotency_key: str
    confirmed: bool
    card_id: int | None
    error: str | None


def compute_idempotency_key(thread_id: str, indices: list[int], front: str) -> str:
    """幂等键 = 会话 + 轮次 + 卡片正面 的哈希。

    为什么不带时间戳？
        重试、双击、网络重发都会得到同一个键，Java 侧据此返回既有 card_id，
        而不是插两条重复卡片。用时间戳就失去了幂等意义。
    """
    raw = f"{thread_id}|{','.join(str(i) for i in sorted(indices))}|{front}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def make_prepare_node(model=None):
    def prepare(state: SaveState) -> dict:
        """选出轮次 → 生成草稿。

        选中集合为空时返回结构化 error，由路由翻译成 422；
        不在节点里抛 HTTPException——图不依赖 Web 层。
        """
        rounds = state.get("rounds") or []
        indices = state.get("round_indices") or []
        selected = [r for r in rounds if r["index"] in indices] if indices else rounds[-1:]

        if not selected:
            return {"error": "NO_ROUNDS"}

        question = "\n".join(r["question"] for r in selected)
        answer = "\n".join(r["answer"] for r in selected)
        # 模型只负责提炼「正面问句 + 章节」；背面固定为完整对话记录（用户要的是原样对话）
        front_draft = build_draft(question, answer, model)
        draft = build_dialogue_draft(selected, front_draft.front, front_draft.chapter)

        return {
            "draft": draft.model_dump(),
            "idempotency_key": compute_idempotency_key(
                state.get("thread_id", ""), [r["index"] for r in selected], draft.front
            ),
            "error": None,
        }

    return prepare


def confirm_node(state: SaveState) -> dict:
    """暂停，把草稿交给调用方确认。

    interrupt 的参数会原样出现在返回值的 __interrupt__ 里，
    前端据此渲染"确认保存"面板。resume 传回什么，interrupt 就返回什么。
    """
    decision = interrupt(
        {
            "preview": state.get("draft"),
            "roundIndices": [r["index"] for r in state.get("rounds") or []],
        }
    )
    if isinstance(decision, dict):
        return {"confirmed": bool(decision.get("confirmed"))}
    return {"confirmed": False}


def persist_node(state: SaveState) -> dict:
    """调 Java 落库（带幂等键）。

    失败不抛异常：返回 {"error": "UPSTREAM_FAILED"}，
    由路由翻译成 503 AI_UNAVAILABLE，前端可提示"稍后重试"。
    """
    if not state.get("confirmed"):
        return {"error": "CANCELLED"}

    draft = state.get("draft") or {}
    # 字段名必须与 contracts/openapi-app.yaml · CreateCardRequest 逐字对齐：
    # Java DTO 是 (front, back, chapter, sourceId, page, cardType, idempotencyKey)。
    # 曾经把 page 写成 pageNumber、cardType 写成 type、幂等键放在请求头里，
    # 结果 Java 校验 400 → 这里只看到笼统的 503，端到端联调才暴露。
    payload = {
        "front": draft.get("front", ""),
        "back": draft.get("back", ""),
        "chapter": draft.get("chapter", ""),
        "sourceId": state.get("source_id", 0),
        "page": state.get("page", 1),
        "cardType": "feynman",
    }
    key = state.get("idempotency_key", "")
    if key:
        payload["idempotencyKey"] = key

    try:
        body = app_client.post_json("/internal/v1/cards", payload)
    except app_client.AppClientError:
        return {"error": "UPSTREAM_FAILED"}

    data = body.get("data") or {}
    return {"card_id": data.get("cardId") or data.get("id")}


def _route_after_confirm(state: SaveState) -> str:
    return "persist" if state.get("confirmed") else END


def build_save_graph(model=None):
    graph = StateGraph(SaveState)
    graph.add_node("prepare", make_prepare_node(model))
    graph.add_node("confirm", confirm_node)
    graph.add_node("persist", persist_node)

    graph.add_edge(START, "prepare")
    graph.add_edge("prepare", "confirm")
    graph.add_conditional_edges(
        "confirm", _route_after_confirm, {"persist": "persist", END: END}
    )
    graph.add_edge("persist", END)

    return graph.compile(checkpointer=InMemorySaver())


@lru_cache(maxsize=1)
def get_save_graph():
    """单例：resume 必须命中同一个 checkpointer，否则找不到暂停点。"""
    return build_save_graph()


def reset_save_graph() -> None:
    get_save_graph.cache_clear()

"""图状态（S1）：LangGraph 里流动的唯一数据结构。

──────────────────────────────── 红线 ────────────────────────────────
节点只能返回「结构化 State 的一部分（dict）」，**禁止**在节点里解析自然语言
再决定下一步走向。原因：
  1. 文本解析不可测——模型换个措辞，分支就偏了；
  2. 不可观测——trace 里看到的是字符串，定位不了是哪一步判断错；
  3. 无法回放——checkpoint 存的是状态，解析逻辑却藏在节点内部，重放会漂移。
条件路由只允许读这里的结构化字段（S2 的 iterations 就是为此存在）。
──────────────────────────────────────────────────────────────────────

为什么用 TypedDict 而不是 pydantic BaseModel？
    LangGraph 的状态是"增量字典"：每个节点只返回自己改的键。
    TypedDict + total=False 天然表达"部分更新"，且零运行时开销。
    （pydantic 更适合校验外部输入，比如 S3 的 HTTP 请求体。）

为什么 messages 要包 Annotated[..., add_messages]？
    add_messages 是 reducer：节点返回 {"messages": [新消息]} 时，
    框架会**追加**而不是覆盖。若忘了这个 Annotated，第二次回复会把历史冲掉，
    典型症状是"多轮对话失忆"。
"""

from __future__ import annotations

from typing import Annotated, Literal, TypedDict

from langchain_core.messages import AnyMessage, HumanMessage
from langgraph.graph.message import add_messages


class FeynmanState(TypedDict, total=False):
    """费曼会话状态。

    字段分三组：
    - 会话：messages / thread_id
    - 输入：mode / source_ids / page
    - 过程：retrieved_chunks / iterations / error
    """

    # 对话历史（reducer 追加；不要手动 messages + [...]）
    messages: Annotated[list[AnyMessage], add_messages]

    # 会话标识：形如 "feynman:{source_id}:{page}"，S3 用它做 checkpoint 续接
    thread_id: str

    # freechat：纯自由对话；document：@某文档，允许检索该文档
    mode: Literal["freechat", "document"]

    # document 模式下锁定的资料与页码
    source_ids: list[int]
    page: int

    # 议题类型：concept 概念探讨 / problem 解题推演（波利亚四步）
    topic: Literal["concept", "problem"]

    # 检索片段：S1 恒为空，S6 换成向量+全文混合检索结果
    retrieved_chunks: list[dict]

    # 已循环轮数：S2 的 max_iterations 保护读它
    iterations: int

    # 结构化错误：节点失败时写这里，由路由层翻译成错误信封
    error: str | None


def new_state(
    message: str,
    *,
    mode: Literal["freechat", "document"] = "freechat",
    source_ids: list[int] | None = None,
    page: int = 1,
    thread_id: str = "",
    topic: Literal["concept", "problem"] = "concept",
) -> FeynmanState:
    """构造一轮输入的初始状态。

    只填"这一轮新增的输入"，历史由 checkpointer 按 thread_id 自动续接。
    这样前端每次只发一条 message，不需要自己维护完整 messages 数组。
    """
    return FeynmanState(
        messages=[HumanMessage(content=message)],
        mode=mode,
        source_ids=source_ids or [],
        page=page,
        retrieved_chunks=[],
        iterations=0,
        thread_id=thread_id,
        topic=topic,
        error=None,
    )

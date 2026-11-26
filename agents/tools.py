"""工具层（S2）：模型能主动调用的两个"手"。

LangChain 的 @tool 有一个容易忽略但很重要的性质：
    **函数签名 + docstring 就是给模型看的 JSON Schema**。
    所以 docstring 不是写给人看的注释，而是提示词的一部分——
    写"在用户保存的卡片里检索"，模型才知道什么时候该调它；
    写"查询数据库"，模型会在闲聊时也乱调。

三个纪律：
    1. 返回 str（或可序列化内容的字符串）。ToolMessage 的 content 最终要进模型上下文，
       返回 dict 会在部分模型适配层被拒。
    2. 失败不抛异常，返回 {"ok": false, "error": ...}。
       工具抛异常 → ToolNode 报错 → 整轮对话中断；返回错误字符串 → 模型可以降级解释。
    3. 结果必须裁剪。一次塞 50 张卡片的全文，上下文直接爆掉且稀释重点。
"""

from __future__ import annotations

import json

from langchain_core.tools import tool

from agents.clients.app_client import AppClientError, get_json


def _dump(payload: dict) -> str:
    """统一序列化：中文不转义，模型读起来更稳。"""
    return json.dumps(payload, ensure_ascii=False)


@tool
def search_cards(q: str, limit: int = 5) -> str:
    """在用户已保存的学习卡片中做全文检索（FTS5），返回最相关的卡片摘要。

    什么时候用：用户提到"我之前记过""那张卡片""复习一下这个知识点"，
    或需要确认某个概念此前是否已经出现过。
    什么时候不用：用户只是闲聊，或问题与该用户的资料无关。

    参数 q：检索关键词，尽量用用户原话中的名词短语，不要改写成长句。
    参数 limit：返回条数，1-10，默认 5。
    """
    # 入参防御：模型可能给出 0 或 999，不能让下游接口 422 直接打断对话
    limit = max(1, min(int(limit), 10))
    q = (q or "").strip()
    if not q:
        return _dump({"ok": False, "error": "检索词为空"})

    try:
        body = get_json("/internal/v1/cards/search", params={"q": q, "limit": limit})
    except AppClientError as exc:
        # 降级：把失败原因交给模型，让它对用户说"检索暂不可用"
        return _dump({"ok": False, "error": str(exc)})

    cards = (body.get("data") or [])[:limit]
    trimmed = [
        {
            "id": c.get("id"),
            "front": (c.get("front") or "")[:120],
            "back": (c.get("back") or "")[:200],
            "chapter": c.get("chapter"),
            "sourceId": c.get("sourceId"),
            "page": c.get("pageNumber"),
        }
        for c in cards
    ]
    return _dump({"ok": True, "count": len(trimmed), "cards": trimmed})


@tool
def read_source_page(source_id: int, page: int) -> str:
    """读取某份资料指定页的原文，用于核对细节或引用原文。

    什么时候用：用户 @ 了某份文档并要求"就这页""原文怎么写的"，
    或你需要确认概念在书中的原始表述，避免凭记忆编造。
    什么时候不用：freechat 模式且用户没有指定资料——此时没有可信的 source_id。

    参数 source_id：资料 ID（正整数），通常来自会话的 source_ids。
    参数 page：页码（从 1 开始）。
    """
    source_id = int(source_id)
    page = int(page)
    if source_id <= 0 or page <= 0:
        return _dump({"ok": False, "error": "source_id 与 page 必须为正整数"})

    try:
        body = get_json(f"/internal/v1/documents/{source_id}/page/{page}")
    except AppClientError as exc:
        return _dump({"ok": False, "error": str(exc)})

    data = body.get("data") or {}
    text = (data.get("text") or "").strip()
    if not text:
        return _dump({"ok": False, "error": "该页没有可读文本（可能是扫描件）"})

    return _dump(
        {
            "ok": True,
            "sourceId": source_id,
            "page": page,
            "pageCount": data.get("pageCount"),
            # 单页文本裁到 1200 字：够核对表述，又不至于挤掉对话历史
            "text": text[:1200],
        }
    )


# 默认工具集：图的构建方可以整体替换（测试注入 FakeTool）
DEFAULT_TOOLS = [search_cards, read_source_page]

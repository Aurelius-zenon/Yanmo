"""建索引（S6·R3）：从 Java 拉全文 → 切块 → 嵌入 → 写 vec.db。

为什么要 AI 服务自己建索引，而不是让 Java 顺手做？
    切块参数、嵌入模型、向量维度都是"会变的外部依赖"。
    把它们放在 Java 里，每次调参都要重启主站；放在 AI 服务里，
    重建索引只是它自己的事，主站完全无感（见 20-系统设计 2.3 职责矩阵）。

为什么不复用 app.db 的 FTS？
    app.db 只索引卡片（cards_fts），没有教材正文；
    而且 AI 服务直连 app.db 违反"单一写者"约束。
    所以 vec.db 里自带一份正文索引，属于 AI 服务的私有派生数据，可随时删库重建。
"""

from __future__ import annotations

import logging

from agents.clients import app_client
from agents.config import get_settings
from agents.rag.chunker import chunk_pages
from agents.rag.embedder import Embedder, EmbedderError, get_embedder
from agents.rag.store import VecStore, get_store

log = logging.getLogger(__name__)

# 单份资料最多翻多少页。防止一个坏掉的 pageCount 把索引任务拖成死循环。
MAX_PAGES = 800


class IndexingError(RuntimeError):
    """建索引失败（Java 不可达、资料不存在、嵌入模型不可用）。"""


def _fetch_document(source_id: int) -> list[dict]:
    """拉一份资料的分页文本。

    契约：contracts/openapi-app.yaml `/internal/v1/documents/{id}/text`
    返回 `{sourceId, page?, pageCount?, text}`：
      - 带 page  → 这是单页内容，直接用；
      - 只有 pageCount → 说明返回的是全文，逐页再取一次，保证引用能落到页码；
      - 两者都没有 → 当作单页，页码记 1（宁可页码不准，也不要丢内容）。
    """
    body = app_client.get_json(f"/internal/v1/documents/{source_id}/text")
    data = body.get("data") or {}
    title = str(data.get("title") or f"资料 {source_id}")
    text = str(data.get("text") or "")
    page = data.get("page")
    page_count = data.get("pageCount")

    if page is not None:
        return [
            {"sourceId": source_id, "page": int(page), "text": text, "title": title}
        ]

    if page_count and int(page_count) > 1:
        pages: list[dict] = []
        for page_no in range(1, min(int(page_count), MAX_PAGES) + 1):
            page_body = app_client.get_json(
                f"/internal/v1/documents/{source_id}/page/{page_no}"
            )
            page_data = page_body.get("data") or {}
            pages.append(
                {
                    "sourceId": source_id,
                    "page": page_no,
                    "text": str(page_data.get("text") or ""),
                    "title": str(page_data.get("title") or title),
                }
            )
        return pages

    return [{"sourceId": source_id, "page": 1, "text": text, "title": title}]


def _embed(embedder: Embedder, texts: list[str], force: bool) -> list[list[float]]:
    """强制重建时绕开缓存；普通重建走缓存（内容没变就不重复付费）。"""
    if force and hasattr(embedder, "reembed"):
        return embedder.reembed(texts)
    return embedder.embed_documents(texts)


def index_source(
    source_id: int,
    force: bool = False,
    embedder: Embedder | None = None,
    store: VecStore | None = None,
) -> dict:
    """重建一份资料的索引，返回 {chunks, cached, embedded}。"""
    settings = get_settings()
    embedder = embedder or get_embedder()
    store = store or get_store()

    pages = _fetch_document(source_id)
    chunks = chunk_pages(pages, settings.rag_chunk_size, settings.rag_chunk_overlap)

    if not chunks:
        store.clear_source(source_id)
        log.info("source=%s 无可用文本，已清空索引", source_id)
        return {"chunks": 0, "cached": 0, "embedded": 0}

    vectors = _embed(embedder, [chunk.text for chunk in chunks], force)
    store.replace_source(source_id, chunks, vectors)

    stats = getattr(embedder, "last_stats", {}) or {}
    result = {
        "chunks": len(chunks),
        "cached": int(stats.get("cached", 0)),
        "embedded": int(stats.get("embedded", len(chunks))),
    }
    log.info("source=%s 索引完成 %s", source_id, result)
    return result


def index_sources(
    source_ids: list[int] | None = None,
    force: bool = False,
    embedder: Embedder | None = None,
    store: VecStore | None = None,
) -> dict:
    """重建若干份（缺省全部）资料的索引。

    全量模式先从 Java 取资料清单；单份失败不中断其余：
    索引是可以重跑的重活，一处失败就让整次任务归零，只会让人反复重试。
    失败明细进入返回值的 `failed`，由路由决定怎么提示。
    """
    embedder = embedder or get_embedder()
    store = store or get_store()

    targets = source_ids
    if targets is None:
        try:
            body = app_client.get_json("/internal/v1/sources")
        except app_client.AppClientError as exc:
            raise IndexingError(f"无法获取资料清单：{exc}") from exc
        targets = [int(item["id"]) for item in (body.get("data") or [])]

    total = {"chunks": 0, "cached": 0, "embedded": 0}
    failed: list[dict] = []

    for source_id in targets:
        try:
            part = index_source(source_id, force, embedder, store)
        except EmbedderError:
            # 模型级故障对每份资料都一样，逐份重试只是把同一个错误重复 N 次；
            # 直接上抛，由路由翻译成 503 + "设置 EMBEDDING_BACKEND=hashing" 的指引。
            raise
        except Exception as exc:  # noqa: BLE001 — 单份失败不影响其余
            # 嵌入模型加载失败会让每一份都失败，但仍逐份记录，
            # 这样前端能看到"第 3 份失败：模型不可用"而不是一个笼统 500。
            log.warning("source=%s 索引失败：%s", source_id, exc)
            failed.append({"sourceId": source_id, "error": f"{type(exc).__name__}: {exc}"})
            continue

        for key in total:
            total[key] += part[key]

    return {**total, "sources": len(targets), "failed": failed}

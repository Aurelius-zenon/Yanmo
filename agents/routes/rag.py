"""RAG 路由（S6）：建索引 / 检索调试。

这两个接口都**不是**给浏览器直接调的：
    建索引是运维动作，检索调试是评测动作，都属于"内部能力"，
    统一挂 `/internal/v1` 并由 Java 侧持有内部 token 转发。
真正的用户入口仍然是 `/feynman/chat`——检索在图的 load_context 节点里发生，
用户不需要知道"索引建没建"（没建就是没有参考资料而已）。

响应形状按 contracts/openapi-ai.yaml 的 IndexResult / QueryResult：
    { "ok": true, ...平铺字段..., "traceId": "..." }
和 feynman 的 `{ok,data,traceId}` 信封不同——契约这么定，就照契约来。
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, Depends, HTTPException

from agents.middleware import get_trace_id, log_event, require_internal_token
from agents.rag.embedder import EmbedderError
from agents.rag.index import IndexingError, index_sources
from agents.rag.store import get_store
from agents.retrieval import retrieve
from agents.schemas import IndexRequest, QueryRequest

log = logging.getLogger(__name__)

# 路由级依赖：两个接口都要求内部 token，避免"某个新接口忘了加鉴权"。
router = APIRouter(dependencies=[Depends(require_internal_token)])


@router.post("/rag/index")
def build_index(payload: IndexRequest):
    """建立/重建索引。单份资料失败不整体失败，失败明细在 failed 里。"""
    source_ids = [payload.source_id] if payload.source_id else None
    try:
        result = index_sources(source_ids, force=payload.force)
    except IndexingError as exc:
        raise HTTPException(
            status_code=503,
            detail={"code": "AI_UNAVAILABLE", "message": str(exc)},
        ) from exc
    except EmbedderError as exc:
        # 嵌入模型不可用是可预期状态（没下载/没联网），
        # 提示要能指导用户下一步，而不是只给一个 500。
        log_event("rag_embed_failed", error=type(exc).__name__)
        raise HTTPException(
            status_code=503,
            detail={
                "code": "INDEX_UNAVAILABLE",
                "message": f"嵌入模型不可用：{exc}",
            },
        ) from exc

    log_event("rag_indexed", **{k: v for k, v in result.items() if k != "failed"})
    return {
        "ok": True,
        **result,
        "stats": get_store().stats(),
        "traceId": get_trace_id(),
    }


@router.post("/rag/query")
def query(payload: QueryRequest):
    """检索调试：返回融合后的命中片段与两路名次。"""
    hits = retrieve(
        payload.query,
        source_ids=payload.source_ids or None,
        top_k=payload.top_k,
        strategy=payload.strategy,
    )
    return {"ok": True, "hits": hits, "traceId": get_trace_id()}

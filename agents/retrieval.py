"""检索（S6·R3）：向量 + FTS5 → RRF 融合。

为什么用 RRF（Reciprocal Rank Fusion）而不是把两路分数加权平均？
    余弦相似度在 [0,1]，bm25 是无界的负数，两者**量纲不可比**。
    想加权就得先归一化，而归一化又会把"这一路整体不自信"和
    "这一路整体很自信"抹平成同一条曲线。
    RRF 只看名次：`score = Σ 1/(k + rank)`，不碰分数本身，
    因此天然免疫量纲问题，实现只有一行，且在混合检索里几乎总是优于调权。

为什么 k 取 60？
    来自原论文的经验值。k 越大，名次差异被压得越平（更宽容）；
    k 越小，头部名次越重要（更激进）。60 是"既不迷信第一名、也不忽略第一名"的位置。

降级顺序（任何一步失败都不该让对话挂掉）：
    向量索引不可用 → 只用 FTS5
    FTS5 也没数据 → 返回空列表（提示词里 context 显示「（无）」）
"""

from __future__ import annotations

import logging

from agents.config import get_settings
from agents.rag.embedder import Embedder, EmbedderError, get_embedder
from agents.rag.store import VecStore, get_store
from agents.state import FeynmanState

log = logging.getLogger(__name__)

RRF_K = 60
# 每一路多取一些候选：融合是"两路都靠前"才占优，
# 只取 top_k 会让第二路几乎无法贡献新片段。
CANDIDATE_FACTOR = 3


def reciprocal_rank_fusion(
    rankings: dict[str, list[int]], rrf_k: int = RRF_K
) -> list[dict]:
    """把多路有序 chunk_id 融合成一个排序。

    输入：{"vector": [id3, id1, ...], "fts": [id1, id7, ...]}
    输出：[{"chunkId": 1, "score": 0.032, "ranks": {"vector": 2, "fts": 1}}, ...]
    `ranks` 保留下来是为了可解释：评测时能看出"这条是靠哪一路捞上来的"。
    """
    fused: dict[int, dict] = {}
    for channel, ids in rankings.items():
        for position, chunk_id in enumerate(ids, start=1):
            entry = fused.setdefault(chunk_id, {"chunkId": chunk_id, "score": 0.0, "ranks": {}})
            entry["score"] += 1.0 / (rrf_k + position)
            entry["ranks"][channel] = position

    return sorted(fused.values(), key=lambda item: item["score"], reverse=True)


def _vector_ids(
    query: str,
    limit: int,
    source_ids: list[int] | None,
    embedder: Embedder,
    store: VecStore,
) -> list[int]:
    """向量召回。失败一律返回空列表并记日志——降级不能靠调用方兜底。"""
    try:
        vector = embedder.embed_query(query)
    except EmbedderError as exc:
        log.warning("查询嵌入失败，本轮退化为仅关键词检索：%s", exc)
        return []
    return [chunk_id for chunk_id, _ in store.search_vector(vector, limit, source_ids)]


def _fts_ids(
    query: str, limit: int, source_ids: list[int] | None, store: VecStore
) -> list[int]:
    return [chunk_id for chunk_id, _ in store.search_fts(query, limit, source_ids)]


def retrieve(
    query: str,
    source_ids: list[int] | None = None,
    top_k: int | None = None,
    strategy: str = "hybrid",
    store: VecStore | None = None,
    embedder: Embedder | None = None,
) -> list[dict]:
    """检索入口。返回形状与契约 QueryResult.hits 一致。

    strategy：
        hybrid（默认）｜ vector ｜ fts —— 评测脚本靠它做三组对照。
    """
    if not query or not query.strip():
        return []

    settings = get_settings()
    top_k = top_k or settings.rag_top_k
    limit = max(top_k * CANDIDATE_FACTOR, 10)

    store = store or get_store()
    # 空索引时直接返回，省掉一次嵌入调用（模型可能还没下载，别在这里炸）。
    if store.stats()["chunks"] == 0:
        return []

    rankings: dict[str, list[int]] = {}
    if strategy in ("hybrid", "fts"):
        rankings["fts"] = _fts_ids(query, limit, source_ids, store)
    if strategy in ("hybrid", "vector"):
        embedder = embedder or get_embedder()
        rankings["vector"] = _vector_ids(query, limit, source_ids, embedder, store)

    rankings = {name: ids for name, ids in rankings.items() if ids}
    if not rankings:
        return []

    fused = reciprocal_rank_fusion(rankings)[:top_k]
    chunks = store.get_chunks([item["chunkId"] for item in fused])

    hits: list[dict] = []
    for item in fused:
        chunk = chunks.get(item["chunkId"])
        if chunk is None:  # 索引在检索中途被重建过，跳过而不是 KeyError
            continue
        hits.append(
            {
                "sourceId": chunk["sourceId"],
                "page": chunk["page"],
                "title": chunk["title"],
                "chunkIndex": chunk["index"],
                "text": chunk["text"],
                "score": round(item["score"], 6),
                "rankVector": item["ranks"].get("vector"),
                "rankFts": item["ranks"].get("fts"),
            }
        )
    return hits


def load_context(state: FeynmanState) -> dict:
    """图节点：为当前问题准备参考资料片段。

    契约（与 S1 的 stub 一致）：
    - 只读，不修改 messages，不产生副作用；
    - freechat 模式返回空列表（没有指定资料，不去猜用户想问哪本书）；
    - **任何异常都吞掉并返回空**：检索是增强项，不该让整轮对话 500。
      真正的错误已经在 retrieve 内部记了日志与 trace。
    """
    if state.get("mode") != "document":
        return {"retrieved_chunks": []}

    messages = state.get("messages") or []
    query = ""
    for message in reversed(messages):
        # 只认用户那句：最后一轮 AI 回复不是"要检索的问题"。
        if getattr(message, "type", "") == "human":
            query = getattr(message, "content", "")
            break
    if not isinstance(query, str) or not query.strip():
        return {"retrieved_chunks": []}

    try:
        hits = retrieve(query, source_ids=state.get("source_ids") or None)
    except Exception as exc:  # noqa: BLE001 — 检索失败不阻断对话
        log.warning("检索异常，本轮无参考资料：%s", exc)
        return {"retrieved_chunks": []}

    return {"retrieved_chunks": hits}

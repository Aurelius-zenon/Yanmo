"""S6 RAG 测试：切块 / 嵌入 / 存储 / 混合检索 / 注入包裹。

设计原则：
    - **不下载模型、不联网、不碰真实 vec.db**：嵌入用 HashEmbedder（确定性），
      存储用 tmp_path，Java 用 monkeypatch 伪造。
    - 每条用例只验一件事，失败时能直接指出是哪一层坏了：
      切块错 → 检索再好也没用；融合错 → 单路都正常但排序不对。
    - sqlite-vec 与 numpy 两条路径都要覆盖：这台机器能装扩展，
      不代表部署机器能装，兜底路径必须有测试兜着。
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from agents import config as cfg
from agents.app import create_app
from agents.prompts import format_context
from agents.rag import embedder as emb
from agents.rag import store as st
from agents.rag.chunker import chunk_pages, split_text
from agents.rag.embedder import HashEmbedder, _VectorCache
from agents.rag.store import VecStore, tokenize_for_fts
from agents.retrieval import load_context, reciprocal_rank_fusion, retrieve

TOKEN = "test-internal-token"


@pytest.fixture
def env(tmp_path, monkeypatch):
    """把配置、单例、工作目录全部隔离到临时目录。"""
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("VEC_DB_PATH", str(tmp_path / "vec.db"))
    monkeypatch.setenv("INTERNAL_TOKEN", TOKEN)
    monkeypatch.setenv("EMBEDDING_BACKEND", "hashing")
    monkeypatch.setenv("EMBED_DIM", "128")
    monkeypatch.setenv("RAG_CHUNK_SIZE", "120")
    monkeypatch.setenv("RAG_CHUNK_OVERLAP", "30")
    for key in ("LLM_MODEL", "LLM_API_KEY", "JINA_API_KEY"):
        monkeypatch.delenv(key, raising=False)
    _reset()
    yield
    _reset()


def _reset():
    cfg.reset_settings()
    st.reset_store()
    emb.reset_embedder()


def make_store(path) -> VecStore:
    return VecStore(str(path))


def seed(store: VecStore, embedder: HashEmbedder, text: str = None):
    text = text or (
        "矩阵可逆的充要条件是行列式不为零。"
        "逆矩阵存在时，线性方程组有唯一解。"
        "特征值与特征向量描述线性变换的不变方向。"
    )
    chunks = chunk_pages(
        [{"sourceId": 7, "page": 12, "title": "线性代数", "text": text}],
        size=60,
        overlap=10,
    )
    store.replace_source(7, chunks, embedder.embed_documents([c.text for c in chunks]))
    return chunks


# ── 切块 ──────────────────────────────────────────────────────────────────


def test_split_text_never_exceeds_size_and_carries_overlap():
    text = "矩阵可逆的充要条件是行列式不为零。" * 12
    chunks = split_text(text, size=60, overlap=15)

    assert chunks, "非空文本必须产出片段"
    assert all(len(chunk) <= 60 for chunk in chunks)
    # 第二段应回带上一段的结尾（长度 = overlap），避免答案落在切口另一侧
    assert chunks[1][:15] == chunks[0][-15:]


def test_split_text_explodes_sentence_without_punctuation():
    """目录/表格抽出的超长"一句"必须先被炸开，否则 size 形同虚设。"""
    chunks = split_text("甲" * 500, size=100, overlap=20)

    assert all(len(chunk) <= 100 for chunk in chunks)
    assert sum(len(chunk) for chunk in chunks) >= 500 - 20 * len(chunks)


def test_chunk_pages_resets_index_per_page():
    pages = [
        {"sourceId": 3, "page": 1, "title": "第一章", "text": "第一页内容。" * 10},
        {"sourceId": 3, "page": 2, "title": "第一章", "text": "第二页内容。" * 10},
    ]
    chunks = chunk_pages(pages, size=40, overlap=0)

    assert {chunk.page for chunk in chunks} == {1, 2}
    # 每页都从 1 开始编号，与纸质书"第 N 页第 K 段"的引用一致
    assert min(chunk.index for chunk in chunks if chunk.page == 2) == 1
    assert len({chunk.uid for chunk in chunks}) == len(chunks)


def test_chunk_pages_tolerates_missing_fields():
    chunks = chunk_pages([{"text": "没有 sourceId 也没有 page"}], size=50)

    assert chunks[0].source_id == 0
    assert chunks[0].page == 1


# ── 分词与存储 ────────────────────────────────────────────────────────────


def test_tokenizer_handles_chinese_bigram_and_ascii():
    tokens = tokenize_for_fts("矩阵可逆 FTS5").split()

    assert "矩阵" in tokens and "阵可" in tokens
    assert "fts5" in tokens  # 英文统一小写，避免大小写失配


def test_store_replace_is_idempotent(env, tmp_path):
    store = make_store(tmp_path / "vec.db")
    embedder = HashEmbedder(128)

    seed(store, embedder)
    first = store.stats()["chunks"]
    seed(store, embedder)  # 同一份资料重建

    assert store.stats()["chunks"] == first
    assert first > 0


def test_store_fts_finds_chinese(env, tmp_path):
    store = make_store(tmp_path / "vec.db")
    seed(store, HashEmbedder(128))

    hits = store.search_fts("逆矩阵 行列式", 3)

    assert hits, "关键词必须能命中（入库与查询走同一分词函数）"
    assert all(isinstance(score, float) for _, score in hits)


def test_store_vector_search_and_source_filter(env, tmp_path):
    store = make_store(tmp_path / "vec.db")
    embedder = HashEmbedder(128)
    seed(store, embedder)

    assert store.search_vector(embedder.embed_query("行列式 可逆"), 3)
    assert store.search_vector(embedder.embed_query("行列式 可逆"), 3, [999]) == []


def test_store_dim_change_wipes_index(env, tmp_path):
    """维度变了必须清空重建：混存只会得到"部分资料永远搜不到"。"""
    path = tmp_path / "vec.db"
    store = make_store(path)
    seed(store, HashEmbedder(128))
    assert store.stats()["chunks"] > 0

    # 换一个维度的嵌入器重建同一份资料
    seed(store, HashEmbedder(64))

    assert store.stats()["dim"] == 64
    assert store.search_vector(HashEmbedder(64).embed_query("逆矩阵"), 3)


def test_store_numpy_fallback(env, tmp_path, monkeypatch):
    """模拟"这台机器装不上 sqlite-vec"：功能必须照常可用。"""
    monkeypatch.setattr(VecStore, "_attach_vec", staticmethod(lambda conn: False))
    store = make_store(tmp_path / "numpy.db")
    embedder = HashEmbedder(128)
    seed(store, embedder)

    assert store.backend == "numpy"
    assert store.search_vector(embedder.embed_query("逆矩阵 唯一解"), 3)
    assert store.search_fts("逆矩阵", 3)


# ── 融合与检索 ────────────────────────────────────────────────────────────


def test_rrf_prefers_document_ranked_by_both_channels():
    fused = reciprocal_rank_fusion({"vector": [9, 3, 5], "fts": [3, 8]})

    assert fused[0]["chunkId"] == 3
    assert fused[0]["ranks"] == {"vector": 2, "fts": 1}
    # 只出现在单路的片段依然保留，只是分数更低
    assert {item["chunkId"] for item in fused} == {3, 5, 8, 9}


def test_rrf_handles_single_channel():
    fused = reciprocal_rank_fusion({"fts": [4, 2]})

    assert [item["chunkId"] for item in fused] == [4, 2]


def test_retrieve_fts_strategy_without_embedder(env, tmp_path):
    store = make_store(tmp_path / "vec.db")
    seed(store, HashEmbedder(128))

    hits = retrieve("逆矩阵", strategy="fts", store=store)

    assert hits
    assert hits[0]["rankFts"] == 1
    assert hits[0]["rankVector"] is None
    assert {"sourceId", "page", "text", "score"} <= set(hits[0])


def test_retrieve_hybrid_marks_both_ranks(env, tmp_path):
    store = make_store(tmp_path / "vec.db")
    embedder = HashEmbedder(128)
    seed(store, embedder)

    hits = retrieve("逆矩阵 行列式", strategy="hybrid", store=store, embedder=embedder)

    assert hits
    assert any(hit["rankVector"] for hit in hits)
    assert any(hit["rankFts"] for hit in hits)


def test_retrieve_empty_index_does_not_call_embedder(env, tmp_path):
    """空索引直接返回：不该为了没有资料的问题去加载模型。"""

    class ExplodingEmbedder:
        name = "boom"

        def embed_documents(self, texts):
            raise AssertionError("空索引不应触发嵌入")

        def embed_query(self, text):
            raise AssertionError("空索引不应触发嵌入")

    store = make_store(tmp_path / "vec.db")
    assert retrieve("任何问题", store=store, embedder=ExplodingEmbedder()) == []


# ── 图节点与提示词注入 ────────────────────────────────────────────────────


def test_load_context_skips_freechat():
    assert load_context({"mode": "freechat", "messages": []}) == {"retrieved_chunks": []}


def test_load_context_degrades_on_retrieval_error(monkeypatch):
    """检索炸了也只能少给参考资料，不能让对话 500。"""

    class Human:
        type = "human"
        content = "什么是可逆矩阵"

    monkeypatch.setattr("agents.retrieval.retrieve", lambda *a, **k: (_ for _ in ()).throw(RuntimeError("boom")))

    assert load_context({"mode": "document", "messages": [Human()]}) == {"retrieved_chunks": []}


def test_load_context_uses_last_human_message(env, tmp_path, monkeypatch):
    store = make_store(tmp_path / "vec.db")
    seed(store, HashEmbedder(128))
    monkeypatch.setattr("agents.retrieval.get_store", lambda: store)

    class Human:
        type = "human"

        def __init__(self, text):
            self.content = text

    class Ai:
        type = "ai"
        content = "你已经问过了"

    out = load_context(
        {"mode": "document", "messages": [Human("逆矩阵"), Ai()], "source_ids": [7]}
    )

    assert out["retrieved_chunks"]
    assert out["retrieved_chunks"][0]["sourceId"] == 7


def test_format_context_wraps_sources_and_truncates():
    text = format_context(
        [{"title": "线性代数", "page": 12, "text": "正文" * 400}]
    )

    assert text.startswith("<<<资料")
    assert text.endswith("资料>>>")
    assert "《线性代数》第 12 页" in text
    assert "…" in text  # 超长片段必须截断，避免一次注入几千字


def test_format_context_empty():
    assert format_context([]) == "（无）"


# ── 嵌入器 ────────────────────────────────────────────────────────────────


def test_hash_embedder_is_deterministic_and_normalized():
    embedder = HashEmbedder(64)
    first = embedder.embed_query("矩阵可逆")
    second = HashEmbedder(64).embed_query("矩阵可逆")

    assert first == second, "同一文本必须得到同一向量（否则索引跨进程作废）"
    norm = sum(value * value for value in first) ** 0.5
    assert norm == pytest.approx(1.0, abs=1e-6)


def test_vector_cache_roundtrip(tmp_path):
    cache = _VectorCache(tmp_path / "c.db")
    key = _VectorCache.key("同一段文字")

    cache.put_many([(key, [0.1, 0.2, 0.3])])

    assert cache.get_many([key])[key] == pytest.approx([0.1, 0.2, 0.3], abs=1e-6)


# ── 建索引 ────────────────────────────────────────────────────────────────


def test_index_source_fetches_chunks_and_reports_stats(env, tmp_path, monkeypatch):
    from agents.rag import index as idx

    monkeypatch.setattr(
        idx.app_client,
        "get_json",
        lambda path, params=None: {
            "ok": True,
            "data": {
                "sourceId": 7,
                "page": None,
                "pageCount": 1,
                "text": "矩阵可逆的充要条件是行列式不为零。" * 10,
            },
        },
    )
    store = make_store(tmp_path / "vec.db")
    embedder = HashEmbedder(128)

    result = idx.index_source(7, embedder=embedder, store=store)

    assert result["chunks"] > 0
    assert result["embedded"] == result["chunks"]
    assert store.stats()["chunks"] == result["chunks"]


def test_index_then_retrieve_end_to_end(env, tmp_path, monkeypatch):
    """建索引 → 检索：验证"写进去的"和"查出来的"是同一批片段。"""
    from agents.rag import index as idx

    monkeypatch.setattr(
        idx.app_client,
        "get_json",
        lambda path, params=None: {
            "ok": True,
            "data": {
                "sourceId": 7,
                "page": 4,
                "pageCount": None,
                "title": "线性代数",
                "text": (
                    "矩阵可逆的充要条件是行列式不为零。逆矩阵存在时方程组有唯一解。"
                    "特征值描述线性变换的不变方向。"
                ),
            },
        },
    )
    store = make_store(tmp_path / "vec.db")
    embedder = HashEmbedder(128)
    idx.index_source(7, embedder=embedder, store=store)

    hits = retrieve("逆矩阵 唯一解", strategy="hybrid", store=store, embedder=embedder)

    assert hits
    assert hits[0]["sourceId"] == 7
    assert hits[0]["page"] == 4


# ── 路由 ──────────────────────────────────────────────────────────────────


@pytest.fixture
def client(env):
    return TestClient(create_app())


def test_rag_query_requires_internal_token(client):
    resp = client.post("/internal/v1/rag/query", json={"query": "逆矩阵"})

    assert resp.status_code == 403
    assert resp.json()["error"]["code"] == "FORBIDDEN"


def test_rag_query_returns_hits(client, tmp_path):
    store = st.get_store()
    seed(store, HashEmbedder(128))

    resp = client.post(
        "/internal/v1/rag/query",
        json={"query": "逆矩阵", "topK": 3, "strategy": "fts"},
        headers={"X-Internal-Token": TOKEN},
    )

    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["hits"]
    assert body["traceId"]


def test_rag_index_degrades_when_java_unavailable(client, monkeypatch):
    from agents.routes import rag as rag_route

    def boom(*args, **kwargs):
        raise rag_route.IndexingError("无法获取资料清单")

    monkeypatch.setattr(rag_route, "index_sources", boom)

    resp = client.post(
        "/internal/v1/rag/index", json={}, headers={"X-Internal-Token": TOKEN}
    )

    assert resp.status_code == 503
    assert resp.json()["error"]["code"] == "AI_UNAVAILABLE"

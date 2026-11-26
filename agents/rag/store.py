"""向量与关键词存储（S6·R2）：sqlite-vec KNN + FTS5，扩展缺失时退到 numpy。

为什么两条腿走路，而不是只留向量检索？
    向量擅长"意思相近但用词不同"（"可逆矩阵" ↔ "存在逆矩阵"），
    但对**专有名词、公式编号、人名**这类必须字面命中的查询会失手；
    FTS5 正好相反。混合检索（RRF 融合）就是把两种排序合并，
    让"两种方法都排前面"的片段胜出——这是 RAG 里性价比最高的一步。

为什么优先 sqlite-vec，而不是 Milvus/Chroma？
    数据量是"一个人的教材"，几万片段量级。为了省一次 pip 装个向量库
    去换一个常驻进程、额外端口和运维，不划算。sqlite-vec 是 SQLite 扩展，
    没有服务、没有网络、随 app.db 一起备份。

为什么还要 numpy 兜底？
    sqlite-vec 在部分 Windows Python 构建上无法加载扩展（enable_load_extension
    被禁用）。兜底不是"优雅降级"的装饰，而是**让功能在这台机器上真的可用**：
    几万条 512 维向量全量点积是毫秒级，单用户场景完全够用。
"""

from __future__ import annotations

import json
import logging
import re
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from agents.config import get_settings
from agents.rag.chunker import Chunk

log = logging.getLogger(__name__)

# ── 分词（FTS5 用）─────────────────────────────────────────────────────────
# FTS5 自带的 unicode61 把整句中文当成一个 token，等于没法检索。
# 所以入库与查询都必须先把文本切成空格分隔的 token，再交给 FTS5。
_CJK_RUN = re.compile(r"[\u3400-\u9fff]+")
_TOKEN_RE = re.compile(r"[\u3400-\u9fff]+|[A-Za-z0-9_]+")

_jieba = None
_jieba_checked = False


def _get_jieba():
    """jieba 是可选依赖：装了用词粒度，没装用 bigram。"""
    global _jieba, _jieba_checked
    if not _jieba_checked:
        _jieba_checked = True
        try:
            import jieba

            jieba.setLogLevel(logging.WARNING)
            _jieba = jieba
        except ImportError:
            _jieba = None
    return _jieba


def tokenize_for_fts(text: str) -> str:
    """把文本切成 FTS5 可用的 token 串。

    中文 bigram 的取舍：
        "矩阵可逆" → "矩阵 阵可 可逆"
        比单字精确（"阵" 单独出现几乎无意义），比 jieba 召回略低但零依赖。
        **入库和查询必须走同一个函数**，否则两边 token 空间不一致，
        MATCH 会静默返回空——这是 RAG 最难查的一类 bug。
    """
    if not text:
        return ""
    jieba = _get_jieba()
    if jieba is not None:
        return " ".join(token for token in jieba.cut(text) if token.strip())

    tokens: list[str] = []
    for match in _TOKEN_RE.finditer(text):
        piece = match.group(0)
        if _CJK_RUN.fullmatch(piece):
            if len(piece) == 1:
                tokens.append(piece)
            else:
                tokens.extend(piece[i : i + 2] for i in range(len(piece) - 1))
        else:
            tokens.append(piece.lower())
    return " ".join(tokens)


_BASE_SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS chunks (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    uid       TEXT NOT NULL UNIQUE,
    source_id INTEGER NOT NULL,
    page      INTEGER NOT NULL,
    idx       INTEGER NOT NULL,
    title     TEXT NOT NULL,
    text      TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_chunks_source ON chunks(source_id);
CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts5(tokens);
CREATE TABLE IF NOT EXISTS vecs (
    chunk_id INTEGER PRIMARY KEY,
    dim      INTEGER NOT NULL,
    vec      BLOB NOT NULL
);
"""


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class VecStore:
    """vec.db 的唯一读写入口。"""

    def __init__(self, path: str | None = None):
        self.path = str(path or get_settings().vec_db_path)
        Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        self.backend = "numpy"
        self._vec_ok = False
        self._init_schema()

    # ── 连接与初始化 ───────────────────────────────────────────────────────
    def _connect(self) -> sqlite3.Connection:
        """每次操作新建连接。

        FastAPI 的同步路由跑在线程池里，复用一个连接会踩
        "SQLite objects created in a thread can only be used in that same thread"。
        单用户场景下建连接的成本可以忽略，换来的是没有线程坑。
        """
        conn = sqlite3.connect(self.path, timeout=10)
        conn.row_factory = sqlite3.Row
        # 关键：loadable extension 是**按连接**注册的，不是按数据库文件。
        # 建库时加载过，不代表下一个连接也能用 vec0——
        # 漏这一步的典型症状就是 "no such module: vec0"。
        if self._vec_ok:
            self._attach_vec(conn)
        return conn

    def _init_schema(self) -> None:
        conn = sqlite3.connect(self.path, timeout=10)
        conn.row_factory = sqlite3.Row
        try:
            conn.executescript(_BASE_SCHEMA)
            self._vec_ok = self._attach_vec(conn)
        finally:
            conn.close()
        self.backend = "sqlite-vec" if self._vec_ok else "numpy"
        log.info("vec store ready path=%s backend=%s", self.path, self.backend)

    @staticmethod
    def _attach_vec(conn: sqlite3.Connection) -> bool:
        try:
            import sqlite_vec

            conn.enable_load_extension(True)
            sqlite_vec.load(conn)
            conn.enable_load_extension(False)
            return True
        except Exception as exc:  # noqa: BLE001 — 扩展缺失/构建不支持
            log.info("sqlite-vec 不可用，使用 numpy 兜底：%s", exc)
            return False

    # ── meta ──────────────────────────────────────────────────────────────
    def _get_meta(self, key: str, conn: sqlite3.Connection | None = None) -> str | None:
        own = conn is None
        conn = conn or self._connect()
        try:
            row = conn.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
            return row["value"] if row else None
        finally:
            if own:
                conn.close()

    def _set_meta(self, key: str, value: str, conn: sqlite3.Connection) -> None:
        conn.execute(
            "INSERT INTO meta (key, value) VALUES (?,?) "
            "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )

    @property
    def dim(self) -> int:
        value = self._get_meta("dim")
        return int(value) if value else 0

    @property
    def indexed_at(self) -> str | None:
        return self._get_meta("index_built_at")

    @property
    def available(self) -> bool:
        """健康检查用：True 表示真正的向量索引（sqlite-vec）可用。"""
        return self.backend == "sqlite-vec"

    # ── 维度一致性 ────────────────────────────────────────────────────────
    def _ensure_dim(self, dim: int, conn: sqlite3.Connection) -> None:
        """维度变了就必须重建。

        为什么不能"新旧混存"？
            一次点积要求两边维度相同，混存只会得到维度错误；
            而如果悄悄丢弃不匹配的向量，用户会遇到"某些资料永远搜不到"。
            所以维度变化时整库清空，并把原因写日志——宁可重建，不要诡异。
        """
        stored = self._get_meta("dim", conn)
        if stored is None:
            self._set_meta("dim", str(dim), conn)
            return
        if int(stored) == dim:
            return

        log.warning("嵌入维度从 %s 变为 %s，清空索引并要求重建", stored, dim)
        conn.execute("DELETE FROM chunks_fts")
        conn.execute("DELETE FROM chunks")
        conn.execute("DELETE FROM vecs")
        conn.execute("DROP TABLE IF EXISTS vec_chunks")
        self._set_meta("dim", str(dim), conn)
        self._set_meta("index_built_at", "", conn)

    def _ensure_vec_table(self, dim: int, conn: sqlite3.Connection) -> None:
        """sqlite-vec 的 vec0 表必须在建表时固定维度（float[512] 是语法一部分）。"""
        if self.backend != "sqlite-vec":
            return
        conn.execute(
            f"CREATE VIRTUAL TABLE IF NOT EXISTS vec_chunks USING vec0("
            f"chunk_id INTEGER PRIMARY KEY, embedding float[{dim}])"
        )

    # ── 写入 ──────────────────────────────────────────────────────────────
    def replace_source(
        self, source_id: int, chunks: list[Chunk], vectors: list[list[float]]
    ) -> int:
        """用新结果整体替换一份资料的索引（幂等）。

        为什么是"替换"而不是"增量追加"？
            资料可能被重新解析、页码会变。增量追加会留下永远搜得到、
            但指向已不存在内容的"幽灵片段"。按 source 整体替换最简单也最安全。
        """
        if len(chunks) != len(vectors):
            raise ValueError(f"chunk 与向量数量不一致：{len(chunks)} vs {len(vectors)}")

        dim = len(vectors[0]) if vectors else self.dim
        with self._connect() as conn:
            if vectors:
                self._ensure_dim(dim, conn)
                self._ensure_vec_table(dim, conn)

            old_ids = [
                row["id"]
                for row in conn.execute(
                    "SELECT id FROM chunks WHERE source_id = ?", (source_id,)
                ).fetchall()
            ]
            if old_ids:
                conn.executemany("DELETE FROM chunks_fts WHERE rowid = ?", [(i,) for i in old_ids])
                conn.executemany("DELETE FROM vecs WHERE chunk_id = ?", [(i,) for i in old_ids])
                if self.backend == "sqlite-vec":
                    conn.executemany("DELETE FROM vec_chunks WHERE chunk_id = ?", [(i,) for i in old_ids])
            conn.execute("DELETE FROM chunks WHERE source_id = ?", (source_id,))

            for chunk, vector in zip(chunks, vectors):
                cursor = conn.execute(
                    "INSERT OR REPLACE INTO chunks (uid, source_id, page, idx, title, text) "
                    "VALUES (?,?,?,?,?,?)",
                    (chunk.uid, chunk.source_id, chunk.page, chunk.index, chunk.title, chunk.text),
                )
                chunk_id = cursor.lastrowid
                conn.execute(
                    "INSERT INTO chunks_fts (rowid, tokens) VALUES (?,?)",
                    (chunk_id, tokenize_for_fts(chunk.text)),
                )
                if self.backend == "sqlite-vec":
                    import sqlite_vec

                    conn.execute(
                        "INSERT INTO vec_chunks (chunk_id, embedding) VALUES (?,?)",
                        (chunk_id, sqlite_vec.serialize_float32(_normalize(vector))),
                    )
                else:
                    conn.execute(
                        "INSERT INTO vecs (chunk_id, dim, vec) VALUES (?,?,?)",
                        (chunk_id, len(vector), json.dumps(_normalize(vector))),
                    )

            self._set_meta("index_built_at", _now(), conn)
        return len(chunks)

    def clear_source(self, source_id: int) -> int:
        return self.replace_source(source_id, [], [])

    # ── 检索 ──────────────────────────────────────────────────────────────
    def search_fts(
        self, query: str, k: int = 5, source_ids: list[int] | None = None
    ) -> list[tuple[int, float]]:
        """关键词检索，返回 [(chunk_id, score)]，score 越大越相关。"""
        tokens = tokenize_for_fts(query).split()
        if not tokens:
            return []

        # 用 OR 而不是空格（=AND）：自然语言问题里总有虚词，
        # AND 会让"什么是可逆矩阵"这种问题因为"什么"不出现而整句失配。
        expression = " OR ".join(f'"{token}"' for token in tokens)

        sql = (
            "SELECT f.rowid AS chunk_id, bm25(chunks_fts) AS rank "
            "FROM chunks_fts f JOIN chunks c ON c.id = f.rowid "
            "WHERE chunks_fts MATCH ?"
        )
        params: list[object] = [expression]
        if source_ids:
            sql += f" AND c.source_id IN ({','.join('?' for _ in source_ids)})"
            params.extend(source_ids)
        sql += " ORDER BY rank LIMIT ?"
        params.append(k)

        with self._connect() as conn:
            rows = conn.execute(sql, params).fetchall()
        # SQLite 的 bm25 越小越相关（负数），取反变成"越大越好"，与向量分数同向。
        return [(row["chunk_id"], -float(row["rank"])) for row in rows]

    def search_vector(
        self, vector: list[float], k: int = 5, source_ids: list[int] | None = None
    ) -> list[tuple[int, float]]:
        """向量检索，返回 [(chunk_id, 余弦相似度)]。"""
        if not vector:
            return []
        if self.dim and len(vector) != self.dim:
            log.warning("查询向量维度 %s 与索引 %s 不一致", len(vector), self.dim)
            return []

        if self.backend == "sqlite-vec":
            return self._search_vec0(vector, k, source_ids)
        return self._search_numpy(vector, k, source_ids)

    def _search_vec0(
        self, vector: list[float], k: int, source_ids: list[int] | None
    ) -> list[tuple[int, float]]:
        import sqlite_vec

        # 带过滤条件时要多取一些：vec0 的 k 是"全局前 k"，
        # 先取回再按 source 过滤，否则很容易过滤完一条不剩。
        fetch = k * 4 if source_ids else k
        with self._connect() as conn:
            rows = conn.execute(
                "SELECT chunk_id, distance FROM vec_chunks "
                "WHERE embedding MATCH ? AND k = ?",
                (sqlite_vec.serialize_float32(vector), fetch),
            ).fetchall()

        allowed = set(source_ids or [])
        ids = [row["chunk_id"] for row in rows]
        owner = self._source_map(ids) if allowed else {}
        hits: list[tuple[int, float]] = []
        for row in rows:
            if allowed and owner.get(row["chunk_id"]) not in allowed:
                continue
            # 向量已归一化：L2 距离 d 与余弦相似度单调反向，转成相似度便于统一排序。
            distance = float(row["distance"])
            hits.append((row["chunk_id"], 1.0 / (1.0 + distance)))
        return hits[:k]

    def _source_map(self, chunk_ids: list[int]) -> dict[int, int]:
        """一次查出 chunk → source 的映射，避免逐行再查一遍（N+1）。"""
        if not chunk_ids:
            return {}
        placeholders = ",".join("?" for _ in chunk_ids)
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT id, source_id FROM chunks WHERE id IN ({placeholders})",
                chunk_ids,
            ).fetchall()
        return {row["id"]: row["source_id"] for row in rows}

    def _search_numpy(
        self, vector: list[float], k: int, source_ids: list[int] | None
    ) -> list[tuple[int, float]]:
        import numpy as np

        sql = "SELECT v.chunk_id, v.vec FROM vecs v"
        params: list[object] = []
        if source_ids:
            sql += (
                " JOIN chunks c ON c.id = v.chunk_id WHERE c.source_id IN "
                f"({','.join('?' for _ in source_ids)})"
            )
            params.extend(source_ids)

        with self._connect() as conn:
            rows = conn.execute(sql, params).fetchall()
        if not rows:
            return []

        matrix = np.array([json.loads(row["vec"]) for row in rows], dtype="float32")
        query = np.array(_normalize(vector), dtype="float32")
        # 向量都已归一化 → 点积即余弦相似度。
        scores = matrix @ query
        top = np.argsort(-scores)[:k]
        return [(int(rows[i]["chunk_id"]), float(scores[i])) for i in top]

    def get_chunks(self, chunk_ids: list[int]) -> dict[int, dict]:
        if not chunk_ids:
            return {}
        placeholders = ",".join("?" for _ in chunk_ids)
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT id, uid, source_id, page, idx, title, text FROM chunks "
                f"WHERE id IN ({placeholders})",
                chunk_ids,
            ).fetchall()
        return {
            row["id"]: {
                "chunkId": row["id"],
                "uid": row["uid"],
                "sourceId": row["source_id"],
                "page": row["page"],
                "index": row["idx"],
                "title": row["title"],
                "text": row["text"],
            }
            for row in rows
        }

    def stats(self) -> dict:
        with self._connect() as conn:
            chunks = conn.execute("SELECT COUNT(*) AS n FROM chunks").fetchone()["n"]
            sources = conn.execute(
                "SELECT COUNT(DISTINCT source_id) AS n FROM chunks"
            ).fetchone()["n"]
        return {
            "chunks": int(chunks),
            "sources": int(sources),
            "backend": self.backend,
            "dim": self.dim,
            "indexedAt": self.indexed_at or None,
        }


def _normalize(vector: list[float]) -> list[float]:
    norm = sum(value * value for value in vector) ** 0.5
    if norm == 0:
        return list(vector)
    return [value / norm for value in vector]


_store: VecStore | None = None


def get_store() -> VecStore:
    """单例：sqlite-vec 扩展加载有成本，没必要每次请求都做一遍探测。"""
    global _store
    if _store is None:
        _store = VecStore()
    return _store


def reset_store() -> None:
    global _store
    _store = None

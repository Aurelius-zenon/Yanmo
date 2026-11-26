"""嵌入（S6·R2）：把文本变成向量，并做内容哈希缓存。

三个后端，按可用性从高到低：

| 后端 | 何时用 | 代价 |
|---|---|---|
| `jina` | 配了 `JINA_API_KEY`（jina-embeddings-v4，支持 Matryoshka 截断维度） | 每次新内容都要联网 |
| `fastembed` | 本机装了 fastembed（默认 bge-small-zh-v1.5，纯本地） | 首次要下载模型 |
| `hashing` | 前两者都不可用（离线 / CI） | 只有词形匹配能力，没有语义 |

**为什么必须有 hashing 这个"低配版"？**
    RAG 链路上，嵌入是唯一一个"要下载几百 MB 模型"的环节。
    如果没有离线替身，任何一个新环境都得先联网才能跑测试，
    而测试本该是纯粹的本地行为。hashing 用「字 bigram + 词」做哈希映射，
    没有语义，但**形状、维度、归一化、缓存全部一致**，
    足以验证检索链路本身是否正确（评测脚本会坦诚显示它和语义模型的差距）。

**为什么缓存键是内容哈希，而不是 (source_id, page)？**
    同一段文字可能出现在多个位置（摘要页、正文、附录）。
    用内容做键，第二次遇到直接命中，既不重复付费也不重复推理；
    用位置做键，内容没变也会重算。
"""

from __future__ import annotations

import hashlib
import re
import sqlite3
import struct
from pathlib import Path
from typing import Protocol

from agents.config import Settings, get_settings


class EmbedderError(RuntimeError):
    """嵌入失败（模型下载失败、API 超时、返回维度不对）。

    调用方必须能区分"没有资料"和"嵌入坏了"：
    前者返回空结果，后者要降级到 FTS5 并把原因写日志。
    """


class Embedder(Protocol):
    """嵌入器协议：只要满足这三个成员，检索层不关心背后是谁。"""

    name: str

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        """批量嵌入"资料"侧文本（入库时用）。"""

    def embed_query(self, text: str) -> list[float]:
        """嵌入"查询"侧文本（检索时用）。"""


# ── 稳定哈希 ────────────────────────────────────────────────────────────────
def _stable_hash(token: str, dim: int) -> tuple[int, float]:
    """把 token 映射到 [0, dim) 的桶，并给一个 ±1 的符号。

    为什么不用内置 hash()？
        Python 对 str 的 hash 带进程级随机盐（PYTHONHASHSEED），
        今天写入的向量明天换个进程就查不到了——索引直接作废。
        所以必须用 hashlib 这类确定性摘要。

    为什么要符号（signed hashing）？
        只做加法时，所有碰撞都让桶值单调变大，文档越长越"相似"。
        带 ±1 后碰撞互相抵消，范数更接近真实词频分布。
    """
    digest = hashlib.blake2b(token.encode("utf-8"), digest_size=8).digest()
    value = int.from_bytes(digest, "big")
    return value % dim, (1.0 if (value >> 63) & 1 else -1.0)


_CJK_RUN = re.compile(r"[\u3400-\u9fff]+")
_TOKEN_RE = re.compile(r"[\u3400-\u9fff]+|[A-Za-z0-9_]+")


def _hash_tokens(text: str) -> list[str]:
    """把文本拆成可哈希的 token：中文取字 bigram，英文取小写词。

    中文为什么用 bigram 而不是单字？
        单字歧义太大（"的"、"是"到处都是）；bigram（"函数"、"矩阵"）
        已经能表达大部分术语，且不需要分词词典。
    """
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
    return tokens


def _l2_normalize(vector: list[float]) -> list[float]:
    """归一化后，余弦相似度 = 点积，检索时省掉一次除法。

    零向量（空文本）保持零向量，直接返回，避免除零。
    """
    norm = sum(value * value for value in vector) ** 0.5
    if norm == 0:
        return vector
    return [value / norm for value in vector]


class HashEmbedder:
    """离线替身：哈希向量化。无语义、但确定、零依赖、可缓存。"""

    def __init__(self, dim: int = 512):
        self.name = f"hashing-{dim}"
        self.dim = dim
        self.last_stats = {"cached": 0, "embedded": 0}

    def _vector(self, text: str) -> list[float]:
        vector = [0.0] * self.dim
        tokens = _hash_tokens(text) or [""]
        for token in tokens:
            bucket, sign = _stable_hash(token, self.dim)
            vector[bucket] += sign
        return _l2_normalize(vector)

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        self.last_stats = {"cached": 0, "embedded": len(texts)}
        return [self._vector(text) for text in texts]

    def embed_query(self, text: str) -> list[float]:
        return self._vector(text)


class _VectorCache:
    """内容哈希 → 向量的持久缓存（独立 sqlite 文件，与 vec.db 分开）。

    为什么单独一个文件？
        vec.db 里是可重建的派生数据，随时可以删；
        缓存的价值在于"重建索引时不用重新付费/重新推理"，
        它应该能独立于索引保留，也能独立清空。
    """

    def __init__(self, path: str | Path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self._connect() as conn:
            conn.execute(
                "CREATE TABLE IF NOT EXISTS cache ("
                "key TEXT PRIMARY KEY, dim INTEGER NOT NULL, vec BLOB NOT NULL)"
            )

    def _connect(self) -> sqlite3.Connection:
        return sqlite3.connect(self.path)

    @staticmethod
    def key(text: str) -> str:
        return hashlib.sha256(text.encode("utf-8")).hexdigest()

    def get_many(self, keys: list[str]) -> dict[str, list[float]]:
        if not keys:
            return {}
        placeholders = ",".join("?" for _ in keys)
        with self._connect() as conn:
            rows = conn.execute(
                f"SELECT key, vec FROM cache WHERE key IN ({placeholders})", keys
            ).fetchall()
        return {row[0]: _unpack(row[1]) for row in rows}

    def put_many(self, items: list[tuple[str, list[float]]]) -> None:
        if not items:
            return
        with self._connect() as conn:
            conn.executemany(
                "INSERT OR REPLACE INTO cache (key, dim, vec) VALUES (?,?,?)",
                [(key, len(vec), _pack(vec)) for key, vec in items],
            )


def _pack(vector: list[float]) -> bytes:
    """float32 打包：相比 JSON 省 3~4 倍空间，且 numpy 能零拷贝读。"""
    return struct.pack(f"<{len(vector)}f", *vector)


def _unpack(blob: bytes) -> list[float]:
    return list(struct.unpack(f"<{len(blob) // 4}f", blob))


class _CachedEmbedder:
    """带缓存的嵌入器骨架：子类只需实现 `_embed_raw`。"""

    name = ""

    def __init__(self, cache: _VectorCache | None):
        self.cache = cache
        self.last_stats = {"cached": 0, "embedded": 0}

    def _embed_raw(self, texts: list[str]) -> list[list[float]]:
        raise NotImplementedError

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        if self.cache is None:
            self.last_stats = {"cached": 0, "embedded": len(texts)}
            return self._embed_raw(texts)

        keys = [_VectorCache.key(text) for text in texts]
        cached = self.cache.get_many(keys)

        missing = [(key, text) for key, text in zip(keys, texts) if key not in cached]
        if missing:
            fresh = self._embed_raw([text for _, text in missing])
            self.cache.put_many([(key, vec) for (key, _), vec in zip(missing, fresh)])
            for (key, _), vec in zip(missing, fresh):
                cached[key] = vec

        self.last_stats = {"cached": len(texts) - len(missing), "embedded": len(missing)}
        return [cached[key] for key in keys]

    def embed_query(self, text: str) -> list[float]:
        """查询侧也过缓存：同一个问题反复问（调试、评测）时零成本。"""
        return self.embed_documents([text])[0]

    def reembed(self, texts: list[str]) -> list[list[float]]:
        """绕过缓存重算（`force=true` 时用），并把新结果写回缓存。

        为什么需要它？
            缓存键是内容哈希，正常情况永远命中——这正是问题：
            换了模型版本、但文本没变时，旧向量会被一直复用。
            force 是给"我升级了嵌入模型、要重建"留的显式出口。
        """
        vectors = self._embed_raw(texts)
        if self.cache is not None:
            self.cache.put_many(
                [(_VectorCache.key(text), vec) for text, vec in zip(texts, vectors)]
            )
        self.last_stats = {"cached": 0, "embedded": len(texts)}
        return vectors


class FastEmbedder(_CachedEmbedder):
    """本地 ONNX 嵌入（fastembed）。首次调用才加载模型。"""

    def __init__(self, model_name: str, cache: _VectorCache | None = None):
        super().__init__(cache)
        self.name = model_name
        self._model = None

    def _load(self):
        """懒加载：构造 Embedder 不该触发几百 MB 的下载。

        这样即使模型没下好，健康检查、FTS5 检索、其它接口仍然正常。
        """
        if self._model is None:
            try:
                from fastembed import TextEmbedding

                self._model = TextEmbedding(model_name=self.name)
            except Exception as exc:  # noqa: BLE001 — 缺包/下载失败/ONNX 不兼容
                raise EmbedderError(
                    f"fastembed 加载失败（{type(exc).__name__}）：{exc}。"
                    "可设置 EMBEDDING_BACKEND=hashing 离线运行，或配置 HF_ENDPOINT 镜像。"
                ) from exc
        return self._model

    def _embed_raw(self, texts: list[str]) -> list[list[float]]:
        model = self._load()
        try:
            return [list(map(float, vec)) for vec in model.embed(texts)]
        except Exception as exc:  # noqa: BLE001
            raise EmbedderError(f"fastembed 嵌入失败：{exc}") from exc


class JinaEmbedder(_CachedEmbedder):
    """jina-embeddings-v4（HTTP）。支持 Matryoshka：按 dimensions 截断维度。"""

    ENDPOINT = "https://api.jina.ai/v1/embeddings"

    def __init__(
        self,
        api_key: str,
        model: str = "jina-embeddings-v4",
        dim: int = 1024,
        cache: _VectorCache | None = None,
        timeout: float = 60.0,
    ):
        super().__init__(cache)
        self.api_key = api_key
        self.name = f"{model}@{dim}"
        self.model = model
        self.dim = dim
        self.timeout = timeout

    def _embed_raw(self, texts: list[str], task: str = "retrieval.passage") -> list[list[float]]:
        """task 必须区分 passage / query。

        jina v4 是非对称模型：资料用 retrieval.passage、问题用 retrieval.query，
        两边用错任务会让"问题"和"答案"被映射到不同子空间，召回明显变差。
        """
        import httpx

        payload = {
            "model": self.model,
            "task": task,
            "dimensions": self.dim,
            "input": [{"text": text} for text in texts],
        }
        try:
            resp = httpx.post(
                self.ENDPOINT,
                json=payload,
                headers={"Authorization": f"Bearer {self.api_key}"},
                timeout=self.timeout,
            )
        except httpx.HTTPError as exc:
            raise EmbedderError(f"jina 请求失败：{exc}") from exc

        if resp.status_code >= 400:
            raise EmbedderError(f"jina 返回 {resp.status_code}：{resp.text[:200]}")

        data = resp.json().get("data") or []
        if len(data) != len(texts):
            raise EmbedderError(f"jina 返回条数不符：期望 {len(texts)}，实际 {len(data)}")

        # 按 index 回排：并发场景下服务端不保证顺序与入参一致。
        ordered = sorted(data, key=lambda item: item.get("index", 0))
        return [list(map(float, item.get("embedding") or [])) for item in ordered]

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        if self.cache is None:
            self.last_stats = {"cached": 0, "embedded": len(texts)}
            return self._embed_raw(texts, task="retrieval.passage")
        return super().embed_documents(texts)

    def embed_query(self, text: str) -> list[float]:
        # 查询侧不走缓存：问题通常只问一次，而 task 与入库不同，
        # 用缓存键会与 passage 向量混淆（同一文本、两种向量）。
        return self._embed_raw([text], task="retrieval.query")[0]


def _cache_path(settings: Settings) -> str:
    """`data/vec.db` → `data/vec.emb.db`，与索引同目录、不同文件。"""
    return str(Path(settings.vec_db_path).with_suffix(".emb.db"))


def build_embedder(settings: Settings | None = None) -> Embedder:
    """按配置选择后端。这个函数**不联网、不下载**，只做能力探测。"""
    settings = settings or get_settings()
    backend = settings.embedding_backend
    cache = _VectorCache(_cache_path(settings))

    if backend == "jina":
        if not settings.jina_configured:
            return HashEmbedder(settings.embed_dim)
        return JinaEmbedder(
            api_key=settings.jina_api_key,
            model=settings.jina_model,
            dim=settings.embed_dim,
            cache=cache,
        )

    if backend == "hashing":
        return HashEmbedder(settings.embed_dim)

    fastembed_available = _module_available("fastembed")
    if backend == "fastembed" or (backend == "auto" and fastembed_available):
        return FastEmbedder(settings.embed_model, cache=cache)

    # auto 且没装 fastembed：优先 jina（有 Key），否则离线替身。
    if settings.jina_configured:
        return JinaEmbedder(
            api_key=settings.jina_api_key,
            model=settings.jina_model,
            dim=settings.embed_dim,
            cache=cache,
        )
    return HashEmbedder(settings.embed_dim)


def _module_available(name: str) -> bool:
    """find_spec 只查"装没装"，不 import，避免启动时拉起 onnxruntime。"""
    import importlib.util

    try:
        return importlib.util.find_spec(name) is not None
    except (ImportError, ValueError):
        return False


_embedder: Embedder | None = None


def get_embedder() -> Embedder:
    """进程级单例：模型加载一次就够，重复构造会反复占内存。"""
    global _embedder
    if _embedder is None:
        _embedder = build_embedder()
    return _embedder


def reset_embedder() -> None:
    global _embedder
    _embedder = None

"""RAG 子包（S6）：切块 → 嵌入 → 向量/关键词存储 → 混合检索。

为什么用一个子包而不是散在 agents/ 根目录？
    这四步的边界非常清楚，而且**只有 retrieval.py 需要对外**。
    收进子包后，外部只能 `from agents.retrieval import retrieve`，
    不会有人顺手 import store 去直接写向量表——写入口只有一个。
"""

from agents.rag.chunker import Chunk, chunk_pages, split_text

__all__ = ["Chunk", "chunk_pages", "split_text"]

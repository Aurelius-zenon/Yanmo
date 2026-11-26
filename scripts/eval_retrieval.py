"""检索评测（S6·R4）：对比「仅 FTS5 / 仅向量 / 混合」三组命中率。

为什么要专门写评测脚本，而不是"感觉搜得挺准"？
    检索质量是 RAG 里**唯一无法靠读代码判断**的部分：
    改一个 chunk_size、换一个嵌入模型，代码都照样通过测试，
    但召回可能从 80% 掉到 40%。没有数字，所有调参都是玄学。

指标口径（只衡量"找没找到"，不衡量"答得好不好"）：
    hit@k  前 k 条里是否出现期望关键词（0/1），对全部 query 取平均 → 命中率
    MRR    第一条命中的名次的倒数（1/rank），越接近 1 越好

两种跑法：
    python scripts/eval_retrieval.py            # 内置小语料，离线可跑（演示/回归）
    python scripts/eval_retrieval.py --live     # 用 vec.db 里已建好的真实索引

内置语料的意义：它把"检索链路"和"外部依赖"解耦——
在没配 Java、没下模型的机器上，也能验证 RRF、分词、打分是否正常。
"""

from __future__ import annotations

import argparse
import os
import sys
import tempfile
from pathlib import Path

# 允许 `python scripts/eval_retrieval.py` 直接跑（把仓库根加入 import 路径）
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agents.config import get_settings  # noqa: E402
from agents.rag.chunker import chunk_pages  # noqa: E402
from agents.rag.embedder import HashEmbedder, build_embedder  # noqa: E402
from agents.rag.store import VecStore, get_store  # noqa: E402
from agents.retrieval import retrieve  # noqa: E402

# 内置语料：三段风格不同的教材文字（定义式 / 推导式 / 对比式），
# 这样能同时考验"关键词命中"和"语义相近"两种能力。
DEMO_PAGES = [
    {
        "sourceId": 1,
        "page": 1,
        "title": "线性代数",
        "text": (
            "矩阵可逆的充要条件是行列式不为零。若方阵 A 可逆，则存在方阵 B 使 AB = BA = E，"
            "称 B 为 A 的逆矩阵，记作 A 的负一次方。逆矩阵存在时，线性方程组 Ax=b 有唯一解。"
        ),
    },
    {
        "sourceId": 1,
        "page": 2,
        "title": "线性代数",
        "text": (
            "特征值与特征向量描述线性变换的不变方向。对非零向量 x，若 Ax=λx，"
            "则 λ 为特征值，x 为对应的特征向量。特征值之积等于行列式，之和等于迹。"
        ),
    },
    {
        "sourceId": 1,
        "page": 3,
        "title": "概率论",
        "text": (
            "贝叶斯公式把先验概率与似然结合得到后验概率。条件独立指在给定第三事件的条件下，"
            "两个事件相互独立。全概率公式按完备事件组对样本空间做划分后加权求和。"
        ),
    },
    {
        "sourceId": 2,
        "page": 1,
        "title": "高等数学",
        "text": (
            "函数在一点连续要求左极限、右极限与函数值三者相等。"
            "可导必连续，但连续不一定可导，例如绝对值函数在原点。"
        ),
    },
    {
        "sourceId": 2,
        "page": 2,
        "title": "高等数学",
        "text": (
            "拉格朗日中值定理：闭区间连续、开区间可导，则存在一点使导数等于两端点连线的斜率。"
            "它是罗尔定理的推广，也是泰勒公式的来源。"
        ),
    },
    {
        "sourceId": 3,
        "page": 1,
        "title": "数据结构",
        "text": (
            "二叉搜索树的中序遍历得到有序序列。平衡因子用于衡量左右子树高度差，"
            "红黑树通过颜色约束把最坏查找复杂度控制在 O(log n)。"
        ),
    },
]

# 每条 query 给出"什么算命中"：一个必须出现在片段里的关键词。
# 这样评测不依赖人工标注相关性，可重复、可对比。
DEMO_QUERIES = [
    {"query": "矩阵什么时候可以求逆", "expect": "行列式不为零"},
    {"query": "方程组唯一解的条件", "expect": "唯一解"},
    {"query": "什么是不变方向", "expect": "特征向量"},
    {"query": "先验概率怎么变成后验", "expect": "贝叶斯"},
    {"query": "两个事件在给定条件下独立", "expect": "条件独立"},
    {"query": "连续和可导谁推谁", "expect": "可导必连续"},
    {"query": "中值定理的斜率含义", "expect": "斜率"},
    {"query": "让查找保持对数时间的树", "expect": "红黑树"},
    # 干扰项：两页都出现"行列式"，只有第二页讲了它和特征值的关系。
    # 这条用来暴露"只看关键词"的局限，也是三组对照最该看的一行。
    {"query": "行列式和特征值之间有什么关系", "expect": "特征值之积"},
]

STRATEGIES = ("fts", "vector", "hybrid")


def build_demo_store(use_hash: bool = False) -> tuple[VecStore, object]:
    """建一个临时索引，函数返回后调用方负责清理目录。"""
    path = os.path.join(tempfile.mkdtemp(prefix="eval-rag-"), "vec.db")
    store = VecStore(path)
    # 默认跟随配置（有 fastembed 就是真语义模型）；--hash 强制离线替身，
    # 这样 CI / 没网的机器也能跑通链路验证。
    embedder = HashEmbedder(get_settings().embed_dim) if use_hash else build_embedder()
    chunks = chunk_pages(DEMO_PAGES, size=100, overlap=20)
    # 按 source 分组写入：replace_source 的删除范围是"这一份资料"，
    # 把不同 source 的片段混在一次调用里会让重复建索引时删不干净。
    by_source: dict[int, list] = {}
    for chunk in chunks:
        by_source.setdefault(chunk.source_id, []).append(chunk)
    for source_id, items in by_source.items():
        store.replace_source(
            source_id, items, embedder.embed_documents([c.text for c in items])
        )
    return store, embedder


def evaluate(hits: list[dict], expect: str) -> tuple[int, float]:
    """返回 (是否命中, 第一条命中的倒数名次)。"""
    for rank, hit in enumerate(hits, start=1):
        if expect in hit["text"]:
            return 1, 1.0 / rank
    return 0, 0.0


def run(store, embedder, queries, top_k: int = 3) -> dict[str, dict]:
    table: dict[str, dict] = {}
    for strategy in STRATEGIES:
        hit_sum = 0
        mrr_sum = 0.0
        misses: list[str] = []
        for item in queries:
            hits = retrieve(
                item["query"],
                top_k=top_k,
                strategy=strategy,
                store=store,
                embedder=embedder,
            )
            hit, rr = evaluate(hits, item["expect"])
            hit_sum += hit
            mrr_sum += rr
            if not hit:
                misses.append(item["query"])
        table[strategy] = {
            "hitRate": hit_sum / len(queries),
            "mrr": mrr_sum / len(queries),
            "misses": misses,
        }
    return table


def print_table(table: dict[str, dict], total: int, top_k: int, embedder_name: str) -> None:
    print(f"\n检索评测（{total} 条 query，hit@{top_k}）")
    print(f"{'策略':<8}{'命中率':>10}{'MRR':>10}   未命中")
    for strategy, row in table.items():
        misses = "；".join(row["misses"]) if row["misses"] else "—"
        print(f"{strategy:<8}{row['hitRate']:>9.0%}{row['mrr']:>10.3f}   {misses}")

    # 平手时优先报 hybrid：它是设计上的默认策略，不该因为字典顺序输给单路。
    best = max(
        table, key=lambda name: (table[name]["hitRate"], table[name]["mrr"], name == "hybrid")
    )
    print(f"\n最优：{best}（命中率 {table[best]['hitRate']:.0%}，MRR {table[best]['mrr']:.3f}）")
    if embedder_name.startswith("hashing"):
        print(
            "注意：当前是 hashing 离线替身（按字面哈希，无语义），"
            "它只能证明链路通，不能体现语义召回的收益；\n"
            "      换成 fastembed / jina 后重跑，才能看到「改写提问」类 query 的差距。"
        )


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG 检索三组对照评测")
    parser.add_argument("--live", action="store_true", help="使用 vec.db 真实索引")
    parser.add_argument("--hash", action="store_true", help="内置语料强制用 hashing 替身（离线）")
    parser.add_argument("--top-k", type=int, default=3)
    args = parser.parse_args()

    if args.live:
        store = get_store()
        if store.stats()["chunks"] == 0:
            print("索引为空：先调用 POST /internal/v1/rag/index 建索引，再跑本脚本。")
            return 1
        embedder = build_embedder()
        print(f"使用真实索引：{store.stats()}")
    else:
        store, embedder = build_demo_store(use_hash=args.hash)
        print(f"使用内置语料：{store.stats()}，嵌入后端 {embedder.name}")

    table = run(store, embedder, DEMO_QUERIES, args.top_k)
    print_table(table, len(DEMO_QUERIES), args.top_k, embedder.name)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

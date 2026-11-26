"""切块（S6·R1）：把一页正文切成适合检索与注入的片段。

为什么不直接用「每 N 个字符切一刀」？
    中文没有空格，硬切经常把一个词甚至一个公式拦腰截断：
    「二次函数」被切成「二次函」+「数」，两半都检索不到原意。
    所以这里按 **句子边界优先、长度上限兜底** 的两级策略：

    1. 先按句末标点（。！？；换行）切成句子，句子是最小的"不可再分的语义单位"；
    2. 顺序累加句子，超过 chunk_size 就封口；
    3. 新片段回带上一段结尾的 overlap 个字符，避免答案恰好落在切口另一侧。

为什么 overlap 不是越大越好？
    overlap 直接乘以片段数就是存储与嵌入成本。经验值 10%~20% 足够覆盖
    "关键词在上句、解释在下句"这种常见情况；再大只是重复劳动。

为什么 chunk 的编号从 1 开始、且按页重置？
    前端与提示词里都按「第 N 页 · 第 K 段」引用。跨页连续编号会让
    "第 3 页第 12 段"这种引用无法核对，按页重置才与纸质书一致。
"""

from __future__ import annotations

import re
from dataclasses import dataclass

# 句末标点：中英文都算。分号也切，因为长难句常在分号处转折。
_SENTENCE_END = set("。！？；!?;\n")

# 连续空白压成一个空格：PDF 抽出的文本常常带大段缩进空格，
# 不压缩会让"长度"被空白吃掉，实际信息量远小于 chunk_size。
_BLANK_RE = re.compile(r"[ \t\u3000]+")


@dataclass(frozen=True)
class Chunk:
    """一个可检索片段。

    frozen=True：切块结果一旦产出就不该被下游改写。
    如果检索阶段需要"把片段拼成上下文"，那是拼一份新的字符串，而不是改 Chunk。
    """

    source_id: int
    page: int
    index: int          # 页内序号，从 1 开始
    title: str
    text: str

    @property
    def uid(self) -> str:
        """全局唯一键：`资料:页:段`。

        为什么不用数据库自增 id 当唯一键？
            重建索引时自增 id 会变，而 uid 由内容位置决定，重复导入同一页
            会命中同一个 uid，`INSERT OR REPLACE` 天然幂等。
        """
        return f"{self.source_id}:{self.page}:{self.index}"


def _split_sentences(text: str) -> list[str]:
    """按句末标点切句，**保留标点**。

    保留标点是为了让片段读起来仍是完整句子；
    后续要拼回全文时也不会丢信息。
    """
    sentences: list[str] = []
    buffer: list[str] = []
    for char in text:
        buffer.append(char)
        if char in _SENTENCE_END:
            sentences.append("".join(buffer))
            buffer = []
    if buffer:
        sentences.append("".join(buffer))
    return sentences


def _explode_long_sentences(sentences: list[str], size: int) -> list[str]:
    """把超长句切成不超过 size 的块。

    为什么需要这一步？
        目录页、公式推导、PDF 表格抽出来的文本可能是几千字没有句号的"一句"。
        如果不先炸开，`len(cur) + len(unit) > size` 的判断永远不会命中，
        最终产出一个远超上限的片段——向量会被"平均"得失去焦点。
    """
    out: list[str] = []
    for sentence in sentences:
        if len(sentence) <= size:
            out.append(sentence)
            continue
        for start in range(0, len(sentence), size):
            out.append(sentence[start : start + size])
    return out


def split_text(text: str, size: int = 400, overlap: int = 80) -> list[str]:
    """纯文本切块（不涉及页码，便于单测与复用）。

    size / overlap 的合法关系由调用方保证；这里再做一次夹取，
    是因为"overlap >= size"会让每次封口后新片段完全等于旧片段——
    一个能在生产环境悄悄制造死循环的配置错误。
    """
    if not text or not text.strip():
        return []

    size = max(50, int(size))
    overlap = max(0, min(int(overlap), size // 2))

    normalized = _BLANK_RE.sub(" ", text.replace("\r\n", "\n"))
    units = _explode_long_sentences(_split_sentences(normalized), size)

    chunks: list[str] = []
    current = ""
    for unit in units:
        if current and len(current) + len(unit) > size:
            chunks.append(current.strip())
            # 只有上一段够长时才回带，否则会把整段重复一遍。
            tail = current[-overlap:] if overlap and len(current) > overlap * 2 else ""
            current = tail + unit
            # 回带后仍可能超限（上一段接近上限 + 本句也很长）：
            # 这时宁可丢掉 overlap，也不能产出超过 size 的片段——
            # 否则"上限"就成了建议值，向量会被拉长稀释。
            if len(current) > size:
                current = unit
        else:
            current += unit

    if current.strip():
        chunks.append(current.strip())
    return [chunk for chunk in chunks if chunk]


def chunk_pages(
    pages: list[dict],
    size: int = 400,
    overlap: int = 80,
) -> list[Chunk]:
    """按页切块。

    pages 的元素形状来自 Java 的 `/internal/v1/documents/{id}/text`：
        {"sourceId": 12, "page": 42, "text": "...", "title": "第三章"}
    这里对缺失字段做降级而不是抛错：一页脏数据不该让整本书索引失败。
    """
    chunks: list[Chunk] = []
    for page in pages:
        source_id = int(page.get("sourceId") or 0)
        page_no = int(page.get("page") or 1)
        title = str(page.get("title") or f"资料 {source_id}")
        text = str(page.get("text") or "")

        for index, piece in enumerate(split_text(text, size, overlap), start=1):
            chunks.append(
                Chunk(
                    source_id=source_id,
                    page=page_no,
                    index=index,
                    title=title,
                    text=piece,
                )
            )
    return chunks

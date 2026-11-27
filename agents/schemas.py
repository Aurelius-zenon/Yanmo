"""请求/响应模型（Pydantic v2）。

为什么可选字段的 alias 必须写在 Annotated 里？
    pydantic 2.14 实测：
        thread_id: Annotated[str, Field(alias="threadId")] | None = None
    会把 Field 挂到 union 成员上，字段本身拿不到 alias，
    结果请求里的 threadId 被静默忽略（thread_id 恒为 None）——
    这是一个不会报错、只会"悄悄丢参数"的坑。
    正确写法：
        thread_id: Annotated[str | None, Field(alias="threadId")] = None
"""

from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field


class ChatRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    message: str = Field(min_length=1, max_length=4000, description="用户本轮输入")
    mode: Literal["freechat", "document"] = Field(
        default="freechat", description="freechat 自由对话 / document 文档模式"
    )
    source_ids: Annotated[list[int], Field(alias="sourceIds", default_factory=list)]
    page: int = Field(default=1, ge=1, description="文档页码，从 1 开始")
    thread_id: Annotated[str | None, Field(alias="threadId")] = None
    topic: Literal["concept", "problem"] = Field(
        default="concept", description="议题类型：concept 概念探讨 / problem 解题推演"
    )


class SaveCardRequest(BaseModel):
    """S5 使用；S3 先定义，避免路由契约临时改形状。"""

    model_config = ConfigDict(populate_by_name=True)

    thread_id: Annotated[str, Field(alias="threadId", min_length=1, pattern=r"^feynman:\d+:\d+$")]
    source_id: Annotated[int, Field(alias="sourceId", ge=0)]
    page: int = Field(default=1, ge=1)
    round_ids: Annotated[list[str], Field(alias="roundIds", default_factory=list)]

    # S5：两段式确认。第一次 confirm=false 拿预览，第二次 confirm=true 落库。
    round_indices: Annotated[list[int], Field(alias="roundIndices", default_factory=list)]
    confirm: bool = False


class IndexRequest(BaseModel):
    """S6 建索引请求（contracts/openapi-ai.yaml · IndexRequest）。

    source_id 缺省 = 全量重建。注意这里用 `int | None` 包在 Annotated 外层，
    原因见文件头的 alias 坑说明。
    """

    model_config = ConfigDict(populate_by_name=True)

    source_id: Annotated[int | None, Field(alias="sourceId", ge=1)] = None
    force: bool = Field(default=False, description="true 时忽略内容哈希缓存重新嵌入")


class QueryRequest(BaseModel):
    """S6 检索调试请求（评测脚本与手动排查共用）。"""

    model_config = ConfigDict(populate_by_name=True)

    query: str = Field(min_length=1, max_length=500)
    source_ids: Annotated[list[int], Field(alias="sourceIds", default_factory=list)]
    top_k: Annotated[int, Field(alias="topK", ge=1, le=50)] = 5
    strategy: Literal["hybrid", "vector", "fts"] = Field(
        default="hybrid", description="hybrid 融合 / vector 仅向量 / fts 仅关键词"
    )

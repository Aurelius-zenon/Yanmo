"""可观测接入（S1）：LangSmith 追踪的环境变量开关。

为什么用环境变量而不是 SDK 调用？
    LangChain/LangGraph 的追踪是"读环境变量后自动埋点"的机制，
    代码里不需要 import langsmith，也不需要给每个节点包 try/except。
    这样做的代价是"隐式"，所以这里显式收口成一个函数，避免散落在各处设置。

安全：
    - 缺省关闭（langsmith_tracing=False），本地开发不会把对话发到第三方；
    - 只有显式开启且配置了 key 才注入，避免空 key 导致每条 trace 报错；
    - 返回值告诉调用方"是否真的开了"，便于 /healthz 展示。
"""

from __future__ import annotations

import os

from agents.config import Settings, get_settings


def apply_tracing_env(settings: Settings | None = None) -> bool:
    """按配置注入 LangSmith 环境变量，返回是否启用。

    同时设置 LANGSMITH_* 与 LANGCHAIN_TRACING_V2：
    - LANGSMITH_* 是新版变量名；
    - LANGCHAIN_TRACING_V2 兼容旧版集成与部分第三方封装。
    两者同时存在不会冲突，取到任意一个即生效。
    """
    s = settings or get_settings()
    if not s.langsmith_tracing or not s.langsmith_api_key:
        return False

    os.environ["LANGSMITH_TRACING"] = "true"
    os.environ["LANGSMITH_API_KEY"] = s.langsmith_api_key
    os.environ["LANGSMITH_PROJECT"] = s.langsmith_project
    os.environ["LANGCHAIN_TRACING_V2"] = "true"
    return True

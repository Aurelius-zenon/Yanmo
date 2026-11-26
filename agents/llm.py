"""模型层（S0）：构造聊天模型的唯一入口。

三个刻意的设计选择，都能在面试里展开：

1. 懒加载单例
   init_chat_model 会创建 HTTP 客户端与连接池。若在模块导入期构造：
   - pytest 收集用例时就联网初始化，测试变慢且依赖网络；
   - 每次调用新建客户端，连接无法复用。
   因此改成"第一次真正要用时才建，之后复用"。

2. 缺配置时抛 LLMNotConfigured，而不是返回 None
   返回 None 会把判断责任推给每个调用方，迟早有人忘了判空。
   抛异常让"未配置"在最早的地方暴露，并且可以被上层翻译成降级提示。

3. 允许注入模型（依赖倒置）
   build_graph(model=...) 接受外部传入的模型，测试即可塞 FakeChatModel，
   不必 monkeypatch 全局变量。这是"可测试性"设计，不是为测试而测试：
   全局单例一旦被 monkeypatch，用例之间的污染很难排查。
"""

from __future__ import annotations

from langchain.chat_models import init_chat_model
from langchain_core.language_models.chat_models import BaseChatModel

from agents.config import Settings, get_settings


class LLMNotConfigured(RuntimeError):
    """未配置 LLM_MODEL / LLM_API_KEY 时抛出。

    上层（S3 的 /healthz 与聊天路由）捕获它并返回
    LLM_NOT_CONFIGURED 错误码 / 演示模式提示，而不是 500。
    """


def build_chat_model(settings: Settings | None = None) -> BaseChatModel:
    """按配置构造一个聊天模型实例（不缓存）。

    - model_provider 固定 openai：DeepSeek、通义、Kimi、本地 vLLM 都兼容该协议；
    - base_url 为空时交给 SDK 用官方地址；
    - temperature 默认 0.4：费曼教练需要一定表达变化，但又不能胡编。
    """
    s = settings or get_settings()
    if not s.llm_configured:
        raise LLMNotConfigured(
            "未配置 LLM_MODEL / LLM_API_KEY；请复制 .env.example 为 .env 并填写"
        )

    return init_chat_model(
        s.llm_model,
        model_provider="openai",
        api_key=s.llm_api_key,
        base_url=s.llm_base_url or None,
        temperature=s.llm_temperature,
        timeout=s.llm_timeout_seconds,
    )


_model: BaseChatModel | None = None


def get_chat_model() -> BaseChatModel:
    """懒加载单例。整个进程复用同一个客户端与连接池。"""
    global _model
    if _model is None:
        _model = build_chat_model()
    return _model


def reset_chat_model() -> None:
    """清空单例（测试 / 配置热更新）。"""
    global _model
    _model = None

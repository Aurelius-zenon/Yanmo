"""配置层（S0）：所有可变参数与密钥的唯一入口。

为什么单独一层？
    配置会被 LLM、图、路由、观测同时使用。如果让 config 反过来 import 业务模块，
    就会出现 "改一个环境变量要动业务代码" 的环。所以这里的约束是硬性的：
    **只依赖 pydantic-settings 与标准库，不 import 本项目任何业务模块。**

为什么用 pydantic-settings 而不是手写 os.getenv？
    1. 自动做类型转换（"720" → int），手写 getenv 忘了 int() 就会在运行期炸；
    2. 自动从 .env 读取，本地开发零配置；
    3. 字段即文档，IDE 能补全，评审时一眼看全。

安全约束：
    - 任何密钥都不允许出现在日志里。需要打印配置时用 Settings.masked_summary()。
    - 测试用 reset_settings() 清缓存 + monkeypatch 环境变量，绝不读取真实 .env。
"""

from __future__ import annotations

from functools import lru_cache

from pydantic import Field, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """进程级配置快照。

    字段名与环境变量一一对应（大小写不敏感）：
        llm_api_key  ←  LLM_API_KEY
        jwt_secret   ←  JWT_SECRET
    前缀规则由 pydantic-settings 自动处理，不需要手写映射表。
    """

    model_config = SettingsConfigDict(
        env_file=".env",          # 本地开发：仓库根目录 .env（已加入 .gitignore）
        env_file_encoding="utf-8",
        extra="ignore",           # 允许 .env 里有暂时用不到的键，避免"多一行就启动失败"
        case_sensitive=False,
    )

    # ── LLM：统一走 OpenAI 兼容协议（DeepSeek / Qwen / 本地 vLLM 都适用）──────
    llm_model: str = ""
    llm_api_key: str = ""
    llm_base_url: str = ""
    llm_temperature: float = 0.4
    llm_timeout_seconds: float = 60.0

    # ── 鉴权：internal_token 是 AI 的唯一凭据；口令/JWT 由 Java 持有 ─────────
    # app_password 与 jwt_secret 在 AI 侧不参与校验（REQ-F-14），保留仅为配置结构对齐。
    app_password: str = ""
    jwt_secret: str = ""
    jwt_expire_minutes: int = 720
    internal_token: str = ""

    # ── Java 主服务（S2 的工具通过它取数；AI 不直连 app.db）────────────────
    app_base_url: str = "http://127.0.0.1:8080"
    app_timeout_seconds: float = 10.0

    # ── 可观测：缺省全关，本地零成本、零外部依赖 ────────────────────────────
    sentry_dsn: str = ""
    langsmith_tracing: bool = False
    langsmith_api_key: str = ""
    langsmith_project: str = "yanmo-feynman"

    # ── 图行为 ─────────────────────────────────────────────────────────────
    # ReAct 循环上限：防止模型反复调用工具烧钱。S2 起生效。
    max_iterations: int = Field(default=6, ge=1, le=10)

    # ── RAG（S6）──────────────────────────────────────────────────────────
    # 向量库放 AI 服务自己的一侧（vec.db），与 Java 的 app.db 物理隔离：
    #   写者唯一原则——app.db 只由 Java 写，vec.db 只由 AI 写，互不越界。
    vec_db_path: str = "data/vec.db"
    # auto = 能用 fastembed 就用，否则退到 hashing（离线可用，无下载）
    embedding_backend: str = "auto"
    embed_model: str = "BAAI/bge-small-zh-v1.5"
    # hashing 退化模式与 jina 的 Matryoshka 维度；fastembed 用模型自带维度
    embed_dim: int = Field(default=512, ge=64, le=4096)
    jina_api_key: str = ""
    jina_model: str = "jina-embeddings-v4"
    rag_chunk_size: int = Field(default=400, ge=100, le=2000)
    rag_chunk_overlap: int = Field(default=80, ge=0, le=800)
    rag_top_k: int = Field(default=5, ge=1, le=20)

    @field_validator("llm_base_url", "app_base_url")
    @classmethod
    def _strip_trailing_slash(cls, value: str) -> str:
        """去掉末尾斜杠，避免拼接出 //chat/completions 这种被网关 403 的路径。"""
        return value.rstrip("/")

    @field_validator("embedding_backend")
    @classmethod
    def _check_backend(cls, value: str) -> str:
        """提前拒绝拼错的后端名。

        放在校验器里而不是运行期：配置错误应该在启动时炸，
        而不是等用户问第一个文档问题时才发现"检索一直返回空"。
        """
        allowed = {"auto", "fastembed", "jina", "hashing"}
        normalized = value.strip().lower()
        if normalized not in allowed:
            raise ValueError(f"EMBEDDING_BACKEND 必须是 {sorted(allowed)} 之一")
        return normalized

    @property
    def jina_configured(self) -> bool:
        """jina 需要 Key；没有 Key 时无论后端怎么配都要降级。"""
        return bool(self.jina_api_key.strip())

    # ── 派生判断（而不是让调用方自己拼条件）──────────────────────────────────

    @property
    def llm_configured(self) -> bool:
        """模型与密钥都具备才算可用。只配一半等于没配，必须显式区分。"""
        return bool(self.llm_model.strip() and self.llm_api_key.strip())

    def masked_summary(self) -> dict[str, object]:
        """可安全打印的配置摘要：密钥只留前 4 位。"""
        key = self.llm_api_key
        return {
            "llm_model": self.llm_model or "(未配置)",
            "llm_base_url": self.llm_base_url or "(官方默认)",
            "llm_api_key": (key[:4] + "***") if key else "(未配置)",
            "llm_temperature": self.llm_temperature,
            "internal_token": "***" if self.internal_token else "(未配置)",
            "langsmith_tracing": self.langsmith_tracing,
            "max_iterations": self.max_iterations,
        }


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    """进程内单例。

    为什么缓存？
        pydantic-settings 每次实例化都会读一遍 .env 与全部环境变量；
        图里每个节点都 new 一次 Settings 属于无谓 IO。
    代价：
        测试必须显式 reset_settings()，否则用例之间会串味——这是刻意的取舍。
    """
    return Settings()


def reset_settings() -> None:
    """清空缓存（仅测试与热重载使用）。"""
    get_settings.cache_clear()


def llm_available() -> bool:
    """S0 准出检查点：无 Key 返回 False，有 Key 返回 True。

    独立成模块级函数是为了让验收命令能一行跑通：
        python -c "from agents.config import llm_available; print(llm_available())"
    它**不抛异常**——"没配模型"是正常状态（本地纯离线调试），不是错误。
    """
    return get_settings().llm_configured

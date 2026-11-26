"""yanmo-ai 独立 FastAPI 应用（:8090）。

为什么要独立应用，而不是挂在 Yanmo 的 ui/app.py 里？
    1. 故障隔离：LLM 超时/崩溃不应该拖垮卡片复习与阅读器（主站是 Java，同理）；
    2. 依赖隔离：AI 侧要装 langchain/langgraph，主站不需要，镜像各自瘦身；
    3. 部署独立：容器平台上两个 service 各自扩缩容，不共享进程。

路由前缀 `/internal/v1` 是契约（contracts/openapi-ai.yaml）：
    这批接口只给 Java 主服务调用，用户 JWT 在 Java 侧校验，AI 侧只认内部 token。
    这不是"少了鉴权"，而是"鉴权在正确的边界做"——用户态在网关，服务态在内部。

启动：
    uvicorn agents.app:app --port 8090
"""

from __future__ import annotations

from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from fastapi.openapi.docs import get_swagger_ui_html
from fastapi.responses import HTMLResponse
from fastapi.staticfiles import StaticFiles
from starlette.exceptions import HTTPException as StarletteHTTPException

from agents.config import get_settings
from agents.middleware import (
    TraceMiddleware,
    get_trace_id,
    http_exception_handler,
    log_event,
    require_internal_token,
    unhandled_exception_handler,
    validation_exception_handler,
)
from agents.routes.feynman import router as feynman_router
from agents.routes.rag import router as rag_router

VERSION = "0.1.0"

# Swagger UI 的前端资源随包发布（agents/static/swagger）：
# FastAPI 默认从 cdn.jsdelivr.net 取，而国内网络经常被 reset，
# 结果是 /docs 打不开、控制台报 "SwaggerUIBundle is not defined"。
# 本地优先的项目不该把“看接口文档”这件小事绑在公网 CDN 上。
STATIC_DIR = Path(__file__).parent / "static"


def _init_sentry() -> bool:
    """按需初始化 Sentry；未装 SDK 或未配 DSN 时安静跳过。

    ImportError 是**预期路径**：requirements 里 sentry-sdk 是可选依赖，
    本地不装也能跑。真正的错误（DSN 格式不对等）才记日志。
    """
    settings = get_settings()
    if not settings.sentry_dsn:
        return False
    try:
        import sentry_sdk
        from sentry_sdk.integrations.fastapi import FastApiIntegration
    except ImportError:
        log_event("sentry_sdk_missing")
        return False

    sentry_sdk.init(
        dsn=settings.sentry_dsn,
        integrations=[FastApiIntegration()],
        traces_sample_rate=0.0,  # 单人项目：先只收错误，不采样性能
        send_default_pii=False,  # 不发送用户标识，避免把对话内容带出去
        release=f"yanmo-ai@{VERSION}",
    )
    log_event("sentry_enabled")
    return True


def create_app() -> FastAPI:
    """应用工厂：测试里可以 create_app() 起独立实例，不污染全局。"""

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        """启动自检：打印可安全示人的配置摘要，缺 token 时大声提醒。

        用 lifespan 而不是 @app.on_event("startup")：
        on_event 已废弃，且无法与其它资源（连接池等）共享同一套上下文管理。
        """
        settings = get_settings()
        _init_sentry()
        log_event("startup", **settings.masked_summary())
        if not settings.internal_token:
            log_event(
                "warn_internal_token_missing",
                hint="未配置 INTERNAL_TOKEN，内部接口将全部 403",
            )
        yield

    app = FastAPI(
        title="yanmo-ai",
        version=VERSION,
        description="费曼学习智能体（内部服务；/internal/v1/** 需 X-Internal-Token，/healthz 开放）",
        lifespan=lifespan,
        # 关掉内置文档：它把前端资源写死在 jsdelivr，见下方 /docs 的自托管实现
        docs_url=None,
        redoc_url=None,
    )

    app.mount("/static", StaticFiles(directory=STATIC_DIR), name="static")

    @app.get("/docs", include_in_schema=False)
    def swagger_ui() -> HTMLResponse:
        """自托管 Swagger UI：JS/CSS 都走 /static/swagger/，断网也能看接口。"""
        return get_swagger_ui_html(
            openapi_url=app.openapi_url,
            title="yanmo-ai · API 文档",
            swagger_js_url="/static/swagger/swagger-ui-bundle.js",
            swagger_css_url="/static/swagger/swagger-ui.css",
        )

    app.add_middleware(TraceMiddleware)
    app.add_exception_handler(StarletteHTTPException, http_exception_handler)
    app.add_exception_handler(RequestValidationError, validation_exception_handler)
    app.add_exception_handler(Exception, unhandled_exception_handler)

    # 健康检查不挂内部 token：容器编排/负载均衡需要无凭据探活，
    # 但它不返回任何业务数据，只有布尔与版本号。
    @app.get("/internal/v1/health", tags=["ops"])
    def health():
        s = get_settings()
        # 索引状态只做"文件存在才探测"：健康检查被容器每秒调用一次，
        # 不该顺手在磁盘上创建一个 vec.db（读接口产生写副作用是大忌）。
        vec_state, index_built_at, chunks = "fallback", None, 0
        try:
            from pathlib import Path

            from agents.rag.store import get_store

            if Path(s.vec_db_path).exists():
                stats = get_store().stats()
                vec_state = "available" if stats["backend"] == "sqlite-vec" else "fallback"
                index_built_at = stats["indexedAt"]
                chunks = stats["chunks"]
        except Exception as exc:  # noqa: BLE001 — 健康检查永远不能 500
            log_event("health_vec_probe_failed", error=type(exc).__name__)

        return {
            "ok": True,
            "data": {
                "status": "ok",
                "version": VERSION,
                "llmConfigured": s.llm_configured,
                "internalTokenConfigured": bool(s.internal_token),
                # 与 contracts/openapi-ai.yaml · AiHealth 对齐
                "llm": "configured" if s.llm_configured else "missing",
                "vec": vec_state,
                "vecAvailable": vec_state == "available",
                "embedModel": s.embed_model,
                "indexBuiltAt": index_built_at,
                "indexChunks": chunks,
                "maxIterations": s.max_iterations,
            },
            "traceId": get_trace_id(),
        }

    app.include_router(feynman_router, prefix="/internal/v1", tags=["feynman"])
    app.include_router(rag_router, prefix="/internal/v1", tags=["rag"])
    return app


app = create_app()

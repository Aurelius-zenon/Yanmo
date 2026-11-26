"""AI 服务的横切层：traceId、内部鉴权、结构化日志、错误信封。

为什么这些放在一起？
    它们都是"所有路由都要经过"的东西。散落在各路由里会出现两套口径：
    一个接口返回 `{"error": "..."}`，另一个返回 `{"detail": "..."}`，前端没法统一处理。

错误信封（契约 contracts/error-codes.md）：
    { "ok": false, "error": { "code", "message", "traceId" } }
    message 面向用户，不得出现堆栈/SQL/密钥/内部路径。

traceId 为什么用 contextvar？
    一次请求可能穿过中间件、路由、图节点、工具。用参数层层传递会污染所有签名；
    contextvar 在协程内自动继承，日志里 `get_trace_id()` 即可拿到，且不会串请求。
"""

from __future__ import annotations

import hmac
import json
import logging
import uuid
from contextvars import ContextVar

from fastapi import Header, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.middleware.base import BaseHTTPMiddleware

from agents.config import get_settings

logger = logging.getLogger("yanmo.ai")

_trace_id: ContextVar[str] = ContextVar("trace_id", default="-")


def get_trace_id() -> str:
    return _trace_id.get()


def log_event(event: str, **fields) -> None:
    """输出一行 JSON 日志。

    为什么不用 f-string 拼中文？
        人读是方便了，但日志系统要的是可检索字段。JSON 一行一个事件，
        后续接 Loki/ELK 时不用再写正则。
    """
    record = {"event": event, "traceId": get_trace_id(), **fields}
    logger.info(json.dumps(record, ensure_ascii=False, default=str))


class TraceMiddleware(BaseHTTPMiddleware):
    """为每个请求分配/透传 traceId，并记录耗时。

    - 上游（Java）传 X-Trace-Id 时沿用，保证跨服务一条链；
    - 没有则本地生成 16 位十六进制；
    - 响应头回写 X-Trace-Id，前端报错截图时可带上。
    """

    async def dispatch(self, request: Request, call_next):
        incoming = request.headers.get("X-Trace-Id", "")
        trace = incoming or uuid.uuid4().hex[:16]
        token = _trace_id.set(trace)
        try:
            response = await call_next(request)
            response.headers["X-Trace-Id"] = trace
            return response
        finally:
            _trace_id.reset(token)


def require_internal_token(
    x_internal_token: str = Header(default="", alias="X-Internal-Token"),
) -> None:
    """内部调用鉴权：只允许持有 INTERNAL_TOKEN 的 Java 主服务访问。

    为什么用 compare_digest 而不是 == ？
        字符串比较会在第一个不同字符处提前返回，理论上可被计时攻击逐步猜出。
        内部 token 虽然只在容器网络里传，但安全习惯不能因为"内网"就打折。

    为什么未配置 token 时直接拒绝？
        "没配置就放行"是本地方便、上线致命的典型开关。缺配置应该表现为 403，
        让部署者立刻发现，而不是悄悄暴露一个无鉴权接口。
    """
    expected = get_settings().internal_token
    if not expected or not hmac.compare_digest(x_internal_token, expected):
        raise HTTPException(
            status_code=403,
            detail={"code": "FORBIDDEN", "message": "内部令牌无效"},
        )


# ── 统一错误信封 ────────────────────────────────────────────────────────────

_STATUS_TO_CODE = {
    400: "VALIDATION_FAILED",
    401: "UNAUTHORIZED",
    403: "FORBIDDEN",
    404: "NOT_FOUND",
    409: "CONFLICT",
    422: "VALIDATION_FAILED",
    429: "RATE_LIMITED",
    500: "INTERNAL",
    503: "AI_UNAVAILABLE",
    504: "AI_TIMEOUT",
}


def error_body(code: str, message: str) -> dict:
    return {
        "ok": False,
        "error": {"code": code, "message": message, "traceId": get_trace_id()},
    }


async def http_exception_handler(request: Request, exc: HTTPException) -> JSONResponse:
    detail = exc.detail
    if isinstance(detail, dict):
        code = detail.get("code") or _STATUS_TO_CODE.get(exc.status_code, "INTERNAL")
        message = detail.get("message") or "请求失败"
    else:
        code = _STATUS_TO_CODE.get(exc.status_code, "INTERNAL")
        message = str(detail)

    log_event("http_error", status=exc.status_code, code=code, path=request.url.path)
    return JSONResponse(
        status_code=exc.status_code, content=error_body(code, message)
    )


async def validation_exception_handler(
    request: Request, exc: RequestValidationError
) -> JSONResponse:
    """422 也走统一信封，并把第一个字段错误指出来，方便前端标红。"""
    first = exc.errors()[0] if exc.errors() else {}
    field = ".".join(str(p) for p in first.get("loc", []) if p != "body")
    message = f"参数校验失败：{field}" if field else "参数校验失败"
    log_event("validation_error", field=field, path=request.url.path)
    return JSONResponse(status_code=422, content=error_body("VALIDATION_FAILED", message))


async def unhandled_exception_handler(request: Request, exc: Exception) -> JSONResponse:
    """兜底：任何未捕获异常都不把堆栈返回给调用方，只留 traceId 供查日志。"""
    logger.exception("unhandled error traceId=%s path=%s", get_trace_id(), request.url.path)
    return JSONResponse(status_code=500, content=error_body("INTERNAL", "服务内部错误"))

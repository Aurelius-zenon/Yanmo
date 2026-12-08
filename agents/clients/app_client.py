"""yanmo-app（Java 主服务）的内部 HTTP 客户端。

为什么要单独一层客户端，而不是在 @tool 里直接 httpx.get？
    1. 头（X-Internal-Token / X-User-Id / X-Trace-Id）必须每处一致，
       散落在各个工具里迟早漏一个，而漏 token 的表现是 403——难查；
    2. 超时、错误映射、traceId 生成集中一处，S3 换异步客户端时只改这里；
    3. 工具函数保持"薄"：只做入参校验与结果裁剪，方便单测替换。

契约来源：contracts/openapi-app.yaml 的 /internal/v1/**。
AI 服务**不直连** app.db —— 数据权威只有一个写者（Java），这条在 20-系统设计里是硬约束。
"""

from __future__ import annotations

import uuid

import httpx

from agents.config import get_settings


class AppClientError(RuntimeError):
    """调用 Java 内部接口失败（网络、超时、非 2xx）。

    工具层会捕获它并转成可读字符串返回给模型，
    这样模型可以说"检索暂时不可用"，而不是整轮对话 500。
    """


def _headers() -> dict[str, str]:
    """内部调用统一头。

    X-User-Id 固定为 "owner"：本项目是单用户应用，Java 侧 JWT 的 sub 也是
    "owner"。AI 不校验用户态，只把身份作为数据归属标记透传；接多用户时
    改这里一处即可（不要在各工具函数里各写一份）。
    """
    s = get_settings()
    return {
        "X-Internal-Token": s.internal_token,
        "X-User-Id": "owner",
        "X-Trace-Id": uuid.uuid4().hex,
    }


def get_json(path: str, params: dict | None = None, timeout: float | None = None) -> dict:
    """GET 内部接口并返回 JSON（失败抛 AppClientError）。

    这里用同步 httpx：S2 的图是同步 invoke；
    流式路由（S3）不经过本函数，它直接转发字节流。

    timeout 允许逐请求覆盖：落轮这类后台动作必须短超时（2s），
    不能沿用工具检索的长超时——它跑在对话完成之后，慢一点没关系但不能拖住线程池。
    """
    s = get_settings()
    url = f"{s.app_base_url}{path}"
    try:
        resp = httpx.get(
            url, params=params, headers=_headers(),
            timeout=timeout if timeout is not None else s.app_timeout_seconds
        )
    except httpx.HTTPError as exc:  # 连接失败/超时/协议错误
        raise AppClientError(f"无法连接 Java 服务：{exc}") from exc

    if resp.status_code >= 400:
        raise AppClientError(f"Java 服务返回 {resp.status_code}：{resp.text[:200]}")

    try:
        return resp.json()
    except ValueError as exc:
        raise AppClientError("Java 服务返回的不是合法 JSON") from exc


def post_json(path: str, payload: dict, extra_headers: dict | None = None,
              timeout: float | None = None) -> dict:
    """POST 内部接口并返回 JSON（失败抛 AppClientError）。

    extra_headers 用于逐请求的附加头（如覆盖 traceId）；
    与 _headers() 里的固定头合并，冲突时以固定头为准（内部令牌不可被覆盖）。
    注意：幂等键按契约放在请求体（idempotencyKey），不是请求头。
    """
    s = get_settings()
    url = f"{s.app_base_url}{path}"
    headers = dict(extra_headers or {})
    headers.update(_headers())

    try:
        resp = httpx.post(
            url, json=payload, headers=headers,
            timeout=timeout if timeout is not None else s.app_timeout_seconds
        )
    except httpx.HTTPError as exc:
        raise AppClientError(f"无法连接 Java 服务：{exc}") from exc

    if resp.status_code >= 400:
        raise AppClientError(f"Java 服务返回 {resp.status_code}：{resp.text[:200]}")

    try:
        return resp.json()
    except ValueError as exc:
        raise AppClientError("Java 服务返回的不是合法 JSON") from exc

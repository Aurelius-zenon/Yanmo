"""费曼对话路由（S3）：流式 JSONL + 同步调试口。

为什么流式用 JSONL 而不是 SSE？
    contracts/stream-frames.md §5 已定：SSE 的 EventSource 不能带 Authorization 头，
    与 JWT 冲突；WebSocket 增加握手/心跳/重连的运维面。普通 HTTP 分块流，
    curl 能直接验，浏览器 fetch 能逐行读，debug 关卡取证也方便。

帧序列（契约）：
    start ─→ (token | tool | interrupt)* ─→ (error)? ─→ done
    - 首帧必须 start，末帧必须 done；
    - 出错也要补 done，前端才不会卡在加载态。
"""

from __future__ import annotations

import json
import re
import time
from typing import Any, AsyncIterator

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from fastapi.responses import StreamingResponse
from langchain_core.messages import AIMessage, ToolMessage
from langgraph.types import Command

from datetime import date as _date

from agents.cards import extract_rounds
from agents.clients import app_client
from agents.config import get_settings
from agents.feynman_graph import get_compiled_graph
from agents.llm import LLMNotConfigured, get_chat_model
from agents.middleware import get_trace_id, log_event, require_internal_token
from agents.save_card_graph import SaveState, get_save_graph
from agents.schemas import ChatRequest, SaveCardRequest
from agents.state import new_state

router = APIRouter(dependencies=[Depends(require_internal_token)])

_THREAD_RE = re.compile(r"^feynman:\d+:\d+$")

# 未配置模型时的演示回复：不假装"AI 在工作"，而是明确告知
_DEMO_TEXT = (
    "（演示模式）当前未配置模型密钥，这是一条本地占位回复。"
    "配置 LLM_API_KEY 后即可获得真实的费曼教练对话。"
)


def resolve_thread_id(payload: ChatRequest) -> str:
    """thread_id 规则：`feynman:{source_id}:{page}`。

    为什么由服务端兜底生成？
        前端漏传 thread_id 时若静默用随机值，用户会觉得"聊两句就失忆"。
        这里用确定性规则兜底：同一文档同一页天然续接；freechat 用 0:1。
    """
    if payload.thread_id:
        if not _THREAD_RE.match(payload.thread_id):
            raise ValueError("threadId 格式应为 feynman:{sourceId}:{page}")
        return payload.thread_id

    source_id = payload.source_ids[0] if payload.source_ids else 0
    return f"feynman:{source_id}:{payload.page}"


def _tool_call_frames(ai_message: AIMessage) -> list[dict]:
    """把 AIMessage.tool_calls 转成 tool/call 帧。

    安全：summary 里**不能**出现工具参数全文——参数可能是用户原文，
    会原样进日志与前端。这里只给"可定位的信息"：
        read_source_page → source=12 page=42
        search_cards     → q_len=4
    """
    frames: list[dict] = []
    for call in ai_message.tool_calls:
        name = call.get("name", "unknown")
        args = call.get("args") or {}
        if name == "read_source_page":
            summary = f"source={args.get('source_id')} page={args.get('page')}"
        elif name == "search_cards":
            summary = f"q_len={len(str(args.get('q') or ''))}"
        else:
            summary = ",".join(sorted(args.keys())) or "-"
        frames.append({"type": "tool", "name": name, "status": "call", "summary": summary})
    return frames


def _tool_result_frame(tool_message: ToolMessage) -> dict:
    """ToolMessage → tool/result 帧，summary 只给体量，不给正文。"""
    content = tool_message.content if isinstance(tool_message.content, str) else ""
    summary = f"ok {len(content)} chars"
    try:
        body = json.loads(content)
        if isinstance(body, dict):
            if body.get("ok") is False:
                summary = "failed"
            elif isinstance(body.get("count"), int):
                summary = f"ok {body['count']} 条"
    except (ValueError, TypeError):
        pass
    return {
        "type": "tool",
        "name": tool_message.name or "tool",
        "status": "result",
        "summary": summary,
    }


def frames_from_update(update: Any) -> list[dict]:
    """从 `updates` 流增量里提取 tool 帧（AIMessage 带 tool_calls / ToolMessage）。"""
    frames: list[dict] = []
    if not isinstance(update, dict):
        return frames
    messages = update.get("messages") or []
    for msg in messages:
        if isinstance(msg, AIMessage):
            frames.extend(_tool_call_frames(msg))
        elif isinstance(msg, ToolMessage):
            frames.append(_tool_result_frame(msg))
    return frames


async def stream_frames(
    graph, payload: dict, thread_id: str, *, demo: bool = False
) -> AsyncIterator[dict]:
    """把图的执行过程翻译成契约帧。

    单独成函数（而不是写在路由里）的原因：它可以在没有 HTTP 的情况下单测，
    用一个 stub 图就能验证帧序，不必起服务、不必联网。

    stream_mode 选择：
        "messages" —— 逐 token 增量（需要模型支持流式；Fake 模型可能一次性给出）
        "updates"  —— 每个节点完成后的状态增量，用来识别工具调用/结果
    """
    yield {"type": "start", "traceId": get_trace_id(), "threadId": thread_id}

    if demo:
        # 未配置模型：正常返回占位文本，再用 LLM_NOT_CONFIGURED 标记"演示模式"
        yield {"type": "token", "text": _DEMO_TEXT}
        yield {
            "type": "error",
            "code": "LLM_NOT_CONFIGURED",
            "message": "未配置模型，当前为演示模式",
        }
        yield {"type": "done", "usage": None, "elapsedMs": 0}
        return

    started = time.perf_counter()
    usage: dict | None = None

    try:
        async for mode, chunk in graph.astream(
            payload,
            config={"configurable": {"thread_id": thread_id}},
            stream_mode=["messages", "updates"],
        ):
            if mode == "messages":
                message, _meta = chunk
                text = getattr(message, "content", "")
                if isinstance(text, str) and text:
                    yield {"type": "token", "text": text}
                meta_usage = getattr(message, "usage_metadata", None)
                if meta_usage:
                    usage = {
                        "promptTokens": meta_usage.get("input_tokens"),
                        "completionTokens": meta_usage.get("output_tokens"),
                    }
            elif mode == "updates":
                # updates 的形状是 {节点名: 该节点返回的增量}
                for _node, update in (chunk or {}).items():
                    for frame in frames_from_update(update):
                        yield frame
    except Exception as exc:  # noqa: BLE001 — 任何异常都要转成 error 帧，不能让流直接断
        log_event("stream_failed", error=type(exc).__name__, detail=str(exc)[:200])
        yield {"type": "error", "code": "INTERNAL", "message": "生成失败，请稍后重试"}
    finally:
        # done 必须发：缺 done 前端会一直转圈
        yield {
            "type": "done",
            "usage": usage,
            "elapsedMs": int((time.perf_counter() - started) * 1000),
        }


@router.post("/feynman/chat")
async def chat(payload: ChatRequest, request: Request):
    """流式对话：返回 application/x-ndjson，一行一帧。"""
    settings = get_settings()

    try:
        thread_id = resolve_thread_id(payload)
    except ValueError as exc:
        # 参数问题走统一信封（流还没开始，可以直接返回 422 JSON）
        from fastapi import HTTPException

        raise HTTPException(
            status_code=422, detail={"code": "VALIDATION_FAILED", "message": str(exc)}
        ) from exc

    state = new_state(
        payload.message,
        mode=payload.mode,
        source_ids=payload.source_ids,
        page=payload.page,
        thread_id=thread_id,
        topic=payload.topic,
    )

    if not settings.llm_configured:
        generator = stream_frames(None, dict(state), thread_id, demo=True)
    else:
        try:
            graph = get_compiled_graph()
        except LLMNotConfigured:
            generator = stream_frames(None, dict(state), thread_id, demo=True)
        else:
            generator = stream_frames(graph, dict(state), thread_id)

    async def ndjson() -> AsyncIterator[str]:
        """逐帧写回；客户端断开时停止消费图，避免继续烧模型。

        为什么要在每帧之间查断开？
            浏览器关闭/切页后连接已断，但服务端的 `async for` 不会自动停；
            继续跑图会一直调用模型直到 END。这里主动 break 并 aclose 生成器，
            让 LangGraph 的异步生成器及时收尾。
        """
        try:
            async for frame in generator:
                if await request.is_disconnected():
                    log_event("chat_client_disconnected", threadId=thread_id)
                    break
                yield json.dumps(frame, ensure_ascii=False) + "\n"
        finally:
            aclose = getattr(generator, "aclose", None)
            if aclose is not None:
                await aclose()

    log_event("chat_start", threadId=thread_id, mode=payload.mode)
    return StreamingResponse(
        ndjson(),
        media_type="application/x-ndjson",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@router.post("/feynman/chat-sync")
async def chat_sync(payload: ChatRequest):
    """同步调试口：给 Swagger 与 curl 用，避免在 /docs 里处理流。

    生产流量走 /feynman/chat；这里只是"能被手动验证"的那扇窗。
    """
    settings = get_settings()
    try:
        thread_id = resolve_thread_id(payload)
    except ValueError as exc:
        from fastapi import HTTPException

        raise HTTPException(
            status_code=422, detail={"code": "VALIDATION_FAILED", "message": str(exc)}
        ) from exc

    if not settings.llm_configured:
        return {
            "ok": False,
            "error": {
                "code": "LLM_NOT_CONFIGURED",
                "message": "未配置模型，当前为演示模式",
                "traceId": get_trace_id(),
            },
        }

    state = new_state(
        payload.message,
        mode=payload.mode,
        source_ids=payload.source_ids,
        page=payload.page,
        thread_id=thread_id,
        topic=payload.topic,
    )

    try:
        graph = get_compiled_graph()
        out = graph.invoke(state, config={"configurable": {"thread_id": thread_id}})
    except LLMNotConfigured:
        return {
            "ok": False,
            "error": {
                "code": "LLM_NOT_CONFIGURED",
                "message": "未配置模型，当前为演示模式",
                "traceId": get_trace_id(),
            },
        }
    except Exception as exc:  # noqa: BLE001
        log_event("chat_sync_failed", error=type(exc).__name__)
        from fastapi import HTTPException

        raise HTTPException(
            status_code=503,
            detail={"code": "AI_UNAVAILABLE", "message": "学习助手暂时不可用，请稍后重试"},
        ) from exc

    last = out["messages"][-1]
    reply = last.content if isinstance(last.content, str) else ""
    return {
        "ok": True,
        "data": {"reply": reply, "threadId": thread_id, "iterations": out.get("iterations", 0)},
        "traceId": get_trace_id(),
    }


# ── 晨课引文：每天一句 ──────────────────────────────────────────────────


_QUOTE_FALLBACKS: list[tuple[str, str]] = [
    ("不积小流，无以成江海。", "今日引文 ·《劝学》"),
    ("学而不思则罔，思而不学则殆。", "今日引文 ·《论语》"),
    ("旧书不厌百回读，熟读深思子自知。", "今日引文 · 苏轼"),
    ("纸上得来终觉浅，绝知此事要躬行。", "今日引文 · 陆游"),
    ("问渠那得清如许，为有源头活水来。", "今日引文 · 朱熹"),
    ("博学之，审问之，慎思之，明辨之，笃行之。", "今日引文 ·《中庸》"),
]

# 按天缓存：晨课一天只出现一次，但刷新会重发请求，不该每次都烧一次模型
_QUOTE_CACHE: dict[str, dict] = {}

_QUOTE_PROMPT = """你是「墨师」。请写一句适合读书人清晨自省的箴言：
1. 14-26 个汉字，一句话；除常规标点外不要引号、书名号、换行；
2. 只围绕一个角度：积累、追问、把知识讲出来、回到原文；
3. 不解释、不署名，只输出这一句。
今天是 {day}，请避开与前几日雷同的表达。"""


@router.get("/quote")
def daily_quote(day: str = Query(default="", max_length=10)):
    """返回当天的一句引文。

    模型可用时让墨师现写；未配置或调用失败时退回固定池。
    两者都按 day 缓存，保证同一天多次刷新看到的是同一句。
    """
    key = day or _date.today().isoformat()
    cached = _QUOTE_CACHE.get(key)
    if cached is not None:
        return {"ok": True, "data": cached, "traceId": get_trace_id()}

    quote: dict | None = None
    try:
        model = get_chat_model()
        message = model.invoke(_QUOTE_PROMPT.format(day=key))
        text = message.content if isinstance(message.content, str) else ""
        text = re.sub(r"[“”\"'「」『』]", "", text).strip().splitlines()[0].strip()
        if 6 <= len(text) <= 40:
            quote = {"text": text, "cite": "今日引文 · 墨师", "day": key}
    except Exception:  # noqa: BLE001 — 引文是锦上添花，任何失败都退回固定池
        quote = None

    if quote is None:
        idx = _date.today().toordinal() % len(_QUOTE_FALLBACKS)
        text, cite = _QUOTE_FALLBACKS[idx]
        quote = {"text": text, "cite": cite, "day": key}

    _QUOTE_CACHE[key] = quote
    return {"ok": True, "data": quote, "traceId": get_trace_id()}


# ── S5：轮次查询 / 两段式保存 / 已存卡片 ───────────────────────────────────


def load_rounds(thread_id: str) -> list[dict]:
    """从 checkpoint 里读取该会话的问答轮次。

    为什么用 get_state_history 而不是 get_state？
        历史快照能追溯到"这一轮当时的状态"，后续若做"回滚到某轮"直接可用。
        这里取最新一条含消息的快照，语义与 get_state 相同，但接口一致。

    无模型时图建不起来（get_compiled_graph 会抛 LLMNotConfigured）：
    没有模型就不可能有历史对话，返回空列表比报错更符合事实。
    """
    try:
        graph = get_compiled_graph()
    except LLMNotConfigured:
        return []

    config = {"configurable": {"thread_id": thread_id}}
    for snapshot in graph.get_state_history(config):
        messages = snapshot.values.get("messages") or []
        if messages:
            return extract_rounds(messages)
    return []


@router.get("/feynman/history")
def history(thread_id: str = Query(alias="threadId", min_length=1)):
    """返回可选轮次（S5 前端"选一轮/多轮"用）。"""
    if not _THREAD_RE.match(thread_id):
        raise HTTPException(
            status_code=422,
            detail={"code": "VALIDATION_FAILED", "message": "threadId 格式应为 feynman:{sourceId}:{page}"},
        )

    rounds = load_rounds(thread_id)
    data = [
        {
            "index": r["index"],
            "question": r["question"][:200],
            "answer": r["answer"][:400],
        }
        for r in rounds
    ]
    return {"ok": True, "data": {"threadId": thread_id, "rounds": data}, "traceId": get_trace_id()}


@router.post("/feynman/save-card")
def save_card(payload: SaveCardRequest):
    """两段式保存卡片。

    第一次（confirm=false）：生成草稿并停在 interrupt，返回预览；
    第二次（confirm=true） ：Command(resume) 继续到落库，返回 cardId。

    为什么要人工确认？
        模型提炼的 front/back 可能歪曲原意。未经确认就写进复习库，
        等于让模型替你决定"你要背什么"——OWASP LLM06 的过度代理风险。
    """
    if payload.source_id <= 0:
        raise HTTPException(
            status_code=422,
            detail={"code": "VALIDATION_FAILED", "message": "source_id 必须大于 0"},
        )

    save_thread = f"{payload.thread_id}:save"
    config = {"configurable": {"thread_id": save_thread}}
    graph = get_save_graph()

    if not payload.confirm:
        rounds = load_rounds(payload.thread_id)
        if not rounds:
            raise HTTPException(
                status_code=422,
                detail={"code": "VALIDATION_FAILED", "message": "该会话还没有可保存的问答"},
            )

        state: SaveState = {
            "thread_id": payload.thread_id,
            "source_id": payload.source_id,
            "page": payload.page,
            "round_indices": payload.round_indices,
            "rounds": rounds,
        }
        out = graph.invoke(state, config=config)

        interrupts = out.get("__interrupt__") or []
        interrupt_value = interrupts[0].value if interrupts else {}
        return {
            "ok": True,
            "data": {
                "status": "awaiting_confirmation",
                "preview": interrupt_value.get("preview"),
                "roundIndices": interrupt_value.get("roundIndices", []),
            },
            "traceId": get_trace_id(),
        }

    # 先确认确实存在"待确认"的暂停点，再 resume。
    # 不加这一步的话，LangGraph 会把 Command(resume) 当作一次新的 invoke，
    # 重新跑到 confirm 再暂停一次——表现为"确认无效但返回 200"。
    snapshot = graph.get_state(config)
    if "confirm" not in (snapshot.next or ()):
        raise HTTPException(
            status_code=409,
            detail={"code": "CONFLICT", "message": "确认已过期，请重新发起保存"},
        )

    try:
        out = graph.invoke(Command(resume={"confirmed": True}), config=config)
    except Exception as exc:  # noqa: BLE001 — 没有待确认的暂停点
        log_event("save_resume_failed", error=type(exc).__name__)
        raise HTTPException(
            status_code=409,
            detail={"code": "CONFLICT", "message": "确认已过期，请重新发起保存"},
        ) from exc

    if out.get("error") == "UPSTREAM_FAILED":
        raise HTTPException(
            status_code=503,
            detail={"code": "AI_UNAVAILABLE", "message": "卡片保存服务暂不可用，请稍后重试"},
        )

    return {
        "ok": True,
        "data": {"status": "saved", "cardId": out.get("card_id")},
        "traceId": get_trace_id(),
    }


@router.get("/feynman/cards")
def list_cards(source_id: int = Query(alias="sourceId", ge=1)):
    """查询某份资料已保存的费曼卡片（双向链接的"文档 → 卡片"方向）。

    数据权威在 Java：这里只转发，不在 AI 侧建第二份卡片表。
    """
    try:
        body = app_client.get_json(
            "/internal/v1/cards", params={"type": "feynman", "sourceId": source_id}
        )
    except app_client.AppClientError:
        raise HTTPException(
            status_code=503,
            detail={"code": "AI_UNAVAILABLE", "message": "卡片服务暂不可用，请稍后重试"},
        ) from None

    return {"ok": True, "data": body.get("data") or [], "traceId": get_trace_id()}

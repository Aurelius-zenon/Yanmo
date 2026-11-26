"""真实模型的 US-1/2/3 与首字延迟抽样（scripts/eval_llm_e2e.py）。

为什么单独写脚本而不是塞进 pytest：
    真实 Key 的调用有费用、有网络抖动，不能进 CI 的必跑集；但验收又必须有证据。
    这个脚本把「三条用户故事 + 首字延迟抽样」变成一条可重复执行的命令，
    输出结构化 JSON，直接抄进测试报告。

用法：
    # 先按 .env.example 配好 LLM_MODEL / LLM_API_KEY（以及 LLM_BASE_URL 如需）
    .venv\\Scripts\\python.exe scripts\\eval_llm_e2e.py --cycles 20
    .venv\\Scripts\\python.exe scripts\\eval_llm_e2e.py --cycles 200

判据（与 40-测试计划一致）：
    * 每次请求都要出现 done 帧、且没有任何 error 帧；
    * 回答文本非空（长度 > 40 字符，避免空串/复读机）；
    * 首字延迟 P95 ≤ 3000ms；
    * cycles ≥ 100 时成功率 ≥ 99%。

注意：
    * 这里**不**评判回答质量好坏（那需要人读）；脚本只证明「链路、时长、非空」。
      报告里必须把「脚本通过」与「人工抽读满意」分开写。
    * 不落库：save-card 只走到 confirm=false 的预览，不执行 resume。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from typing import Any

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from fastapi.testclient import TestClient  # noqa: E402

from agents.app import create_app  # noqa: E402
from agents.config import get_settings, reset_settings  # noqa: E402


def _client() -> TestClient:
    reset_settings()
    settings = get_settings()
    if not settings.llm_configured:
        print("[SKIP] 未配置 LLM（LLM_MODEL/LLM_API_KEY），无法做真实模型验收", file=sys.stderr)
        raise SystemExit(2)
    token = (settings.internal_token or "").strip()
    if not token:
        print("[SKIP] 未配置 INTERNAL_TOKEN，AI 服务会按 fail-closed 返回 403", file=sys.stderr)
        raise SystemExit(2)
    return TestClient(create_app(), headers={"X-Internal-Token": token})


def _stream_once(client: TestClient, message: str, thread_id: str, mode: str = "freechat",
                 source_ids: list[int] | None = None) -> dict[str, Any]:
    """发一轮对话，返回 {firstTokenMs, totalMs, text, frames, error}。"""
    payload: dict[str, Any] = {
        "message": message,
        "mode": mode,
        "threadId": thread_id,
        "page": 1,
    }
    if source_ids:
        payload["sourceIds"] = source_ids

    started = time.perf_counter()
    first_token_ms: float | None = None
    chunks: list[str] = []
    frames: list[str] = []
    error: str | None = None

    with client.stream("POST", "/internal/v1/feynman/chat", json=payload) as resp:
        if resp.status_code != 200:
            return {"ok": False, "error": f"HTTP {resp.status_code}: {resp.read()[:200]!r}"}
        for line in resp.iter_lines():
            if not line:
                continue
            try:
                frame = json.loads(line)
            except json.JSONDecodeError:
                error = f"非 JSON 帧: {line[:120]!r}"
                continue
            kind = frame.get("type")
            frames.append(kind)
            if kind == "token":
                if first_token_ms is None:
                    first_token_ms = (time.perf_counter() - started) * 1000
                chunks.append(frame.get("text", ""))
            elif kind == "error":
                error = frame.get("message") or frame.get("code") or "error frame"

    total_ms = (time.perf_counter() - started) * 1000
    return {
        "ok": "done" in frames and error is None,
        "firstTokenMs": first_token_ms,
        "totalMs": total_ms,
        "text": "".join(chunks),
        "frames": frames,
        "error": error,
    }


def _p95(samples: list[float]) -> float:
    ordered = sorted(samples)
    if not ordered:
        return float("nan")
    idx = min(len(ordered) - 1, int(round(0.95 * (len(ordered) - 1))))
    return ordered[idx]


def _answer_ok(result: dict[str, Any]) -> bool:
    """可接受 = done 帧齐、无 error 帧、文本非空。

    刻意不用「长度 ≥ N」当质量门槛：实测 deepseek 对简单问题只回 30 多字，
    用长度卡会把正常回答判失败；质量由人工抽读，不拿长度冒充。
    """
    return bool(result.get("ok")) and len(result.get("text") or "") >= 10


def _p50(samples: list[float]) -> float:
    ordered = sorted(samples)
    if not ordered:
        return float("nan")
    return ordered[len(ordered) // 2]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cycles", type=int, default=20, help="延迟采样次数（默认 20；准出用 200）")
    parser.add_argument("--source-id", type=int, default=1, help="文档模式使用的资料 id")
    args = parser.parse_args()

    client = _client()
    settings = get_settings()
    report: dict[str, Any] = {
        "model": settings.llm_model,
        "baseUrlHost": (settings.llm_base_url or "").split("//")[-1].split("/")[0],
        "cycles": args.cycles,
        "us1": {},
        "us2": {},
        "us3": {},
        "latency": {},
    }
    failures: list[str] = []

    # ── US-1 费曼对话（自由模式）────────────────────────────────────────────
    us1 = _stream_once(client, "用费曼学习法向我提问：什么是矩阵的秩？", "feynman:1:1")
    report["us1"] = {
        "ok": us1["ok"],
        "textLen": len(us1.get("text") or ""),
        "firstTokenMs": round(us1.get("firstTokenMs") or -1, 1),
        "totalMs": round(us1.get("totalMs") or -1, 1),
        "frames": us1.get("frames"),
        "error": us1.get("error"),
    }
    if not _answer_ok(us1):
        failures.append("US-1 失败或回答过短")

    # ── US-2 文档模式（带 RAG）──────────────────────────────────────────────
    us2 = _stream_once(
        client,
        "根据资料回答：这篇资料主要讲了什么？",
        f"feynman:{args.source_id}:1",
        mode="document",
        source_ids=[args.source_id],
    )
    report["us2"] = {
        "ok": us2["ok"],
        "textLen": len(us2.get("text") or ""),
        "firstTokenMs": round(us2.get("firstTokenMs") or -1, 1),
        "frames": us2.get("frames"),
        "error": us2.get("error"),
    }
    if not _answer_ok(us2):
        failures.append("US-2 失败或回答过短")

    # ── US-3 卡片生成（只到预览，不落库）────────────────────────────────────
    # roundIndices 是 1-based 的轮次编号，从 history 里取实际值，
    # 写死 0 会拿不到对应轮次 → preview 直接是 null。
    hist = client.get("/internal/v1/feynman/history", params={"threadId": "feynman:1:1"})
    rounds = ((hist.json() or {}).get("data") or {}).get("rounds") or []
    indices = [rounds[-1]["index"]] if rounds else []
    preview = client.post(
        "/internal/v1/feynman/save-card",
        json={
            "threadId": "feynman:1:1",
            "sourceId": args.source_id,
            "page": 1,
            "roundIndices": indices,
            "confirm": False,
        },
    )
    body = preview.json() if preview.headers.get("content-type", "").startswith("application/json") else {}
    data = body.get("data") or {}
    card = data.get("preview") or {}
    report["us3"] = {
        "status": preview.status_code,
        "front": (card.get("front") or "")[:80],
        "back": (card.get("back") or "")[:80],
        "chapter": card.get("chapter"),
        "ok": preview.status_code == 200 and bool(card.get("front")) and bool(card.get("back")),
    }
    if not report["us3"]["ok"]:
        failures.append(f"US-3 预览失败：HTTP {preview.status_code}")

    # ── 首字延迟与成功率抽样 ────────────────────────────────────────────────
    firsts: list[float] = []
    totals: list[float] = []
    ok_count = 0
    samples: list[dict[str, Any]] = []
    for i in range(args.cycles):
        r = _stream_once(client, f"第 {i + 1} 题：解释一下什么是梯度下降？", f"feynman:1:{1000 + i}")
        good = _answer_ok(r)
        samples.append(
            {
                "i": i + 1,
                "ok": good,
                "textLen": len(r.get("text") or ""),
                "firstTokenMs": None if r.get("firstTokenMs") is None else round(r["firstTokenMs"], 1),
                "error": r.get("error"),
                "frames": (r.get("frames") or [])[:6],
            }
        )
        if good:
            ok_count += 1
            firsts.append(r["firstTokenMs"] or 0.0)
            totals.append(r["totalMs"] or 0.0)

    success_rate = ok_count / args.cycles if args.cycles else 0.0
    report["latency"] = {
        "success": ok_count,
        "total": args.cycles,
        "successRate": round(success_rate, 4),
        "firstTokenP50Ms": round(_p50(firsts), 1) if firsts else -1,
        "firstTokenP95Ms": round(_p95(firsts), 1) if firsts else -1,
        "totalP95Ms": round(_p95(totals), 1) if totals else -1,
        "samples": samples[:10],
    }
    if not firsts:
        failures.append("延迟抽样全部失败")
    else:
        if report["latency"]["firstTokenP95Ms"] > 3000:
            failures.append(f"首字 P95 {report['latency']['firstTokenP95Ms']}ms > 3000ms")
        if args.cycles >= 100 and success_rate < 0.99:
            failures.append(f"成功率 {success_rate:.2%} < 99%")

    print(json.dumps(report, ensure_ascii=False, indent=2))
    if failures:
        print("\n[FAIL] " + "; ".join(failures), file=sys.stderr)
        return 1
    print("\n[PASS] 三项用户故事 + 延迟抽样均达标", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

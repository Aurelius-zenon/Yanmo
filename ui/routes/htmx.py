"""HTMX 片段路由（通用交互，不含阅读器与后台专属）。

来源：ui/app.py L163-241、L266-314、L509-584（R0-2 拆分，逐字搬运，未改逻辑）。
"""

import shutil
from pathlib import Path

from fastapi import APIRouter, File, Form, Request, UploadFile
from fastapi.responses import HTMLResponse

import core.db as db
from cards.templates import format_card_back
from ingest.markdown import ingest_markdown
from ingest.pdf import ingest_pdf
from planner.planner import daily_plan, set_exam_date
from scheduler.scheduler import process_review, schedule_new_card
from search.search import search
from tracker.tracker import get_weak_chapters, log_error
from ui.routes._common import UPLOAD_DIR, _get_due_items, render_template

router = APIRouter()


# ── HTMX endpoints ────────────────────────────────────────────────────────────

@router.post("/htmx/search", response_class=HTMLResponse)
def htmx_search(request: Request, q: str = Form("")):
    results = search(q) if q else []
    return render_template(request, "partials/search_results.html", {
        "request": request,
        "results": results,
        "q": q,
    })


@router.post("/htmx/import", response_class=HTMLResponse)
def htmx_import(
    request: Request,
    title: str = Form(...),
    subject: str = Form(...),
    chapter: str = Form("未分类"),
    file: UploadFile = File(...),
):
    dest = UPLOAD_DIR / Path(file.filename).name  # strip directory components
    if not dest.name or dest.name.startswith('.'):
        return render_template(request, "partials/import_result.html", {
            "request": request, "ok": False, "msg": "无效文件名",
        })
    with dest.open("wb") as f:
        shutil.copyfileobj(file.file, f)
    try:
        ext = Path(file.filename).suffix.lower()
        if ext == ".pdf":
            source_id = ingest_pdf(str(dest), title, subject, chapter)
        elif ext in (".md", ".markdown", ".txt"):
            source_id = ingest_markdown(str(dest), title, subject, chapter)
        else:
            raise ValueError(f"不支持的文件格式：{ext}")
        source = db.get_source(source_id)
        msg = f"导入成功：{source.title}，已收录" if source else "导入完成"
        ok = True
    except (FileNotFoundError, ValueError, OSError) as e:
        msg = f"导入失败：{e}"
        ok = False
    return render_template(request, "partials/import_result.html", {
        "request": request,
        "ok": ok,
        "msg": msg,
        "source_id": source_id if ok else None,
    })


@router.post("/htmx/error", response_class=HTMLResponse)
def htmx_log_error(request: Request, card_id: int = Form(...),
                   note: str = Form(""), error_type: str = Form("")):
    log_error(card_id, note, error_type=error_type)
    weak = get_weak_chapters()
    return render_template(request, "partials/weak_chapters.html", {
        "request": request,
        "weak_chapters": weak,
    })


@router.post("/htmx/review", response_class=HTMLResponse)
def htmx_review(request: Request, card_id: int = Form(...),
                rating: int = Form(...), elapsed_ms: int = Form(0)):
    card = db.get_card(card_id)
    subject_code = ""
    if card:
        source = db.get_source(card.source_id)
        subject_code = source.subject if source else ""
    process_review(card_id, rating, elapsed_ms=elapsed_ms, subject_code=subject_code)
    plan = daily_plan()
    mix = plan["mix"]
    current = mix[0] if mix else None
    return render_template(request, "partials/review_card.html", {
        "request": request,
        "current": current,
        "remaining": len(mix) - 1 if mix else 0,
        "total": plan["mix_count"],
        "is_done": plan["is_done"],
    })


# ── Exam countdown ────────────────────────────────────────────────────────────

@router.post("/htmx/exam-date", response_class=HTMLResponse)
def htmx_set_exam_date(request: Request, exam_date: str = Form("")):
    from datetime import date as d
    if exam_date:
        set_exam_date(d.fromisoformat(exam_date))
    else:
        set_exam_date(None)
    plan = daily_plan()
    return render_template(request, "partials/countdown.html", {
        "request": request,
        "plan": plan,
    })


# ── Card creation ─────────────────────────────────────────────────────────────

@router.post("/htmx/create-card", response_class=HTMLResponse)
def htmx_create_card(
    request: Request,
    chapter: str = Form("未分类"),
    card_type: str = Form("concept"),
    front: str = Form(...),
    back: str = Form(""),
    steps: str = Form(""),
    choice_a: str = Form(""),
    choice_b: str = Form(""),
    answer: str = Form(""),
    reasoning: str = Form(""),
):
    final_back = format_card_back(
        card_type, back=back, steps=steps,
        choice_a=choice_a, choice_b=choice_b,
        answer=answer, reasoning=reasoning,
    )
    # Get or create a "manual" source for hand-created cards
    manual_source = _get_manual_source()
    card_id = db.insert_card(manual_source, chapter, card_type, front, final_back)
    schedule_new_card(card_id)
    return HTMLResponse(f'<p class="msg-ok">卡片已创建：{front[:50]}</p>')


def _get_manual_source() -> int:
    """Get or create the 'manual' source for hand-created cards."""
    source = db.get_source_by_path("__manual__")
    if source:
        return source.id
    return db.insert_source("__manual__", "手动创建", "通用", 0)


# ── Focus sessions ───────────────────────────────────────────────────────────

@router.post("/htmx/focus-session", response_class=HTMLResponse)
def htmx_focus_session(request: Request,
                       started_at: str = Form(...),
                       duration_ms: int = Form(...),
                       note: str = Form("")):
    from datetime import datetime as dt
    ended_at = dt.now().isoformat()
    db.insert_focus_session(started_at, ended_at, duration_ms, note)
    return HTMLResponse('<p class="msg-ok">专注时段已记录</p>')


# ── Drill endpoints ──────────────────────────────────────────────────────────

@router.post("/htmx/drill/record", response_class=HTMLResponse)
def htmx_drill_record(request: Request,
                      card_id: int = Form(...),
                      elapsed_ms: int = Form(0)):
    """Record drill answer with implicit rating based on time."""
    # Implicit rating: <10s = easy(4), <30s = good(3), <60s = hard(2), else again(1)
    if elapsed_ms < 10000:
        rating = 4
    elif elapsed_ms < 30000:
        rating = 3
    elif elapsed_ms < 60000:
        rating = 2
    else:
        rating = 1

    card = db.get_card(card_id)
    subject_code = ""
    if card:
        source = db.get_source(card.source_id)
        subject_code = source.subject if source else ""
    process_review(card_id, rating, elapsed_ms=elapsed_ms, subject_code=subject_code)
    return HTMLResponse(f'<p class="msg-ok">已记录 (评分: {rating})</p>')


# ── Stats HTMX partials ─────────────────────────────────────────────────────

@router.get("/htmx/heatmap", response_class=HTMLResponse)
def htmx_heatmap(request: Request):
    heatmap_data = db.get_heatmap_data()
    return render_template(request, "partials/heatmap.html", {
        "request": request,
        "heatmap_data": heatmap_data,
    })


@router.get("/htmx/focus-stats", response_class=HTMLResponse)
def htmx_focus_stats(request: Request):
    focus_stats = db.get_focus_stats()
    return render_template(request, "partials/focus_stats.html", {
        "request": request,
        "focus_stats": focus_stats,
    })


@router.get("/htmx/due-items", response_class=HTMLResponse)
def htmx_due_items(request: Request):
    due_items = _get_due_items()
    return render_template(request, "partials/due_items.html", {
        "request": request,
        "due_items": due_items,
    })


@router.get("/htmx/daily-timeline", response_class=HTMLResponse)
def htmx_daily_timeline(request: Request, date: str = ""):
    timeline = db.get_daily_timeline(date or None)
    return render_template(request, "partials/daily_timeline.html", {
        "request": request,
        "timeline": timeline,
    })

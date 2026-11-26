"""页面路由（含重定向）。

来源：ui/app.py L48-161、L244-263（R0-2 拆分，逐字搬运，未改逻辑）。
"""

from fastapi import APIRouter, Request
from fastapi.responses import HTMLResponse

import core.db as db
from cards.templates import CARD_TEMPLATES
from planner.planner import build_drill_set, daily_plan, get_plan_by_subject
from plugins.loader import list_profiles
from search.search import search
from tracker.tracker import (
    ERROR_TYPE_LABELS,
    get_error_chapter_stats,
    get_error_logs,
    get_error_type_stats,
    get_weak_chapters,
    refresh_all_weak_chapters,
)
from ui.routes._common import _get_due_items, render_template

router = APIRouter()


# ── Pages ─────────────────────────────────────────────────────────────────────

@router.get("/", response_class=HTMLResponse)
def index(request: Request):
    plan = daily_plan()
    sources = db.list_sources()
    # Edge-of-forgetting items for floating title matrix
    due_items = _get_due_items()
    focus_stats = db.get_focus_stats()
    return render_template(request, "index.html", {
        "request": request,
        "plan": plan,
        "sources": sources,
        "due_items": due_items,
        "focus_stats": focus_stats,
    })


@router.get("/search", response_class=HTMLResponse)
def search_page(request: Request, q: str = ""):
    results = search(q) if q else []
    return render_template(request, "search.html", {
        "request": request,
        "q": q,
        "results": results,
    })


@router.get("/tracker", response_class=HTMLResponse)
def tracker_page(request: Request):
    refresh_all_weak_chapters()
    weak = get_weak_chapters()
    errors = get_error_logs()
    cards = db.list_cards()
    type_stats = get_error_type_stats()
    chapter_stats = get_error_chapter_stats()
    heatmap_data = db.get_heatmap_data()
    focus_stats = db.get_focus_stats()
    timeline = db.get_daily_timeline()
    return render_template(request, "tracker.html", {
        "request": request,
        "weak_chapters": weak,
        "error_logs": errors,
        "cards": cards,
        "type_stats": type_stats,
        "chapter_stats": chapter_stats,
        "type_labels": ERROR_TYPE_LABELS,
        "heatmap_data": heatmap_data,
        "focus_stats": focus_stats,
        "timeline": timeline,
    })


@router.get("/import", response_class=HTMLResponse)
def import_page(request: Request):
    return render_template(request, "import.html", {
        "request": request,
        "card_templates": CARD_TEMPLATES,
        "profiles": list_profiles(),
        "sources": db.list_sources(),
    })


@router.get("/review", response_class=HTMLResponse)
def review_page(request: Request):
    plan = daily_plan()
    mix = plan["mix"]
    current = mix[0] if mix else None
    return render_template(request, "review.html", {
        "request": request,
        "current": current,
        "remaining": len(mix) - 1 if mix else 0,
        "total": plan["mix_count"],
        "is_done": plan["is_done"],
        "mix": mix,
    })


@router.get("/plan", response_class=HTMLResponse)
def plan_page(request: Request):
    plan = daily_plan()
    grouped = get_plan_by_subject()
    return render_template(request, "plan.html", {
        "request": request,
        "plan": plan,
        "grouped": grouped,
    })


@router.get("/drill", response_class=HTMLResponse)
def drill_page(request: Request, chapter: str = "", error_type: str = ""):
    items = build_drill_set(
        chapter=chapter or None,
        error_type=error_type or None,
        limit=10,
    )
    return render_template(request, "drill.html", {
        "request": request,
        "items": items,
        "chapter": chapter,
        "error_type": error_type,
        "total": len(items),
    })


@router.get("/add-card", response_class=HTMLResponse)
def add_card_page(request: Request):
    return render_template(request, "add_card.html", {
        "request": request,
        "card_templates": CARD_TEMPLATES,
        "profiles": list_profiles(),
        "sources": db.list_sources(),
    })


# ── Drill-down endpoints ─────────────────────────────────────────────────────

@router.get("/tracker/chapter/{chapter}", response_class=HTMLResponse)
def tracker_chapter(request: Request, chapter: str):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url=f"/drill?chapter={chapter}", status_code=302)


@router.get("/tracker/type/{error_type}", response_class=HTMLResponse)
def tracker_type(request: Request, error_type: str):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url=f"/drill?error_type={error_type}", status_code=302)


# ── Schedule view (redirects to plan) ────────────────────────────────────────

@router.get("/schedule", response_class=HTMLResponse)
def schedule_page(request: Request):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url="/plan", status_code=302)

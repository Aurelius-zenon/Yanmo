from contextlib import asynccontextmanager
from fastapi import FastAPI, Request, Form, UploadFile, File, Cookie, Depends
from fastapi.responses import HTMLResponse, Response
from fastapi.staticfiles import StaticFiles
from fastapi.templating import Jinja2Templates
from pathlib import Path
import hashlib, hmac, os, secrets, shutil

import core.db as db
from ingest.pdf import ingest_pdf
from ingest.markdown import ingest_markdown
from ingest.cache import read_odl_cache
from search.search import search
from tracker.tracker import (
    log_error, get_weak_chapters, get_error_logs,
    get_error_type_stats, get_error_chapter_stats,
    ERROR_TYPE_LABELS,
    refresh_all_weak_chapters,
)
from planner.planner import daily_plan, set_exam_date, get_exam_date, build_drill_set, get_plan_by_subject
from scheduler.scheduler import process_review, schedule_new_card
from cards.templates import CARD_TEMPLATES, format_card_back, get_templates
from plugins.loader import list_profiles, get_card_types, get_error_types
from reader.renderer import (
    render_page, get_word_boxes, extract_rect_text, get_toc, get_page_count,
)

@asynccontextmanager
async def lifespan(app: FastAPI):
    db.migrate()
    yield


app = FastAPI(title="考研学习工具", lifespan=lifespan)
app.mount("/static", StaticFiles(directory="ui/static"), name="static")
templates = Jinja2Templates(directory="ui/templates")

UPLOAD_DIR = Path("data/uploads")
UPLOAD_DIR.mkdir(parents=True, exist_ok=True)

_MD_EXTS = {".md", ".markdown", ".txt"}


def render_template(request: Request, name: str, context: dict):
    return templates.TemplateResponse(request, name, context)


# ── Pages ─────────────────────────────────────────────────────────────────────

@app.get("/", response_class=HTMLResponse)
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


@app.get("/search", response_class=HTMLResponse)
def search_page(request: Request, q: str = ""):
    results = search(q) if q else []
    return render_template(request, "search.html", {
        "request": request,
        "q": q,
        "results": results,
    })


@app.get("/tracker", response_class=HTMLResponse)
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


@app.get("/import", response_class=HTMLResponse)
def import_page(request: Request):
    return render_template(request, "import.html", {
        "request": request,
        "card_templates": CARD_TEMPLATES,
        "profiles": list_profiles(),
        "sources": db.list_sources(),
    })


@app.get("/review", response_class=HTMLResponse)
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


@app.get("/plan", response_class=HTMLResponse)
def plan_page(request: Request):
    plan = daily_plan()
    grouped = get_plan_by_subject()
    return render_template(request, "plan.html", {
        "request": request,
        "plan": plan,
        "grouped": grouped,
    })


@app.get("/drill", response_class=HTMLResponse)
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


@app.get("/add-card", response_class=HTMLResponse)
def add_card_page(request: Request):
    return render_template(request, "add_card.html", {
        "request": request,
        "card_templates": CARD_TEMPLATES,
        "profiles": list_profiles(),
        "sources": db.list_sources(),
    })


# ── HTMX endpoints ────────────────────────────────────────────────────────────

@app.post("/htmx/search", response_class=HTMLResponse)
def htmx_search(request: Request, q: str = Form("")):
    results = search(q) if q else []
    return render_template(request, "partials/search_results.html", {
        "request": request,
        "results": results,
        "q": q,
    })


@app.post("/htmx/import", response_class=HTMLResponse)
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


@app.post("/htmx/error", response_class=HTMLResponse)
def htmx_log_error(request: Request, card_id: int = Form(...),
                   note: str = Form(""), error_type: str = Form("")):
    log_error(card_id, note, error_type=error_type)
    weak = get_weak_chapters()
    return render_template(request, "partials/weak_chapters.html", {
        "request": request,
        "weak_chapters": weak,
    })


@app.post("/htmx/review", response_class=HTMLResponse)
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


# ── Drill-down endpoints ─────────────────────────────────────────────────────

@app.get("/tracker/chapter/{chapter}", response_class=HTMLResponse)
def tracker_chapter(request: Request, chapter: str):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url=f"/drill?chapter={chapter}", status_code=302)


@app.get("/tracker/type/{error_type}", response_class=HTMLResponse)
def tracker_type(request: Request, error_type: str):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url=f"/drill?error_type={error_type}", status_code=302)


# ── Schedule view (redirects to plan) ────────────────────────────────────────

@app.get("/schedule", response_class=HTMLResponse)
def schedule_page(request: Request):
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url="/plan", status_code=302)


# ── Exam countdown ────────────────────────────────────────────────────────────

@app.post("/htmx/exam-date", response_class=HTMLResponse)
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

@app.post("/htmx/create-card", response_class=HTMLResponse)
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


# ── Reader ───────────────────────────────────────────────────────────────────

@app.get("/reader", response_class=HTMLResponse)
def reader_index(request: Request):
    """Bare /reader without source_id — redirect back to import page."""
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url="/import", status_code=302)


@app.get("/reader/{source_id}", response_class=HTMLResponse)
def reader_page(request: Request, source_id: int, page: int = 1):
    source = db.get_source(source_id)
    if not source:
        return HTMLResponse("资料不存在", status_code=404)

    real_path = db.resolve_source_path(source.path)
    is_md = Path(real_path).suffix.lower() in _MD_EXTS

    if is_md:
        # Markdown files: read raw text and render in a dedicated template
        try:
            md_text = Path(real_path).read_text(encoding="utf-8")
        except FileNotFoundError:
            return HTMLResponse("文件不存在", status_code=404)
        return render_template(request, "reader_md.html", {
            "request": request,
            "source": source,
            "md_text": md_text,
        })

    # PDF path
    toc = get_toc(real_path) if source.path != "__manual__" else []
    annotations = db.list_annotations(source_id, page)
    return render_template(request, "reader.html", {
        "request": request,
        "source": source,
        "page": page,
        "toc": toc,
        "annotations": annotations,
    })


@app.get("/reader/{source_id}/page/{page_num}.png")
def reader_page_png(source_id: int, page_num: int):
    source = db.get_source(source_id)
    if not source:
        return Response("not found", status_code=404)
    real_path = db.resolve_source_path(source.path)
    if Path(real_path).suffix.lower() in _MD_EXTS:
        return Response("Markdown 文件无需图片渲染", status_code=404)
    png = render_page(real_path, page_num, source_id=source_id)
    return Response(content=png, media_type="image/png")


@app.get("/reader/{source_id}/words/{page_num}")
def reader_words(source_id: int, page_num: int):
    source = db.get_source(source_id)
    if not source:
        return []
    real_path = db.resolve_source_path(source.path)
    if Path(real_path).suffix.lower() in _MD_EXTS:
        return []
    return get_word_boxes(real_path, page_num)


@app.post("/htmx/annotation", response_class=HTMLResponse)
def htmx_create_annotation(
    request: Request,
    source_id: int = Form(...),
    page_number: int = Form(...),
    ann_type: str = Form("highlight"),
    color: str = Form("#FBBF24"),
    x0: float = Form(...),
    y0: float = Form(...),
    x1: float = Form(...),
    y1: float = Form(...),
    content: str = Form(""),
):
    source = db.get_source(source_id)
    if source and source.path != "__manual__":
        real_path = db.resolve_source_path(source.path)
        if Path(real_path).suffix.lower() not in _MD_EXTS:
            text = extract_rect_text(real_path, page_number, x0, y0, x1, y1)
            if not content:
                content = text
    db.insert_annotation(source_id, page_number, ann_type, x0, y0, x1, y1,
                         color=color, content=content)
    annotations = db.list_annotations(source_id, page_number)
    return render_template(request, "partials/annotation_overlay.html", {
        "request": request,
        "annotations": annotations,
        "source_id": source_id,
        "page": page_number,
    })


@app.delete("/htmx/annotation/{ann_id}", response_class=HTMLResponse)
def htmx_delete_annotation(request: Request, ann_id: int,
                           source_id: int = 0, page_number: int = 1):
    db.delete_annotation(ann_id)
    annotations = db.list_annotations(source_id, page_number)
    return render_template(request, "partials/annotation_overlay.html", {
        "request": request,
        "annotations": annotations,
        "source_id": source_id,
        "page": page_number,
    })


@app.get("/htmx/annotations/{source_id}/{page_num}", response_class=HTMLResponse)
def htmx_annotations(request: Request, source_id: int, page_num: int):
    annotations = db.list_annotations(source_id, page_num)
    return render_template(request, "partials/annotation_overlay.html", {
        "request": request,
        "annotations": annotations,
        "source_id": source_id,
        "page": page_num,
    })


@app.post("/htmx/reader/create-card", response_class=HTMLResponse)
def htmx_reader_create_card(
    request: Request,
    source_id: int = Form(...),
    page_number: int = Form(...),
    ann_id: int = Form(0),
    chapter: str = Form("未分类"),
    front: str = Form(...),
    back: str = Form(""),
):
    card_id = db.insert_card(
        source_id=source_id, chapter=chapter, card_type="concept",
        front=front, back=back, page_number=page_number,
    )
    schedule_new_card(card_id)
    if ann_id:
        db.update_annotation_card(ann_id, card_id)
    return HTMLResponse(f'<p class="msg-ok">卡片已创建（ID: {card_id}）</p>')


# ── ODL structured elements ─────────────────────────────────────────────────

_ELEMENT_TYPE_TO_CARD_TYPE = {
    "heading": "concept",
    "paragraph": "concept",
    "table": "concept",
    "list": "concept",
    "formula": "computation",
    "caption": "concept",
    "image": "concept",
}


@app.get("/htmx/reader/elements/{source_id}/{page_num}", response_class=HTMLResponse)
def htmx_reader_elements(request: Request, source_id: int, page_num: int):
    """Render ODL-parsed elements for a page as an HTMX partial."""
    cache = read_odl_cache(source_id)
    elements = []
    parser = "none"
    if cache:
        parser = cache.get("parser", "unknown")
        elements = [e for e in cache.get("elements", []) if e.get("page") == page_num]
    return render_template(request, "partials/odl_elements.html", {
        "request": request,
        "elements": elements,
        "source_id": source_id,
        "page_num": page_num,
        "parser": parser,
    })


@app.post("/htmx/reader/forge-card", response_class=HTMLResponse)
def htmx_forge_card(
    request: Request,
    source_id: int = Form(...),
    page_number: int = Form(...),
    element_type: str = Form("paragraph"),
    content: str = Form(...),
    chapter: str = Form("未分类"),
):
    """Create a card from an ODL element — the '结丹入匣' action."""
    front = f"[p.{page_number}] {content[:120]}"
    card_type = _ELEMENT_TYPE_TO_CARD_TYPE.get(element_type, "concept")
    card_id = db.insert_card(
        source_id=source_id, chapter=chapter, card_type=card_type,
        front=front, back=content, page_number=page_number,
        context_snippet=content[:200],
    )
    schedule_new_card(card_id)
    return HTMLResponse(f'<p class="msg-ok">结丹入匣（ID: {card_id}）</p>')


# ── Focus sessions ───────────────────────────────────────────────────────────

@app.post("/htmx/focus-session", response_class=HTMLResponse)
def htmx_focus_session(request: Request,
                       started_at: str = Form(...),
                       duration_ms: int = Form(...),
                       note: str = Form("")):
    from datetime import datetime as dt
    ended_at = dt.now().isoformat()
    db.insert_focus_session(started_at, ended_at, duration_ms, note)
    return HTMLResponse('<p class="msg-ok">专注时段已记录</p>')


# ── Drill endpoints ──────────────────────────────────────────────────────────

@app.post("/htmx/drill/record", response_class=HTMLResponse)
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

@app.get("/htmx/heatmap", response_class=HTMLResponse)
def htmx_heatmap(request: Request):
    heatmap_data = db.get_heatmap_data()
    return render_template(request, "partials/heatmap.html", {
        "request": request,
        "heatmap_data": heatmap_data,
    })


@app.get("/htmx/focus-stats", response_class=HTMLResponse)
def htmx_focus_stats(request: Request):
    focus_stats = db.get_focus_stats()
    return render_template(request, "partials/focus_stats.html", {
        "request": request,
        "focus_stats": focus_stats,
    })


@app.get("/htmx/due-items", response_class=HTMLResponse)
def htmx_due_items(request: Request):
    due_items = _get_due_items()
    return render_template(request, "partials/due_items.html", {
        "request": request,
        "due_items": due_items,
    })


@app.get("/htmx/daily-timeline", response_class=HTMLResponse)
def htmx_daily_timeline(request: Request, date: str = ""):
    timeline = db.get_daily_timeline(date or None)
    return render_template(request, "partials/daily_timeline.html", {
        "request": request,
        "timeline": timeline,
    })


# ── Helpers ──────────────────────────────────────────────────────────────────

def _get_due_items(limit: int = 12) -> list[dict]:
    """Get cards near the edge of forgetting (R between 0.5 and 0.85)."""
    from scheduler.scheduler import get_retrievability
    from datetime import datetime as dt
    reviews = db.get_due_reviews(as_of=dt(2099, 12, 31))  # all pending
    items = []
    for r in reviews[:50]:  # cap scan
        try:
            ret = get_retrievability(r.card_id)
        except Exception:
            continue
        if 0.3 <= ret <= 0.85:
            card = db.get_card(r.card_id)
            if card:
                items.append({
                    "card_id": card.id,
                    "front": card.front[:30],
                    "chapter": card.chapter,
                    "retrievability": ret,
                })
    items.sort(key=lambda x: x["retrievability"])
    return items[:limit]


# ── Admin (password-protected) ──────────────────────────────────────────────

ADMIN_KEY = os.environ.get("YANMO_ADMIN_KEY", "")


def _make_token(key: str) -> str:
    return hmac.new(key.encode(), b"yanmo-admin-session", hashlib.sha256).hexdigest()


def _verify_admin(yanmo_admin: str = Cookie(default="")) -> bool:
    if not ADMIN_KEY:
        return False
    return hmac.compare_digest(yanmo_admin, _make_token(ADMIN_KEY))


@app.get("/admin", response_class=HTMLResponse)
def admin_page(request: Request, authenticated: bool = Depends(_verify_admin)):
    if not ADMIN_KEY:
        return HTMLResponse("管理功能未启用（未配置 YANMO_ADMIN_KEY）", status_code=403)
    if not authenticated:
        return render_template(request, "admin.html", {
            "request": request, "authenticated": False,
        })
    stats = db.get_db_stats()
    sources = db.get_admin_source_stats()
    return render_template(request, "admin.html", {
        "request": request, "authenticated": True,
        "stats": stats, "sources": sources,
    })


@app.post("/htmx/admin/login", response_class=HTMLResponse)
def htmx_admin_login(request: Request, password: str = Form(...)):
    if not ADMIN_KEY or not secrets.compare_digest(password, ADMIN_KEY):
        return HTMLResponse('<p class="msg-error">钥匙不对</p>')
    resp = HTMLResponse("", status_code=200)
    resp.set_cookie(
        "yanmo_admin", _make_token(ADMIN_KEY),
        httponly=True, samesite="strict", max_age=86400,
    )
    resp.headers["HX-Redirect"] = "/admin"
    return resp


@app.post("/htmx/admin/logout", response_class=HTMLResponse)
def htmx_admin_logout(request: Request):
    resp = HTMLResponse(
        '<p class="font-serif text-ink-light text-sm">已退出管理</p>'
        '<script>setTimeout(()=>location.reload(),800)</script>'
    )
    resp.delete_cookie("yanmo_admin")
    return resp


@app.delete("/htmx/admin/source/{source_id}", response_class=HTMLResponse)
def htmx_admin_delete_source(request: Request, source_id: int,
                              authenticated: bool = Depends(_verify_admin)):
    if not authenticated:
        return HTMLResponse("未授权", status_code=403)
    db.delete_source_cascade(source_id)
    sources = db.get_admin_source_stats()
    stats = db.get_db_stats()
    return render_template(request, "partials/admin_dashboard.html", {
        "request": request, "stats": stats, "sources": sources,
    })


@app.post("/htmx/admin/clear-all", response_class=HTMLResponse)
def htmx_admin_clear_all(request: Request,
                          authenticated: bool = Depends(_verify_admin)):
    if not authenticated:
        return HTMLResponse("未授权", status_code=403)
    db.clear_all_data()
    stats = db.get_db_stats()
    sources = db.get_admin_source_stats()
    return render_template(request, "partials/admin_dashboard.html", {
        "request": request, "stats": stats, "sources": sources,
    })


@app.get("/htmx/admin/table/{table}", response_class=HTMLResponse)
def htmx_admin_table(request: Request, table: str, page: int = 1,
                     authenticated: bool = Depends(_verify_admin)):
    if not authenticated:
        return HTMLResponse("未授权", status_code=403)
    data = db.browse_table(table, page=page)
    return render_template(request, "partials/admin_table.html", {
        "request": request, **data,
    })

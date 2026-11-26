"""阅读器路由（含标注与 ODL 元素抽卡）。

来源：ui/app.py L317-507（R0-2 拆分，逐字搬运，未改逻辑）。
"""

from pathlib import Path

from fastapi import APIRouter, Form, Request
from fastapi.responses import HTMLResponse, Response

import core.db as db
from ingest.cache import read_odl_cache
from reader.renderer import extract_rect_text, get_toc, get_word_boxes, render_page
from scheduler.scheduler import schedule_new_card
from ui.routes._common import _MD_EXTS, render_template

router = APIRouter()


# ── Reader ───────────────────────────────────────────────────────────────────

@router.get("/reader", response_class=HTMLResponse)
def reader_index(request: Request):
    """Bare /reader without source_id — redirect back to import page."""
    from fastapi.responses import RedirectResponse
    return RedirectResponse(url="/import", status_code=302)


@router.get("/reader/{source_id}", response_class=HTMLResponse)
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


@router.get("/reader/{source_id}/page/{page_num}.png")
def reader_page_png(source_id: int, page_num: int):
    source = db.get_source(source_id)
    if not source:
        return Response("not found", status_code=404)
    real_path = db.resolve_source_path(source.path)
    if Path(real_path).suffix.lower() in _MD_EXTS:
        return Response("Markdown 文件无需图片渲染", status_code=404)
    png = render_page(real_path, page_num, source_id=source_id)
    return Response(content=png, media_type="image/png")


@router.get("/reader/{source_id}/words/{page_num}")
def reader_words(source_id: int, page_num: int):
    source = db.get_source(source_id)
    if not source:
        return []
    real_path = db.resolve_source_path(source.path)
    if Path(real_path).suffix.lower() in _MD_EXTS:
        return []
    return get_word_boxes(real_path, page_num)


@router.post("/htmx/annotation", response_class=HTMLResponse)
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


@router.delete("/htmx/annotation/{ann_id}", response_class=HTMLResponse)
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


@router.get("/htmx/annotations/{source_id}/{page_num}", response_class=HTMLResponse)
def htmx_annotations(request: Request, source_id: int, page_num: int):
    annotations = db.list_annotations(source_id, page_num)
    return render_template(request, "partials/annotation_overlay.html", {
        "request": request,
        "annotations": annotations,
        "source_id": source_id,
        "page": page_num,
    })


@router.post("/htmx/reader/create-card", response_class=HTMLResponse)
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


@router.get("/htmx/reader/elements/{source_id}/{page_num}", response_class=HTMLResponse)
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


@router.post("/htmx/reader/forge-card", response_class=HTMLResponse)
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

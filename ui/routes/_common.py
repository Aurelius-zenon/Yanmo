"""共享资源：模板实例、上传目录、渲染助手。

来源：ui/app.py（R0-2 拆分，逐字搬运，未改逻辑）。
"""

from pathlib import Path
import html
import re

from fastapi import Request
from fastapi.templating import Jinja2Templates

import core.db as db

# 源 app.py L36
templates = Jinja2Templates(directory="ui/templates")

# 源 app.py L38-39
UPLOAD_DIR = Path("data/uploads")
UPLOAD_DIR.mkdir(parents=True, exist_ok=True)

# 源 app.py L41
_MD_EXTS = {".md", ".markdown", ".txt"}

_MARK_TAG = re.compile(r"&lt;(/?mark)&gt;")


def _only_mark_safe(value: object) -> str:
    """只放行 <mark> 标签，其余 HTML 一律转义。

    背景：FTS5 的 snippet() 会把命中词包成 <mark>，但**不会转义**原文；
    卡片正文可能来自导入的 Markdown 或模型输出。若模板直接 `|safe`，
    正文里的 <script>/<img onerror> 就会被浏览器执行（存储型 XSS）。

    做法：先整体 escape，再把被转义成 `&lt;mark&gt;` 的那一对标签还原。
    这样高亮还在，其它标签全部失效。
    """
    escaped = html.escape(str(value or ""))
    return _MARK_TAG.sub(r"<\1>", escaped)


templates.env.filters["only_mark_safe"] = _only_mark_safe


# 源 app.py L44-45
def render_template(request: Request, name: str, context: dict):
    return templates.TemplateResponse(request, name, context)


# 源 app.py L588-609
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

"""后台管理路由。

历史遗留的 Cookie + HMAC 后台鉴权（`YANMO_ADMIN_KEY`），与费曼子系统的 JWT 无关，
在管理后台下线前保持原样，不做重写或改造。

来源：ui/app.py L612-700（R0-2 拆分，逐字搬运，未改逻辑）。
"""

import hashlib
import hmac
import os
import secrets

from fastapi import APIRouter, Cookie, Depends, Form, Request
from fastapi.responses import HTMLResponse

import core.db as db
from ui.routes._common import render_template

router = APIRouter()


# ── Admin (password-protected) ──────────────────────────────────────────────

ADMIN_KEY = os.environ.get("YANMO_ADMIN_KEY", "")


def _make_token(key: str) -> str:
    return hmac.new(key.encode(), b"yanmo-admin-session", hashlib.sha256).hexdigest()


def _verify_admin(yanmo_admin: str = Cookie(default="")) -> bool:
    if not ADMIN_KEY:
        return False
    return hmac.compare_digest(yanmo_admin, _make_token(ADMIN_KEY))


@router.get("/admin", response_class=HTMLResponse)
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


@router.post("/htmx/admin/login", response_class=HTMLResponse)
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


@router.post("/htmx/admin/logout", response_class=HTMLResponse)
def htmx_admin_logout(request: Request):
    resp = HTMLResponse(
        '<p class="font-serif text-ink-light text-sm">已退出管理</p>'
        '<script>setTimeout(()=>location.reload(),800)</script>'
    )
    resp.delete_cookie("yanmo_admin")
    return resp


@router.delete("/htmx/admin/source/{source_id}", response_class=HTMLResponse)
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


@router.post("/htmx/admin/clear-all", response_class=HTMLResponse)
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


@router.get("/htmx/admin/table/{table}", response_class=HTMLResponse)
def htmx_admin_table(request: Request, table: str, page: int = 1,
                     authenticated: bool = Depends(_verify_admin)):
    if not authenticated:
        return HTMLResponse("未授权", status_code=403)
    data = db.browse_table(table, page=page)
    return render_template(request, "partials/admin_table.html", {
        "request": request, **data,
    })

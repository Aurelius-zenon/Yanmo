"""应用装配层：只负责实例化、生命周期、静态资源与路由挂载。

R0-2 拆分自原 700 行单体（ui/app.py），页面 / HTMX / 阅读器 / 后台路由
分别位于 ui/routes/，共享资源在 ui/routes/_common.py。
"""

from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.staticfiles import StaticFiles

import core.db as db
from ui.routes import admin, htmx, pages, reader


@asynccontextmanager
async def lifespan(app: FastAPI):
    db.migrate()
    yield


app = FastAPI(title="考研学习工具", lifespan=lifespan)
app.mount("/static", StaticFiles(directory="ui/static"), name="static")

app.include_router(pages.router)
app.include_router(htmx.router)
app.include_router(reader.router)
app.include_router(admin.router)

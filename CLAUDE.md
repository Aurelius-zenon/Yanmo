# Study Tool - CLAUDE.md

## 项目目标
本地考研学习管理工具，Python 3.12+，完全离线可用。

## 架构约束
- 数据库操作只在 core/db.py
- 新学科 = 新TOML文件，不是新Python类
- UI层不包含业务逻辑
- 不引入新的外部服务依赖（保持离线）

## 技术栈
- PDF: pymupdf
- OCR: pytesseract (paddleocr备选)
- 搜索: sqlite3 FTS5
- 卡片: genanki
- SRS: py-fsrs
- LLM: ollama (本地，第二阶段)
- UI: FastAPI + HTMX

## 禁止事项
- 不用ORM（直接sqlite3，保持简单）
- 不用async（除非IO密集型必须）
- 不创建抽象基类（用Protocol）

## 依赖方向（单向）
ui → planner/tracker/cards/search → scheduler → core/models
plugins → scheduler（注入，不继承）

## MVP范围
1. PDF导入 + 全文检索
2. 错题手动记录 + 薄弱章节统计
3. 基于错题的每日复习提醒

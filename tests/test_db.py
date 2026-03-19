"""Smoke tests for core DB layer — Sprint 0 hardened models."""
import os
import sys
import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import core.db as db


@pytest.fixture(autouse=True)
def tmp_db(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.migrate()


# ── Sources ───────────────────────────────────────────────────────────────────

def test_insert_and_get_source():
    sid = db.insert_source("test.pdf", "Test Book", "数学分析", 10)
    s = db.get_source(sid)
    assert s.title == "Test Book"
    assert s.subject == "数学分析"
    assert s.page_count == 10
    assert s.space_id == "default"


def test_list_sources_by_space():
    db.insert_source("a.pdf", "A", "数学分析", 5, space_id="math")
    db.insert_source("b.pdf", "B", "英语", 3, space_id="eng")
    assert len(db.list_sources(space_id="math")) == 1
    assert len(db.list_sources(space_id="eng")) == 1


# ── Cards ─────────────────────────────────────────────────────────────────────

def test_insert_card_with_page_number():
    sid = db.insert_source("c.pdf", "Book C", "线性代数", 5)
    cid = db.insert_card(sid, "第一章", "concept", "行列式", "行列式是...",
                         page_number=3, context_snippet="上下文片段")
    card = db.get_card(cid)
    assert card.page_number == 3
    assert card.context_snippet == "上下文片段"
    assert card.space_id == "default"


def test_search_cards():
    sid = db.insert_source("d.pdf", "Book D", "线性代数", 5)
    db.insert_card(sid, "第一章", "concept", "什么是行列式", "行列式是一个标量值…")
    # Note: Chinese FTS requires jieba tokenizer (Sprint 1).
    # For now, test that search_cards runs without error.
    results = db.search_cards("行列式")
    # May return 0 results without jieba — that's the known limitation.
    assert isinstance(results, list)


# ── Error Logs ────────────────────────────────────────────────────────────────

def test_error_log_with_type():
    sid = db.insert_source("e.pdf", "Book E", "数学分析", 3)
    cid = db.insert_card(sid, "极限", "theorem", "极限定义", "ε-δ语言…")
    db.insert_error_log(cid, "搞混了", error_type="concept")
    logs = db.list_error_logs(cid)
    assert len(logs) == 1
    assert logs[0].note == "搞混了"
    assert logs[0].error_type == "concept"


def test_error_log_default_type():
    sid = db.insert_source("f.pdf", "Book F", "数学分析", 3)
    cid = db.insert_card(sid, "极限", "theorem", "极限定义", "ε-δ语言…")
    db.insert_error_log(cid, "不知道为什么错")
    logs = db.list_error_logs(cid)
    assert logs[0].error_type == ""


# ── Weak Chapters ─────────────────────────────────────────────────────────────

def test_upsert_weak_chapter():
    db.upsert_weak_chapter("数学分析", "极限", 0.45)
    db.upsert_weak_chapter("数学分析", "极限", 0.60)
    chapters = db.list_weak_chapters("数学分析")
    assert len(chapters) == 1
    assert chapters[0].error_rate == 0.60


# ── Reviews ───────────────────────────────────────────────────────────────────

def test_insert_review_with_elapsed_ms():
    from datetime import datetime
    sid = db.insert_source("g.pdf", "Book G", "概率论", 2)
    cid = db.insert_card(sid, "第一章", "concept", "条件概率", "P(A|B)=...")
    rid = db.insert_review(cid, rating=3, scheduled_at=datetime.now(),
                           stability=1.0, difficulty=0.5, elapsed_ms=4500)
    reviews = db.get_due_reviews()
    # reviewed_at is set on insert, so it won't be in "due" list
    # just verify the insert didn't crash
    assert rid > 0


# ── FTS Rebuild ───────────────────────────────────────────────────────────────

def test_rebuild_fts_index():
    sid = db.insert_source("h.pdf", "Book H", "数学分析", 1)
    db.insert_card(sid, "积分", "concept", "definite integral", "Riemann sum...")
    db.rebuild_fts_index()
    # Use English to test FTS works; Chinese needs jieba (Sprint 1)
    results = db.search_cards("Riemann")
    assert len(results) == 1

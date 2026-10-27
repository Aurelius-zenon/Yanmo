"""Sprint 2 tests: error stats, drill-down, schedule views."""
import os
import sys
import pytest
from datetime import datetime, timedelta

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import core.db as db


@pytest.fixture(autouse=True)
def tmp_db(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.migrate()


def _seed_errors():
    """Create cards and errors for testing."""
    sid = db.insert_source("test.pdf", "高数18讲", "高等数学", 10)
    c1 = db.insert_card(sid, "极限", "concept", "极限定义", "ε-δ")
    c2 = db.insert_card(sid, "积分", "theorem", "积分中值", "...")
    c3 = db.insert_card(sid, "极限", "computation", "求极限", "...")
    db.insert_error_log(c1, "搞混了", error_type="concept")
    db.insert_error_log(c1, "又错了", error_type="concept")
    db.insert_error_log(c2, "算错了", error_type="calculation")
    db.insert_error_log(c3, "方法不对", error_type="method")
    return sid, c1, c2, c3


def test_error_stats_by_type():
    _seed_errors()
    stats = db.error_stats_by_type()
    assert len(stats) >= 2
    # concept should be first (2 errors)
    assert stats[0]["error_type"] == "concept"
    assert stats[0]["count"] == 2


def test_error_stats_by_chapter():
    _seed_errors()
    stats = db.error_stats_by_chapter()
    assert len(stats) >= 1
    # 极限 chapter should have most errors (3)
    limit_stat = next(s for s in stats if s["chapter"] == "极限")
    assert limit_stat["error_count"] == 3


def test_list_errors_by_chapter():
    _seed_errors()
    errors = db.list_errors_by_chapter("极限")
    assert len(errors) == 3
    assert all(e["chapter"] == "极限" for e in errors)
    assert "source_title" in errors[0]


def test_list_errors_by_type():
    _seed_errors()
    errors = db.list_errors_by_type("concept")
    assert len(errors) == 2
    assert all(e["error_type"] == "concept" for e in errors)


def test_reviews_due_today():
    from scheduler.scheduler import schedule_new_card
    sid = db.insert_source("a.pdf", "A", "线代", 5)
    cid = db.insert_card(sid, "矩阵", "concept", "矩阵乘法", "...")
    schedule_new_card(cid)
    today = db.get_reviews_due_today()
    assert len(today) == 1
    assert today[0]["chapter"] == "矩阵"


def test_reviews_due_week():
    # Insert a review scheduled for 3 days from now
    sid = db.insert_source("b.pdf", "B", "概率", 3)
    cid = db.insert_card(sid, "条件概率", "concept", "贝叶斯", "...")
    future = datetime.now() + timedelta(days=3)
    db.insert_review(cid, rating=-1, scheduled_at=future,
                     stability=0, difficulty=0, reviewed_at=None)
    week = db.get_reviews_due_week()
    assert len(week) == 1
    assert week[0]["chapter"] == "条件概率"

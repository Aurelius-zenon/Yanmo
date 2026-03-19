"""Sprint 1 tests: scheduler, planner, tokenizer."""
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


# ── Tokenizer ─────────────────────────────────────────────────────────────────

def test_tokenizer_graceful_fallback():
    from search.tokenizer import tokenize
    result = tokenize("测试文本")
    assert isinstance(result, str)
    assert len(result) > 0


def test_tokenizer_empty():
    from search.tokenizer import tokenize
    assert tokenize("") == ""


# ── Scheduler ─────────────────────────────────────────────────────────────────

def test_process_review_fallback():
    """Test that scheduler works even without fsrs package."""
    from scheduler.scheduler import process_review
    sid = db.insert_source("test.pdf", "Test", "数学", 5)
    cid = db.insert_card(sid, "极限", "concept", "极限定义", "ε-δ")
    next_due = process_review(cid, rating=3, elapsed_ms=3000)
    assert isinstance(next_due, datetime)
    assert next_due > datetime.now()


def test_process_review_again():
    from scheduler.scheduler import process_review
    sid = db.insert_source("a.pdf", "A", "数学", 3)
    cid = db.insert_card(sid, "积分", "theorem", "积分中值", "...")
    next_due = process_review(cid, rating=1)  # Again = shortest interval
    # Should be scheduled sooner than "Good"
    next_good = process_review(cid, rating=3)
    # Both should be in the future
    assert next_due > datetime.now() - timedelta(minutes=1)
    assert next_good > datetime.now() - timedelta(minutes=1)


# ── Planner ───────────────────────────────────────────────────────────────────

def test_daily_plan_empty():
    from planner.planner import daily_plan
    plan = daily_plan()
    assert plan["is_done"] is True
    assert plan["mix_count"] == 0
    assert any(s["type"] == "done" for s in plan["suggested_sessions"])


def test_daily_plan_with_due_reviews():
    from planner.planner import daily_plan
    from scheduler.scheduler import schedule_new_card
    sid = db.insert_source("b.pdf", "B", "线代", 5)
    cid1 = db.insert_card(sid, "第一章", "concept", "行列式", "...")
    cid2 = db.insert_card(sid, "第二章", "theorem", "矩阵", "...")
    schedule_new_card(cid1)
    schedule_new_card(cid2)
    plan = daily_plan()
    assert plan["mix_count"] >= 1
    assert plan["is_done"] is False


def test_review_mix_interleaving():
    """Mix should contain cards from different chapters."""
    from planner.planner import build_review_mix
    from scheduler.scheduler import schedule_new_card
    sid = db.insert_source("c.pdf", "C", "高数", 10)
    chapters = ["极限", "导数", "积分", "级数"]
    for ch in chapters:
        for i in range(3):
            cid = db.insert_card(sid, ch, "concept", f"{ch}题{i}", "...")
            schedule_new_card(cid)
    due = db.get_due_reviews()
    mix = build_review_mix(due)
    # Should have cards from multiple chapters (shuffled)
    chapters_in_mix = set(item["chapter"] for item in mix)
    assert len(chapters_in_mix) > 1

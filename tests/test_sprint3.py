"""Sprint 3 tests: markdown ingest, exam countdown, card templates."""
import os
import sys
import pytest
from datetime import date, timedelta

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import core.db as db


@pytest.fixture(autouse=True)
def tmp_db(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.migrate()


# ── Markdown ingest ───────────────────────────────────────────────────────────

def test_ingest_markdown_with_cards(tmp_path):
    from ingest.markdown import ingest_markdown
    md = tmp_path / "notes.md"
    md.write_text("# 极限\n\n极限定义 :: ε-δ语言\n\n泰勒公式 :: 带余项的多项式展开\n", encoding="utf-8")
    sid = ingest_markdown(str(md), "极限笔记", "高等数学", "极限")
    cards = db.list_cards()
    assert len(cards) == 2
    assert cards[0].chapter == "极限"


def test_ingest_markdown_no_cards(tmp_path):
    from ingest.markdown import ingest_markdown
    md = tmp_path / "plain.md"
    md.write_text("# 普通笔记\n\n这是一段没有卡片语法的笔记。\n", encoding="utf-8")
    sid = ingest_markdown(str(md), "普通笔记", "高等数学")
    cards = db.list_cards()
    assert len(cards) == 1  # whole file as one card


def test_ingest_markdown_frontmatter(tmp_path):
    from ingest.markdown import ingest_markdown
    md = tmp_path / "fm.md"
    md.write_text("---\ntitle: test\ntags: [math]\n---\n\nQ :: A\n", encoding="utf-8")
    sid = ingest_markdown(str(md), "FM笔记", "高等数学")
    cards = db.list_cards()
    assert len(cards) == 1
    assert "---" not in cards[0].front


# ── Exam countdown ────────────────────────────────────────────────────────────

def test_exam_countdown():
    from planner.planner import set_exam_date, days_until_exam, is_sprint_mode
    exam = date.today() + timedelta(days=30)
    set_exam_date(exam)
    assert days_until_exam() == 30
    assert is_sprint_mode() is True  # 30 < 60
    set_exam_date(None)  # cleanup


def test_sprint_mode_off():
    from planner.planner import set_exam_date, is_sprint_mode
    exam = date.today() + timedelta(days=100)
    set_exam_date(exam)
    assert is_sprint_mode() is False  # 100 > 60
    set_exam_date(None)


def test_sprint_mode_caps_cards():
    from planner.planner import set_exam_date, daily_plan
    from scheduler.scheduler import schedule_new_card
    exam = date.today() + timedelta(days=20)
    set_exam_date(exam)
    sid = db.insert_source("big.pdf", "Big Book", "高数", 50)
    for i in range(25):
        cid = db.insert_card(sid, f"ch{i%5}", "concept", f"Q{i}", f"A{i}")
        schedule_new_card(cid)
    plan = daily_plan()
    assert plan["sprint_mode"] is True
    assert plan["mix_count"] <= 15  # sprint cap
    set_exam_date(None)


# ── Card templates ────────────────────────────────────────────────────────────

def test_format_procedural():
    from cards.templates import format_card_back
    back = format_card_back("procedural", steps="步骤1：换元\n步骤2：积分")
    assert "步骤1" in back


def test_format_judgment():
    from cards.templates import format_card_back
    back = format_card_back("judgment", choice_a="换元", choice_b="分部",
                            answer="A", reasoning="被积函数含复合函数")
    assert "换元" in back
    assert "理由" in back


def test_format_concept_fallback():
    from cards.templates import format_card_back
    back = format_card_back("concept", back="简单答案")
    assert back == "简单答案"

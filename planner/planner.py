"""Daily review planner with interleaved mix, Review Zero, and exam countdown."""
from datetime import date, datetime
from random import shuffle

import core.db as db
from core.models import DEFAULT_SPACE, WeakChapter
from plugins.loader import get_rules
from scheduler.scheduler import get_retrievability

MAX_DAILY_CARDS = 30  # fallback
SPRINT_THRESHOLD_DAYS = 60
SPRINT_SKIP_RETRIEVABILITY = 0.85  # skip card if R on exam day > this

# ── Exam config (persisted to DB) ─────────────────────────────────────────


def set_exam_date(d: date | None):
    db.set_setting("exam_date", d.isoformat() if d else None)


def get_exam_date() -> date | None:
    val = db.get_setting("exam_date")
    if val:
        try:
            return date.fromisoformat(val)
        except ValueError:
            return None
    return None


def days_until_exam(target: date | None = None) -> int | None:
    exam = get_exam_date()
    if exam is None:
        return None
    target = target or date.today()
    delta = (exam - target).days
    return max(0, delta)


def is_sprint_mode(target: date | None = None) -> bool:
    """Sprint mode activates in the last 60 days before exam."""
    d = days_until_exam(target)
    return d is not None and d <= SPRINT_THRESHOLD_DAYS


# ── Daily plan ────────────────────────────────────────────────────────────────

def daily_plan(target_date: date | None = None,
               space_id: str = DEFAULT_SPACE,
               subject_code: str = "") -> dict:
    target_date = target_date or date.today()
    due_dt = datetime(target_date.year, target_date.month, target_date.day, 23, 59, 59)

    rules = get_rules(subject_code)
    due_reviews = db.get_due_reviews(as_of=due_dt, space_id=space_id)
    weak = db.list_weak_chapters(space_id=space_id)[:5]
    sprint = is_sprint_mode(target_date)
    remaining = days_until_exam(target_date)

    mix = build_review_mix(due_reviews, sprint=sprint, space_id=space_id,
                           rules=rules, days_remaining=remaining)
    is_done = len(mix) == 0

    return {
        "date": target_date.isoformat(),
        "due_review_count": len(due_reviews),
        "mix": mix,
        "mix_count": len(mix),
        "weak_chapters": weak,
        "is_done": is_done,
        "sprint_mode": sprint,
        "days_remaining": remaining,
        "exam_date": get_exam_date().isoformat() if get_exam_date() else None,
        "suggested_sessions": _build_sessions(mix, weak, is_done, sprint, remaining),
    }


def build_review_mix(due_reviews, sprint: bool = False,
                     space_id: str = DEFAULT_SPACE,
                     rules: dict | None = None,
                     days_remaining: int | None = None) -> list[dict]:
    """Build review mix. Interleaves if rules allow it."""
    if not due_reviews:
        return []

    rules = rules or get_rules("")
    cap = rules.get("sprint_cap", 15) if sprint else rules.get("normal_cap", MAX_DAILY_CARDS)
    do_interleave = rules.get("interleave", True)

    # For sprint mode: compute exam datetime for retrievability check
    exam_dt = None
    if sprint and days_remaining is not None and days_remaining > 0:
        from datetime import timedelta
        exam_dt = datetime.now() + timedelta(days=days_remaining)

    items = []
    for rev in due_reviews:
        card = db.get_card(rev.card_id)
        if card is None:
            continue

        # Sprint mode: skip cards that will still be remembered on exam day
        if sprint and exam_dt and rev.stability > 0:
            r_exam = get_retrievability(card.id, at=exam_dt, space_id=space_id)
            if r_exam > SPRINT_SKIP_RETRIEVABILITY:
                continue

        source = db.get_source(card.source_id)
        items.append({
            "review_id": rev.id,
            "card_id": card.id,
            "source_id": card.source_id,
            "chapter": card.chapter,
            "card_type": card.card_type,
            "front": card.front,
            "back": card.back,
            "page_number": card.page_number,
            "context_snippet": card.context_snippet,
            "source_title": source.title if source else "未知来源",
            "source_subject": source.subject if source else "",
            "stability": rev.stability,
        })

    # Interleave: shuffle so different chapters are mixed (if rules allow)
    if do_interleave:
        shuffle(items)

    return items[:cap]


def _build_sessions(mix: list, weak_chapters: list[WeakChapter],
                    is_done: bool, sprint: bool,
                    remaining: int | None) -> list[dict]:
    sessions = []

    if sprint and remaining is not None:
        sessions.append({
            "type": "countdown",
            "label": f"距离考试还有 {remaining} 天",
            "duration_min": 0,
        })

    if mix:
        est_min = max(5, len(mix) * 2)
        label = f"今日复习 Mix：{len(mix)} 张卡片"
        if sprint:
            label += "（冲刺模式：聚焦薄弱点）"
        sessions.append({
            "type": "review",
            "label": label,
            "duration_min": est_min,
        })

    for wc in weak_chapters:
        threshold = 0.2 if sprint else 0.3
        if wc.error_rate > threshold:
            sessions.append({
                "type": "weak",
                "label": f"强化：{wc.subject} / {wc.chapter}（错误率 {wc.error_rate:.0%}）",
                "duration_min": 30,
            })

    if sprint and is_done:
        sessions.append({
            "type": "done",
            "label": "卡片复习完毕，建议做一套模拟卷",
            "duration_min": 0,
        })
    elif is_done:
        sessions.append({
            "type": "done",
            "label": "今日复习已完成，去做真题吧",
            "duration_min": 0,
        })
    elif not sessions:
        sessions.append({
            "type": "free",
            "label": "今日无待复习内容，可自由学习",
            "duration_min": 0,
        })

    return sessions

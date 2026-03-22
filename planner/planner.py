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
    weak = db.list_weak_chapters(space_id=space_id)[:5]
    sprint = is_sprint_mode(target_date)
    remaining = days_until_exam(target_date)

    mix = build_review_mix(as_of=due_dt, sprint=sprint, space_id=space_id,
                           rules=rules, days_remaining=remaining)
    is_done = len(mix) == 0

    return {
        "date": target_date.isoformat(),
        "due_review_count": len(mix),
        "mix": mix,
        "mix_count": len(mix),
        "weak_chapters": weak,
        "is_done": is_done,
        "sprint_mode": sprint,
        "days_remaining": remaining,
        "exam_date": exam.isoformat() if (exam := get_exam_date()) else None,
        "suggested_sessions": _build_sessions(mix, weak, is_done, sprint, remaining),
    }


def build_review_mix(as_of: datetime | None = None,
                     sprint: bool = False,
                     space_id: str = DEFAULT_SPACE,
                     rules: dict | None = None,
                     days_remaining: int | None = None) -> list[dict]:
    """Build review mix using a single JOIN query (no N+1)."""
    if as_of is None:
        t = date.today()
        as_of = datetime(t.year, t.month, t.day, 23, 59, 59)

    rows = db.get_due_reviews_with_details(as_of, space_id)
    if not rows:
        return []

    rules = rules or get_rules("")
    cap = rules.get("sprint_cap", 15) if sprint else rules.get("normal_cap", MAX_DAILY_CARDS)

    # Sprint mode: compute exam datetime for retrievability check
    exam_dt = None
    if sprint and days_remaining is not None and days_remaining > 0:
        from datetime import timedelta
        exam_dt = datetime.now() + timedelta(days=days_remaining)

    items = []
    for r in rows:
        # Sprint: skip cards that will still be remembered on exam day
        if sprint and exam_dt and r["stability"] > 0:
            r_exam = get_retrievability(r["card_id"], at=exam_dt, space_id=space_id)
            if r_exam > SPRINT_SKIP_RETRIEVABILITY:
                continue

        items.append({
            "review_id": r["review_id"],
            "card_id": r["card_id"],
            "source_id": r["source_id"],
            "chapter": r["chapter"],
            "card_type": r["card_type"],
            "front": r["front"],
            "back": r["back"],
            "page_number": r["page_number"],
            "context_snippet": r["context_snippet"],
            "source_title": r["source_title"],
            "source_subject": r["source_subject"],
            "stability": r["stability"],
        })

    if rules.get("interleave", True):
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


# ── Drill set builder ────────────────────────────────────────────────────────

def build_drill_set(chapter: str | None = None,
                    error_type: str | None = None,
                    limit: int = 10,
                    space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Pick weak cards for drill mode, sorted by retrievability ascending."""
    if chapter:
        errors = db.list_errors_by_chapter(chapter, space_id)
    elif error_type:
        errors = db.list_errors_by_type(error_type, space_id)
    else:
        # Default: pull from all weak chapters
        weak = db.list_weak_chapters(space_id=space_id)[:5]
        errors = []
        for wc in weak:
            errors.extend(db.list_errors_by_chapter(wc.chapter, space_id))

    # Deduplicate by card_id, keep most recent error
    seen: dict[int, dict] = {}
    for e in errors:
        cid = e["card_id"]
        if cid not in seen:
            seen[cid] = e

    items = list(seen.values())

    # Sort by retrievability (lowest first = most forgotten)
    for item in items:
        try:
            item["retrievability"] = get_retrievability(item["card_id"], space_id=space_id)
        except Exception:
            item["retrievability"] = 0.0

    items.sort(key=lambda x: x["retrievability"])
    return items[:limit]


def get_plan_by_subject(target_date: date | None = None,
                        space_id: str = DEFAULT_SPACE) -> dict[str, list[dict]]:
    """Group today's review mix by subject for the plan page."""
    plan = daily_plan(target_date, space_id)
    grouped: dict[str, list[dict]] = {}
    for item in plan["mix"]:
        subj = item.get("source_subject", "通用")
        grouped.setdefault(subj, []).append(item)
    return grouped

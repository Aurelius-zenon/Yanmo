from collections import defaultdict

import core.db as db
from core.models import ErrorLog, WeakChapter


def log_error(card_id: int, note: str = "", error_type: str = "") -> int:
    """Record an error for a card and refresh weak chapter stats."""
    error_id = db.insert_error_log(card_id, note, error_type=error_type)
    _refresh_weak_chapters()
    return error_id


def _refresh_weak_chapters():
    """Recompute error_rate for all (subject, chapter) pairs.
    error_rate = (unique cards with errors) / (total cards in chapter), capped at 1.0.
    Uses a single JOIN query to avoid N+1 get_source calls.
    """
    with db.read_conn() as conn:
        # Single query: get chapter stats with subject info via JOIN
        rows = conn.execute(
            """SELECT s.subject, c.chapter, c.id as card_id
               FROM cards c
               JOIN sources s ON s.id = c.source_id"""
        ).fetchall()

        error_card_ids = conn.execute(
            "SELECT DISTINCT card_id FROM error_logs"
        ).fetchall()

    errored = {r["card_id"] for r in error_card_ids}

    chapter_total: dict[tuple, int] = defaultdict(int)
    chapter_error_cards: dict[tuple, set] = defaultdict(set)

    for row in rows:
        key = (row["subject"], row["chapter"])
        chapter_total[key] += 1
        if row["card_id"] in errored:
            chapter_error_cards[key].add(row["card_id"])

    for (subject, chapter), total in chapter_total.items():
        error_count = len(chapter_error_cards[(subject, chapter)])
        rate = min(1.0, error_count / total) if total else 0.0
        db.upsert_weak_chapter(subject, chapter, round(rate, 4))


def get_weak_chapters(subject: str | None = None) -> list[WeakChapter]:
    return db.list_weak_chapters(subject)


def get_error_logs(card_id: int | None = None) -> list[ErrorLog]:
    return db.list_error_logs(card_id)


def get_error_type_stats() -> list[dict]:
    return db.error_stats_by_type()


def get_error_chapter_stats() -> list[dict]:
    return db.error_stats_by_chapter()


def get_errors_for_chapter(chapter: str) -> list[dict]:
    return db.list_errors_by_chapter(chapter)


def get_errors_for_type(error_type: str) -> list[dict]:
    return db.list_errors_by_type(error_type)


ERROR_TYPE_LABELS = {
    "calculation": "计算错误",
    "concept": "概念理解",
    "method": "方法选择",
    "reading": "审题错误",
}


def get_error_type_labels(subject_code: str = "") -> dict:
    """Get error type labels — from TOML if available, else built-in."""
    if not subject_code:
        return ERROR_TYPE_LABELS
    from plugins.loader import get_error_types
    loaded = get_error_types(subject_code)
    return loaded if loaded else ERROR_TYPE_LABELS

from collections import defaultdict
from datetime import datetime

import core.db as db
from core.models import ErrorLog, WeakChapter


def log_error(card_id: int, note: str = "", error_type: str = "") -> int:
    """Record an error and incrementally refresh only the affected chapter."""
    error_id = db.insert_error_log(card_id, note, error_type=error_type)
    _refresh_chapter_for_card(card_id)
    return error_id


def _refresh_chapter_for_card(card_id: int):
    """Recompute error_rate for the single chapter containing this card."""
    card = db.get_card(card_id)
    if not card:
        return
    source = db.get_source(card.source_id)
    if not source:
        return

    subject, chapter = source.subject, card.chapter

    with db.read_conn() as conn:
        total = conn.execute(
            """SELECT COUNT(*) FROM cards c
               JOIN sources s ON s.id = c.source_id
               WHERE s.subject = ? AND c.chapter = ?""",
            (subject, chapter),
        ).fetchone()[0]

        error_count = conn.execute(
            """SELECT COUNT(DISTINCT e.card_id)
               FROM error_logs e
               JOIN cards c ON c.id = e.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE s.subject = ? AND c.chapter = ?""",
            (subject, chapter),
        ).fetchone()[0]

    rate = min(1.0, error_count / total) if total > 0 else 0.0
    db.upsert_weak_chapter(subject, chapter, round(rate, 4))


def refresh_all_weak_chapters():
    """Full recompute of all weak chapters. Call on tracker page load."""
    with db.read_conn() as conn:
        rows = conn.execute(
            """SELECT s.subject, c.chapter, c.id as card_id
               FROM cards c JOIN sources s ON s.id = c.source_id"""
        ).fetchall()
        error_card_ids = conn.execute(
            "SELECT DISTINCT card_id FROM error_logs"
        ).fetchall()

    errored = {r["card_id"] for r in error_card_ids}
    chapter_total: dict[tuple, int] = defaultdict(int)
    chapter_errors: dict[tuple, set] = defaultdict(set)

    for row in rows:
        key = (row["subject"], row["chapter"])
        chapter_total[key] += 1
        if row["card_id"] in errored:
            chapter_errors[key].add(row["card_id"])

    # Single transaction: clear stale entries then upsert current data
    with db.transaction() as conn:
        conn.execute("DELETE FROM weak_chapters WHERE space_id = 'default'")
        now = datetime.now().isoformat()
        for (subject, chapter), total in chapter_total.items():
            error_count = len(chapter_errors[(subject, chapter)])
            rate = min(1.0, error_count / total) if total else 0.0
            conn.execute(
                """INSERT INTO weak_chapters (subject, chapter, error_rate, space_id, last_updated)
                   VALUES (?,?,?,?,?)
                   ON CONFLICT(subject, chapter, space_id) DO UPDATE SET
                       error_rate=excluded.error_rate, last_updated=excluded.last_updated""",
                (subject, chapter, round(rate, 4), "default", now),
            )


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

from collections import defaultdict

import core.db as db
from core.models import ErrorLog, WeakChapter


def log_error(card_id: int, note: str = "", error_type: str = "") -> int:
    """Record an error for a card and refresh weak chapter stats."""
    error_id = db.insert_error_log(card_id, note, error_type=error_type)
    _refresh_weak_chapters()
    return error_id


def _refresh_weak_chapters():
    """Recompute error_rate for all (subject, chapter) pairs."""
    all_cards = db.list_cards()
    all_errors = db.list_error_logs()

    error_counts: dict[int, int] = defaultdict(int)
    for e in all_errors:
        error_counts[e.card_id] += 1

    chapter_total: dict[tuple, int] = defaultdict(int)
    chapter_errors: dict[tuple, int] = defaultdict(int)

    for card in all_cards:
        source = db.get_source(card.source_id)
        if source is None:
            continue
        key = (source.subject, card.chapter)
        chapter_total[key] += 1
        chapter_errors[key] += error_counts.get(card.id, 0)

    for (subject, chapter), total in chapter_total.items():
        errors = chapter_errors[(subject, chapter)]
        rate = errors / total if total else 0.0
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

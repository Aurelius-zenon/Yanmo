"""Load balancing for review scheduling.
Shifts review dates to the lightest day within a ±3 day window
to prevent review clustering on specific days.
"""
from datetime import datetime, timedelta

import core.db as db

BALANCE_WINDOW_DAYS = 3


def balance_load(target: datetime, space_id: str = "default") -> datetime:
    """Shift target date to the day with fewest pending reviews in ±3 day window.
    Preserves the time-of-day from the original target.
    """
    base_date = target.date()
    best_date = base_date
    best_count = _count_reviews_on_date(base_date, space_id)

    for offset in range(1, BALANCE_WINDOW_DAYS + 1):
        for delta in (offset, -offset):
            candidate = base_date + timedelta(days=delta)
            if candidate <= datetime.now().date():
                continue  # don't shift to past or today
            count = _count_reviews_on_date(candidate, space_id)
            if count < best_count:
                best_count = count
                best_date = candidate

    return datetime.combine(best_date, target.time())


def _count_reviews_on_date(d, space_id: str) -> int:
    """Count pending reviews scheduled for a specific date."""
    day_start = datetime(d.year, d.month, d.day, 0, 0, 0).isoformat()
    day_end = datetime(d.year, d.month, d.day, 23, 59, 59).isoformat()
    with db.read_conn() as conn:
        row = conn.execute(
            """SELECT COUNT(*) as cnt FROM reviews
               WHERE reviewed_at IS NULL
                 AND scheduled_at >= ? AND scheduled_at <= ?
                 AND space_id=?""",
            (day_start, day_end, space_id),
        ).fetchone()
        return row["cnt"] if row else 0

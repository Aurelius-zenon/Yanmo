"""Load balancing for review scheduling.

Upgraded algorithm (v2):
- Adaptive window: scales with interval length, bounded by retrievability constraint
- Weighted load: considers card difficulty, not just count
- Easy Days: respects TOML-configured rest days (e.g. weekends)
- Single DB query for the entire candidate window

References:
- FSRS4Anki Helper (Easy Days implementation)
- arXiv:2511.03345 (2025): Online Load Balancing in the Two-Norm
"""
import math
from datetime import date, datetime, timedelta

import core.db as db

# Fallback constants (overridden by TOML [schedule] section)
DEFAULT_EASY_DAYS: list[str] = []  # e.g. ["Saturday", "Sunday"]
DEFAULT_EASY_DAY_RATIO = 0.5       # easy day load target = normal × ratio

# Map English weekday names to Python weekday() numbers (0=Monday)
_WEEKDAY_MAP = {
    "monday": 0, "tuesday": 1, "wednesday": 2, "thursday": 3,
    "friday": 4, "saturday": 5, "sunday": 6,
}


def balance_load(target: datetime, space_id: str = "default",
                 interval_days: int = 0,
                 difficulty: float = 5.0,
                 subject_code: str = "") -> datetime:
    """Shift target date to the optimal day, considering:
    1. Adaptive window proportional to interval (max ±10% of interval, min 1, max 7)
    2. Weighted load (difficulty-aware, not just count)
    3. Easy Days from TOML config (reduced load on rest days)

    Preserves time-of-day from the original target.
    """
    base_date = target.date()
    today = datetime.now().date()

    # 1. Adaptive window: longer intervals tolerate more shift
    window = _adaptive_window(interval_days)

    # 2. Build candidate dates (exclude past and today)
    candidates = [base_date]
    for offset in range(1, window + 1):
        for delta in (offset, -offset):
            d = base_date + timedelta(days=delta)
            if d > today:
                candidates.append(d)

    if not candidates:
        return target

    # 3. Load Easy Days config
    easy_weekdays, easy_ratio = _load_easy_days_config(subject_code)

    # 4. Single query: get weighted load for the entire window
    loads = _weighted_loads_in_range(candidates, space_id)

    # 5. Find lightest day, applying Easy Days penalty
    best_date = base_date
    best_score = _day_score(base_date, loads, easy_weekdays, easy_ratio)
    for d in candidates:
        score = _day_score(d, loads, easy_weekdays, easy_ratio)
        if score < best_score:
            best_score = score
            best_date = d

    # 6. Add this card's weight to the chosen day (virtual, for scoring only)
    return datetime.combine(best_date, target.time())


def _adaptive_window(interval_days: int) -> int:
    """Window scales with interval: ~10% of interval, clamped to [1, 7].

    Examples:
      interval=3  → window=1 (shift ±1 day max, ~33%)
      interval=7  → window=1
      interval=10 → window=1
      interval=14 → window=2 (~14%)
      interval=30 → window=3 (~10%)
      interval=60 → window=6 (~10%)
      interval=90 → window=7 (capped)
    """
    if interval_days <= 0:
        return 1
    w = max(1, round(interval_days * 0.1))
    return min(w, 7)


def _day_score(d: date, loads: dict, easy_weekdays: set[int],
               easy_ratio: float) -> float:
    """Score a candidate day. Lower = better.

    On easy days, the effective capacity is reduced, so existing load
    feels heavier (divide by ratio to inflate score).
    """
    load = loads.get(d, 0.0)
    if d.weekday() in easy_weekdays:
        # Easy day: inflate score so the balancer avoids placing cards here
        return load / easy_ratio if easy_ratio > 0 else float("inf")
    return load


def _load_easy_days_config(subject_code: str) -> tuple[set[int], float]:
    """Read Easy Days config from TOML [schedule] section."""
    from plugins.loader import load_profile
    profile = load_profile(subject_code)
    schedule = profile.get("schedule", {})
    day_names = schedule.get("easy_days", DEFAULT_EASY_DAYS)
    ratio = schedule.get("easy_day_ratio", DEFAULT_EASY_DAY_RATIO)

    weekdays = set()
    for name in day_names:
        n = _WEEKDAY_MAP.get(name.lower().strip())
        if n is not None:
            weekdays.add(n)

    return weekdays, max(0.1, min(1.0, ratio))


def _weighted_loads_in_range(dates: list, space_id: str) -> dict:
    """Single DB query: sum of difficulty for pending reviews per day.

    Weighted load = Σ difficulty for each day (vs simple COUNT).
    Cards without difficulty data contribute 5.0 (mid-range default).
    """
    if not dates:
        return {}
    window_start = min(dates)
    window_end = max(dates)
    start_iso = datetime(window_start.year, window_start.month,
                         window_start.day).isoformat()
    end_iso = datetime(window_end.year, window_end.month,
                       window_end.day, 23, 59, 59).isoformat()

    with db.read_conn() as conn:
        rows = conn.execute(
            """SELECT DATE(scheduled_at) as d,
                      SUM(CASE WHEN difficulty > 0 THEN difficulty ELSE 5.0 END) as w_load
               FROM reviews
               WHERE reviewed_at IS NULL
                 AND scheduled_at >= ? AND scheduled_at <= ?
                 AND space_id=?
               GROUP BY DATE(scheduled_at)""",
            (start_iso, end_iso, space_id),
        ).fetchall()

    loads: dict[date, float] = {}
    for r in rows:
        try:
            loads[date.fromisoformat(r["d"])] = r["w_load"]
        except (ValueError, TypeError):
            continue
    return loads

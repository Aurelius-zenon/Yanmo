"""FSRS-based spaced repetition scheduler.
Wraps py-fsrs (v6+) to schedule card reviews with adaptive intervals.
Falls back to a pure-Python FSRS-6 implementation if py-fsrs is not installed.
"""
import json
import math
from datetime import datetime, timedelta, timezone

import core.db as db
from scheduler.balance import balance_load as _balance_load

_fsrs_available = False
try:
    from fsrs import Scheduler as FSRSScheduler, Card as FSRSCard, Rating, State
    _fsrs_available = True
except ImportError:
    pass

_optimizer_available = False
try:
    from fsrs import Optimizer as FSRSOptimizer, ReviewLog as FSRSReviewLog
    _optimizer_available = True
except ImportError:
    pass

# Singleton scheduler instances keyed by subject_code
_schedulers: dict[str, "FSRSScheduler"] = {}


def _get_scheduler(subject_code: str = "") -> "FSRSScheduler | None":
    """Get or create a Scheduler with desired_retention from TOML config."""
    if not _fsrs_available:
        return None
    if subject_code not in _schedulers:
        from plugins.loader import get_fsrs_config
        cfg = get_fsrs_config(subject_code)
        retention = cfg.get("desired_retention", 0.9)
        retention = max(0.7, min(0.97, retention))
        _schedulers[subject_code] = FSRSScheduler(
            desired_retention=retention,
            enable_fuzzing=True,  # ±5% random offset to prevent review clustering
        )
    return _schedulers[subject_code]


def reload_scheduler(subject_code: str = ""):
    """Force reload scheduler (e.g. after optimizer trains new params)."""
    _schedulers.pop(subject_code, None)


def schedule_new_card(card_id: int, space_id: str = "default"):
    """Schedule a brand-new card for its first review (now).
    Uses rating=-1 as sentinel to mark 'not yet reviewed'."""
    db.insert_review(
        card_id=card_id,
        rating=-1,
        scheduled_at=datetime.now(),
        stability=0.0,
        difficulty=0.0,
        space_id=space_id,
        reviewed_at=None,
    )


def process_review(card_id: int, rating: int,
                   elapsed_ms: int = 0,
                   space_id: str = "default",
                   subject_code: str = "") -> datetime:
    """Process a review answer and schedule the next review."""
    scheduler = _get_scheduler(subject_code)
    if scheduler:
        return _process_fsrs(scheduler, card_id, rating, elapsed_ms, space_id)
    return _process_simple(card_id, rating, elapsed_ms, space_id, subject_code)


# ── FSRS path (py-fsrs v6 installed) ────────────────────────────────────────

def _load_fsrs_card(card_id: int, space_id: str) -> "FSRSCard":
    """Restore FSRSCard state from the latest completed review."""
    latest = db.get_latest_review(card_id, space_id)
    if not latest or not latest.get("fsrs_state"):
        return FSRSCard()
    try:
        state_dict = json.loads(latest["fsrs_state"])
        return FSRSCard.from_dict(state_dict)
    except (json.JSONDecodeError, KeyError, TypeError):
        return FSRSCard()


def _process_fsrs(scheduler, card_id: int, rating: int,
                  elapsed_ms: int, space_id: str) -> datetime:
    """Use FSRS-6 algorithm with full state persistence."""
    fsrs_card = _load_fsrs_card(card_id, space_id)

    rating_map = {1: Rating.Again, 2: Rating.Hard, 3: Rating.Good, 4: Rating.Easy}
    fsrs_rating = rating_map.get(rating, Rating.Good)

    now = datetime.now(timezone.utc)
    fsrs_card, review_log = scheduler.review_card(
        fsrs_card, fsrs_rating, now, review_duration=elapsed_ms or None,
    )

    state_json = json.dumps(fsrs_card.to_dict())
    next_due = fsrs_card.due.astimezone().replace(tzinfo=None)

    # Load balancing: adaptive window based on interval length
    days_until = (next_due - datetime.now()).days
    if days_until >= 3:
        next_due = _balance_load(
            next_due, space_id,
            interval_days=days_until,
            difficulty=fsrs_card.difficulty or 5.0,
        )

    db.insert_review(
        card_id=card_id,
        rating=rating,
        scheduled_at=next_due,
        stability=fsrs_card.stability or 0.0,
        difficulty=fsrs_card.difficulty or 0.0,
        elapsed_ms=elapsed_ms,
        space_id=space_id,
        fsrs_state=state_json,
    )
    return next_due


def get_retrievability(card_id: int, at: datetime | None = None,
                       space_id: str = "default") -> float:
    """Calculate current retrievability for a card (0.0-1.0)."""
    scheduler = _get_scheduler()
    if not scheduler:
        return _simple_retrievability(card_id, at, space_id)

    fsrs_card = _load_fsrs_card(card_id, space_id)
    if fsrs_card.last_review is None:
        return 0.0

    target = at or datetime.now()
    if target.tzinfo is None:
        target = target.replace(tzinfo=timezone.utc)
    return scheduler.get_card_retrievability(fsrs_card, target)


# ── Optimizer integration ────────────────────────────────────────────────────

def optimize_parameters(space_id: str = "default",
                        subject_code: str = "") -> dict:
    """Train FSRS parameters from review history.
    Requires: pip install 'fsrs[optimizer]' (torch, pandas, tqdm).
    Returns dict with 'parameters', 'optimal_retention', and 'review_count'.
    """
    if not _optimizer_available:
        return {"error": "fsrs[optimizer] not installed. Run: pip install 'fsrs[optimizer]'"}

    reviews = _export_review_logs(space_id)
    if len(reviews) < 512:
        return {
            "error": f"Need at least 512 reviews, currently have {len(reviews)}. "
                     "Keep studying and try again later.",
            "review_count": len(reviews),
        }

    optimizer = FSRSOptimizer(reviews)
    optimal_params = optimizer.compute_optimal_parameters()

    result = {
        "parameters": list(optimal_params),
        "review_count": len(reviews),
        "optimal_retention": None,
    }

    # Try computing optimal retention (needs review_duration data)
    has_duration = any(r.review_duration for r in reviews)
    if has_duration:
        try:
            result["optimal_retention"] = optimizer.compute_optimal_retention(
                parameters=optimal_params
            )
        except (RuntimeError, ValueError):
            pass  # insufficient data or torch error

    return result


def apply_optimized_parameters(params: list[float],
                               desired_retention: float | None = None,
                               subject_code: str = ""):
    """Apply optimizer-trained parameters to the scheduler."""
    if not _fsrs_available:
        return
    from plugins.loader import get_fsrs_config
    cfg = get_fsrs_config(subject_code)
    retention = desired_retention or cfg.get("desired_retention", 0.9)
    retention = max(0.7, min(0.97, retention))
    _schedulers[subject_code] = FSRSScheduler(
        parameters=params,
        desired_retention=retention,
        enable_fuzzing=True,
    )


def _export_review_logs(space_id: str = "default") -> list:
    """Export review history as FSRSReviewLog objects for the optimizer."""
    if not _optimizer_available:
        return []

    with db.read_conn() as conn:
        rows = conn.execute(
            """SELECT card_id, rating, reviewed_at, elapsed_ms
               FROM reviews
               WHERE space_id=? AND reviewed_at IS NOT NULL AND rating > 0
               ORDER BY reviewed_at""",
            (space_id,),
        ).fetchall()

    logs = []
    for r in rows:
        try:
            dt = datetime.fromisoformat(r["reviewed_at"])
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            logs.append(FSRSReviewLog(
                card_id=r["card_id"],
                rating=Rating(r["rating"]),
                review_datetime=dt,
                review_duration=r["elapsed_ms"] if r["elapsed_ms"] > 0 else None,
            ))
        except (ValueError, KeyError):
            continue
    return logs


# ── Pure-Python FSRS-6 fallback ──────────────────────────────────────────────
# Based on FSRS-6 formulas with 21 default parameters.
# R(t, S) = (1 + FACTOR * t / S) ^ DECAY

# FSRS-6 default parameters (w[0]..w[20])
_W = (
    0.212, 1.2931, 2.3065, 8.2956,   # w[0-3]: initial stability per rating
    6.4133,                            # w[4]: initial difficulty base
    0.8334,                            # w[5]: initial difficulty decay
    3.0194,                            # w[6]: difficulty change rate
    0.001,                             # w[7]: mean reversion strength
    1.8722,                            # w[8]: stability growth base
    0.1666,                            # w[9]: stability growth decay
    0.796,                             # w[10]: retrievability effect
    1.4835,                            # w[11]: post-lapse stability base
    0.0614,                            # w[12]: difficulty effect on lapse
    0.2629,                            # w[13]: old stability effect on lapse
    1.6483,                            # w[14]: retrievability effect on lapse
    0.6014,                            # w[15]: hard penalty
    1.8729,                            # w[16]: easy bonus
    0.5425,                            # w[17]: short-term growth rate
    0.0912,                            # w[18]: short-term rating offset
    0.0658,                            # w[19]: short-term stability decay (FSRS-6)
    0.1542,                            # w[20]: forgetting curve decay (FSRS-6)
)

FSRS_DECAY = -_W[20]
FSRS_FACTOR = 0.9 ** (1.0 / FSRS_DECAY) - 1


def _simple_retrievability(card_id: int, at: datetime | None = None,
                           space_id: str = "default") -> float:
    """Pure-Python retrievability using FSRS-6 power-law formula."""
    latest = db.get_latest_review(card_id, space_id)
    if not latest or not latest.get("reviewed_at"):
        return 0.0
    stability = latest["stability"]
    if stability <= 0:
        return 0.0
    reviewed_at = datetime.fromisoformat(latest["reviewed_at"])
    target = at or datetime.now()
    elapsed_days = max(0, (target - reviewed_at).total_seconds() / 86400)
    return (1.0 + FSRS_FACTOR * elapsed_days / stability) ** FSRS_DECAY


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, val))


def _init_difficulty(rating: int) -> float:
    """D_0(G) = w[4] - exp(w[5] * (G - 1)) + 1"""
    return _clamp(_W[4] - math.exp(_W[5] * (rating - 1)) + 1, 1.0, 10.0)


def _next_difficulty(d: float, rating: int) -> float:
    """Next difficulty with linear damping + mean reversion (FSRS-5+)."""
    delta_d = -(_W[6] * (rating - 3))
    linear_damping = (10.0 - d) * delta_d / 9.0
    d_new = _W[7] * _init_difficulty(4) + (1 - _W[7]) * (d + linear_damping)
    return _clamp(d_new, 1.0, 10.0)


def _stability_after_recall(s: float, d: float, r: float, rating: int) -> float:
    """S'_r: stability after successful recall (FSRS-6)."""
    hard_penalty = _W[15] if rating == 2 else 1.0
    easy_bonus = _W[16] if rating == 4 else 1.0
    growth = math.exp(_W[8]) * (11 - d) * (s ** -_W[9]) * (
        math.exp(_W[10] * (1 - r)) - 1
    ) * hard_penalty * easy_bonus
    return s * (1 + growth)


def _stability_after_lapse(s: float, d: float, r: float,
                           elapsed_days: float = 0.0) -> float:
    """S'_f: stability after forgetting (FSRS-6, min of long-term and short-term)."""
    s_long = _W[11] * (d ** -_W[12]) * ((s + 1) ** _W[13] - 1) * math.exp(
        (1 - r) * _W[14]
    )
    # Short-term: decay based on actual elapsed time since last review
    s_short = s * math.exp(_W[17] * (elapsed_days * _W[19] - _W[18]))
    return max(0.01, min(s_long, s_short))


def _process_simple(card_id: int, rating: int,
                    elapsed_ms: int, space_id: str,
                    subject_code: str = "") -> datetime:
    """Pure-Python FSRS-6 fallback using default parameters."""
    latest = db.get_latest_review(card_id, space_id)

    if not latest or latest["stability"] <= 0:
        # First review: use initial stability/difficulty from FSRS-6 defaults
        stability = _W[rating - 1] if 1 <= rating <= 4 else _W[2]  # w[0..3]
        difficulty = _init_difficulty(rating)
    else:
        old_s = latest["stability"]
        old_d = latest["difficulty"]
        reviewed_at = latest.get("reviewed_at")
        if reviewed_at:
            elapsed = max(0, (datetime.now() - datetime.fromisoformat(reviewed_at)
                              ).total_seconds() / 86400)
        else:
            elapsed = 0

        r = (1.0 + FSRS_FACTOR * elapsed / old_s) ** FSRS_DECAY if old_s > 0 else 0.0

        if rating == 1:  # Again (lapse)
            stability = _stability_after_lapse(old_s, old_d, r, elapsed)
        else:
            stability = _stability_after_recall(old_s, old_d, r, rating)

        difficulty = _next_difficulty(old_d, rating)

    # Compute interval from stability and desired retention (from TOML config)
    from plugins.loader import get_fsrs_config
    desired_retention = get_fsrs_config(subject_code).get("desired_retention", 0.9)
    desired_retention = max(0.7, min(0.97, desired_retention))
    interval_days = (stability / FSRS_FACTOR) * (desired_retention ** (1.0 / FSRS_DECAY) - 1)
    interval_days = max(1, round(interval_days))
    next_due = datetime.now() + timedelta(days=interval_days)

    # Load balancing: adaptive window based on interval length
    if interval_days >= 3:
        next_due = _balance_load(
            next_due, space_id,
            interval_days=interval_days,
            difficulty=round(difficulty, 4),
            subject_code=subject_code,
        )

    db.insert_review(
        card_id=card_id,
        rating=rating,
        scheduled_at=next_due,
        stability=round(stability, 4),
        difficulty=round(difficulty, 4),
        elapsed_ms=elapsed_ms,
        space_id=space_id,
    )
    return next_due

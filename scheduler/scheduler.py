"""FSRS-based spaced repetition scheduler.
Wraps py-fsrs to schedule card reviews with adaptive intervals.
Falls back to a pure-Python FSRS implementation if py-fsrs is not installed.
"""
import json
from datetime import datetime, timedelta, timezone

import core.db as db

_fsrs_available = False
try:
    from fsrs import Scheduler as FSRSScheduler, Card as FSRSCard, Rating, State
    _fsrs_available = True
except ImportError:
    pass

# Singleton scheduler instance
_scheduler = None


def _get_scheduler():
    global _scheduler
    if _scheduler is None and _fsrs_available:
        _scheduler = FSRSScheduler()
    return _scheduler


def schedule_new_card(card_id: int, space_id: str = "default"):
    """Schedule a brand-new card for its first review (now)."""
    db.insert_review(
        card_id=card_id,
        rating=0,
        scheduled_at=datetime.now(),
        stability=0.0,
        difficulty=0.0,
        space_id=space_id,
        reviewed_at=None,
    )


def process_review(card_id: int, rating: int,
                   elapsed_ms: int = 0,
                   space_id: str = "default") -> datetime:
    """Process a review answer and schedule the next review."""
    scheduler = _get_scheduler()
    if scheduler and _fsrs_available:
        return _process_fsrs(scheduler, card_id, rating, elapsed_ms, space_id)
    return _process_simple(card_id, rating, elapsed_ms, space_id)


# ── FSRS path (py-fsrs installed) ────────────────────────────────────────────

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
    """Use FSRS algorithm with full state persistence."""
    fsrs_card = _load_fsrs_card(card_id, space_id)

    rating_map = {1: Rating.Again, 2: Rating.Hard, 3: Rating.Good, 4: Rating.Easy}
    fsrs_rating = rating_map.get(rating, Rating.Good)

    now = datetime.now(timezone.utc)
    fsrs_card, review_log = scheduler.review_card(fsrs_card, fsrs_rating, now)

    state_json = json.dumps(fsrs_card.to_dict())
    # Convert UTC due time to local naive datetime for consistency
    next_due = fsrs_card.due.astimezone().replace(tzinfo=None)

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
    if not scheduler or not _fsrs_available:
        return _simple_retrievability(card_id, at, space_id)

    fsrs_card = _load_fsrs_card(card_id, space_id)
    if fsrs_card.last_review is None:
        return 0.0

    target = at or datetime.now()
    if target.tzinfo is None:
        target = target.replace(tzinfo=timezone.utc)
    return scheduler.get_card_retrievability(fsrs_card, target)


# ── Pure-Python FSRS fallback ────────────────────────────────────────────────
# Based on FSRS v4.5 formulas: R(t, S) = (1 + FACTOR * t / S) ^ DECAY

FSRS_DECAY = -0.5
FSRS_FACTOR = 19.0 / 81.0  # R = 0.9 when t = S

# Default initial stability per rating (from FSRS default params w[0]-w[3])
_INIT_STABILITY = {1: 0.40, 2: 0.60, 3: 2.40, 4: 5.80}
_INIT_DIFFICULTY = {1: 7.0, 2: 5.5, 3: 3.5, 4: 1.5}
_D_MEAN_REVERSION = 0.1


def _simple_retrievability(card_id: int, at: datetime | None = None,
                           space_id: str = "default") -> float:
    """Pure-Python retrievability using FSRS power-law formula."""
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


def _process_simple(card_id: int, rating: int,
                    elapsed_ms: int, space_id: str) -> datetime:
    """Pure-Python FSRS fallback using default parameters."""
    latest = db.get_latest_review(card_id, space_id)

    if not latest or latest["stability"] <= 0:
        stability = _INIT_STABILITY.get(rating, 2.4)
        difficulty = _INIT_DIFFICULTY.get(rating, 3.5)
    else:
        old_s = latest["stability"]
        old_d = latest["difficulty"]
        reviewed_at = latest.get("reviewed_at")
        if reviewed_at:
            elapsed = max(0, (datetime.now() - datetime.fromisoformat(reviewed_at)).total_seconds() / 86400)
        else:
            elapsed = 0

        if rating == 1:  # Again (lapse)
            stability = max(0.5, old_s * 0.3)
            difficulty = min(10.0, old_d + 1.0)
        else:
            # Simplified FSRS S'_r growth factor
            growth = 1.0 + (11.0 - old_d) * (old_s ** -0.2) * (2.0 ** (rating - 3))
            stability = old_s * max(1.1, growth)
            d_delta = {2: 0.5, 3: 0.0, 4: -0.5}.get(rating, 0.0)
            difficulty = old_d * (1 - _D_MEAN_REVERSION) + 5.0 * _D_MEAN_REVERSION + d_delta

        difficulty = max(1.0, min(10.0, difficulty))

    next_due = datetime.now() + timedelta(days=max(1, round(stability)))

    db.insert_review(
        card_id=card_id,
        rating=rating,
        scheduled_at=next_due,
        stability=stability,
        difficulty=difficulty,
        elapsed_ms=elapsed_ms,
        space_id=space_id,
    )
    return next_due

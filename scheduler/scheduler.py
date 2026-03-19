"""FSRS-based spaced repetition scheduler.
Wraps py-fsrs to schedule card reviews with adaptive intervals.
Falls back to a simple SM-2-like schedule if fsrs is not installed.
"""
from datetime import datetime, timedelta
from typing import Optional

import core.db as db

_fsrs_available = False
try:
    from fsrs import FSRS, Card as FSRSCard, Rating, State
    _fsrs_available = True
except ImportError:
    pass

# Singleton FSRS instance
_scheduler: Optional["FSRS"] = None


def _get_scheduler() -> "FSRS":
    global _scheduler
    if _scheduler is None and _fsrs_available:
        _scheduler = FSRS()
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
        reviewed_at=None,  # not yet reviewed
    )


def process_review(card_id: int, rating: int,
                   elapsed_ms: int = 0,
                   space_id: str = "default") -> datetime:
    """Process a review answer and schedule the next review.
    rating: 1=Again, 2=Hard, 3=Good, 4=Easy
    Returns the next scheduled review datetime.
    """
    scheduler = _get_scheduler()

    if scheduler and _fsrs_available:
        return _process_fsrs(scheduler, card_id, rating, elapsed_ms, space_id)
    else:
        return _process_simple(card_id, rating, elapsed_ms, space_id)


def _process_fsrs(scheduler, card_id: int, rating: int,
                  elapsed_ms: int, space_id: str) -> datetime:
    """Use FSRS algorithm for scheduling."""
    fsrs_card = FSRSCard()

    # Map our 1-4 rating to FSRS Rating enum
    rating_map = {1: Rating.Again, 2: Rating.Hard, 3: Rating.Good, 4: Rating.Easy}
    fsrs_rating = rating_map.get(rating, Rating.Good)

    now = datetime.now()
    fsrs_card, review_log = scheduler.review_card(fsrs_card, fsrs_rating, now)

    next_due = fsrs_card.due
    stability = fsrs_card.stability
    difficulty = fsrs_card.difficulty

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


def _process_simple(card_id: int, rating: int,
                    elapsed_ms: int, space_id: str) -> datetime:
    """Simple fallback: fixed intervals based on rating."""
    intervals = {1: 1, 2: 3, 3: 7, 4: 14}  # days
    days = intervals.get(rating, 7)
    next_due = datetime.now() + timedelta(days=days)

    db.insert_review(
        card_id=card_id,
        rating=rating,
        scheduled_at=next_due,
        stability=0.0,
        difficulty=0.0,
        elapsed_ms=elapsed_ms,
        space_id=space_id,
    )
    return next_due

from dataclasses import dataclass, field
from datetime import datetime

DEFAULT_SPACE = "default"


@dataclass
class Space:
    id: str
    name: str
    subject: str  # maps to plugins/configs/*.toml


@dataclass
class Source:
    id: int
    path: str
    title: str
    subject: str
    page_count: int
    space_id: str = DEFAULT_SPACE
    imported_at: datetime = field(default_factory=datetime.now)


@dataclass
class Card:
    id: int
    source_id: int
    chapter: str
    card_type: str  # theorem / proof / computation / concept
    front: str
    back: str
    page_number: int = 0
    context_snippet: str = ""
    space_id: str = DEFAULT_SPACE
    created_at: datetime = field(default_factory=datetime.now)


@dataclass
class Review:
    id: int
    card_id: int
    rating: int          # 1-4 (Again/Hard/Good/Easy)
    scheduled_at: datetime
    reviewed_at: datetime | None
    stability: float
    difficulty: float
    elapsed_ms: int = 0  # answer time in ms
    space_id: str = DEFAULT_SPACE
    fsrs_state: str = ""  # JSON-serialized FSRSCard state


@dataclass
class ErrorLog:
    id: int
    card_id: int
    note: str
    error_type: str = ""  # calculation / concept / method / reading
    space_id: str = DEFAULT_SPACE
    reviewed_at: datetime = field(default_factory=datetime.now)


@dataclass
class Annotation:
    id: int
    source_id: int
    page_number: int
    ann_type: str  # highlight | note | occlusion
    color: str = "#FBBF24"
    x0: float = 0.0
    y0: float = 0.0
    x1: float = 0.0
    y1: float = 0.0
    content: str = ""
    card_id: int | None = None
    space_id: str = DEFAULT_SPACE
    created_at: datetime = field(default_factory=datetime.now)


@dataclass
class WeakChapter:
    subject: str
    chapter: str
    error_rate: float    # 0.0 - 1.0
    space_id: str = DEFAULT_SPACE
    last_updated: datetime = field(default_factory=datetime.now)


@dataclass
class FocusSession:
    id: int
    started_at: str
    ended_at: str | None = None
    duration_ms: int = 0
    space_id: str = DEFAULT_SPACE
    note: str = ""

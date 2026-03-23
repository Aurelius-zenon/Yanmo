import sqlite3
from contextlib import contextmanager
from datetime import datetime
from pathlib import Path
from typing import Generator

from core.models import (
    Annotation, Card, ErrorLog, FocusSession, Review, Source, Space, WeakChapter, DEFAULT_SPACE,
)

DB_PATH = Path("data/study.db")
DATA_DIR = Path("data")


def resolve_source_path(relative_path: str) -> str:
    """将 sources.path 的相对路径解析为实际文件系统路径。"""
    if relative_path == "__manual__":
        return "__manual__"
    return str(DATA_DIR / relative_path)


def get_connection() -> sqlite3.Connection:
    DB_PATH.parent.mkdir(exist_ok=True)
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    conn.execute("PRAGMA synchronous=NORMAL")   # safe with WAL, 2-3x faster writes
    conn.execute("PRAGMA cache_size=-8000")      # 8MB page cache (default 2MB)
    conn.execute("PRAGMA busy_timeout=5000")     # wait 5s on lock instead of failing
    return conn


@contextmanager
def transaction() -> Generator[sqlite3.Connection, None, None]:
    conn = get_connection()
    try:
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


@contextmanager
def read_conn() -> Generator[sqlite3.Connection, None, None]:
    """Read-only connection with guaranteed cleanup."""
    conn = get_connection()
    try:
        yield conn
    finally:
        conn.close()


def migrate():
    """Create all tables and FTS index. Safe to run multiple times."""
    with transaction() as conn:
        conn.executescript("""
            CREATE TABLE IF NOT EXISTS spaces (
                id      TEXT PRIMARY KEY,
                name    TEXT NOT NULL,
                subject TEXT NOT NULL
            );

            INSERT OR IGNORE INTO spaces (id, name, subject)
            VALUES ('default', '默认', '通用');

            CREATE TABLE IF NOT EXISTS sources (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                path        TEXT NOT NULL UNIQUE,
                title       TEXT NOT NULL,
                subject     TEXT NOT NULL,
                page_count  INTEGER NOT NULL,
                space_id    TEXT NOT NULL DEFAULT 'default',
                imported_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS cards (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id        INTEGER NOT NULL REFERENCES sources(id),
                chapter          TEXT NOT NULL,
                card_type        TEXT NOT NULL,
                front            TEXT NOT NULL,
                back             TEXT NOT NULL,
                page_number      INTEGER NOT NULL DEFAULT 0,
                context_snippet  TEXT NOT NULL DEFAULT '',
                space_id         TEXT NOT NULL DEFAULT 'default',
                created_at       TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS reviews (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                card_id      INTEGER NOT NULL REFERENCES cards(id),
                rating       INTEGER NOT NULL,
                scheduled_at TEXT NOT NULL,
                reviewed_at  TEXT,
                stability    REAL NOT NULL DEFAULT 0.0,
                difficulty   REAL NOT NULL DEFAULT 0.0,
                elapsed_ms   INTEGER NOT NULL DEFAULT 0,
                space_id     TEXT NOT NULL DEFAULT 'default'
            );

            CREATE TABLE IF NOT EXISTS error_logs (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                card_id     INTEGER NOT NULL REFERENCES cards(id),
                note        TEXT NOT NULL,
                error_type  TEXT NOT NULL DEFAULT '',
                space_id    TEXT NOT NULL DEFAULT 'default',
                reviewed_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS weak_chapters (
                subject      TEXT NOT NULL,
                chapter      TEXT NOT NULL,
                error_rate   REAL NOT NULL DEFAULT 0.0,
                space_id     TEXT NOT NULL DEFAULT 'default',
                last_updated TEXT NOT NULL,
                PRIMARY KEY (subject, chapter, space_id)
            );

            -- FTS5 index: content is managed manually (not synced via triggers)
            -- because we need to tokenize Chinese text at the application layer.
            CREATE VIRTUAL TABLE IF NOT EXISTS cards_fts USING fts5(
                front, back, chapter
            );

            CREATE TABLE IF NOT EXISTS annotations (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id   INTEGER NOT NULL REFERENCES sources(id),
                page_number INTEGER NOT NULL,
                ann_type    TEXT NOT NULL,
                color       TEXT NOT NULL DEFAULT '#FBBF24',
                x0          REAL NOT NULL,
                y0          REAL NOT NULL,
                x1          REAL NOT NULL,
                y1          REAL NOT NULL,
                content     TEXT NOT NULL DEFAULT '',
                card_id     INTEGER REFERENCES cards(id),
                space_id    TEXT NOT NULL DEFAULT 'default',
                created_at  TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_ann_source_page
                ON annotations(source_id, page_number);

            -- reviews: get_latest_review() hot path (called every rating)
            CREATE INDEX IF NOT EXISTS idx_reviews_card_latest
                ON reviews(card_id, space_id, reviewed_at DESC);

            -- reviews: get_due_reviews() / balance_load() pending reviews
            CREATE INDEX IF NOT EXISTS idx_reviews_pending
                ON reviews(space_id, scheduled_at)
                WHERE reviewed_at IS NULL;

            -- cards: list_cards(source_id=X), JOIN in weak chapter refresh
            CREATE INDEX IF NOT EXISTS idx_cards_source
                ON cards(source_id, space_id);

            -- cards: list_errors_by_chapter JOIN, error_stats_by_chapter
            CREATE INDEX IF NOT EXISTS idx_cards_chapter
                ON cards(chapter, space_id);

            -- error_logs: DISTINCT card_id in weak chapter refresh
            CREATE INDEX IF NOT EXISTS idx_error_logs_card
                ON error_logs(card_id);

            -- error_logs: error_stats_by_type, list_errors_by_type
            CREATE INDEX IF NOT EXISTS idx_error_logs_space_type
                ON error_logs(space_id, error_type);

            CREATE TABLE IF NOT EXISTS focus_sessions (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at  TEXT NOT NULL,
                ended_at    TEXT,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                space_id    TEXT NOT NULL DEFAULT 'default',
                note        TEXT NOT NULL DEFAULT ''
            );
            CREATE INDEX IF NOT EXISTS idx_focus_sessions_date
                ON focus_sessions(started_at, space_id);

            CREATE TABLE IF NOT EXISTS settings (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
        """)
        # Migration: add fsrs_state column to reviews (safe to run multiple times)
        try:
            conn.execute("ALTER TABLE reviews ADD COLUMN fsrs_state TEXT NOT NULL DEFAULT ''")
        except sqlite3.OperationalError:
            pass  # column already exists


def rebuild_fts_index():
    """Drop and rebuild the FTS index from cards table with tokenization."""
    from search.tokenizer import tokenize
    with transaction() as conn:
        conn.execute("DROP TABLE IF EXISTS cards_fts")
        conn.execute("""CREATE VIRTUAL TABLE cards_fts USING fts5(
            front, back, chapter
        )""")
        rows = conn.execute("SELECT id, front, back, chapter FROM cards").fetchall()
        for r in rows:
            conn.execute(
                "INSERT INTO cards_fts(rowid, front, back, chapter) VALUES (?,?,?,?)",
                (r["id"], tokenize(r["front"]), tokenize(r["back"]), tokenize(r["chapter"])),
            )


# ── Sources ──────────────────────────────────────────────────────────────────

def insert_source(path: str, title: str, subject: str, page_count: int,
                  space_id: str = DEFAULT_SPACE) -> int:
    with transaction() as conn:
        cur = conn.execute(
            """INSERT INTO sources (path, title, subject, page_count, space_id, imported_at)
               VALUES (?,?,?,?,?,?)""",
            (path, title, subject, page_count, space_id, datetime.now().isoformat()),
        )
        return cur.lastrowid


def get_source(source_id: int) -> Source | None:
    with read_conn() as conn:
        row = conn.execute("SELECT * FROM sources WHERE id=?", (source_id,)).fetchone()
        return Source(**dict(row)) if row else None


def get_source_by_path(path: str) -> Source | None:
    """Lookup source by path (uses UNIQUE index on sources.path)."""
    with read_conn() as conn:
        row = conn.execute("SELECT * FROM sources WHERE path=?", (path,)).fetchone()
        return Source(**dict(row)) if row else None


def list_sources(space_id: str = DEFAULT_SPACE) -> list[Source]:
    with read_conn() as conn:
        rows = conn.execute(
            "SELECT * FROM sources WHERE space_id=? ORDER BY imported_at DESC",
            (space_id,),
        ).fetchall()
        return [Source(**dict(r)) for r in rows]


# ── Cards ─────────────────────────────────────────────────────────────────────

def insert_card(source_id: int, chapter: str, card_type: str,
                front: str, back: str, page_number: int = 0,
                context_snippet: str = "",
                space_id: str = DEFAULT_SPACE) -> int:
    from search.tokenizer import tokenize
    with transaction() as conn:
        cur = conn.execute(
            """INSERT INTO cards
               (source_id, chapter, card_type, front, back,
                page_number, context_snippet, space_id, created_at)
               VALUES (?,?,?,?,?,?,?,?,?)""",
            (source_id, chapter, card_type, front, back,
             page_number, context_snippet, space_id,
             datetime.now().isoformat()),
        )
        card_id = cur.lastrowid
        conn.execute(
            "INSERT INTO cards_fts(rowid, front, back, chapter) VALUES (?,?,?,?)",
            (card_id, tokenize(front), tokenize(back), tokenize(chapter)),
        )
        return card_id


def get_card(card_id: int) -> Card | None:
    with read_conn() as conn:
        row = conn.execute("SELECT * FROM cards WHERE id=?", (card_id,)).fetchone()
        return Card(**dict(row)) if row else None


def list_cards(source_id: int | None = None,
               space_id: str = DEFAULT_SPACE) -> list[Card]:
    with read_conn() as conn:
        if source_id:
            rows = conn.execute(
                "SELECT * FROM cards WHERE source_id=? AND space_id=? ORDER BY chapter",
                (source_id, space_id),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM cards WHERE space_id=? ORDER BY chapter",
                (space_id,),
            ).fetchall()
        return [Card(**dict(r)) for r in rows]


# ── Search ────────────────────────────────────────────────────────────────────

def search_cards(query: str, limit: int = 20) -> list[dict]:
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT c.id, c.source_id, c.chapter, c.card_type,
                      c.page_number, c.space_id,
                      snippet(cards_fts, 0, '<mark>', '</mark>', '…', 20) AS front_snippet,
                      snippet(cards_fts, 1, '<mark>', '</mark>', '…', 20) AS back_snippet
               FROM cards_fts
               JOIN cards c ON c.id = cards_fts.rowid
               WHERE cards_fts MATCH ?
               ORDER BY rank
               LIMIT ?""",
            (query, limit),
        ).fetchall()
        return [dict(r) for r in rows]


# ── Error Logs ────────────────────────────────────────────────────────────────

def insert_error_log(card_id: int, note: str, error_type: str = "",
                     space_id: str = DEFAULT_SPACE) -> int:
    with transaction() as conn:
        cur = conn.execute(
            """INSERT INTO error_logs (card_id, note, error_type, space_id, reviewed_at)
               VALUES (?,?,?,?,?)""",
            (card_id, note, error_type, space_id, datetime.now().isoformat()),
        )
        return cur.lastrowid


def list_error_logs(card_id: int | None = None,
                    space_id: str = DEFAULT_SPACE) -> list[ErrorLog]:
    with read_conn() as conn:
        if card_id:
            rows = conn.execute(
                "SELECT * FROM error_logs WHERE card_id=? AND space_id=? ORDER BY reviewed_at DESC",
                (card_id, space_id),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM error_logs WHERE space_id=? ORDER BY reviewed_at DESC",
                (space_id,),
            ).fetchall()
        return [ErrorLog(**dict(r)) for r in rows]


# ── Weak Chapters ─────────────────────────────────────────────────────────────

def upsert_weak_chapter(subject: str, chapter: str, error_rate: float,
                        space_id: str = DEFAULT_SPACE):
    with transaction() as conn:
        conn.execute(
            """INSERT INTO weak_chapters (subject, chapter, error_rate, space_id, last_updated)
               VALUES (?,?,?,?,?)
               ON CONFLICT(subject, chapter, space_id) DO UPDATE SET
                   error_rate=excluded.error_rate,
                   last_updated=excluded.last_updated""",
            (subject, chapter, error_rate, space_id, datetime.now().isoformat()),
        )


def list_weak_chapters(subject: str | None = None,
                       space_id: str = DEFAULT_SPACE) -> list[WeakChapter]:
    with read_conn() as conn:
        if subject:
            rows = conn.execute(
                "SELECT * FROM weak_chapters WHERE subject=? AND space_id=? ORDER BY error_rate DESC",
                (subject, space_id),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM weak_chapters WHERE space_id=? ORDER BY error_rate DESC",
                (space_id,),
            ).fetchall()
        return [WeakChapter(**dict(r)) for r in rows]


# ── Reviews ───────────────────────────────────────────────────────────────────

_REVIEWED_NOW = object()  # sentinel: default = mark as reviewed now


def insert_review(card_id: int, rating: int, scheduled_at: datetime,
                  stability: float, difficulty: float,
                  elapsed_ms: int = 0,
                  space_id: str = DEFAULT_SPACE,
                  reviewed_at: datetime | None = _REVIEWED_NOW,
                  fsrs_state: str = "") -> int:
    with transaction() as conn:
        if reviewed_at is _REVIEWED_NOW:
            ra = datetime.now().isoformat()
        elif reviewed_at is None:
            ra = None
        else:
            ra = reviewed_at.isoformat()
        cur = conn.execute(
            """INSERT INTO reviews
               (card_id, rating, scheduled_at, reviewed_at, stability, difficulty,
                elapsed_ms, space_id, fsrs_state)
               VALUES (?,?,?,?,?,?,?,?,?)""",
            (card_id, rating, scheduled_at.isoformat(), ra,
             stability, difficulty, elapsed_ms, space_id, fsrs_state),
        )
        return cur.lastrowid


def get_latest_review(card_id: int, space_id: str = DEFAULT_SPACE) -> dict | None:
    """Get the most recent completed review for a card (with fsrs_state)."""
    with read_conn() as conn:
        row = conn.execute(
            """SELECT * FROM reviews
               WHERE card_id=? AND space_id=? AND reviewed_at IS NOT NULL
               ORDER BY reviewed_at DESC LIMIT 1""",
            (card_id, space_id),
        ).fetchone()
        return dict(row) if row else None


def get_due_reviews(as_of: datetime | None = None,
                    space_id: str = DEFAULT_SPACE) -> list[Review]:
    as_of = as_of or datetime.now()
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT * FROM reviews
               WHERE reviewed_at IS NULL AND scheduled_at <= ? AND space_id=?
               ORDER BY scheduled_at""",
            (as_of.isoformat(), space_id),
        ).fetchall()
        return [Review(**dict(r)) for r in rows]


def get_due_reviews_with_details(
    as_of: datetime, space_id: str = DEFAULT_SPACE
) -> list[dict]:
    """Load pending reviews with card + source details in a single JOIN query."""
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT r.id AS review_id, r.card_id, r.scheduled_at,
                      r.stability, r.difficulty, r.fsrs_state,
                      c.front, c.back, c.chapter, c.card_type,
                      c.source_id, c.page_number, c.context_snippet,
                      s.title AS source_title, s.subject AS source_subject
               FROM reviews r
               JOIN cards c ON c.id = r.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE r.reviewed_at IS NULL
                 AND r.scheduled_at <= ?
                 AND r.space_id = ?
               ORDER BY r.scheduled_at""",
            (as_of.isoformat(), space_id),
        ).fetchall()
        return [dict(r) for r in rows]


# ── Error Stats ───────────────────────────────────────────────────────────────

def error_stats_by_type(space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Count errors grouped by error_type."""
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT error_type, COUNT(*) as count
               FROM error_logs WHERE space_id=? AND error_type != ''
               GROUP BY error_type ORDER BY count DESC""",
            (space_id,),
        ).fetchall()
        return [dict(r) for r in rows]


def error_stats_by_chapter(space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Count errors grouped by chapter, with card details."""
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT c.chapter, s.subject, COUNT(e.id) as error_count
               FROM error_logs e
               JOIN cards c ON c.id = e.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE e.space_id=?
               GROUP BY c.chapter, s.subject
               ORDER BY error_count DESC""",
            (space_id,),
        ).fetchall()
        return [dict(r) for r in rows]


def list_errors_by_chapter(chapter: str,
                           space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Get all error logs for a specific chapter with card details."""
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT e.id, e.card_id, e.note, e.error_type, e.reviewed_at,
                      c.front, c.back, c.chapter, c.page_number,
                      s.title as source_title
               FROM error_logs e
               JOIN cards c ON c.id = e.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE c.chapter=? AND e.space_id=?
               ORDER BY e.reviewed_at DESC""",
            (chapter, space_id),
        ).fetchall()
        return [dict(r) for r in rows]


def list_errors_by_type(error_type: str,
                        space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Get all error logs of a specific error type with card details."""
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT e.id, e.card_id, e.note, e.error_type, e.reviewed_at,
                      c.front, c.back, c.chapter, c.page_number,
                      s.title as source_title
               FROM error_logs e
               JOIN cards c ON c.id = e.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE e.error_type=? AND e.space_id=?
               ORDER BY e.reviewed_at DESC""",
            (error_type, space_id),
        ).fetchall()
        return [dict(r) for r in rows]


# ── Time-based review views ──────────────────────────────────────────────────

def get_reviews_due_today(space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Cards due today (not yet reviewed)."""
    today_end = datetime.now().replace(hour=23, minute=59, second=59).isoformat()
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT r.id as review_id, r.card_id, r.scheduled_at,
                      c.front, c.chapter, c.page_number, c.source_id,
                      s.title as source_title
               FROM reviews r
               JOIN cards c ON c.id = r.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE r.reviewed_at IS NULL AND r.scheduled_at <= ? AND r.space_id=?
               ORDER BY r.scheduled_at""",
            (today_end, space_id),
        ).fetchall()
        return [dict(r) for r in rows]


def get_reviews_due_week(space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Cards due this week but not today."""
    from datetime import timedelta
    now = datetime.now()
    today_end = now.replace(hour=23, minute=59, second=59)
    week_end = (now + timedelta(days=7)).replace(hour=23, minute=59, second=59)
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT r.id as review_id, r.card_id, r.scheduled_at,
                      c.front, c.chapter, c.page_number, c.source_id,
                      s.title as source_title
               FROM reviews r
               JOIN cards c ON c.id = r.card_id
               JOIN sources s ON s.id = c.source_id
               WHERE r.reviewed_at IS NULL
                 AND r.scheduled_at > ? AND r.scheduled_at <= ?
                 AND r.space_id=?
               ORDER BY r.scheduled_at""",
            (today_end.isoformat(), week_end.isoformat(), space_id),
        ).fetchall()
        return [dict(r) for r in rows]


# ── Annotations ──────────────────────────────────────────────────────────────

def insert_annotation(source_id: int, page_number: int, ann_type: str,
                      x0: float, y0: float, x1: float, y1: float,
                      color: str = "#FBBF24", content: str = "",
                      card_id: int | None = None,
                      space_id: str = DEFAULT_SPACE) -> int:
    with transaction() as conn:
        cur = conn.execute(
            """INSERT INTO annotations
               (source_id, page_number, ann_type, color, x0, y0, x1, y1,
                content, card_id, space_id, created_at)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
            (source_id, page_number, ann_type, color, x0, y0, x1, y1,
             content, card_id, space_id, datetime.now().isoformat()),
        )
        return cur.lastrowid


def list_annotations(source_id: int, page_number: int,
                     space_id: str = DEFAULT_SPACE) -> list[Annotation]:
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT * FROM annotations
               WHERE source_id=? AND page_number=? AND space_id=?
               ORDER BY created_at""",
            (source_id, page_number, space_id),
        ).fetchall()
        return [Annotation(**dict(r)) for r in rows]


def delete_annotation(ann_id: int) -> None:
    with transaction() as conn:
        conn.execute("DELETE FROM annotations WHERE id=?", (ann_id,))


def update_annotation_card(ann_id: int, card_id: int) -> None:
    with transaction() as conn:
        conn.execute(
            "UPDATE annotations SET card_id=? WHERE id=?",
            (card_id, ann_id),
        )


def list_cards_for_page(source_id: int, page_number: int,
                        space_id: str = DEFAULT_SPACE) -> list[Card]:
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT * FROM cards
               WHERE source_id=? AND page_number=? AND space_id=?
               ORDER BY created_at""",
            (source_id, page_number, space_id),
        ).fetchall()
        return [Card(**dict(r)) for r in rows]


# ── Settings ────────────────────────────────────────────────────────────────

def get_setting(key: str) -> str | None:
    with read_conn() as conn:
        row = conn.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
        return row["value"] if row else None


def set_setting(key: str, value: str | None):
    with transaction() as conn:
        if value is None:
            conn.execute("DELETE FROM settings WHERE key=?", (key,))
        else:
            conn.execute(
                """INSERT INTO settings (key, value) VALUES (?, ?)
                   ON CONFLICT(key) DO UPDATE SET value=excluded.value""",
                (key, value),
            )


# ── Focus Sessions ──────────────────────────────────────────────────────────

def insert_focus_session(started_at: str, ended_at: str | None,
                         duration_ms: int, note: str = "",
                         space_id: str = DEFAULT_SPACE) -> int:
    with transaction() as conn:
        cur = conn.execute(
            """INSERT INTO focus_sessions (started_at, ended_at, duration_ms, note, space_id)
               VALUES (?,?,?,?,?)""",
            (started_at, ended_at, duration_ms, note, space_id),
        )
        return cur.lastrowid


def list_focus_sessions(days: int = 30,
                        space_id: str = DEFAULT_SPACE) -> list[FocusSession]:
    from datetime import timedelta
    cutoff = (datetime.now() - timedelta(days=days)).isoformat()
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT * FROM focus_sessions
               WHERE started_at >= ? AND space_id=?
               ORDER BY started_at DESC""",
            (cutoff, space_id),
        ).fetchall()
        return [FocusSession(**dict(r)) for r in rows]


def get_heatmap_data(weeks: int = 52,
                     space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Per-day aggregation: review count + focus minutes for heatmap."""
    from datetime import timedelta
    cutoff = (datetime.now() - timedelta(weeks=weeks)).strftime("%Y-%m-%d")
    with read_conn() as conn:
        rows = conn.execute(
            """SELECT date(r.reviewed_at) AS day,
                      COUNT(*) AS review_count
               FROM reviews r
               WHERE r.reviewed_at IS NOT NULL
                 AND date(r.reviewed_at) >= ?
                 AND r.space_id = ?
               GROUP BY date(r.reviewed_at)""",
            (cutoff, space_id),
        ).fetchall()
        review_map = {r["day"]: r["review_count"] for r in rows}

        focus_rows = conn.execute(
            """SELECT date(started_at) AS day,
                      SUM(duration_ms) AS total_ms
               FROM focus_sessions
               WHERE date(started_at) >= ?
                 AND space_id = ?
               GROUP BY date(started_at)""",
            (cutoff, space_id),
        ).fetchall()
        focus_map = {r["day"]: r["total_ms"] for r in focus_rows}

    all_days = sorted(set(list(review_map.keys()) + list(focus_map.keys())))
    return [
        {
            "day": d,
            "reviews": review_map.get(d, 0),
            "focus_ms": focus_map.get(d, 0),
        }
        for d in all_days
    ]


def get_focus_stats(space_id: str = DEFAULT_SPACE) -> dict:
    """Today / this week / this month total focus duration in ms."""
    from datetime import timedelta
    now = datetime.now()
    today = now.strftime("%Y-%m-%d")
    week_start = (now - timedelta(days=now.weekday())).strftime("%Y-%m-%d")
    month_start = now.strftime("%Y-%m-01")

    with read_conn() as conn:
        def _sum(since: str) -> int:
            row = conn.execute(
                """SELECT COALESCE(SUM(duration_ms), 0) AS total
                   FROM focus_sessions
                   WHERE date(started_at) >= ? AND space_id = ?""",
                (since, space_id),
            ).fetchone()
            return row["total"]

        return {
            "today_ms": _sum(today),
            "week_ms": _sum(week_start),
            "month_ms": _sum(month_start),
        }


# ── Admin ────────────────────────────────────────────────────────────────────

def get_db_stats() -> dict:
    """Summary counts for the admin dashboard."""
    with read_conn() as conn:
        row = conn.execute("""
            SELECT
                (SELECT COUNT(*) FROM sources) AS source_count,
                (SELECT COUNT(*) FROM cards) AS card_count,
                (SELECT COUNT(*) FROM reviews) AS review_count,
                (SELECT COUNT(*) FROM error_logs) AS error_count,
                (SELECT COUNT(*) FROM annotations) AS annotation_count,
                (SELECT COUNT(*) FROM focus_sessions) AS focus_count
        """).fetchone()
        stats = dict(row)
    import shutil
    size = DB_PATH.stat().st_size if DB_PATH.exists() else 0
    stats["db_size_kb"] = round(size / 1024, 1)
    disk = shutil.disk_usage(DB_PATH.parent if DB_PATH.exists() else ".")
    stats["disk_free_gb"] = round(disk.free / (1024 ** 3), 1)
    stats["disk_total_gb"] = round(disk.total / (1024 ** 3), 1)
    return stats


def get_admin_source_stats() -> list[dict]:
    """All sources with aggregated child counts."""
    with read_conn() as conn:
        rows = conn.execute("""
            SELECT s.id, s.path, s.title, s.subject, s.page_count, s.imported_at,
                   COUNT(DISTINCT c.id) AS card_count,
                   COUNT(DISTINCT r.id) AS review_count,
                   COUNT(DISTINCT e.id) AS error_count,
                   COUNT(DISTINCT a.id) AS annotation_count
            FROM sources s
            LEFT JOIN cards c ON c.source_id = s.id
            LEFT JOIN reviews r ON r.card_id = c.id
            LEFT JOIN error_logs e ON e.card_id = c.id
            LEFT JOIN annotations a ON a.source_id = s.id
            GROUP BY s.id
            ORDER BY s.imported_at DESC
        """).fetchall()
        return [dict(r) for r in rows]


def delete_source_cascade(source_id: int) -> None:
    """Delete a source and all its children (cards, reviews, errors, annotations, FTS)."""
    with transaction() as conn:
        card_ids = [r["id"] for r in conn.execute(
            "SELECT id FROM cards WHERE source_id=?", (source_id,)
        ).fetchall()]

        if card_ids:
            placeholders = ",".join("?" * len(card_ids))
            conn.execute(f"DELETE FROM reviews WHERE card_id IN ({placeholders})", card_ids)
            conn.execute(f"DELETE FROM error_logs WHERE card_id IN ({placeholders})", card_ids)
            for cid in card_ids:
                conn.execute("DELETE FROM cards_fts WHERE rowid=?", (cid,))

        conn.execute("DELETE FROM annotations WHERE source_id=?", (source_id,))
        conn.execute("DELETE FROM cards WHERE source_id=?", (source_id,))

        # Delete the physical file
        row = conn.execute("SELECT path FROM sources WHERE id=?", (source_id,)).fetchone()
        if row and row["path"] != "__manual__":
            fp = DATA_DIR / row["path"]
            if fp.exists():
                fp.unlink(missing_ok=True)

        conn.execute("DELETE FROM sources WHERE id=?", (source_id,))


def clear_all_data() -> None:
    """Wipe all user data. Preserves settings and spaces."""
    with transaction() as conn:
        conn.executescript("""
            DELETE FROM reviews;
            DELETE FROM error_logs;
            DELETE FROM annotations;
            DELETE FROM cards;
            DELETE FROM weak_chapters;
            DELETE FROM focus_sessions;
            DELETE FROM sources;
            DROP TABLE IF EXISTS cards_fts;
            CREATE VIRTUAL TABLE cards_fts USING fts5(front, back, chapter);
        """)

    # Clean uploaded files
    uploads = DATA_DIR / "uploads"
    if uploads.exists():
        for f in uploads.iterdir():
            if f.is_file():
                f.unlink(missing_ok=True)


_BROWSABLE_TABLES = {
    "sources": "典籍",
    "cards": "卡片",
    "reviews": "复习",
    "error_logs": "错题",
    "annotations": "标注",
    "focus_sessions": "专注",
    "weak_chapters": "薄弱章节",
}


def browse_table(table: str, page: int = 1, page_size: int = 50) -> dict:
    """Return paginated rows from a browsable table."""
    if table not in _BROWSABLE_TABLES:
        return {"columns": [], "rows": [], "total": 0, "page": page, "page_size": page_size}
    offset = (page - 1) * page_size
    with read_conn() as conn:
        total = conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
        rows = conn.execute(
            f"SELECT * FROM {table} LIMIT ? OFFSET ?", (page_size, offset)
        ).fetchall()
        columns = [d[0] for d in conn.execute(f"SELECT * FROM {table} LIMIT 0").description or []]
        if rows:
            columns = list(rows[0].keys())
    return {
        "columns": columns,
        "rows": [dict(r) for r in rows],
        "total": total,
        "page": page,
        "page_size": page_size,
        "pages": max(1, (total + page_size - 1) // page_size),
        "table": table,
        "table_label": _BROWSABLE_TABLES[table],
        "browsable_tables": _BROWSABLE_TABLES,
    }


def get_daily_timeline(date_str: str | None = None,
                       space_id: str = DEFAULT_SPACE) -> list[dict]:
    """Events for a single day: reviews + focus sessions, sorted by time."""
    if date_str is None:
        date_str = datetime.now().strftime("%Y-%m-%d")

    events: list[dict] = []
    with read_conn() as conn:
        reviews = conn.execute(
            """SELECT r.reviewed_at AS time, 'review' AS type,
                      c.front, c.chapter, r.rating
               FROM reviews r
               JOIN cards c ON c.id = r.card_id
               WHERE date(r.reviewed_at) = ? AND r.space_id = ?
                 AND r.reviewed_at IS NOT NULL
               ORDER BY r.reviewed_at""",
            (date_str, space_id),
        ).fetchall()
        events.extend({"time": r["time"], "type": "review",
                        "front": r["front"][:60], "chapter": r["chapter"],
                        "rating": r["rating"]} for r in reviews)

        sessions = conn.execute(
            """SELECT started_at AS time, 'focus' AS type,
                      duration_ms, note
               FROM focus_sessions
               WHERE date(started_at) = ? AND space_id = ?
               ORDER BY started_at""",
            (date_str, space_id),
        ).fetchall()
        events.extend({"time": s["time"], "type": "focus",
                        "duration_ms": s["duration_ms"],
                        "note": s["note"]} for s in sessions)

    events.sort(key=lambda e: e["time"])
    return events

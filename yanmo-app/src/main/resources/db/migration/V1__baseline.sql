-- ============================================================================
--  V1 基线：与现网 app.db 结构对齐（单一来源是 Yanmo-main/core/db.py 的 migrate()）
--
--  用途：
--    1. 读过 Java 代码但没读过 Python 的人，能在一个文件里看到全表结构；
--    2. 测试用它快速建一个空库（不需要起 Python 服务）；
--    3. SchemaBaselineTest 会验证这份 SQL 能成功执行且包含 Java 依赖的表。
--
--  注意：
--    * 这里**不**执行自动迁移。现网库已存在，改结构仍以 Python migrate() 为准，
--      两边同步属于独立任务（见 tasks.md · J1-1 的评审记录）。
--    * fsrs_state 在 Python 侧是 ALTER TABLE 补的列，这里直接建在 CREATE 里。
-- ============================================================================

CREATE TABLE IF NOT EXISTS spaces (
    id      TEXT PRIMARY KEY,
    name    TEXT NOT NULL,
    subject TEXT NOT NULL
);

INSERT OR IGNORE INTO spaces (id, name, subject) VALUES ('default', '默认', '通用');

CREATE TABLE IF NOT EXISTS sources (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    path        TEXT NOT NULL UNIQUE,
    title       TEXT NOT NULL,
    subject     TEXT NOT NULL,
    page_count  INTEGER NOT NULL,
    space_id    TEXT NOT NULL DEFAULT 'default',
    imported_at TEXT NOT NULL,
    favorite    INTEGER NOT NULL DEFAULT 0,
    deleted_at  TEXT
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
    created_at       TEXT NOT NULL,
    favorite         INTEGER NOT NULL DEFAULT 0,
    deleted_at       TEXT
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
    space_id     TEXT NOT NULL DEFAULT 'default',
    fsrs_state   TEXT NOT NULL DEFAULT ''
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

-- 手工维护的 FTS5 索引（没有触发器同步，写入方必须同时写 cards 与 cards_fts）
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

CREATE INDEX IF NOT EXISTS idx_ann_source_page ON annotations(source_id, page_number);
CREATE INDEX IF NOT EXISTS idx_reviews_card_latest ON reviews(card_id, space_id, reviewed_at DESC);
CREATE INDEX IF NOT EXISTS idx_reviews_pending ON reviews(space_id, scheduled_at) WHERE reviewed_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_cards_source ON cards(source_id, space_id);
CREATE INDEX IF NOT EXISTS idx_cards_chapter ON cards(chapter, space_id);
CREATE INDEX IF NOT EXISTS idx_error_logs_card ON error_logs(card_id);
CREATE INDEX IF NOT EXISTS idx_error_logs_space_type ON error_logs(space_id, error_type);

CREATE TABLE IF NOT EXISTS focus_sessions (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    started_at  TEXT NOT NULL,
    ended_at    TEXT,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    space_id    TEXT NOT NULL DEFAULT 'default',
    note        TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_focus_sessions_date ON focus_sessions(started_at, space_id);

CREATE TABLE IF NOT EXISTS settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

-- 「我的书签」：用户自钉的自定义目录，按正文块下标锚定
CREATE TABLE IF NOT EXISTS bookmarks (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id  INTEGER NOT NULL REFERENCES sources(id),
    anchor_idx INTEGER NOT NULL,
    quote      TEXT NOT NULL DEFAULT '',
    title      TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bookmarks_source ON bookmarks(source_id, anchor_idx);

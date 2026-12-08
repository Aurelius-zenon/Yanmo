package com.yanmo.app.db;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.config.YanmoProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 数据库“结构体检”：启动时确认 app.db 里该有的表都在。
 *
 * <p>为什么需要它？
 * 双服务架构下，表结构由 Python 的 {@code core/db.py::migrate()} 创建。
 * 如果用户只启动了 Java 服务而没初始化数据库，接口会在第一次查询时抛
 * “no such table: sources”——这个报错既不友好，也容易被误判成代码 bug。
 * 这里在启动阶段做一次体检，后续接口统一返回“主库未初始化”的明确提示。</p>
 *
 * <p>为什么不用 Flyway/Liquibase？
 * 现网库已经有数据、且没有版本表；引入迁移工具需要先“基线化”整个 schema，
 * 属于独立里程碑的工作量。当前策略是：
 * 结构定义仍以 Python migrate() 为准；Java 只补齐自己专属的表（幂等键表）。</p>
 */
@Component
public class DatabaseGuard {

    private static final Logger log = LoggerFactory.getLogger(DatabaseGuard.class);

    /** Java 依赖的最小表集合：缺任何一个都视为“库未初始化”。 */
    private static final List<String> REQUIRED_TABLES = List.of("sources", "cards", "reviews", "cards_fts");

    private final JdbcTemplate jdbc;
    private final Path dbFile;

    private boolean ready;
    private String reason = "数据库未检查";

    public DatabaseGuard(JdbcTemplate jdbc, YanmoProperties props) {
        this.jdbc = jdbc;
        this.dbFile = Path.of(props.dbPath()).toAbsolutePath().normalize();
    }

    @PostConstruct
    void inspect() {
        try {
            if (!Files.exists(dbFile)) {
                ready = false;
                reason = "app.db 不存在";
                return;
            }
            List<String> existing = jdbc.queryForList(
                    "SELECT name FROM sqlite_master WHERE type IN ('table','view')", String.class);
            List<String> missing = REQUIRED_TABLES.stream().filter(t -> !existing.contains(t)).toList();
            if (!missing.isEmpty()) {
                ready = false;
                reason = "缺少表 " + missing;
                return;
            }
            ensureJavaOwnedTables();
            ready = true;
            reason = "ok";
        } catch (Exception ex) {
            // 打不开（权限/被占用）也归为“不可用”，但服务仍启动，便于健康检查暴露原因
            ready = false;
            reason = "打开失败: " + ex.getMessage();
            log.warn("数据库体检失败: {}", reason);
        }
    }

    /**
     * 幂等键表：{@code POST /internal/v1/cards} 的去重凭据。
     *
     * <p>为什么要独立一张表，而不是查“同 front 是否已存在”？
     * 内容相同不等于“同一次保存”：用户可能真的想建两张相似的卡。
     * 幂等键由调用方（Python）按“会话 + 轮次 + 确认内容”算出来，
     * 语义是“这一次保存动作”，而不是“这段文字”。</p>
     */
    private void ensureJavaOwnedTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS card_idempotency (
                    idem_key     TEXT PRIMARY KEY,
                    content_hash TEXT NOT NULL,
                    card_id      INTEGER NOT NULL,
                    created_at   TEXT NOT NULL
                )
                """);
        // 收匣（收藏 / 软删除）：老库没有这两列，启动时幂等补齐
        ensureColumn("sources", "favorite", "favorite INTEGER NOT NULL DEFAULT 0");
        ensureColumn("sources", "deleted_at", "deleted_at TEXT");
        ensureColumn("cards", "favorite", "favorite INTEGER NOT NULL DEFAULT 0");
        ensureColumn("cards", "deleted_at", "deleted_at TEXT");
        // 「我的书签」：用户自钉的自定义目录，按正文块下标锚定
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS bookmarks (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_id  INTEGER NOT NULL,
                    anchor_idx INTEGER NOT NULL,
                    quote      TEXT NOT NULL DEFAULT '',
                    title      TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_bookmarks_source ON bookmarks(source_id, anchor_idx)");
        // 「续读」：每篇资料只留一行阅读位置。
        // 为什么不放进 Python 的 migrate()？这张表只服务 Java 的进度接口，
        // 且需要与书签同源（块下标锚点），放这里可以和 bookmarks 一起演进。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS reading_progress (
                    source_id    INTEGER PRIMARY KEY,
                    page_number  INTEGER NOT NULL,
                    block_anchor INTEGER NOT NULL,
                    scroll_ratio REAL    NOT NULL DEFAULT 0,
                    mode         TEXT    NOT NULL DEFAULT 'page',
                    updated_at   TEXT    NOT NULL
                )
                """);
        // 「旧谈」：费曼会话与逐轮问答。
        // 为什么由 Java 建表而不是 Python migrate()？
        //   会话要支撑 Java 的列表/续谈接口，且与本文件的进度、书签共用同一套
        //   「资料 → 页 → 轮次」坐标；Python 侧只经内部令牌读写，不直接碰库。
        // 会话表的主键就是 threadId（feynman:{sourceId}:{page}），
        // 因此「同一资料同一页」天然只有一段会话，符合前端右栏的展示粒度。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS feynman_session (
                    thread_id  TEXT PRIMARY KEY,
                    source_id  INTEGER NOT NULL,
                    page       INTEGER NOT NULL,
                    title      TEXT NOT NULL DEFAULT '',
                    turn_count INTEGER NOT NULL DEFAULT 0,
                    last_at    TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE INDEX IF NOT EXISTS idx_feynman_session_source
                    ON feynman_session(source_id, last_at DESC)
                """);
        // 轮次表用自增 id 做物理主键、UNIQUE(thread_id, seq) 做业务幂等键：
        // 幂等键负责「同一轮重复提交不新增」，自增 id 负责给后续可能的
        // 编辑/引用留一个稳定的行标识（thread_id + seq 作为外键组合更笨重）。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS feynman_turn (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    thread_id  TEXT NOT NULL,
                    seq        INTEGER NOT NULL,
                    question   TEXT NOT NULL,
                    answer     TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    UNIQUE(thread_id, seq)
                )
                """);
        jdbc.execute("""
                CREATE INDEX IF NOT EXISTS idx_feynman_turn_thread
                    ON feynman_turn(thread_id, seq)
                """);
        // 「分层知识图谱」：M1 增量写入基础设施。
        // 为什么由 Java 建表？与书签、续读、旧谈同理——Java 独占 app.db 写，
        // 且 KG 表与 CardService.create() 同事务写入；Python 侧还没开始调，
        // 也不需要独立迁移。
        // kg_node：概念节点，label_norm 是规范化主键（NFKC+lower+去标点）。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kg_node (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    label_norm TEXT    NOT NULL UNIQUE,
                    label      TEXT    NOT NULL,
                    kind       TEXT    NOT NULL DEFAULT 'concept',
                    created_at TEXT    NOT NULL
                )
                """);
        // kg_alias：节点别名（字面不同但语义相同的历史写法）。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kg_alias (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    node_id     INTEGER NOT NULL,
                    alias_norm  TEXT    NOT NULL UNIQUE,
                    created_at  TEXT    NOT NULL
                )
                """);
        // kg_card_node：卡片与节点的关联，携带锚点用于阅读器跳转。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kg_card_node (
                    card_id      INTEGER NOT NULL,
                    node_id      INTEGER NOT NULL,
                    page_number  INTEGER NOT NULL,
                    block_anchor INTEGER,
                    role         TEXT    NOT NULL DEFAULT 'concept',
                    weight       REAL    NOT NULL DEFAULT 1.0,
                    PRIMARY KEY(card_id, node_id)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_kg_card_node_node ON kg_card_node(node_id)");
        // kg_edge：节点间关系，UNIQUE(from,to,relation,card_id) 幂等。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kg_edge (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    from_id    INTEGER NOT NULL,
                    to_id      INTEGER NOT NULL,
                    relation   TEXT    NOT NULL,
                    card_id    INTEGER NOT NULL,
                    origin     TEXT    NOT NULL DEFAULT 'dialogue',
                    confidence REAL    NOT NULL DEFAULT 1.0,
                    created_at TEXT    NOT NULL,
                    UNIQUE(from_id, to_id, relation, card_id)
                )
                """);
        // kg_snapshot：子图快照（按 source_id 存 version + payload_json）。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kg_snapshot (
                    source_id    INTEGER PRIMARY KEY,
                    version      INTEGER NOT NULL DEFAULT 0,
                    payload_json TEXT    NOT NULL DEFAULT '{}',
                    rebuilt_at   TEXT    NOT NULL
                )
                """);
    }

    /** 幂等补列：SQLite 的 ADD COLUMN 不支持 IF NOT EXISTS，先查 PRAGMA。 */
    private void ensureColumn(String table, String column, String ddl) {
        List<String> columns = jdbc.query("PRAGMA table_info(" + table + ")",
                (rs, rowNum) -> rs.getString("name"));
        if (!columns.contains(column)) {
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + ddl);
            log.info("补齐数据库列 {}.{}", table, column);
        }
    }

    public boolean ready() {
        return ready;
    }

    public String reason() {
        return reason;
    }

    /** 在需要读写库的入口调用：把“库不可用”变成明确的 500 信封，而不是 SQL 异常。 */
    public void requireReady() {
        if (!ready) {
            throw new ApiException(ErrorCode.INTERNAL, "主库尚未初始化（" + reason + "）");
        }
    }
}

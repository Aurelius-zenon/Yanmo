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

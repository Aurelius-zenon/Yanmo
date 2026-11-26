package com.yanmo.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 数据源配置：直连现网 app.db（SQLite 文件）。
 *
 * <p>为什么不用连接池（HikariCP）？
 * SQLite 是“单写多读”的文件数据库，连接池能带来的收益主要是“省掉建连开销”；
 * 而我们的并发量是单人使用，加上 WAL 模式 + busy_timeout 就足以避免锁冲突。
 * 少一层池化，也少一类“池内连接状态不一致”的诡异问题。</p>
 *
 * <p>URL 上的参数是 sqlite-jdbc 支持的连接属性：
 * <ul>
 *   <li>{@code busy_timeout=5000}：遇到写锁时最多等 5 秒（Python 侧同样设置），
 *       避免 Java 与 Python 同时写时直接抛 "database is locked"；</li>
 *   <li>{@code foreign_keys=on}：SQLite 默认不启用外键约束，必须每个连接显式打开。</li>
 * </ul></p>
 *
 * <p>注意：Java 与 Python 共享同一个文件，因此 Java 侧只做“受控写”
 * （卡片、复习、幂等表），资料导入等写操作仍归 Python（后续里程碑会统一到 Java）。</p>
 */
@Configuration
public class DataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfig.class);

    @Bean
    public DataSource dataSource(YanmoProperties props) {
        Path dbFile = Path.of(props.dbPath()).toAbsolutePath().normalize();
        if (Files.exists(dbFile)) {
            log.info("app.db 就绪: {}", dbFile);
        } else {
            // 不阻断启动：健康检查会显示 db=down，便于用户先看到“服务起来了但库没准备好”
            log.warn("app.db 不存在: {}（首次启动会自动建表；已有库请用 core.db.migrate() 升级）", dbFile);
        }

        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile + "?busy_timeout=5000&foreign_keys=on");
        bootstrapSchemaIfEmpty(ds, dbFile);
        return ds;
    }

    /**
     * 空库自举：容器里的 {@code /data} 是空卷，没有任何表时所有查询都会 500，
     * {@code /healthz} 会一直是 {@code db=down}——compose 起来也不可用。
     *
     * <p>这里只做“从零建库”，不做迁移：</p>
     * <ul>
     *   <li>表结构唯一来源仍是 Python 侧 {@code core/db.py} 的 {@code migrate()}，
     *       {@code db/migration/V1__baseline.sql} 是它的镜像；</li>
     *   <li>只要库里已有 {@code sources} 表就完全不动，避免 Java 与 Python 各自改结构打架；</li>
     *   <li>脚本全部是 {@code IF NOT EXISTS}，即使并发/重复执行也幂等。</li>
     * </ul>
     */
    static void bootstrapSchemaIfEmpty(DataSource ds, Path dbFile) {
        try {
            if (dbFile.getParent() != null) {
                Files.createDirectories(dbFile.getParent());
            }
        } catch (IOException e) {
            log.error("无法创建数据库目录 {}: {}", dbFile.getParent(), e.getMessage());
        }

        if (hasTable(ds, "sources")) {
            return;
        }
        try (Connection conn = ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/migration/V1__baseline.sql"));
            log.warn("检测到空库，已按 V1 基线建表: {}", dbFile);
        } catch (SQLException e) {
            // 建表失败不阻断启动：沿用原有“先起服务、healthz 报 db=down”的降级语义
            log.error("空库自举失败（/healthz 将显示 db=down）: {}", e.getMessage());
        }
    }

    private static boolean hasTable(DataSource ds, String table) {
        String sql = "SELECT name FROM sqlite_master WHERE type='table' AND name=?";
        try (Connection conn = ds.getConnection();
             var ps = conn.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }
}

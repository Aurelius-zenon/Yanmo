package com.yanmo.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;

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
            log.warn("app.db 不存在: {}（请先在 Yanmo-main 运行 core.db.migrate()）", dbFile);
        }

        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile + "?busy_timeout=5000&foreign_keys=on");
        return ds;
    }
}

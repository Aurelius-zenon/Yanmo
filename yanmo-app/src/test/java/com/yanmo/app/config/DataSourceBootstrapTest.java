package com.yanmo.app.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 空库自举测试（对应 compose 首次启动：/data 是空卷）。
 *
 * <p>背景：compose 起来后曾出现 {@code {"app":"degraded","db":"down"}}，
 * 因为镜像里没有任何建表逻辑——只有 Python 侧的 migrate() 会建表。
 * 这里把“空库 → 可查询”的行为钉死，防止以后又被当成“只是没数据”。</p>
 */
class DataSourceBootstrapTest {

    @TempDir
    Path tmp;

    private YanmoProperties props(Path db) {
        return new YanmoProperties(
                db.toString(),
                tmp.resolve("cache").toString(),
                "pw",
                "secret",
                720,
                "tok",
                new YanmoProperties.Ai("http://127.0.0.1:8090", "tok", 1000, 5000, 30000),
                "ui/static",
                false);
    }

    @Test
    void emptyDatabaseIsBootstrappedWithAllCoreTables() throws Exception {
        Path db = tmp.resolve("nested/dir/study.db");
        DataSource ds = new DataSourceConfig().dataSource(props(db));

        assertThat(Files.exists(db)).as("数据库文件应被创建").isTrue();
        for (String table : new String[]{"spaces", "sources", "cards", "reviews", "annotations", "cards_fts"}) {
            assertThat(tableExists(ds, table)).as("表 %s 应存在", table).isTrue();
        }
        // spaces 的默认行由脚本插入，说明脚本真的执行了而不只是建了空表
        assertThat(count(ds, "SELECT COUNT(*) FROM spaces")).isEqualTo(1);
    }

    @Test
    void bootstrapIsIdempotentOnSecondStart() {
        Path db = tmp.resolve("study.db");
        new DataSourceConfig().dataSource(props(db));

        assertThatCode(() -> {
            DataSource ds2 = new DataSourceConfig().dataSource(props(db));
            assertThat(count(ds2, "SELECT COUNT(*) FROM spaces")).isEqualTo(1);
        }).doesNotThrowAnyException();
    }

    @Test
    void existingDatabaseIsNotTouched() throws Exception {
        Path db = tmp.resolve("existing.db");
        org.sqlite.SQLiteDataSource raw = new org.sqlite.SQLiteDataSource();
        raw.setUrl("jdbc:sqlite:" + db);
        try (Connection conn = raw.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE sources (id INTEGER PRIMARY KEY, title TEXT)");
            st.execute("INSERT INTO sources (title) VALUES ('哨兵资料')");
        }

        DataSource ds = new DataSourceConfig().dataSource(props(db));

        // 已有 sources 表 → 不执行基线脚本，哨兵行与“缺列”的旧结构都应原样保留
        assertThat(count(ds, "SELECT COUNT(*) FROM sources")).isEqualTo(1);
        assertThat(tableExists(ds, "cards")).as("基线脚本不应在已有库上执行").isFalse();
    }

    private static boolean tableExists(DataSource ds, String table) throws Exception {
        try (Connection conn = ds.getConnection();
             var ps = conn.prepareStatement("SELECT name FROM sqlite_master WHERE name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long count(DataSource ds, String sql) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        }
    }
}

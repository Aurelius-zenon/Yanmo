package com.yanmo.app.testsupport;

import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 测试用 SQLite 库：每个测试类一份独立的临时文件，互不干扰。
 *
 * <p>为什么不用 H2 的 SQLite 兼容模式？
 * 我们用到了 FTS5 虚拟表与 {@code snippet()/rank} 等 SQLite 专有能力，
 * H2 根本不支持。用真的 sqlite-jdbc 建临时库，测试才是“真的在测生产行为”。</p>
 */
public final class TestDatabase {

    /** 一份测试数据库 + 配套的解析缓存目录。 */
    public record Fixture(Path dbFile, Path cacheDir) {
    }

    private TestDatabase() {
    }

    /** 建一个空库：执行 {@code db/migration/V1__baseline.sql}。 */
    public static Fixture create() {
        try {
            Path dir = Files.createTempDirectory("yanmo-app-test-");
            Path dbFile = dir.resolve("study.db");
            Path cacheDir = dir.resolve("cache");
            Files.createDirectories(cacheDir);

            String sql = readResource("/db/migration/V1__baseline.sql");
            try (Connection connection = open(dbFile); Statement statement = connection.createStatement()) {
                for (String chunk : sql.split(";")) {
                    if (!chunk.isBlank()) {
                        statement.execute(chunk);
                    }
                }
            }
            return new Fixture(dbFile, cacheDir);
        } catch (IOException | SQLException ex) {
            throw new IllegalStateException("创建测试数据库失败", ex);
        }
    }

    /**
     * 每个测试前重置数据：清空业务表 → 插入两份资料 → 写一份两页的解析缓存。
     *
     * <p>“重置”而不是“只建一次”，是为了让每个 {@code @Test} 都能假设
     * “库里只有种子数据”，不必担心执行顺序（测试互相污染是最难查的失败来源）。</p>
     */
    public static void seed(Fixture fixture) {
        try (Connection connection = open(fixture.dbFile()); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM card_idempotency");
            // 会话轮次与阅读进度是 Java 启动时补齐的表：先清轮次再清会话，
            // 虽然当前没有外键，但保持「子表 → 父表」的清理顺序便于以后加约束。
            statement.executeUpdate("DELETE FROM feynman_turn");
            statement.executeUpdate("DELETE FROM feynman_session");
            statement.executeUpdate("DELETE FROM reviews");
            statement.executeUpdate("DELETE FROM cards_fts");
            statement.executeUpdate("DELETE FROM cards");
            statement.executeUpdate("DELETE FROM sources");
            statement.executeUpdate("DELETE FROM sqlite_sequence WHERE name IN ('sources','cards','reviews')");

            statement.executeUpdate("""
                    INSERT INTO sources (path, title, subject, page_count, space_id, imported_at)
                    VALUES ('demo.md', '演示资料', '数学', 2, 'default', '2026-01-01T08:00:00')
                    """);
            statement.executeUpdate("""
                    INSERT INTO sources (path, title, subject, page_count, space_id, imported_at)
                    VALUES ('other.md', '英语笔记', '英语', 1, 'default', '2026-01-02T08:00:00')
                    """);
        } catch (SQLException ex) {
            throw new IllegalStateException("初始化测试数据失败", ex);
        }

        // 资料 1 的“已解析”缓存（结构与 data/cache/{id}/odl_elements.json 一致）
        Path sourceCache = fixture.cacheDir().resolve("1");
        try {
            Files.createDirectories(sourceCache);
            Files.writeString(sourceCache.resolve("odl_elements.json"), """
                    {"version":1,"parser":"test","source_id":1,"page_count":2,"elements":[
                      {"type":"paragraph","page":1,"content":"第一页：矩阵与可逆矩阵的定义"},
                      {"type":"paragraph","page":2,"content":"第二页：逆矩阵的求法"}
                    ]}
                    """, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("写入解析缓存失败", ex);
        }
    }

    public static Connection open(Path dbFile) throws SQLException {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + dbFile + "?busy_timeout=5000&foreign_keys=on");
        return dataSource.getConnection();
    }

    private static String readResource(String path) throws IOException {
        try (InputStream input = TestDatabase.class.getResourceAsStream(path)) {
            if (input == null) {
                throw new IOException("缺少资源：" + path);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

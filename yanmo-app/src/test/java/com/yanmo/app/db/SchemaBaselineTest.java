package com.yanmo.app.db;

import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表结构快照测试：保证 Java 依赖的列与真实 app.db 一致。
 *
 * <h2>为什么需要</h2>
 * <p>Java 与 Python 共用一个 SQLite 文件，却没有共享的迁移工具。
 * 一旦 Python 侧改了列名（比如 {@code page_number → page_no}），
 * Java 的 SQL 会在运行期才炸，而且报错是 “no such column”——
 * 这种错误信息不会告诉你“契约变了”。本测试把这类漂移在 CI 阶段拦住。</p>
 *
 * <h2>两条断言</h2>
 * <ol>
 *   <li>基线 SQL 建出来的库里，Java 用到的列必须存在（防止基线自身写漏）；</li>
 *   <li>若本机有真实 app.db，则真实库的列必须覆盖 Java 用到的列（防止与现网脱节）。</li>
 * </ol>
 */
class SchemaBaselineTest {

    /** Java SQL 里引用到的列（写死在此，改动仓储 SQL 时要同步）。 */
    private static final Map<String, List<String>> REQUIRED_COLUMNS = Map.of(
            "sources", List.of("id", "path", "title", "subject", "page_count", "imported_at"),
            "cards", List.of("id", "source_id", "chapter", "card_type", "front", "back",
                    "page_number", "context_snippet", "space_id", "created_at"),
            "reviews", List.of("id", "card_id", "rating", "scheduled_at", "reviewed_at",
                    "stability", "difficulty", "elapsed_ms", "space_id", "fsrs_state")
    );

    @Test
    void baseline_schema_contains_required_columns() throws Exception {
        TestDatabase.Fixture fixture = TestDatabase.create();
        for (Map.Entry<String, List<String>> entry : REQUIRED_COLUMNS.entrySet()) {
            Set<String> actual = columns(fixture.dbFile(), entry.getKey());
            assertTrue(actual.containsAll(entry.getValue()),
                    "基线缺少列: " + entry.getKey() + " 需要 " + entry.getValue() + "，实际 " + actual);
        }
    }

    @Test
    void live_database_matches_baseline_for_java_tables() throws Exception {
        Path liveDb = Path.of("..", "data", "study.db").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(liveDb), "本机没有 data/study.db，跳过现网快照对比");

        for (Map.Entry<String, List<String>> entry : REQUIRED_COLUMNS.entrySet()) {
            Set<String> actual = columns(liveDb, entry.getKey());
            Assumptions.assumeFalse(actual.isEmpty(), "现网库缺少表 " + entry.getKey() + "，跳过该表");
            assertTrue(actual.containsAll(entry.getValue()),
                    "现网表结构已漂移: " + entry.getKey() + " 需要 " + entry.getValue() + "，实际 " + actual);
        }
    }

    private static Set<String> columns(Path dbFile, String table) throws Exception {
        Set<String> columns = new LinkedHashSet<>();
        try (Connection connection = TestDatabase.open(dbFile);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                columns.add(rs.getString("name"));
            }
        }
        return columns;
    }
}

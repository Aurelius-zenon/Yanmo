package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SourcePurgeService 资料级真删测试。
 *
 * <p>覆盖：整资料级联清 cards + KG 五表，保留其他 source 数据不动，不存在时返回 -1。</p>
 */
class SourcePurgeServiceTest {

    private TestDatabase.Fixture fixture;
    private JdbcTemplate jdbc;
    private SourcePurgeService service;

    @BeforeEach
    void setUp() throws Exception {
        fixture = TestDatabase.create();
        try (Connection conn = TestDatabase.open(fixture.dbFile());
             Statement st = conn.createStatement()) {
            // 复用 V1 baseline 已有的表结构（TestDatabase.create 会跑 V1 migration）
            // 这里只确保 KG 五表存在，以及 reviews / card_idempotency / cards_fts 存在
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_node (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        label_norm TEXT NOT NULL UNIQUE, label TEXT NOT NULL,
                        kind TEXT NOT NULL DEFAULT 'concept', created_at TEXT NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_alias (id INTEGER PRIMARY KEY AUTOINCREMENT,
                        node_id INTEGER NOT NULL, alias_norm TEXT NOT NULL UNIQUE, created_at TEXT NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_card_node (
                        card_id INTEGER NOT NULL, node_id INTEGER NOT NULL,
                        page_number INTEGER NOT NULL, block_anchor INTEGER,
                        role TEXT NOT NULL DEFAULT 'concept', weight REAL NOT NULL DEFAULT 1.0,
                        PRIMARY KEY(card_id, node_id))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_edge (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        from_id INTEGER NOT NULL, to_id INTEGER NOT NULL,
                        relation TEXT NOT NULL, card_id INTEGER NOT NULL,
                        origin TEXT NOT NULL DEFAULT 'dialogue',
                        confidence REAL NOT NULL DEFAULT 1.0, created_at TEXT NOT NULL,
                        UNIQUE(from_id, to_id, relation, card_id))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_snapshot (
                        source_id INTEGER PRIMARY KEY,
                        version INTEGER NOT NULL DEFAULT 0,
                        payload_json TEXT NOT NULL DEFAULT '{}',
                        rebuilt_at TEXT NOT NULL)
                    """);

            // 关联表（硬删要清）
            st.execute("""
                    CREATE TABLE IF NOT EXISTS reviews (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        card_id INTEGER NOT NULL, rating INTEGER NOT NULL,
                        scheduled_at TEXT NOT NULL, created_at TEXT NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS card_idempotency (
                        card_id INTEGER PRIMARY KEY, idempotency_key TEXT NOT NULL UNIQUE)
                    """);
            st.execute("""
                    CREATE VIRTUAL TABLE IF NOT EXISTS cards_fts USING fts5(
                        front, back, content='cards', content_rowid='id')
                    """);
        }

        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + fixture.dbFile() + "?foreign_keys=on");
        jdbc = new JdbcTemplate(ds);
        DatabaseGuard guard = Mockito.mock(DatabaseGuard.class);
        SourceRepository sources = new SourceRepository(jdbc, guard);
        KnowledgeGraphRepository kgRepo = new KnowledgeGraphRepository(jdbc, guard);
        KnowledgeGraphService kg = new KnowledgeGraphService(kgRepo);
        service = new SourcePurgeService(sources, kg);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixture != null) {
            java.nio.file.Files.deleteIfExists(fixture.dbFile());
            java.nio.file.Files.deleteIfExists(fixture.cacheDir());
        }
    }

    private long insertSource(String title) {
        String uniquePath = "t-" + System.nanoTime() + ".md";
        return jdbc.execute((org.springframework.jdbc.core.StatementCallback<Long>) stmt -> {
            stmt.executeUpdate(String.format(
                    "INSERT INTO sources(path, title, subject, page_count, space_id, imported_at) " +
                    "VALUES ('%s', '%s', 't', 5, 'default', '2026-01-01')", uniquePath, title));
            try (var rs = stmt.executeQuery("SELECT last_insert_rowid()")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    private long insertCard(long sourceId, int page) {
        return jdbc.execute((org.springframework.jdbc.core.StatementCallback<Long>) stmt -> {
            stmt.executeUpdate(String.format(
                    "INSERT INTO cards(source_id, chapter, card_type, front, back, page_number, space_id, created_at) " +
                    "VALUES (%d, 'ch1', 'note', 'f', 'b', %d, 'default', '2026-01-01')",
                    sourceId, page));
            try (var rs = stmt.executeQuery("SELECT last_insert_rowid()")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    private void linkFts(long cardId, String front, String back) {
        jdbc.update("INSERT INTO cards_fts(rowid, front, back) VALUES (?, ?, ?)", cardId, front, back);
    }

    private void linkReview(long cardId) {
        jdbc.update("INSERT INTO reviews(card_id, rating, scheduled_at, stability, difficulty, elapsed_ms, space_id, fsrs_state) VALUES (?, 3, '2026-01-01', 1.0, 5.0, 0, 'default', '{}')", cardId);
    }

    private void linkIdempotency(long cardId, String key) {
        jdbc.update("INSERT INTO card_idempotency(card_id, idempotency_key) VALUES (?, ?)", cardId, key);
    }

    private Map<String, Object> node(String id, String label) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id); n.put("label", label); n.put("kind", "concept"); n.put("origin", "d");
        return n;
    }

    private void writeKG(long cardId, long sourceId, Map<String, Object>... nodes) {
        // 直接用 repo 写，绕开 Service（Service 会 bump 快照，不影响 purge 测试）
        var guard = Mockito.mock(DatabaseGuard.class);
        var repo = new KnowledgeGraphRepository(jdbc, guard);
        for (var n : nodes) {
            long dbId = repo.upsertNode((String)n.get("label"), (String)n.get("label"), (String)n.getOrDefault("kind", "concept"));
            repo.insertCardNode(cardId, dbId, 1, null, (String)n.getOrDefault("origin", "d"), 1.0);
        }
        repo.bumpSnapshotVersion(sourceId);
    }

    // ── 测试 ──────────────────────────────────────────────────────────

    @Test
    void purge_cascades_cards_and_kg() {
        long src1 = insertSource("资料A");
        long src2 = insertSource("资料B"); // 另一份资料，不能被碰

        long card1 = insertCard(src1, 1);
        long card2 = insertCard(src1, 3);

        linkFts(card1, "front1", "back1");
        linkFts(card2, "front2", "back2");
        linkReview(card1);
        linkIdempotency(card1, "key1");

        // 写 KG
        writeKG(card1, src1, node("n1", "概念1"));
        writeKG(card2, src1, node("n2", "概念2"));

        // src2 有一张独立卡 + KG，purge src1 后 src2 必须完整保留
        long card3 = insertCard(src2, 1);
        writeKG(card3, src2, node("n3", "概念3"));

        // 删前确认数据
        assertEquals(Integer.valueOf(2), jdbc.queryForObject("SELECT COUNT(*) FROM cards WHERE source_id=?", Integer.class, src1));
        assertEquals(Integer.valueOf(3), jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class));

        int deleted = service.hardDelete(src1);

        assertEquals(2, deleted);

        // src1 的卡片没了
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM cards WHERE source_id=?", Integer.class, src1));
        // src2 的卡还在
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM cards WHERE source_id=?", Integer.class, src2));

        // 源资料也没了
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, src1));
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, src2));

        // KG：概念1+概念2 被删（变成孤儿），概念3 保留；src2 的 card_node 还在
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class));
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class));

        // 关联表清干净
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM reviews", Integer.class));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM card_idempotency", Integer.class));
    }

    @Test
    void purge_nonexistent_returns_minus_one() {
        int result = service.hardDelete(99999L);
        assertEquals(-1, result);
    }

    @Test
    void purge_shared_kg_node_only_cleans_references() {
        long src1 = insertSource("A");
        long src2 = insertSource("B");
        long card1 = insertCard(src1, 1);
        long card2 = insertCard(src2, 1);

        writeKG(card1, src1, node("n1", "共享概念"));
        writeKG(card2, src2, node("n1", "共享概念"));

        Integer nodesBefore = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer cardNodesBefore = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        assertEquals(Integer.valueOf(1), nodesBefore);
        assertEquals(Integer.valueOf(2), cardNodesBefore);

        service.hardDelete(src1);

        // src1 没了，但共享节点应该保留（src2 还在引用它）
        Integer nodesAfter = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer cardNodesAfter = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        assertEquals(Integer.valueOf(1), nodesAfter);
        assertEquals(Integer.valueOf(1), cardNodesAfter);
    }

    @Test
    void purge_soft_deleted_cards_are_also_physically_removed() {
        // src1 有两张卡：card1 正常，card2 软删（deleted_at 非空）
        long src1 = insertSource("A");
        long card1 = insertCard(src1, 1);
        long card2 = insertCard(src1, 2);
        jdbc.update("UPDATE cards SET deleted_at='2026-01-01' WHERE id=?", card2);

        writeKG(card1, src1, node("n1", "正卡节点"));
        writeKG(card2, src1, node("n2", "软删卡节点"));

        service.hardDelete(src1);

        // 不管软删硬删，资料删了就一起物理清理
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM cards", Integer.class));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class));
    }
}

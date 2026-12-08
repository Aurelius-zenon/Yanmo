package com.yanmo.app.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.db.DatabaseGuard;
import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.StatementCallback;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * M2: KnowledgeGraphQueryService 快照懒重建测试。
 *
 * <p>覆盖场景：空文档、首次重建、缓存命中、无快照但有数据、快照损坏触发重建。</p>
 */
class KnowledgeGraphQueryServiceTest {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeGraphQueryServiceTest.class);

    private TestDatabase.Fixture fixture;
    private JdbcTemplate jdbc;
    private KnowledgeGraphQueryService service;
    private KnowledgeGraphRepository repo;

    @BeforeEach
    void setUp() throws Exception {
        fixture = TestDatabase.create();
        try (Connection conn = TestDatabase.open(fixture.dbFile());
             Statement st = conn.createStatement()) {
            // cards 表由 V1 baseline 已建好，这里只建 KG 五表
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_node (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        label_norm TEXT NOT NULL UNIQUE,
                        label TEXT NOT NULL,
                        kind TEXT NOT NULL DEFAULT 'concept',
                        created_at TEXT NOT NULL DEFAULT '2026-01-01T00:00:00'
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_alias (id INTEGER PRIMARY KEY,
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
                        confidence REAL NOT NULL DEFAULT 1.0,
                        created_at TEXT NOT NULL DEFAULT '2026-01-01T00:00:00',
                        UNIQUE(from_id, to_id, relation, card_id))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS kg_snapshot (
                        source_id INTEGER PRIMARY KEY,
                        version INTEGER NOT NULL DEFAULT 0,
                        payload_json TEXT NOT NULL DEFAULT '{}',
                        rebuilt_at TEXT NOT NULL DEFAULT '2026-01-01T00:00:00')
                    """);
        }

        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + fixture.dbFile() + "?busy_timeout=5000&foreign_keys=on");
        jdbc = new JdbcTemplate(ds);
        DatabaseGuard guard = Mockito.mock(DatabaseGuard.class);
        ObjectMapper mapper = new ObjectMapper();
        service = new KnowledgeGraphQueryService(jdbc, guard, mapper);
        repo = new KnowledgeGraphRepository(jdbc, guard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixture != null) {
            java.nio.file.Files.deleteIfExists(fixture.dbFile());
            java.nio.file.Files.deleteIfExists(fixture.cacheDir());
        }
    }

    // ── 辅助：插一张卡 + 关联节点/边 ────────────────────────────────

    private long insertCard(long sourceId, int page) {
        // 先确保 sources 行存在（cards 有外键约束）
        Integer srcCount = jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, sourceId);
        if (srcCount == null || srcCount == 0) {
            jdbc.update("""
                    INSERT INTO sources(id, path, title, subject, page_count, space_id, imported_at)
                    VALUES (?, ?, ?, ?, ?, 'default', '2026-01-01T00:00:00')
                    """, sourceId, "test.md", "测试", "test", page + 1);
        }
        // INSERT + last_insert_rowid 必须在同一个连接上（DriverManagerDataSource 每次新建连接）
        // 用 StatementCallback 保证单连接
        return jdbc.execute((StatementCallback<Long>) stmt -> {
            String sql = String.format(
                    "INSERT INTO cards(source_id, chapter, card_type, front, back, page_number, space_id, created_at) " +
                    "VALUES (%d, 'ch1', 'feynman', 'front', 'back', %d, 'default', '2026-01-01T00:00:00')",
                    sourceId, page);
            stmt.executeUpdate(sql);
            try (var rs = stmt.executeQuery("SELECT last_insert_rowid()")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    // ── 空态 ────────────────────────────────────────────────────────

    @Test
    void empty_document_no_cards_returns_empty() {
        // sourceId=1 根本没有卡片表的行
        var view = service.getSubGraph(1L);
        assertNotNull(view);
        assertEquals(1L, view.sourceId());
        assertEquals(0, view.nodes().size());
        assertTrue(view.edges().isEmpty());
        assertTrue(view.anchors().isEmpty());
    }

    @Test
    void document_has_cards_but_no_kg_returns_empty() {
        // 有卡片但没有任何 KG 数据 → 子图也是空
        insertCard(1L, 3);
        var view = service.getSubGraph(1L);
        assertNotNull(view);
        assertTrue(view.nodes().isEmpty());
    }

    // ── 重建 ────────────────────────────────────────────────────────

    @Test
    void first_query_rebuilds_snapshot() {
        // 插卡 + KG 数据
        long cardId = insertCard(1L, 3);

        long n1 = repo.upsertNode("feynmanjqiao", "费曼技巧", "concept");
        long n2 = repo.upsertNode("fsrs", "FSRS", "concept");
        repo.insertCardNode(cardId, n1, 3, 15, "main", 1.0);
        repo.insertCardNode(cardId, n2, 3, 16, "secondary", 0.5);
        repo.insertEdge(n1, n2, "relates", cardId, "dialogue", 1.0);
        repo.bumpSnapshotVersion(1L);

        var view = service.getSubGraph(1L);
        assertNotNull(view);
        assertEquals(2, view.nodes().size());
        assertEquals(1, view.edges().size());
        // anchors 有 n1 和 n2 各一条
        assertNotNull(view.anchors().get(n1));
        assertEquals(1, view.anchors().get(n1).size());
        assertEquals(3, view.anchors().get(n1).get(0).page());
        assertEquals(Integer.valueOf(15), view.anchors().get(n1).get(0).blockAnchor());

        // 快照 payload 应该被写回
        Integer version = jdbc.queryForObject(
                "SELECT version FROM kg_snapshot WHERE source_id=1", Integer.class);
        assertEquals(Integer.valueOf(1), version);
        String payload = jdbc.queryForObject(
                "SELECT payload_json FROM kg_snapshot WHERE source_id=1", String.class);
        assertNotNull(payload);
        assertTrue(payload.contains("\"feynman技巧\"") || payload.contains("费曼技巧"));
    }

    // ── 缓存命中 ────────────────────────────────────────────────────

    @Test
    void second_query_hits_cache() {
        long cardId = insertCard(1L, 3);
        long n1 = repo.upsertNode("n1", "复述", "concept");
        repo.insertCardNode(cardId, n1, 3, null, "main", 1.0);
        repo.bumpSnapshotVersion(1L);

        // 第一次：重建
        service.getSubGraph(1L);
        String payload1 = jdbc.queryForObject(
                "SELECT payload_json FROM kg_snapshot WHERE source_id=1", String.class);

        // 第二次：应该命中缓存（payload 相同，version 相同）
        service.getSubGraph(1L);
        String payload2 = jdbc.queryForObject(
                "SELECT payload_json FROM kg_snapshot WHERE source_id=1", String.class);

        assertEquals(payload1, payload2);
    }

    // ── 快照损坏触发重建 ────────────────────────────────────────────

    @Test
    void corrupted_snapshot_triggers_rebuild() {
        long cardId = insertCard(1L, 3);
        long n1 = repo.upsertNode("n1", "讲解", "concept");
        repo.insertCardNode(cardId, n1, 3, 20, "main", 1.0);

        // 预写一个无效 JSON
        jdbc.update("""
                INSERT INTO kg_snapshot(source_id, version, payload_json, rebuilt_at)
                VALUES (?, ?, ?, '2026-01-01T00:00:00')
                """, 1L, 1, "{not valid json");

        var view = service.getSubGraph(1L);
        // 损坏 → 解析失败 → 自动重建
        assertNotNull(view);
        assertEquals(1, view.nodes().size());
    }

    // ── 多卡片 ────────────────────────────────────────────────────────

    @Test
    void multiple_cards_same_source_aggregated() {
        long card1 = insertCard(1L, 2);
        long card2 = insertCard(1L, 5);
        // n1 被两张卡共用 → 应该只出现一次
        long n1 = repo.upsertNode("n1", "主概念", "concept");
        long n2 = repo.upsertNode("n2", "次概念", "concept");

        repo.insertCardNode(card1, n1, 2, 10, "main", 1.0);
        repo.insertCardNode(card2, n1, 5, 25, "main", 1.0);
        repo.insertCardNode(card2, n2, 5, 26, "secondary", 0.8);

        repo.bumpSnapshotVersion(1L);

        var view = service.getSubGraph(1L);
        assertEquals(2, view.nodes().size());
        // n1 有两个锚点
        assertEquals(2, view.anchors().get(n1).size());
        assertEquals(1, view.anchors().get(n2).size());
    }

    // ── M3: deleted_at IS NULL 过滤 ─────────────────────────────────

    @Test
    void soft_deleted_card_is_excluded_from_query() {
        // 两张卡，卡1 软删
        long card1 = insertCard(1L, 2);
        long card2 = insertCard(1L, 5);

        long n1 = repo.upsertNode("n1", "主概念", "concept");
        long n2 = repo.upsertNode("n2", "次概念", "concept");
        repo.insertCardNode(card1, n1, 2, 10, "main", 1.0);
        repo.insertCardNode(card2, n2, 5, 25, "main", 1.0);

        // 软删卡1
        jdbc.update("UPDATE cards SET deleted_at='2026-01-01' WHERE id=?", card1);

        var view = service.getSubGraph(1L);
        // 卡1 被软删 → n1 不应该出现（它只被卡1 引用）
        // 卡2 还在 → n2 应该出现
        assertEquals(1, view.nodes().size());
        assertEquals(n2, view.nodes().get(0).id());
    }

    @Test
    void all_cards_soft_deleted_returns_empty() {
        long card1 = insertCard(1L, 2);
        long n1 = repo.upsertNode("n1", "孤立", "concept");
        repo.insertCardNode(card1, n1, 2, 10, "main", 1.0);

        jdbc.update("UPDATE cards SET deleted_at='2026-01-01' WHERE id=?", card1);

        var view = service.getSubGraph(1L);
        assertNotNull(view);
        assertEquals(0, view.nodes().size());
    }
}

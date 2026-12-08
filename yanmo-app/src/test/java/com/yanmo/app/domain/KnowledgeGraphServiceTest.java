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
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * M1: KnowledgeGraphService 的 mind → KG 完整链路测试。
 *
 * <p>覆盖场景：</p>
 * <ul>
 *   <li>正常 network.nodes/edges 写入</li>
 *   <li>null mind → 跳过</li>
 *   <li>空 nodes → 跳过</li>
 *   <li>扁平结构（mind.nodes 而非 mind.network.nodes）</li>
 *   <li>edge 引用未注册节点 → 跳过该边</li>
 *   <li>重复 node（不同 cardId）→ 不新建 node_id</li>
 *   <li>规范化生效："费曼技巧!" vs "费曼技巧"</li>
 * </ul>
 */
class KnowledgeGraphServiceTest {

    private TestDatabase.Fixture fixture;
    private JdbcTemplate jdbc;
    private KnowledgeGraphService service;

    @BeforeEach
    void setUp() throws Exception {
        fixture = TestDatabase.create();
        try (Connection conn = TestDatabase.open(fixture.dbFile());
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE kg_node (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        label_norm TEXT NOT NULL UNIQUE,
                        label TEXT NOT NULL,
                        kind TEXT NOT NULL DEFAULT 'concept',
                        created_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE kg_alias (id INTEGER PRIMARY KEY AUTOINCREMENT,
                        node_id INTEGER NOT NULL, alias_norm TEXT NOT NULL UNIQUE, created_at TEXT NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE kg_card_node (
                        card_id INTEGER NOT NULL, node_id INTEGER NOT NULL,
                        page_number INTEGER NOT NULL, block_anchor INTEGER,
                        role TEXT NOT NULL DEFAULT 'concept', weight REAL NOT NULL DEFAULT 1.0,
                        PRIMARY KEY(card_id, node_id))
                    """);
            st.execute("""
                    CREATE TABLE kg_edge (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        from_id INTEGER NOT NULL, to_id INTEGER NOT NULL,
                        relation TEXT NOT NULL, card_id INTEGER NOT NULL,
                        origin TEXT NOT NULL DEFAULT 'dialogue',
                        confidence REAL NOT NULL DEFAULT 1.0, created_at TEXT NOT NULL,
                        UNIQUE(from_id, to_id, relation, card_id))
                    """);
            st.execute("""
                    CREATE TABLE kg_snapshot (
                        source_id INTEGER PRIMARY KEY,
                        version INTEGER NOT NULL DEFAULT 0,
                        payload_json TEXT NOT NULL DEFAULT '{}',
                        rebuilt_at TEXT NOT NULL)
                    """);
            // purge 路径需要 cards 表（硬删要查 sourceId）
            st.execute("""
                    CREATE TABLE IF NOT EXISTS sources (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        path TEXT NOT NULL, title TEXT NOT NULL,
                        subject TEXT, page_count INTEGER NOT NULL,
                        space_id TEXT NOT NULL DEFAULT 'default',
                        imported_at TEXT NOT NULL,
                        deleted_at TEXT)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS cards (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        source_id INTEGER NOT NULL,
                        chapter TEXT, card_type TEXT,
                        front TEXT, back TEXT,
                        page_number INTEGER NOT NULL,
                        space_id TEXT NOT NULL DEFAULT 'default',
                        created_at TEXT NOT NULL,
                        deleted_at TEXT,
                        favorite INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(source_id) REFERENCES sources(id))
                    """);
        }

        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + fixture.dbFile());
        jdbc = new JdbcTemplate(ds);
        DatabaseGuard guard = Mockito.mock(DatabaseGuard.class);
        KnowledgeGraphRepository repo = new KnowledgeGraphRepository(jdbc, guard);
        service = new KnowledgeGraphService(repo);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixture != null) {
            java.nio.file.Files.deleteIfExists(fixture.dbFile());
            java.nio.file.Files.deleteIfExists(fixture.cacheDir());
        }
    }

    // ── 正常写入 ────────────────────────────────────────────────────

    @Test
    void normal_network_nodes_and_edges() {
        Map<String, Object> n1 = node("n1", "复述", "concept", "dialogue");
        Map<String, Object> n2 = node("n2", "讲解", "concept", "dialogue");
        Map<String, Object> n3 = node("n3", "理解", "concept", "dialogue");
        Map<String, Object> e1 = edge("n1", "n2", "prereq", "dialogue");
        Map<String, Object> e2 = edge("n2", "n3", "causes", "dialogue");

        Map<String, Object> network = new LinkedHashMap<>();
        network.put("nodes", List.of(n1, n2, n3));
        network.put("edges", List.of(e1, e2));
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("network", network);

        int count = service.incrementFromMind(mind, 100L, 1L, 3);

        assertEquals(3, count);
        // 查各表行数
        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer cardNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node WHERE card_id=100", Integer.class);
        Integer edges = jdbc.queryForObject("SELECT COUNT(*) FROM kg_edge WHERE card_id=100", Integer.class);
        Integer version = jdbc.queryForObject("SELECT version FROM kg_snapshot WHERE source_id=1", Integer.class);
        assertEquals(Integer.valueOf(3), nodes);
        assertEquals(Integer.valueOf(3), cardNodes);
        assertEquals(Integer.valueOf(2), edges);
        assertEquals(Integer.valueOf(1), version);
    }

    @Test
    void flat_structure_nodes_directly_under_mind() {
        // 扁平结构：nodes 直接在 mind 下，不走 network 包装
        Map<String, Object> n1 = node("n1", "费曼技巧", "concept", "dialogue");
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("nodes", List.of(n1));

        int count = service.incrementFromMind(mind, 100L, 1L, 1);
        assertEquals(1, count);

        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        assertEquals(Integer.valueOf(1), nodes);
    }

    // ── 跳过条件 ────────────────────────────────────────────────────

    @Test
    void null_mind_returns_zero() {
        int count = service.incrementFromMind(null, 100L, 1L, 1);
        assertEquals(0, count);
        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        assertEquals(Integer.valueOf(0), nodes);
    }

    @Test
    void non_object_mind_returns_zero() {
        int count = service.incrementFromMind("just a string", 100L, 1L, 1);
        assertEquals(0, count);
    }

    @Test
    void empty_nodes_list_returns_zero() {
        Map<String, Object> network = new LinkedHashMap<>();
        network.put("nodes", List.of());
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("network", network);

        int count = service.incrementFromMind(mind, 100L, 1L, 1);
        assertEquals(0, count);
    }

    @Test
    void node_label_empty_after_normalization_is_skipped() {
        // 只含标点的节点 → 规范化后为空 → 跳过
        Map<String, Object> n1 = node("n1", "!!!", "concept", "dialogue");
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("nodes", List.of(n1));

        int count = service.incrementFromMind(mind, 100L, 1L, 1);
        assertEquals(0, count);
    }

    // ── 边界条件 ────────────────────────────────────────────────────

    @Test
    void edge_referencing_unknown_node_is_skipped() {
        Map<String, Object> n1 = node("n1", "复述", "concept", "dialogue");
        // edge 引用 n1 + ghost（ghost 未注册）
        Map<String, Object> e1 = edge("n1", "ghost", "relates", "dialogue");
        Map<String, Object> network = new LinkedHashMap<>();
        network.put("nodes", List.of(n1));
        network.put("edges", List.of(e1));
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("network", network);

        int count = service.incrementFromMind(mind, 100L, 1L, 2);
        assertEquals(1, count);  // 只有 n1

        Integer edges = jdbc.queryForObject("SELECT COUNT(*) FROM kg_edge WHERE card_id=100", Integer.class);
        assertEquals(Integer.valueOf(0), edges);  // ghost 不存在 → 跳过
    }

    @Test
    void same_normalized_label_reuses_node() {
        // 第一张卡写 "费曼技巧"
        Map<String, Object> n1 = node("n1", "费曼技巧!", "concept", "dialogue");
        Map<String, Object> mind1 = new LinkedHashMap<>();
        mind1.put("nodes", List.of(n1));
        service.incrementFromMind(mind1, 100L, 1L, 3);

        // 第二张卡写 "费曼技巧。" → label_norm 相同 → 复用 node
        Map<String, Object> n2 = node("n1", "费曼技巧。", "concept", "dialogue");
        Map<String, Object> mind2 = new LinkedHashMap<>();
        mind2.put("nodes", List.of(n2));
        service.incrementFromMind(mind2, 200L, 1L, 5);

        // kg_node 只有 1 行
        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        assertEquals(Integer.valueOf(1), nodes);
        // kg_card_node 有 2 行（每张卡各一条）
        Integer cardNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        assertEquals(Integer.valueOf(2), cardNodes);
    }

    @Test
    void snapshot_bump_on_each_write() {
        Map<String, Object> n = node("n1", "矩阵", "concept", "dialogue");
        Map<String, Object> mind = new LinkedHashMap<>();
        mind.put("nodes", List.of(n));

        service.incrementFromMind(mind, 100L, 42L, 1);
        service.incrementFromMind(mind, 200L, 42L, 5);
        service.incrementFromMind(mind, 300L, 42L, 8);

        Integer version = jdbc.queryForObject("SELECT version FROM kg_snapshot WHERE source_id=42", Integer.class);
        assertEquals(Integer.valueOf(3), version);
    }

    // ── 辅助方法 ────────────────────────────────────────────────────

    private Map<String, Object> node(String id, String label, String kind, String origin) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("label", label);
        n.put("kind", kind);
        n.put("origin", origin);
        return n;
    }

    private Map<String, Object> edge(String from, String to, String relation, String origin) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("from", from);
        e.put("to", to);
        e.put("relation", relation);
        e.put("origin", origin);
        return e;
    }

    private long insertSourceCard(long sourceId, int page) {
        // 确保 source 存在
        Integer srcCount = jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, sourceId);
        if (srcCount == null || srcCount == 0) {
            jdbc.update("""
                    INSERT INTO sources(id, path, title, subject, page_count, space_id, imported_at)
                    VALUES (?, 't.md', 't', 't', ?, 'default', '2026-01-01')
                    """, sourceId, page + 1);
        }
        // INSERT + last_insert_rowid 必须单连接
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

    // ── M3 purgeCardImpact ──────────────────────────────────────────

    @Test
    void purge_removes_card_nodes_and_edges_but_keeps_shared_nodes() {
        // source 1 有两张卡，共享节点 n1
        long sourceId = 1L;
        long card1 = insertSourceCard(sourceId, 1);
        long card2 = insertSourceCard(sourceId, 2);

        // 卡1 有 n1 + n2；卡2 有 n1 + n3
        Map<String, Object> m1 = new LinkedHashMap<>();
        m1.put("nodes", List.of(node("n1", "共享节点", "concept", "d"), node("n2", "卡1独有", "concept", "d")));
        service.incrementFromMind(m1, card1, sourceId, 1);

        Map<String, Object> m2 = new LinkedHashMap<>();
        m2.put("nodes", List.of(node("n1", "共享节点", "concept", "d"), node("n3", "卡2独有", "concept", "d")));
        service.incrementFromMind(m2, card2, sourceId, 2);

        Integer beforeNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer beforeCN = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        // 期望 3 节点，4 卡-节点关联
        assertEquals(Integer.valueOf(3), beforeNodes);
        assertEquals(Integer.valueOf(4), beforeCN);

        // 硬删卡1 → card_node 减 2（n1 和 n2 都不再被 card1 引用）
        // n2 变成孤儿被 cascade 删，n1 仍被 card2 引用保留
        service.purgeCardImpact(card1, sourceId);

        Integer afterNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer afterCN = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        assertEquals(Integer.valueOf(2), afterNodes); // n1 + n3
        assertEquals(Integer.valueOf(2), afterCN);   // card2 还引用 n1 + n3
    }

    @Test
    void purge_last_reference_cascades_orphan_node() {
        long sourceId = 1L;
        long card1 = insertSourceCard(sourceId, 1);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodes", List.of(node("n1", "孤立节点", "concept", "d")));
        service.incrementFromMind(m, card1, sourceId, 1);

        // 硬删唯一引用 → 节点应该 cascade 删除
        service.purgeCardImpact(card1, sourceId);

        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer cardNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        assertEquals(Integer.valueOf(0), nodes);
        assertEquals(Integer.valueOf(0), cardNodes);
    }

    @Test
    void purge_bumps_snapshot_version() {
        long sourceId = 1L;
        long card1 = insertSourceCard(sourceId, 1);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodes", List.of(node("n1", "节点", "concept", "d")));
        service.incrementFromMind(m, card1, sourceId, 1);

        Integer beforeVersion = jdbc.queryForObject("SELECT version FROM kg_snapshot WHERE source_id=?", Integer.class, sourceId);

        service.purgeCardImpact(card1, sourceId);

        Integer afterVersion = jdbc.queryForObject("SELECT version FROM kg_snapshot WHERE source_id=?", Integer.class, sourceId);
        assertEquals(beforeVersion + 1, afterVersion.intValue());
    }

    @Test
    void soft_delete_doesnt_touch_kg_data() {
        // 软删是改 deleted_at，不碰 KG 数据；KG 数据保留等 QueryService JOIN 过滤
        long sourceId = 1L;
        long card1 = insertSourceCard(sourceId, 1);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodes", List.of(node("n1", "软删节点", "concept", "d")));
        service.incrementFromMind(m, card1, sourceId, 1);

        // 软删卡（只改 deleted_at，不调 purge）
        jdbc.update("UPDATE cards SET deleted_at='2026-01-01' WHERE id=?", card1);

        Integer nodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node", Integer.class);
        Integer cardNodes = jdbc.queryForObject("SELECT COUNT(*) FROM kg_card_node", Integer.class);
        // KG 数据应该还在——因为软删不调 purgeCardImpact
        assertEquals(Integer.valueOf(1), nodes);
        assertEquals(Integer.valueOf(1), cardNodes);
    }
}

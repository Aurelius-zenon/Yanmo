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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * M1: KG 仓储的幂等与约束测试。
 *
 * <p>为什么用真 SQLite 而不是 mock？
 * Repository 的核心逻辑全靠 SQLite 的 UNIQUE 约束 + INSERT OR IGNORE：
 * 用 mock 测只会测 Spring 的调用转发，测不出真正的幂等性。</p>
 */
class KnowledgeGraphRepositoryTest {

    private TestDatabase.Fixture fixture;
    private JdbcTemplate jdbc;
    private KnowledgeGraphRepository repo;

    @BeforeEach
    void setUp() throws Exception {
        fixture = TestDatabase.create();
        // 手动建 KG 五表（模拟 DatabaseGuard.ensureJavaOwnedTables）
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
                    CREATE TABLE kg_alias (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        node_id INTEGER NOT NULL,
                        alias_norm TEXT NOT NULL UNIQUE,
                        created_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE kg_card_node (
                        card_id INTEGER NOT NULL,
                        node_id INTEGER NOT NULL,
                        page_number INTEGER NOT NULL,
                        block_anchor INTEGER,
                        role TEXT NOT NULL DEFAULT 'concept',
                        weight REAL NOT NULL DEFAULT 1.0,
                        PRIMARY KEY(card_id, node_id)
                    )
                    """);
            st.execute("""
                    CREATE TABLE kg_edge (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        from_id INTEGER NOT NULL,
                        to_id INTEGER NOT NULL,
                        relation TEXT NOT NULL,
                        card_id INTEGER NOT NULL,
                        origin TEXT NOT NULL DEFAULT 'dialogue',
                        confidence REAL NOT NULL DEFAULT 1.0,
                        created_at TEXT NOT NULL,
                        UNIQUE(from_id, to_id, relation, card_id)
                    )
                    """);
            st.execute("""
                    CREATE TABLE kg_snapshot (
                        source_id INTEGER PRIMARY KEY,
                        version INTEGER NOT NULL DEFAULT 0,
                        payload_json TEXT NOT NULL DEFAULT '{}',
                        rebuilt_at TEXT NOT NULL
                    )
                    """);
        }

        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + fixture.dbFile());
        jdbc = new JdbcTemplate(ds);
        // mock DatabaseGuard：requireReady() 不做任何事情（测试手动建过表了）
        DatabaseGuard guard = Mockito.mock(DatabaseGuard.class);
        repo = new KnowledgeGraphRepository(jdbc, guard);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixture != null) {
            java.nio.file.Files.deleteIfExists(fixture.dbFile());
            java.nio.file.Files.deleteIfExists(fixture.cacheDir());
        }
    }

    @Test
    void upsertNode_inserts_new() {
        long id = repo.upsertNode("feynmanjqiao", "费曼技巧", "concept");
        assertEquals(1, id);
    }

    @Test
    void upsertNode_returns_existing_for_same_labelNorm() {
        long id1 = repo.upsertNode("feynmanjqiao", "费曼技巧", "concept");
        long id2 = repo.upsertNode("feynmanjqiao", "费曼 技巧!", "concept");
        assertEquals(id1, id2);
        // 只一行
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM kg_node WHERE label_norm=?", Integer.class, "feynmanjqiao");
        assertEquals(Integer.valueOf(1), count);
    }

    @Test
    void upsertNode_different_labelNorm_creates_different_node() {
        long id1 = repo.upsertNode("feynmanjqiao", "费曼技巧", "concept");
        long id2 = repo.upsertNode("fsrs", "FSRS", "concept");
        assertNotEquals(id1, id2);
    }

    @Test
    void insertCardNode_is_idempotent_on_primary_key() {
        long nodeId = repo.upsertNode("n1", "复述", "concept");
        repo.insertCardNode(100L, nodeId, 3, 15, "concept", 1.0);
        repo.insertCardNode(100L, nodeId, 3, 15, "concept", 1.0);  // 重复
        repo.insertCardNode(100L, nodeId, 3, null, "concept", 1.0);  // 锚点不同，仍被 PK 拦
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kg_card_node WHERE card_id=100 AND node_id=?",
                Integer.class, nodeId);
        assertEquals(Integer.valueOf(1), count);  // 只一行
    }

    @Test
    void insertEdge_is_idempotent_on_unique_constraint() {
        long n1 = repo.upsertNode("n1", "复述", "concept");
        long n2 = repo.upsertNode("n2", "讲解", "concept");
        repo.insertEdge(n1, n2, "prereq", 100L, "dialogue", 1.0);
        repo.insertEdge(n1, n2, "prereq", 100L, "dialogue", 1.0);  // 重复
        repo.insertEdge(n1, n2, "prereq", 200L, "dialogue", 1.0);  // 不同 card_id → 新边
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM kg_edge", Integer.class);
        assertEquals(Integer.valueOf(2), count);  // 两行
    }

    @Test
    void bumpSnapshotVersion_inserts_new_for_first_time() {
        repo.bumpSnapshotVersion(1L);
        Integer version = jdbc.queryForObject(
                "SELECT version FROM kg_snapshot WHERE source_id=1", Integer.class);
        assertEquals(Integer.valueOf(1), version);
    }

    @Test
    void bumpSnapshotVersion_increments_existing() {
        repo.bumpSnapshotVersion(1L);
        repo.bumpSnapshotVersion(1L);
        repo.bumpSnapshotVersion(1L);
        Integer version = jdbc.queryForObject(
                "SELECT version FROM kg_snapshot WHERE source_id=1", Integer.class);
        assertEquals(Integer.valueOf(3), version);
    }

    @Test
    void deleteCardNodeByCardId_removes_all_associations() {
        long n1 = repo.upsertNode("n1", "复述", "concept");
        long n2 = repo.upsertNode("n2", "讲解", "concept");
        repo.insertCardNode(100L, n1, 3, null, "concept", 1.0);
        repo.insertCardNode(100L, n2, 3, null, "concept", 1.0);
        repo.insertCardNode(200L, n1, 5, null, "concept", 1.0);

        repo.deleteCardNodeByCardId(100L);
        Integer card100 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kg_card_node WHERE card_id=100", Integer.class);
        Integer card200 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kg_card_node WHERE card_id=200", Integer.class);
        assertEquals(Integer.valueOf(0), card100);
        assertEquals(Integer.valueOf(1), card200);
    }

    @Test
    void deleteEdgeByCardId_removes_all_edges() {
        long n1 = repo.upsertNode("n1", "复述", "concept");
        long n2 = repo.upsertNode("n2", "讲解", "concept");
        repo.insertEdge(n1, n2, "prereq", 100L, "dialogue", 1.0);
        repo.insertEdge(n1, n2, "relates", 100L, "dialogue", 1.0);
        repo.insertEdge(n1, n2, "prereq", 200L, "dialogue", 1.0);

        repo.deleteEdgeByCardId(100L);
        Integer card100 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kg_edge WHERE card_id=100", Integer.class);
        Integer card200 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kg_edge WHERE card_id=200", Integer.class);
        assertEquals(Integer.valueOf(0), card100);
        assertEquals(Integer.valueOf(1), card200);
    }
}

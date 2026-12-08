package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

/**
 * 知识图谱仓储：五表增/删/改。
 *
 * <p>为什么 kg_node 用 upsert 返回 id 而不是「先查 label_norm 再 insert」？
 * 两件事合成一条 SQL，少一次往返，也避免并发结丹时出现
 * 「都查不到 → 都 INSERT UNIQUE 冲突」的竞态。SQLite 是单写者，
 * 同一事务内 {@code INSERT OR IGNORE} 天然安全。</p>
 */
@Repository
public class KnowledgeGraphRepository {

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public KnowledgeGraphRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /**
     * Upsert 节点：按 {@code label_norm} 命中则返回已有 id，否则 INSERT 新行。
     *
     * @param labelNorm 规范化标签（调用方必须先走 LabelNormalizer.normalize）
     * @param label     原始标签（保留格式）
     * @param kind      类型：concept / doc / orphan
     * @return 节点 id（> 0 必有值）
     */
    public long upsertNode(String labelNorm, String label, String kind) {
        guard.requireReady();
        // 先查是否已存在（用 query + findFirst，避免 queryForObject 的 EmptyResultDataAccessException）
        List<Integer> existing = jdbc.query(
                "SELECT id FROM kg_node WHERE label_norm=?",
                (rs, rowNum) -> rs.getInt("id"), labelNorm);
        if (!existing.isEmpty()) {
            return existing.get(0).longValue();
        }
        // 不存在 → INSERT OR IGNORE（防止极小概率的并发竞态）
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT OR IGNORE INTO kg_node (label_norm, label, kind, created_at)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, labelNorm);
            ps.setString(2, label);
            ps.setString(3, kind);
            ps.setString(4, Times.nowLocalIso());
            return ps;
        }, keyHolder);

        Number key = keyHolder.getKey();
        if (key != null) {
            return key.longValue();
        }
        // INSERT OR IGNORE 没返回键 → 说明被 UNIQUE 约束跳过了；兜底再查一次
        List<Integer> fallback = jdbc.query(
                "SELECT id FROM kg_node WHERE label_norm=?",
                (rs, rowNum) -> rs.getInt("id"), labelNorm);
        if (!fallback.isEmpty()) {
            return fallback.get(0).longValue();
        }
        throw new IllegalStateException("upsertNode 兜底失败：label_norm=" + labelNorm);
    }

    /**
     * 写卡片-节点关联（幂等：PRIMARY KEY(card_id, node_id)）。
     *
     * <p>同一个节点被两张卡片引用是正常的「共享概念」；
     * 同一张卡片里多次提到同一概念则只记一条关联。</p>
     */
    public void insertCardNode(long cardId, long nodeId, int pageNumber,
                               Integer blockAnchor, String role, double weight) {
        guard.requireReady();
        jdbc.update("""
                INSERT OR IGNORE INTO kg_card_node
                    (card_id, node_id, page_number, block_anchor, role, weight)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                cardId, nodeId, pageNumber, blockAnchor,
                role == null ? "concept" : role, weight);
    }

    /**
     * 写节点间关系（幂等：UNIQUE(from_id, to_id, relation, card_id)）。
     */
    public void insertEdge(long fromId, long toId, String relation, long cardId,
                           String origin, double confidence) {
        guard.requireReady();
        jdbc.update("""
                INSERT OR IGNORE INTO kg_edge
                    (from_id, to_id, relation, card_id, origin, confidence, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                fromId, toId, relation, cardId,
                origin == null ? "dialogue" : origin, confidence, Times.nowLocalIso());
    }

    /**
     * 递增指定文档的快照版本号（payload 不重建）。
     *
     * <p>为什么只 bump version 而不重建 payload_json？
     * 快照是「查询时懒重建」（stale-while-revalidate）——
     * 结丹是写入密集场景，应该尽可能轻；真正打开子图时才重建。
     *
     * <p>用 INSERT OR UPDATE 保证首次 bump 也不会丢：
     * 文档第一次被结丹引用时，kg_snapshot 里还没有 source_id 行。</p>
     */
    public void bumpSnapshotVersion(long sourceId) {
        guard.requireReady();
        jdbc.update("""
                INSERT INTO kg_snapshot (source_id, version, payload_json, rebuilt_at)
                VALUES (?, 1, '{}', ?)
                ON CONFLICT(source_id) DO UPDATE SET
                    version    = kg_snapshot.version + 1,
                    rebuilt_at = excluded.rebuilt_at
                """,
                sourceId, Times.nowLocalIso());
    }

    // ── 按 card_id 删除（M3 用，但先写在这里） ─────────────────

    /**
     * 删除指定卡片的所有 card_node 关联（硬删卡片时调用）。
     *
     * <p>软删卡片不调这个——卡片还在 cards 表里，关联还合法；
     * QueryService 的 JOIN 已经过滤了 {@code deleted_at IS NULL}，
     * 软删卡的节点不会出现在脉络图里。</p>
     */
    public void deleteCardNodeByCardId(long cardId) {
        guard.requireReady();
        jdbc.update("DELETE FROM kg_card_node WHERE card_id=?", cardId);
    }

    /**
     * 删除指定卡片的所有 edge（硬删卡片时调用）。
     */
    public void deleteEdgeByCardId(long cardId) {
        guard.requireReady();
        jdbc.update("DELETE FROM kg_edge WHERE card_id=?", cardId);
    }

    /**
     * 级联清理孤立节点：删除后不再被任何 kg_card_node 引用的 kg_node 行。
     *
     * <p>这是硬删卡片的第二步——先删 card_node + edge，
     * 再检查有没有节点变成了"无家可归"的孤儿。</p>
     *
     * @return 实际删除的节点数
     */
    public int deleteOrphanNodes() {
        guard.requireReady();
        return jdbc.update(
                "DELETE FROM kg_node WHERE id NOT IN (SELECT DISTINCT node_id FROM kg_card_node)");
    }

    /**
     * 删除指定资料的所有 KG 数据（硬删整个 source 时调用）。
     *
     * <p>按 card_id 批量：不按 JOIN cards 一次删到底——
     * cards 被删后 JOIN 不到，分批反而更稳。</p>
     *
     * @return 清理的 card_node 行数
     */
    public int purgeBySource(long sourceId) {
        guard.requireReady();
        jdbc.update("""
                DELETE FROM kg_card_node
                 WHERE card_id IN (SELECT id FROM cards WHERE source_id=?)
                """, sourceId);
        jdbc.update("""
                DELETE FROM kg_edge
                 WHERE card_id IN (SELECT id FROM cards WHERE source_id=?)
                """, sourceId);
        return deleteOrphanNodes();
    }
}

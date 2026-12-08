package com.yanmo.app.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.api.dto.NodeAnchorView;
import com.yanmo.app.api.dto.SubGraphEdgeView;
import com.yanmo.app.api.dto.SubGraphNodeView;
import com.yanmo.app.api.dto.SubGraphView;
import com.yanmo.app.db.DatabaseGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 知识图谱查询服务：子图快照懒重建 + 降级兜底。
 *
 * <h2>查询流程</h2>
 * <ol>
 *   <li>查文档是否有任何卡片 → 没有 → 返回空态，不建快照；</li>
 *   <li>有 kg_snapshot 且 payload_json ≠ '{}' → 反序列化返回（命中缓存，≤ 10ms）；</li>
 *   <li>无快照 / payload = '{}' → 完整聚合重建 + 写回；</li>
 *   <li>重建抛异常 → 降级（只 nodes/edges 不 anchors）；
 *       连降级都失败 → 返回空态，前端隐藏脉络面板。</li>
 * </ol>
 *
 * <h2>为什么快照里的 version 与重建前一致？</h2>
 * <p>M1 写入时只 bump version（KG 增量写入是高频路径，尽可能轻），payload_json 保持 '{}'；
 * M2 查询时发现 payload 为空才重建。version 不应该被重建动作改变——
 * 它代表「数据快照的版本号」，写入时 bump，查询重建只是把对应版本的 payload 填上。
 * 重建期间如果又有新写入，version 会被 bump 到新值，
 * 下一次查询自然会再重建（stale-while-revalidate 语义）。</p>
 */
@Service
public class KnowledgeGraphQueryService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeGraphQueryService.class);

    /** 快照 JSON 超过 256KB 只记 WARN 不拦截（spec §性能）。 */
    private static final int SNAPSHOT_SIZE_WARN = 256 * 1024;

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;
    private final ObjectMapper mapper;

    public KnowledgeGraphQueryService(JdbcTemplate jdbc, DatabaseGuard guard, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.mapper = mapper;
    }

    /**
     * 获取某文档的子图。
     *
     * <p>空态处理：文档无卡片 → 直接返回 {@link SubGraphView#empty}，
     * 不查 KG 表，也不建快照行。</p>
     */
    public SubGraphView getSubGraph(long sourceId) {
        guard.requireReady();

        // 快速判空：文档没有任何未删除卡片 → KG 必然空
        Long cardCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM cards WHERE source_id=? AND deleted_at IS NULL", Long.class, sourceId);
        if (cardCount == null || cardCount == 0L) {
            return SubGraphView.empty(sourceId);
        }

        // 查快照
        SnapshotRow snap = querySnapshot(sourceId);
        if (snap != null && snap.payloadJson() != null && !snap.payloadJson().equals("{}")) {
            SubGraphView cached = parseSnapshot(snap.payloadJson, sourceId);
            if (cached != null) {
                return cached;
            }
            log.warn("kg_snapshot JSON 解析失败，重建。sourceId={}", sourceId);
        }

        return rebuildAndReturn(sourceId);
    }

    // ── 快照查询 ────────────────────────────────────────────────

    private SnapshotRow querySnapshot(long sourceId) {
        List<SnapshotRow> rows = jdbc.query(
                "SELECT version, payload_json FROM kg_snapshot WHERE source_id=?",
                (rs, rowNum) -> new SnapshotRow(rs.getInt("version"), rs.getString("payload_json")),
                sourceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ── 重建 ────────────────────────────────────────────────────

    private SubGraphView rebuildAndReturn(long sourceId) {
        try {
            SubGraphView view = rebuildFull(sourceId);
            String payload = serializeSnapshot(view);
            writeSnapshot(sourceId, view.version(), payload);

            if (payload.length() > SNAPSHOT_SIZE_WARN) {
                log.warn("kg_snapshot 体积超限 ({} bytes): sourceId={}, nodes={}, edges={}",
                        payload.length(), sourceId, view.nodes().size(), view.edges().size());
            }
            return view;
        } catch (Exception e) {
            log.error("kg_snapshot 重建失败，降级。sourceId={}", sourceId, e);
            return rebuildFallback(sourceId);
        }
    }

    /**
     * 完整重建：节点 + 边 + 锚点。
     *
     * <p>version 取现有快照 version（或 1）——只 bump version 不重建，重建不改 version。</p>
     */
    private SubGraphView rebuildFull(long sourceId) {
        List<NodeRow> nodeRows = jdbc.query("""
                SELECT DISTINCT n.id, n.label, n.kind
                FROM kg_node n
                JOIN kg_card_node cn ON cn.node_id = n.id
                JOIN cards c ON c.id = cn.card_id
                WHERE c.source_id = ? AND c.deleted_at IS NULL
                ORDER BY n.id
                """,
                (rs, rowNum) -> new NodeRow(
                        rs.getLong("id"),
                        rs.getString("label"),
                        rs.getString("kind")),
                sourceId);

        if (nodeRows.isEmpty()) {
            return SubGraphView.empty(sourceId);
        }

        List<EdgeRow> edgeRows = jdbc.query("""
                SELECT e.from_id, e.to_id, e.relation, e.card_id
                FROM kg_edge e
                JOIN cards c ON c.id = e.card_id
                WHERE c.source_id = ? AND c.deleted_at IS NULL
                """,
                (rs, rowNum) -> new EdgeRow(
                        rs.getLong("from_id"),
                        rs.getLong("to_id"),
                        rs.getString("relation"),
                        rs.getLong("card_id")),
                sourceId);

        List<AnchorRow> anchorRows = jdbc.query("""
                SELECT cn.node_id, cn.card_id, cn.page_number, cn.block_anchor
                FROM kg_card_node cn
                JOIN cards c ON c.id = cn.card_id
                WHERE c.source_id = ? AND c.deleted_at IS NULL
                ORDER BY cn.page_number
                """,
                (rs, rowNum) -> new AnchorRow(
                        rs.getLong("node_id"),
                        rs.getLong("card_id"),
                        rs.getInt("page_number"),
                        (Integer) rs.getObject("block_anchor")),
                sourceId);

        Map<Long, List<NodeAnchorView>> anchors = new LinkedHashMap<>();
        for (AnchorRow ar : anchorRows) {
            anchors.computeIfAbsent(ar.nodeId(), k -> new ArrayList<>())
                    .add(new NodeAnchorView(ar.cardId(), ar.pageNumber(), ar.blockAnchor()));
        }

        SnapshotRow snap = querySnapshot(sourceId);
        int version = snap != null ? snap.version() : 1;

        List<SubGraphNodeView> nodes = nodeRows.stream()
                .map(r -> new SubGraphNodeView(r.id(), r.label(), r.kind()))
                .toList();
        List<SubGraphEdgeView> edges = edgeRows.stream()
                .map(r -> new SubGraphEdgeView(r.fromId(), r.toId(), r.relation(), r.cardId()))
                .toList();

        return new SubGraphView(sourceId, version, nodes, edges, anchors);
    }

    /**
     * 降级重建：只 nodes + edges，不 anchors。
     * 前端点节点会看到「N 个出处（降级）」提示，但脉络图本身正常渲染。
     */
    private SubGraphView rebuildFallback(long sourceId) {
        try {
            List<NodeRow> nodeRows = jdbc.query("""
                    SELECT DISTINCT n.id, n.label, n.kind
                    FROM kg_node n
                    JOIN kg_card_node cn ON cn.node_id = n.id
                    JOIN cards c ON c.id = cn.card_id
                    WHERE c.source_id = ? AND c.deleted_at IS NULL
                    ORDER BY n.id
                    """,
                    (rs, rowNum) -> new NodeRow(
                            rs.getLong("id"),
                            rs.getString("label"),
                            rs.getString("kind")),
                    sourceId);
            if (nodeRows.isEmpty()) return SubGraphView.empty(sourceId);

            List<EdgeRow> edgeRows = jdbc.query("""
                    SELECT e.from_id, e.to_id, e.relation, e.card_id
                    FROM kg_edge e
                    JOIN cards c ON c.id = e.card_id
                    WHERE c.source_id = ? AND c.deleted_at IS NULL
                    """,
                    (rs, rowNum) -> new EdgeRow(
                            rs.getLong("from_id"),
                            rs.getLong("to_id"),
                            rs.getString("relation"),
                            rs.getLong("card_id")),
                    sourceId);

            SnapshotRow snap = querySnapshot(sourceId);
            int version = snap != null ? snap.version() : 1;

            return new SubGraphView(
                    sourceId,
                    version,
                    nodeRows.stream().map(r -> new SubGraphNodeView(r.id(), r.label(), r.kind())).toList(),
                    edgeRows.stream().map(r -> new SubGraphEdgeView(r.fromId(), r.toId(), r.relation(), r.cardId())).toList(),
                    Map.of());
        } catch (DataAccessException dbEx) {
            log.error("kg_snapshot 降级也失败，返回空态。sourceId={}", sourceId, dbEx);
            return SubGraphView.empty(sourceId);
        }
    }

    // ── JSON 序列化 / 反序列化 ────────────────────────────────────

    private String serializeSnapshot(SubGraphView view) throws JsonProcessingException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", view.version());
        payload.put("nodes", view.nodes());
        payload.put("edges", view.edges());
        payload.put("anchors", view.anchors());
        return mapper.writeValueAsString(payload);
    }

    @SuppressWarnings("unchecked")
    private SubGraphView parseSnapshot(String json, long sourceId) {
        try {
            Map<String, Object> map = mapper.readValue(json, new TypeReference<>() {});

            int version = ((Number) map.getOrDefault("version", 0)).intValue();

            // nodes
            List<Map<String, Object>> nodeList = (List<Map<String, Object>>) map.getOrDefault("nodes", List.of());
            List<SubGraphNodeView> nodes = nodeList.stream()
                    .collect(Collectors.collectingAndThen(
                            Collectors.toList(),
                            list -> list.stream()
                                    .map(m -> new SubGraphNodeView(
                                            ((Number) m.get("id")).longValue(),
                                            (String) m.get("label"),
                                            (String) m.get("kind")))
                                    .toList()));

            // edges
            List<Map<String, Object>> edgeList = (List<Map<String, Object>>) map.getOrDefault("edges", List.of());
            List<SubGraphEdgeView> edges = edgeList.stream()
                    .map(m -> new SubGraphEdgeView(
                            ((Number) m.get("from")).longValue(),
                            ((Number) m.get("to")).longValue(),
                            (String) m.get("relation"),
                            ((Number) m.get("cardId")).longValue()))
                    .toList();

            // anchors
            Map<String, Object> anchorsRaw = (Map<String, Object>) map.getOrDefault("anchors", Map.of());
            Map<Long, List<NodeAnchorView>> anchors = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : anchorsRaw.entrySet()) {
                Long nodeId = Long.valueOf(e.getKey());
                List<Map<String, Object>> anchorList = (List<Map<String, Object>>) e.getValue();
                List<NodeAnchorView> views = anchorList.stream()
                        .map(m -> {
                            Object block = m.get("blockAnchor");
                            Integer blockInt = block == null ? null : ((Number) block).intValue();
                            return new NodeAnchorView(
                                    ((Number) m.get("cardId")).longValue(),
                                    ((Number) m.get("page")).intValue(),
                                    blockInt);
                        })
                        .toList();
                anchors.put(nodeId, views);
            }

            return new SubGraphView(sourceId, version, nodes, edges, anchors);
        } catch (Exception ex) {
            log.warn("kg_snapshot JSON 解析失败", ex);
            return null;
        }
    }

    // ── 快照写入 ────────────────────────────────────────────────

    private void writeSnapshot(long sourceId, int version, String payload) {
        try {
            jdbc.update("""
                    INSERT INTO kg_snapshot (source_id, version, payload_json, rebuilt_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(source_id) DO UPDATE SET
                        payload_json = excluded.payload_json,
                        rebuilt_at   = excluded.rebuilt_at
                    """, sourceId, version, payload, Times.nowLocalIso());
        } catch (DataAccessException e) {
            // 写快照失败不抛——查询是只读意图
            log.warn("kg_snapshot payload 写入失败。sourceId={}", sourceId, e);
        }
    }

    // ── 内部行 DTO ────────────────────────────────────────────────

    record SnapshotRow(int version, String payloadJson) {}
    record NodeRow(long id, String label, String kind) {}
    record EdgeRow(long fromId, long toId, String relation, long cardId) {}
    record AnchorRow(long nodeId, long cardId, int pageNumber, Integer blockAnchor) {}
}

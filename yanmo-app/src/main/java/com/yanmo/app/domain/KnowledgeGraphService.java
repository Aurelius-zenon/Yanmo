package com.yanmo.app.domain;

import com.yanmo.app.db.LabelNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识图谱服务：从卡片的 {@code mind} JSON 解析出节点/边，增量写入 kg 表。
 *
 * <h2>输入结构</h2>
 * <p>支持 condense-mind-card spec 定义的完整结构：</p>
 * <pre>
 * {
 *   "network": {
 *     "nodes": [{"id": "n1", "label": "复述", "kind": "concept", "origin": "dialogue"}],
 *     "edges": [{"from": "n1", "to": "n2", "relation": "prereq", "origin": "dialogue"}]
 *   }
 * }
 * </pre>
 *
 * <p>也兼容扁平结构（nodes/edges 在 mind 顶层直接出现），方便后续演进。</p>
 *
 * <h2>容错策略</h2>
 * <ul>
 *   <li>{@code mind == null} → 整条链路跳过，返回 0；</li>
 *   <li>{@code mind} 不是对象（字符串/数字） → 同上，静默跳过；</li>
 *   <li>单个节点 label 为空 / 全空白 / 全标点 → 跳过（规范化后得到空串）；</li>
 *   <li>单个边 from/to 找不到对应节点 → 跳过（不报错）；</li>
 *   <li>数据库层异常（UNIQUE 冲突等） → 由 Repository 层 INSERT OR IGNORE 兜底。</li>
 * </ul>
 *
 * <p>为什么这么宽容？mind JSON 由 LLM 生成，结构可能轻微不合规；
 * 结丹是 HITL 已确认的重要动作，不应因图谱写入的小问题整体回滚。</p>
 */
@Service
public class KnowledgeGraphService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeGraphService.class);

    private final KnowledgeGraphRepository kg;

    public KnowledgeGraphService(KnowledgeGraphRepository kg) {
        this.kg = kg;
    }

    /**
     * 增量写入一张卡片的 mind 到 KG。
     *
     * <p>本方法在 {@link CardService#create} 的事务内调用——
     * 任何数据库异常都会触发整体回滚（卡片 + KG 一起回滚）。</p>
     *
     * @param mind       mind JSON 对象（Jackson 反序列化为 LinkedHashMap）；null 时直接返回
     * @param cardId     已落库的卡片 id
     * @param sourceId   卡片所属资料 id（用于快照 version bump）
     * @param pageNumber 卡片出处页码（写入 kg_card_node）
     * @return 实际写入的节点数（mind 为空或无有效节点时返回 0）
     */
    @SuppressWarnings("unchecked")
    public int incrementFromMind(Object mind, long cardId, long sourceId, int pageNumber) {
        if (mind == null) {
            return 0;
        }
        if (!(mind instanceof Map)) {
            log.debug("mind 不是 Map 类型（{}），跳过 KG 写入", mind.getClass().getSimpleName());
            return 0;
        }

        Map<String, Object> mindObj = (Map<String, Object>) mind;

        // 优先从 mind.network 取，其次从 mind 顶层取（兼容演进）
        List<Map<String, Object>> rawNodes = extractNodes(mindObj);
        List<Map<String, Object>> rawEdges = extractEdges(mindObj);

        if (rawNodes == null || rawNodes.isEmpty()) {
            log.debug("mind 无有效 nodes，跳过 KG 写入");
            return 0;
        }

        // 第一遍：upsert 所有节点，建立 local_id → db_node_id 映射
        // condense-mind-card 用 n1/n2/o1 这种字符串 id
        Map<String, Long> localToDbId = new HashMap<>();
        for (Map<String, Object> node : rawNodes) {
            String localId = String.valueOf(node.getOrDefault("id", "")).trim();
            String label = String.valueOf(node.getOrDefault("label", "")).trim();
            String kind = String.valueOf(node.getOrDefault("kind", "concept")).trim();
            String role = String.valueOf(node.getOrDefault("origin", "dialogue")).trim();
            // origin=old-card 的节点也作为 concept 存（不特殊处理 origin）

            String labelNorm = LabelNormalizer.normalize(label);
            if (labelNorm.isEmpty()) {
                // 规范化后为空 → 跳过
                continue;
            }

            long dbNodeId = kg.upsertNode(labelNorm, label, kind.isEmpty() ? "concept" : kind);
            if (!localId.isEmpty()) {
                localToDbId.put(localId, dbNodeId);
            }
            // 即使没有 localId，也写 card_node 关联（用 labelNorm 当 key）
            if (localId.isEmpty()) {
                // 无 id 时用 labelNorm 当关联 key
                localToDbId.put(labelNorm, dbNodeId);
            }

            kg.insertCardNode(cardId, dbNodeId, pageNumber, null, role.isEmpty() ? "concept" : role, 1.0);
        }

        // 第二遍：写边（需要 db_node_id 映射）
        if (rawEdges != null && !rawEdges.isEmpty()) {
            for (Map<String, Object> edge : rawEdges) {
                String fromLocalId = String.valueOf(edge.getOrDefault("from", "")).trim();
                String toLocalId = String.valueOf(edge.getOrDefault("to", "")).trim();
                String relation = String.valueOf(edge.getOrDefault("relation", "relates")).trim();
                String origin = String.valueOf(edge.getOrDefault("origin", "dialogue")).trim();

                Long fromId = localToDbId.get(fromLocalId);
                Long toId = localToDbId.get(toLocalId);
                if (fromId == null || toId == null) {
                    // 边引用了不存在的节点 → 跳过
                    log.debug("edge 引用了未注册节点: from={}, to={}", fromLocalId, toLocalId);
                    continue;
                }

                if (relation.isEmpty()) {
                    relation = "relates";
                }
                kg.insertEdge(fromId, toId, relation, cardId, origin.isEmpty() ? "dialogue" : origin, 1.0);
            }
        }

        // 第三遍：bump 快照 version（不重建 payload）
        kg.bumpSnapshotVersion(sourceId);

        int nodeCount = localToDbId.size();
        log.info("KG 增量写入完成: cardId={}, sourceId={}, 节点={}, 边={}",
                cardId, sourceId, nodeCount, rawEdges != null ? rawEdges.size() : 0);
        return nodeCount;
    }

    // ── M3 删除路径 ────────────────────────────────────────────────

    /**
     * 硬删一张卡片的 KG 级联清理：card_node → edge → 孤立节点 → bump 快照。
     *
     * <p>软删卡片不调这个——卡片还在 cards 表里，QueryService JOIN 已过滤 deleted_at，
     * 软删卡的节点只是暂时不出现在脉络图里，恢复后自然回来。
     * 只有真删（DELETE FROM cards）才调这个。</p>
     */
    public void purgeCardImpact(long cardId, long sourceId) {
        kg.deleteCardNodeByCardId(cardId);
        kg.deleteEdgeByCardId(cardId);
        int orphans = kg.deleteOrphanNodes();
        kg.bumpSnapshotVersion(sourceId);
        log.info("KG 卡片清理完成: cardId={}, sourceId={}, 孤立节点={}", cardId, sourceId, orphans);
    }

    /**
     * 硬删整个资料的 KG 清理（按 sourceId 批量）。
     */
    public void purgeSourceImpact(long sourceId) {
        int orphans = kg.purgeBySource(sourceId);
        kg.bumpSnapshotVersion(sourceId);
        log.info("KG 资料清理完成: sourceId={}, 孤立节点={}", sourceId, orphans);
    }

    // ── 私有解析 ────────────────────────────────────────────────────

    /** 从 mind 对象里取 nodes 列表：优先 network.nodes，其次顶层 nodes。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractNodes(Map<String, Object> mind) {
        // 路径 1: mind.network.nodes
        Object network = mind.get("network");
        if (network instanceof Map) {
            Object nodes = ((Map<String, Object>) network).get("nodes");
            if (nodes instanceof List) {
                return asNodeList((List<Object>) nodes);
            }
        }
        // 路径 2: mind.nodes（扁平）
        Object nodes = mind.get("nodes");
        if (nodes instanceof List) {
            return asNodeList((List<Object>) nodes);
        }
        return null;
    }

    /** 从 mind 对象里取 edges 列表：优先 network.edges，其次顶层 edges。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractEdges(Map<String, Object> mind) {
        Object network = mind.get("network");
        if (network instanceof Map) {
            Object edges = ((Map<String, Object>) network).get("edges");
            if (edges instanceof List) {
                return asEdgeList((List<Object>) edges);
            }
        }
        Object edges = mind.get("edges");
        if (edges instanceof List) {
            return asEdgeList((List<Object>) edges);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asNodeList(List<Object> raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : raw) {
            if (o instanceof Map) {
                result.add((Map<String, Object>) o);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asEdgeList(List<Object> raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : raw) {
            if (o instanceof Map) {
                result.add((Map<String, Object>) o);
            }
        }
        return result;
    }
}

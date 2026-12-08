package com.yanmo.app.api.dto;

import java.util.List;
import java.util.Map;

/**
 * 子图完整视图：节点 + 边 + 锚点。
 *
 * <h2>快照懒重建</h2>
 * <p>首次查询 / 版本不一致时，后端从 kg_* 表聚合重建 JSON blob 并写入 kg_snapshot；
 * 版本一致时直接返回缓存（stale-while-revalidate）。</p>
 *
 * <h2>anchors 结构</h2>
 * <p>{@code nodeId → List<NodeAnchorView>}：每个节点出现在哪些卡片、哪些页码、
 * 哪个块锚点。前端点击节点时从 anchors 取出出处列表展示。</p>
 */
public record SubGraphView(
        long sourceId,
        int version,
        List<SubGraphNodeView> nodes,
        List<SubGraphEdgeView> edges,
        Map<Long, List<NodeAnchorView>> anchors
) {

    /** 空态：文档无卡片 / 无有效 KG 数据。 */
    public static SubGraphView empty(long sourceId) {
        return new SubGraphView(sourceId, 0, List.of(), List.of(), Map.of());
    }
}

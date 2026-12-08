package com.yanmo.app.api.dto;

/**
 * 节点锚点出处（kg_card_node → 前端点击跳转阅读器）。
 *
 * <p>为什么 blockAnchor 允许 null？卡片未绑定锚点时只回退页码定位，
 * 这是 M2 就支持的降级路径（spec REQ-KG-06）。</p>
 */
public record NodeAnchorView(
        long cardId,
        int page,
        Integer blockAnchor
) {
}

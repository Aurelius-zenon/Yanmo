package com.yanmo.app.api.dto;

/**
 * 子图边视图（kg_edge → 前端渲染连线）。
 */
public record SubGraphEdgeView(
        long from,
        long to,
        String relation,
        long cardId
) {
}

package com.yanmo.app.api.dto;

import java.util.List;

/**
 * 子图节点视图（kg_node → 前端渲染）。
 */
public record SubGraphNodeView(
        long id,
        String label,
        String kind
) {
}

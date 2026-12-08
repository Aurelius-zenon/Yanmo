package com.yanmo.app.api.dto;

import com.yanmo.app.domain.FeynmanTurnRow;

/**
 * 单轮问答视图（内部读接口与前端旧谈载入共用）。
 *
 * <p>字段名与 Python {@code /feynman/history} 的 rounds 保持接近，
 * 让前端渲染历史轮次时可以复用实时对话的同一套渲染函数。</p>
 */
public record FeynmanTurnView(
        int seq,
        String question,
        String answer,
        String createdAt
) {

    public static FeynmanTurnView of(FeynmanTurnRow row) {
        return new FeynmanTurnView(row.seq(), row.question(), row.answer(), row.createdAt());
    }
}

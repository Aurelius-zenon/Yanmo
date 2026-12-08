package com.yanmo.app.api.dto;

import com.yanmo.app.domain.FeynmanSessionRow;

/**
 * 一段旧谈的列表视图（右栏「旧谈 · 本卷」用）。
 *
 * <p>为什么把 page 单独给出、而不是让前端从 threadId 里 split？
 * 前端点击时需要先跳到该页再载入轮次；从字符串里解析页码属于「隐含协议」，
 * 一旦 threadId 规则调整（例如加版本号），解析就会静默失败。显式字段更稳。</p>
 */
public record FeynmanSessionView(
        String threadId,
        long sourceId,
        int page,
        String title,
        int turnCount,
        String lastAt,
        String createdAt
) {

    public static FeynmanSessionView of(FeynmanSessionRow row) {
        return new FeynmanSessionView(
                row.threadId(), row.sourceId(), row.page(), row.title(),
                row.turnCount(), row.lastAt(), row.createdAt());
    }
}

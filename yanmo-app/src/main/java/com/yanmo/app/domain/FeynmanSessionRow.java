package com.yanmo.app.domain;

/**
 * 一段费曼会话（{@code feynman_session} 的一行）。
 *
 * <p>为什么 threadId 就是「资料 + 页」？
 * 前端右栏按页展示旧谈，用户对「这一页聊过什么」有直觉；
 * 同一资料同一页只保留一段会话，点开即可接着上次的话头继续，
 * 不会出现「同一页五段互不相干的对话」这种选择困难。</p>
 *
 * @param threadId  会话标识，形如 {@code feynman:{sourceId}:{page}}
 * @param sourceId  资料 id（freechat 为 0）
 * @param page      页码（与阅读器一致，从 0 开始）
 * @param title     首问摘要（列表展示用，≤24 字；首轮写入后不再覆盖）
 * @param turnCount 已落库轮数，由 {@code feynman_turn} 实际行数回算
 * @param lastAt    最后一次落轮时间（列表排序依据）
 * @param createdAt 首次落轮时间
 */
public record FeynmanSessionRow(
        String threadId,
        long sourceId,
        int page,
        String title,
        int turnCount,
        String lastAt,
        String createdAt
) {
}

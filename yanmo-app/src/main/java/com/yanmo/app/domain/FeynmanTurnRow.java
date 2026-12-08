package com.yanmo.app.domain;

/**
 * 费曼会话中的一轮问答（{@code feynman_turn} 的一行）。
 *
 * <p>为什么 seq 不直接用自增 id？
 * 自增 id 是「落库顺序」，而前端看到的是「第几轮」——两者在重复提交、
 * 冷启动回填时并不一致。seq 由会话内人类消息序号决定，
 * 配合 {@code UNIQUE(thread_id, seq)} 让重试天然幂等。</p>
 *
 * @param seq       轮次序号，从 1 开始
 * @param question  用户提问原文（超长已截断）
 * @param answer    模型完整回答（超长已截断）
 * @param createdAt 落库时间
 */
public record FeynmanTurnRow(
        int seq,
        String question,
        String answer,
        String createdAt
) {
}

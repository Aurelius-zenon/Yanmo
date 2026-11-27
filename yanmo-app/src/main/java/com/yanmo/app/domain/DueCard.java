package com.yanmo.app.domain;

/**
 * 待复习卡片（reviews 待办 JOIN cards JOIN sources 的结果）。
 *
 * <p>为什么一次 JOIN 取全？
 * 复习页要显示“正面 + 章节 + 出自哪本书”，如果先查 reviews 再逐条查 cards，
 * 就是典型的 N+1 查询（N 条待办 = N+1 次数据库往返）。</p>
 *
 * @param reviewId    复习记录 id
 * @param cardId      卡片 id
 * @param scheduledAt 计划复习时间
 * @param front       正面
 * @param back        背面
 * @param chapter     章节
 * @param cardType    卡片类型
 * @param sourceId    资料 id（用于“跳回原文”）
 * @param pageNumber  页码
 * @param sourceTitle 资料标题
 * @param subject     资料科目（复习页的彩色标签来自这里）
 * @param contextSnippet 卡片出处上下文（cards.context_snippet，可为空）
 * @param favorite   是否已收藏（收匣）
 */
public record DueCard(
        long reviewId,
        long cardId,
        String scheduledAt,
        String front,
        String back,
        String chapter,
        String cardType,
        long sourceId,
        int pageNumber,
        String sourceTitle,
        String subject,
        String contextSnippet,
        boolean favorite
) {
}

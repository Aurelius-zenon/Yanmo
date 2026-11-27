package com.yanmo.app.api.dto;

import com.yanmo.app.domain.CardRow;
import com.yanmo.app.domain.DueCard;

/**
 * 卡片视图（对外 JSON 形状，对应契约 {@code Card}）。
 *
 * <p>为什么不直接把 {@code CardRow} 返回给前端？
 * 行对象包含内部字段（space_id 等），直接返回会把数据库结构变成 API 契约；
 * 一旦要改表就得改接口。视图对象是一层“防耦合的膜”。</p>
 */
public record CardView(
        long id,
        long sourceId,
        String chapter,
        String cardType,
        String front,
        String back,
        int pageNumber,
        String due,
        String subject,
        String sourceTitle,
        String contextSnippet,
        boolean favorite
) {

    /** 卡片列表/检索路径：行对象没有科目与上下文，留空即可。 */
    public static CardView of(CardRow row) {
        return new CardView(row.id(), row.sourceId(), row.chapter(), row.cardType(),
                row.front(), row.back(), row.pageNumber(), row.due(),
                null, null, null, row.favorite());
    }

    /** 待复习路径：一次 JOIN 把科目、标题、上下文都带出来，复习页直接渲染。 */
    public static CardView of(DueCard due) {
        return new CardView(due.cardId(), due.sourceId(), due.chapter(), due.cardType(),
                due.front(), due.back(), due.pageNumber(), due.scheduledAt(),
                due.subject(), due.sourceTitle(), due.contextSnippet(), due.favorite());
    }
}

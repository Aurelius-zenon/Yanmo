package com.yanmo.app.domain;

/**
 * 卡片行（对应 app.db 的 {@code cards} 表 + 待复习时间）。
 *
 * <p>字段名与 {@code contracts/openapi-app.yaml · Card} 对齐：
 * 数据库里的 snake_case 在仓储层统一翻译成 camelCase，对外不再暴露列名。</p>
 *
 * @param id        卡片 id
 * @param sourceId  所属资料 id
 * @param chapter   章节
 * @param cardType  类型：feynman / concept / theorem ...
 * @param front     正面（问题）
 * @param back      背面（答案）
 * @param pageNumber 出处页码（0 表示无）
 * @param due       下次到期时间；null 表示没有待复习排程
 * @param favorite  是否已收藏（收匣）
 */
public record CardRow(
        long id,
        long sourceId,
        String chapter,
        String cardType,
        String front,
        String back,
        int pageNumber,
        String due,
        boolean favorite
) {
}

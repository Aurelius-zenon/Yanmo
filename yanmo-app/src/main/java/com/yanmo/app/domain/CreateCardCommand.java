package com.yanmo.app.domain;

/**
 * “创建卡片”命令：领域服务的输入。
 *
 * @param front          正面（问题/概念）
 * @param back           背面（解释/答案）
 * @param chapter        章节（可空，落库时补“未分类”）
 * @param sourceId       所属资料
 * @param page           出处页码
 * @param cardType       卡片类型（费曼卡片固定 feynman）
 * @param idempotencyKey 幂等键（由 Python 按“会话+轮次+确认内容”算出）
 */
public record CreateCardCommand(
        String front,
        String back,
        String chapter,
        long sourceId,
        int page,
        String cardType,
        String idempotencyKey,
        /**
         * 可选：凝神 mind JSON 对象（来自 condense-mind-card spec）。
         * null 时 KnowledgeGraphService 自动跳过 KG 写入。
         */
        Object mind
) {

    /** 兼容旧调用（不带 mind）。 */
    public CreateCardCommand(String front, String back, String chapter, long sourceId,
                             int page, String cardType, String idempotencyKey) {
        this(front, back, chapter, sourceId, page, cardType, idempotencyKey, null);
    }
}

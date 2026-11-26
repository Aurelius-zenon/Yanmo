package com.yanmo.app.domain;

/**
 * 创建卡片的结果（对应契约 {@code CreateCardResult}）。
 *
 * @param cardId  卡片 id（新建或幂等命中的既有卡）
 * @param created true=本次新建；false=命中幂等键，返回既有卡
 */
public record CreateCardResult(long cardId, boolean created) {
}

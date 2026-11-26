package com.yanmo.app.domain;

/**
 * 复习结果（对应契约 {@code ReviewResult}）。
 *
 * @param cardId     卡片 id
 * @param due        下次到期时间（本地 ISO 字符串，直接可显示）
 * @param stability  新的稳定性（天）
 * @param difficulty 新的难度（1~10）
 */
public record ReviewResult(long cardId, String due, double stability, double difficulty) {
}

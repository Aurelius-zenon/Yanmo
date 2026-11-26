package com.yanmo.app.domain;

/**
 * 最近一次“已完成”的复习记录（计算 FSRS 的输入）。
 *
 * @param reviewedAt 复习时间（本地 ISO 字符串）
 * @param stability  FSRS 稳定性（天）
 * @param difficulty FSRS 难度（1~10）
 * @param fsrsState  FSRS 卡片状态的 JSON（与 py-fsrs {@code Card.to_dict()} 同构）
 */
public record LatestReview(String reviewedAt, double stability, double difficulty, String fsrsState) {
}

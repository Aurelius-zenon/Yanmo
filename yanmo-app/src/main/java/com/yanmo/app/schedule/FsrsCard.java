package com.yanmo.app.schedule;

import java.time.Instant;

/**
 * FSRS 卡片状态（不可变）。
 *
 * <p>字段与 py-fsrs {@code Card} 一一对应，因为 {@code reviews.fsrs_state}
 * 里存的就是 {@code Card.to_dict()} 的 JSON —— 两端的“内存模型”必须同构，
 * 否则 Java 写进去的状态 Python 读不出来（反之亦然）。</p>
 *
 * <p>为什么用 record？
 * 调度是纯函数：给定旧状态 + 评分 + 时间 → 新状态。
 * 不可变对象让“旧状态被意外改写”这种 bug 从根上不可能发生。</p>
 *
 * @param cardId    卡片 id（app.db 的 cards.id）
 * @param state     状态码：1=Learning 2=Review 3=Relearning
 * @param step      学习步下标；Review 态为 null
 * @param stability 稳定性（天）：记忆能保持多久
 * @param difficulty 难度（1~10）
 * @param due       下次到期时刻（UTC）
 * @param lastReview 上次复习时刻（UTC）；从未复习为 null
 */
public record FsrsCard(
        long cardId,
        int state,
        Integer step,
        Double stability,
        Double difficulty,
        Instant due,
        Instant lastReview
) {

    /** 全新卡片：Learning / step 0 / 无历史。等价于 Python 的 {@code Card(card_id=...)}。 */
    public static FsrsCard newCard(long cardId, Instant now) {
        return new FsrsCard(cardId, FsrsState.LEARNING.code(), 0, null, null, now, null);
    }

    public FsrsState stateEnum() {
        return FsrsState.fromCode(state);
    }
}

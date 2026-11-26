package com.yanmo.app.domain;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.schedule.FsrsCard;
import com.yanmo.app.schedule.FsrsScheduler;
import com.yanmo.app.schedule.FsrsStateCodec;
import com.yanmo.app.schedule.Rating;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 复习用例：读旧状态 → FSRS 计算 → 写新记录。
 *
 * <h2>为什么“先写一条未完成记录，再在评分时写完成记录”？</h2>
 * <p>这样“待复习列表”可以直接用 {@code reviewed_at IS NULL} 过滤，
 * 不需要额外维护一张“待办表”；而历史记录天然按时间追加，不会被覆盖。
 * 代价是每张卡在任意时刻只应有一条“未完成”记录——由 {@link ReviewRepository}
 * 的插入时机（新卡入队时插一条）保证。</p>
 *
 * <h2>时间的两套表示</h2>
 * <ul>
 *   <li>FSRS 计算用 {@link Instant}（绝对时刻，UTC），保证跨时区一致；</li>
 *   <li>落库用本地 ISO 字符串，与 Python 侧历史数据保持同构。</li>
 * </ul>
 */
@Service
public class ReviewService {

    private final ReviewRepository reviews;
    private final CardRepository cards;
    private final FsrsScheduler scheduler;

    public ReviewService(ReviewRepository reviews, CardRepository cards, FsrsScheduler scheduler) {
        this.reviews = reviews;
        this.cards = cards;
        this.scheduler = scheduler;
    }

    /**
     * 提交一次复习评分。
     *
     * @param cardId    卡片 id
     * @param ratingCode 1=Again 2=Hard 3=Good 4=Easy
     * @param elapsedMs 作答耗时（毫秒），仅供统计，不参与 FSRS 计算
     */
    @Transactional
    public ReviewResult submit(long cardId, int ratingCode, int elapsedMs) {
        if (ratingCode < 1 || ratingCode > 4) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "rating 必须是 1~4");
        }
        cards.find(cardId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "卡片不存在：" + cardId));

        // 旧状态：有历史就读 fsrs_state；没有就当全新卡（Learning / 无 S、D）
        FsrsCard previous = reviews.latestCompleted(cardId)
                .map(latest -> FsrsStateCodec.fromJson(latest.fsrsState(), cardId))
                .orElseGet(() -> FsrsCard.newCard(cardId, Instant.now()));

        Instant now = Instant.now();
        FsrsCard next = scheduler.review(previous, Rating.fromCode(ratingCode), now);

        // 对外/入库都用本地时间：用户看到的“明天 08:00 到期”应该是本地 08:00
        String dueLocal = Times.toLocalIso(LocalDateTime.ofInstant(next.due(), ZoneId.systemDefault()));
        String reviewedAtLocal = Times.toLocalIso(LocalDateTime.ofInstant(now, ZoneId.systemDefault()));

        reviews.completeAndScheduleNext(cardId, ratingCode, reviewedAtLocal, dueLocal,
                next.stability(), next.difficulty(), Math.max(elapsedMs, 0),
                FsrsStateCodec.toJson(next));

        return new ReviewResult(cardId, dueLocal, next.stability(), next.difficulty());
    }
}

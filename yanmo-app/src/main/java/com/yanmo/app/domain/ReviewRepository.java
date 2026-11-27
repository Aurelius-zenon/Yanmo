package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 复习仓储（{@code reviews} 表）。
 *
 * <h2>数据模型（沿用 Python 侧约定）</h2>
 * <p>reviews 表既存“待办”也存“历史”，靠 {@code reviewed_at} 是否为空区分：
 * <ul>
 *   <li>待办：新卡落库时插入一条 {@code rating=-1, reviewed_at=NULL}，
 *       表示“这张卡还没复习过，等用户来”；</li>
 *   <li>历史：每次评分插入一条 {@code reviewed_at=now}，携带 FSRS 的
 *       stability / difficulty / fsrs_state（下一次计算要用它）。</li>
 * </ul>
 * 这样“待复习列表”和“复习历史”是同一张表的两个视图，不用两份数据保持同步。</p>
 */
@Repository
public class ReviewRepository {

    private static final RowMapper<DueCard> DUE_MAPPER = (rs, rowNum) -> new DueCard(
            rs.getLong("review_id"),
            rs.getLong("card_id"),
            rs.getString("scheduled_at"),
            rs.getString("front"),
            rs.getString("back"),
            rs.getString("chapter"),
            rs.getString("card_type"),
            rs.getLong("source_id"),
            rs.getInt("page_number"),
            rs.getString("source_title"),
            rs.getString("subject"),
            rs.getString("context_snippet"),
            rs.getBoolean("favorite")
    );

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public ReviewRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 新卡入队：插入一条“未复习”的待办。 */
    public void insertPending(long cardId) {
        insertPendingAt(cardId, Times.nowLocalIso());
    }

    /** 按指定计划时间插入待办（复习完成后排下一次）。 */
    public void insertPendingAt(long cardId, String scheduledAt) {
        guard.requireReady();
        jdbc.update("""
                INSERT INTO reviews
                    (card_id, rating, scheduled_at, reviewed_at, stability, difficulty,
                     elapsed_ms, space_id, fsrs_state)
                VALUES (?, -1, ?, NULL, 0, 0, 0, 'default', '')
                """, cardId, scheduledAt);
    }

    /**
     * 完成“当前这条待办”并排下一次。
     *
     * <h2>为什么是 UPDATE 而不是 INSERT 一条新历史</h2>
     * <p>Python 侧旧实现是“每次评分 INSERT 一条已完成记录”，但那条
     * {@code reviewed_at IS NULL} 的待办行永远留着 —— 结果是这张卡在
     * “待复习”里永不消失，会被反复复习。
     * Java 侧把一轮复习建模成“一条记录的生命周期”：
     * <pre>
     *   建卡：INSERT (reviewed_at=NULL, scheduled_at=now)      ← 待办
     *   评分：UPDATE 该行 (rating/reviewed_at/S/D/fsrs_state)  ← 历史
     *         INSERT 新行 (reviewed_at=NULL, scheduled_at=due) ← 下一次待办
     * </pre>
     * 这样“任意时刻每张卡最多一条待办”成为不变式，
     * {@code /api/cards/due} 的口径也就自洽了。</p>
     *
     * @return 实际完成的历史记录对应的 reviewed_at（用于返回给前端）
     */
    public void completeAndScheduleNext(long cardId, int rating, String reviewedAt, String nextDue,
                                        double stability, double difficulty, int elapsedMs, String fsrsState) {
        guard.requireReady();
        int updated = jdbc.update("""
                UPDATE reviews
                   SET rating=?, reviewed_at=?, stability=?, difficulty=?, elapsed_ms=?, fsrs_state=?
                 WHERE id = (
                     SELECT id FROM reviews
                      WHERE card_id=? AND reviewed_at IS NULL
                      ORDER BY scheduled_at DESC
                      LIMIT 1
                 )
                """, rating, reviewedAt, stability, difficulty, elapsedMs, fsrsState, cardId);

        if (updated == 0) {
            // 历史数据可能没有待办行（例如由旧脚本写入），补一条已完成记录
            insertCompleted(cardId, rating, reviewedAt, reviewedAt, stability, difficulty, elapsedMs, fsrsState);
        }
        insertPendingAt(cardId, nextDue);
    }

    /** 最近一次“已完成”的复习（FSRS 计算的状态来源）。 */
    public Optional<LatestReview> latestCompleted(long cardId) {
        guard.requireReady();
        return jdbc.query("""
                SELECT reviewed_at, stability, difficulty, fsrs_state
                  FROM reviews
                 WHERE card_id=? AND reviewed_at IS NOT NULL
                 ORDER BY reviewed_at DESC
                 LIMIT 1
                """, (rs, rowNum) -> new LatestReview(
                rs.getString("reviewed_at"),
                rs.getDouble("stability"),
                rs.getDouble("difficulty"),
                rs.getString("fsrs_state")
        ), cardId).stream().findFirst();
    }

    /** 写入一条已完成复习。 */
    public void insertCompleted(long cardId, int rating, String scheduledAt, String reviewedAt,
                                double stability, double difficulty, int elapsedMs, String fsrsState) {
        guard.requireReady();
        jdbc.update("""
                INSERT INTO reviews
                    (card_id, rating, scheduled_at, reviewed_at, stability, difficulty,
                     elapsed_ms, space_id, fsrs_state)
                VALUES (?,?,?,?,?,?,?, 'default', ?)
                """, cardId, rating, scheduledAt, reviewedAt, stability, difficulty, elapsedMs, fsrsState);
    }

    /**
     * 待复习列表：取“未完成且已到期”的记录，按计划时间升序。
     *
     * @param asOf 截止时间（本地 ISO）；测试里传固定值即可消除“跑测试时刚好跨秒”的抖动
     */
    public List<DueCard> listDue(String asOf, int limit) {
        guard.requireReady();
        return jdbc.query("""
                SELECT r.id AS review_id, r.card_id, r.scheduled_at,
                       c.front, c.back, c.chapter, c.card_type,
                       c.source_id, c.page_number,
                       c.context_snippet, c.favorite,
                       s.title AS source_title, s.subject
                  FROM reviews r
                  JOIN cards c ON c.id = r.card_id
                  JOIN sources s ON s.id = c.source_id
                 WHERE r.reviewed_at IS NULL
                   AND r.scheduled_at <= ?
                   AND c.deleted_at IS NULL
                 ORDER BY r.scheduled_at
                 LIMIT ?
                """, DUE_MAPPER, asOf, limit);
    }
}

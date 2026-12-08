package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 费曼会话的读写（数据权威在 Java）。
 *
 * <p>为什么写轮次用 {@code INSERT OR IGNORE} 而不是「先查再插」？
 * 落轮是 AI 侧 fire-and-forget 的后台动作，网络抖动会导致同一轮被重发；
 * 「先查再插」在并发下仍然可能双写，而唯一键 + IGNORE 把幂等交给数据库，
 * 调用方无需关心重试时序。</p>
 *
 * <p>为什么 turn_count 要在写轮后回算，而不是 {@code +1}？
 * 后台重试、冷启动回填都可能乱序到达；回算永远等于真实行数，
 * 比「自增计数器」少一类越界/漂移的故障。</p>
 */
@Repository
public class FeynmanSessionRepository {

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public FeynmanSessionRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 按 threadId 查会话；不存在返回空。 */
    public Optional<FeynmanSessionRow> findSession(String threadId) {
        guard.requireReady();
        List<FeynmanSessionRow> rows = jdbc.query("""
                        SELECT thread_id, source_id, page, title, turn_count, last_at, created_at
                        FROM feynman_session
                        WHERE thread_id = ?
                        """,
                (rs, rowNum) -> new FeynmanSessionRow(
                        rs.getString("thread_id"),
                        rs.getLong("source_id"),
                        rs.getInt("page"),
                        rs.getString("title"),
                        rs.getInt("turn_count"),
                        rs.getString("last_at"),
                        rs.getString("created_at")),
                threadId);
        return rows.stream().findFirst();
    }

    /**
     * 写入或更新会话摘要。
     *
     * <p>title 用「已有非空则保留」的策略：首问摘要一旦确定就不再随新轮次改变，
     * 否则列表里的标题会随着对话推进不断跳变，历史条目看起来像换了一篇。</p>
     */
    public void upsertSession(FeynmanSessionRow row) {
        guard.requireReady();
        jdbc.update("""
                        INSERT INTO feynman_session
                            (thread_id, source_id, page, title, turn_count, last_at, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(thread_id) DO UPDATE SET
                            turn_count = excluded.turn_count,
                            last_at    = excluded.last_at,
                            title      = CASE
                                             WHEN feynman_session.title = '' THEN excluded.title
                                             ELSE feynman_session.title
                                         END
                        """,
                row.threadId(), row.sourceId(), row.page(), row.title(),
                row.turnCount(), row.lastAt(), row.createdAt());
    }

    /**
     * 追加一轮问答。
     *
     * @return {@code true} 表示这次真的插入了新行；{@code false} 表示
     *         {@code (thread_id, seq)} 已存在（重复提交/回填），本次无副作用
     */
    public boolean appendTurn(String threadId, int seq, String question, String answer, String createdAt) {
        guard.requireReady();
        return jdbc.update("""
                        INSERT OR IGNORE INTO feynman_turn
                            (thread_id, seq, question, answer, created_at)
                        VALUES (?, ?, ?, ?, ?)
                        """,
                threadId, seq, question, answer, createdAt) > 0;
    }

    /** 会话实际轮数（用于回算 turn_count，避免计数器漂移）。 */
    public int countTurns(String threadId) {
        guard.requireReady();
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM feynman_turn WHERE thread_id = ?", Integer.class, threadId);
        return count == null ? 0 : count;
    }

    /** 某会话全部轮次，按 seq 升序（冷启动回填与旧谈载入共用）。 */
    public List<FeynmanTurnRow> listTurns(String threadId) {
        guard.requireReady();
        return jdbc.query("""
                        SELECT seq, question, answer, created_at
                        FROM feynman_turn
                        WHERE thread_id = ?
                        ORDER BY seq ASC
                        """,
                (rs, rowNum) -> new FeynmanTurnRow(
                        rs.getInt("seq"),
                        rs.getString("question"),
                        rs.getString("answer"),
                        rs.getString("created_at")),
                threadId);
    }

    /** 某资料的会话列表，最近聊过的排前面（右栏「旧谈 · 本卷」用）。 */
    public List<FeynmanSessionRow> listBySource(long sourceId, int limit) {
        guard.requireReady();
        return jdbc.query("""
                        SELECT thread_id, source_id, page, title, turn_count, last_at, created_at
                        FROM feynman_session
                        WHERE source_id = ?
                        ORDER BY last_at DESC, thread_id DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> new FeynmanSessionRow(
                        rs.getString("thread_id"),
                        rs.getLong("source_id"),
                        rs.getInt("page"),
                        rs.getString("title"),
                        rs.getInt("turn_count"),
                        rs.getString("last_at"),
                        rs.getString("created_at")),
                sourceId, limit);
    }
}

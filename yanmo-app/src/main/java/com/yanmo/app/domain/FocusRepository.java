package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 专注时长统计。
 *
 * <p>数据来自表 {@code focus_sessions}（旧站的“燃香计时”写这张表，Java 复用同一份数据）。
 * 这里只做「按起始时间求和」，不解释时间语义——今天/本周/本月的边界由调用方传入 ISO 字符串，
 * 避免 Java 与 SQLite 各自处理时区导致口径漂移。</p>
 */
@Repository
public class FocusRepository {

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public FocusRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 起始时间不早于 {@code sinceIso} 的专注总毫秒数；没有记录时返回 0。 */
    public long sumSince(String sinceIso) {
        guard.requireReady();
        Long value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(duration_ms), 0) FROM focus_sessions WHERE started_at >= ?",
                Long.class, sinceIso);
        return value == null ? 0L : value;
    }

    /** 每日专注时长（毫秒），按 {@code started_at} 前 10 位的日期分组，升序。 */
    public List<DailyFocus> dailySince(String sinceIso) {
        guard.requireReady();
        return jdbc.query("""
                        SELECT substr(started_at, 1, 10) AS d, COALESCE(SUM(duration_ms), 0) AS ms
                        FROM focus_sessions
                        WHERE started_at >= ?
                        GROUP BY d
                        ORDER BY d ASC
                        """,
                (rs, rowNum) -> new DailyFocus(rs.getString("d"), rs.getLong("ms")),
                sinceIso);
    }

    public record DailyFocus(String date, long ms) {
    }
}

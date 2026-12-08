package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 阅读进度的读写。
 *
 * <p>为什么只有「读一行 / 写一行」两个动作？
 * 续读的语义是「最后位置」，历史轨迹没有产品需求；保留多行只会让查询变慢、
 * 还会引入「该信哪一行」的一致性问题。因此把 {@code source_id} 直接做主键。</p>
 */
@Repository
public class ReadingProgressRepository {

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public ReadingProgressRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    public Optional<ReadingProgressRow> find(long sourceId) {
        guard.requireReady();
        List<ReadingProgressRow> rows = jdbc.query("""
                        SELECT source_id, page_number, block_anchor, scroll_ratio, mode, updated_at
                        FROM reading_progress
                        WHERE source_id = ?
                        """,
                (rs, rowNum) -> new ReadingProgressRow(
                        rs.getLong("source_id"),
                        rs.getInt("page_number"),
                        rs.getInt("block_anchor"),
                        rs.getDouble("scroll_ratio"),
                        rs.getString("mode"),
                        rs.getString("updated_at")),
                sourceId);
        return rows.stream().findFirst();
    }

    /**
     * 写入或覆盖进度。
     *
     * <p>用 upsert 而不是「先查再决定 insert/update」：两件事合成一条语句，
     * 既少一次往返，也避免并发翻页时出现「都查不到 → 都插入」的主键冲突。</p>
     */
    public void upsert(ReadingProgressRow row) {
        guard.requireReady();
        jdbc.update("""
                        INSERT INTO reading_progress
                            (source_id, page_number, block_anchor, scroll_ratio, mode, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT(source_id) DO UPDATE SET
                            page_number  = excluded.page_number,
                            block_anchor = excluded.block_anchor,
                            scroll_ratio = excluded.scroll_ratio,
                            mode         = excluded.mode,
                            updated_at   = excluded.updated_at
                        """,
                row.sourceId(), row.pageNumber(), row.blockAnchor(),
                row.scrollRatio(), row.mode(), row.updatedAt());
    }
}

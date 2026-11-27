package com.yanmo.app.domain;

import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 自定义书签的读写。
 *
 * <p>为什么按 source 存锚点（block 下标）而不是页码？
 * 页码是前端按纸宽算出来的，换个窗口宽度就变了；块下标在正文不变时是稳定的，
 * 再配合 quote 原文，即便资料重导入导致下标位移也能按文字找回。</p>
 */
@Repository
public class BookmarkRepository {

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public BookmarkRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 按正文顺序（块下标升序）列出某篇资料的书签。 */
    public List<BookmarkRow> list(long sourceId) {
        guard.requireReady();
        return jdbc.query("""
                        SELECT id, source_id, anchor_idx, quote, title, created_at
                        FROM bookmarks
                        WHERE source_id = ?
                        ORDER BY anchor_idx ASC, id ASC
                        """,
                (rs, rowNum) -> new BookmarkRow(
                        rs.getLong("id"),
                        rs.getLong("source_id"),
                        rs.getInt("anchor_idx"),
                        rs.getString("quote"),
                        rs.getString("title"),
                        rs.getString("created_at")),
                sourceId);
    }

    public long create(long sourceId, int anchorIdx, String quote, String title) {
        guard.requireReady();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        String now = LocalDateTime.now().toString();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO bookmarks (source_id, anchor_idx, quote, title, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, sourceId);
            ps.setInt(2, anchorIdx);
            ps.setString(3, quote == null ? "" : quote);
            ps.setString(4, title);
            ps.setString(5, now);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? -1 : key.longValue();
    }

    /** 改名；返回是否命中。 */
    public boolean rename(long id, String title) {
        guard.requireReady();
        return jdbc.update("UPDATE bookmarks SET title = ? WHERE id = ?", title, id) > 0;
    }

    public boolean delete(long id) {
        guard.requireReady();
        return jdbc.update("DELETE FROM bookmarks WHERE id = ?", id) > 0;
    }
}

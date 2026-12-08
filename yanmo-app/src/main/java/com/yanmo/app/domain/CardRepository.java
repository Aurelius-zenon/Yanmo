package com.yanmo.app.domain;

import com.yanmo.app.db.ChineseTokenizer;
import com.yanmo.app.db.DatabaseGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * 卡片仓储：{@code cards} 主表 + {@code cards_fts} 全文索引。
 *
 * <p><b>关键约束</b>：两张表必须一起写。
 * cards_fts 是“手工维护”的 FTS5 虚拟表（没有触发器），
 * 只插 cards 不插 FTS，卡片就会“存在于数据库但搜不到”——
 * 这类 bug 不会报错，只会让用户觉得“搜索坏了”。</p>
 */
@Repository
public class CardRepository {

    /**
     * 统一的查询列 + 待复习时间子查询。
     * 待复习时间取“最近一条未完成复习”的计划时间，语义与 Python 侧一致。
     */
    private static final String SELECT_CARD = """
            SELECT c.id, c.source_id, c.chapter, c.card_type, c.front, c.back, c.page_number, c.favorite,
                   (SELECT r.scheduled_at FROM reviews r
                     WHERE r.card_id = c.id AND r.reviewed_at IS NULL
                     ORDER BY r.scheduled_at LIMIT 1) AS due
              FROM cards c
            """;

    private static final RowMapper<CardRow> MAPPER = (rs, rowNum) -> new CardRow(
            rs.getLong("id"),
            rs.getLong("source_id"),
            rs.getString("chapter"),
            rs.getString("card_type"),
            rs.getString("front"),
            rs.getString("back"),
            rs.getInt("page_number"),
            rs.getString("due"),
            rs.getBoolean("favorite")
    );

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public CardRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /**
     * 插入卡片并同步全文索引，返回新卡片 id。
     *
     * <p>为什么要 {@link KeyHolder} 而不是 {@code SELECT last_insert_rowid()}？
     * 后者依赖“同一个连接”，在连接池/多线程下可能拿到别的插入 id。
     * JDBC 标准做法是让驱动回传生成键，SQLite 驱动支持良好。</p>
     */
    public long insert(long sourceId, String chapter, String cardType,
                       String front, String back, int pageNumber, String contextSnippet) {
        guard.requireReady();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO cards
                        (source_id, chapter, card_type, front, back,
                         page_number, context_snippet, space_id, created_at)
                    VALUES (?,?,?,?,?,?,?, 'default', ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, sourceId);
            ps.setString(2, chapter);
            ps.setString(3, cardType);
            ps.setString(4, front);
            ps.setString(5, back);
            ps.setInt(6, pageNumber);
            ps.setString(7, contextSnippet == null ? "" : contextSnippet);
            ps.setString(8, Times.nowLocalIso());
            return ps;
        }, keyHolder);

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入卡片失败：数据库未返回主键");
        }
        long cardId = key.longValue();
        insertFts(cardId, front, back, chapter);
        return cardId;
    }

    /** 同步写入 FTS 索引（内容先做中文 n-gram 切分）。 */
    public void insertFts(long cardId, String front, String back, String chapter) {
        jdbc.update("INSERT INTO cards_fts(rowid, front, back, chapter) VALUES (?,?,?,?)",
                cardId,
                ChineseTokenizer.forIndex(front),
                ChineseTokenizer.forIndex(back),
                ChineseTokenizer.forIndex(chapter));
    }

    public Optional<CardRow> find(long id) {
        guard.requireReady();
        return jdbc.query(SELECT_CARD + " WHERE c.id=?", MAPPER, id).stream().findFirst();
    }

    /**
     * 按资料列卡片；{@code cardType} 为空表示不按类型过滤。
     */
    public List<CardRow> listBySource(long sourceId, String cardType, int limit) {
        guard.requireReady();
        if (cardType == null || cardType.isBlank()) {
            return jdbc.query(SELECT_CARD + " WHERE c.source_id=? AND c.deleted_at IS NULL ORDER BY c.chapter, c.id LIMIT ?",
                    MAPPER, sourceId, limit);
        }
        return jdbc.query(SELECT_CARD + " WHERE c.source_id=? AND c.card_type=? AND c.deleted_at IS NULL ORDER BY c.chapter, c.id LIMIT ?",
                MAPPER, sourceId, cardType, limit);
    }

    /**
     * FTS5 全文检索。
     *
     * <p>注意 {@code WHERE cards_fts MATCH ?} 里的表名不能换成别名：
     * FTS5 的 MATCH 左操作数必须是虚拟表本身，用别名会报 "no such column"。</p>
     */
    public List<CardRow> search(String rawQuery, int limit) {
        guard.requireReady();
        String match = ChineseTokenizer.forQuery(rawQuery);
        if (match == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT c.id, c.source_id, c.chapter, c.card_type, c.front, c.back, c.page_number, c.favorite,
                       (SELECT r.scheduled_at FROM reviews r
                         WHERE r.card_id = c.id AND r.reviewed_at IS NULL
                         ORDER BY r.scheduled_at LIMIT 1) AS due
                  FROM cards_fts
                  JOIN cards c ON c.id = cards_fts.rowid
                 WHERE cards_fts MATCH ?
                   AND c.deleted_at IS NULL
                 ORDER BY rank
                 LIMIT ?
                """, MAPPER, match, limit);
    }

    // ── 收匣：收藏 / 软删除 / 恢复 / 废纸篓 ─────────────────────────

    public void setFavorite(long id, boolean favorite) {
        guard.requireReady();
        jdbc.update("UPDATE cards SET favorite=? WHERE id=?", favorite ? 1 : 0, id);
    }

    public void softDelete(long id, String deletedAt) {
        guard.requireReady();
        jdbc.update("UPDATE cards SET deleted_at=? WHERE id=?", deletedAt, id);
    }

    public void restore(long id) {
        guard.requireReady();
        jdbc.update("UPDATE cards SET deleted_at=NULL WHERE id=?", id);
    }

    /** 真删（不经过废纸篓）——硬删时先查 sourceId 返回给调用方级联清理 KG。 */
    public Long hardDelete(long id) {
        guard.requireReady();
        List<Long> rows = jdbc.query(
                "SELECT source_id FROM cards WHERE id=?",
                (rs, rowNum) -> rs.getLong("source_id"), id);
        if (rows.isEmpty()) return null;
        Long sourceId = rows.get(0);
        jdbc.update("DELETE FROM cards WHERE id=?", id);
        // 同步删 FTS 索引行（rowid = card id）
        jdbc.update("DELETE FROM cards_fts WHERE rowid=?", id);
        return sourceId;
    }

    /** 废纸篓里的卡片；用正面文字当标题。 */
    public List<TrashRow> listTrash() {
        guard.requireReady();
        return jdbc.query("""
                SELECT id, front AS title, deleted_at
                  FROM cards
                 WHERE deleted_at IS NOT NULL
                 ORDER BY deleted_at DESC
                """, (rs, rowNum) -> new TrashRow(
                rs.getLong("id"), rs.getString("title"), rs.getString("deleted_at")));
    }
}

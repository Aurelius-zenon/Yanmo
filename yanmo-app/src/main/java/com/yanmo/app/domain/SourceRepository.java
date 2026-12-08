package com.yanmo.app.domain;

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
 * 资料仓储（{@code sources} 表）。
 *
 * <p>为什么用 JdbcTemplate 而不是 JPA？
 * app.db 的表结构由 Python 侧定义（snake_case、部分字段是“历史遗留”），
 * JPA 的实体映射要额外维护一套“注解版 schema”，一旦两侧不一致就会在运行期炸。
 * 手写 SQL 虽然啰嗦，但和数据库真实结构是一一对应的——对学习项目反而更透明。</p>
 *
 * <p>读多写少：{@code list}/{@code find}/{@code exists} 给页面与 AI 索引用；
 * 唯一的写入口 {@link #create} 留给 Java 导入流程——契约规定 app.db 的唯一写者是 Java，
 * 所以“新增一份资料”必须经过这里，AI 不能直连写库。</p>
 */
@Repository
public class SourceRepository {

    private static final String COLUMNS = "id, path, title, subject, page_count, imported_at, favorite";

    private static final RowMapper<SourceRow> MAPPER = (rs, rowNum) -> new SourceRow(
            rs.getLong("id"),
            rs.getString("path"),
            rs.getString("title"),
            rs.getString("subject"),
            rs.getInt("page_count"),
            rs.getString("imported_at"),
            rs.getBoolean("favorite")
    );

    private final JdbcTemplate jdbc;
    private final DatabaseGuard guard;

    public SourceRepository(JdbcTemplate jdbc, DatabaseGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 资料列表；subject 为空表示不过滤。已移入废纸篓的资料不出现。 */
    public List<SourceRow> list(String subject) {
        guard.requireReady();
        if (subject == null || subject.isBlank()) {
            return jdbc.query("SELECT " + COLUMNS + " FROM sources WHERE deleted_at IS NULL ORDER BY imported_at DESC", MAPPER);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM sources WHERE deleted_at IS NULL AND subject=? ORDER BY imported_at DESC",
                MAPPER, subject);
    }

    public Optional<SourceRow> find(long id) {
        guard.requireReady();
        return jdbc.query("SELECT " + COLUMNS + " FROM sources WHERE id=?", MAPPER, id)
                .stream().findFirst();
    }

    public boolean exists(long id) {
        guard.requireReady();
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, id);
        return count != null && count > 0;
    }

    /**
     * 插入一份资料，返回数据库生成的自增 id。
     *
     * <p>path 存的是“相对 data 目录”的相对路径（如 {@code imports/xxx.md}），
     * 与 {@code DocumentTextService} 的 {@code dataDir.resolve(path)} 解析规则对齐；
     * 这样同一份资料既能被阅读页读到，也能被 AI 建索引时回调取到全文。</p>
     *
     * @param path       相对 data 目录的文件路径
     * @param title      资料标题
     * @param subject    科目
     * @param pageCount  页数（markdown 恒为 1）
     * @param importedAt 导入时间（本地 ISO）
     * @return 新资料的自增 id
     */
    public long create(String path, String title, String subject, int pageCount, String importedAt) {
        guard.requireReady();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO sources (path, title, subject, page_count, space_id, imported_at)
                    VALUES (?, ?, ?, ?, 'default', ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, path);
            ps.setString(2, title);
            ps.setString(3, subject);
            ps.setInt(4, pageCount);
            ps.setString(5, importedAt);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入资料后未拿到自增 id");
        }
        return key.longValue();
    }

    // ── 收匣：收藏 / 软删除 / 恢复 / 废纸篓 ─────────────────────────

    public void setFavorite(long id, boolean favorite) {
        guard.requireReady();
        jdbc.update("UPDATE sources SET favorite=? WHERE id=?", favorite ? 1 : 0, id);
    }

    /**
     * 软删除资料：资料与其下所有未删除的卡片一起打上同一个时间戳。
     * 返回一并移入废纸篓的卡片数（前端确认文案要用）。
     */
    public int softDelete(long id, String deletedAt) {
        guard.requireReady();
        int cards = jdbc.update(
                "UPDATE cards SET deleted_at=? WHERE source_id=? AND deleted_at IS NULL", deletedAt, id);
        jdbc.update("UPDATE sources SET deleted_at=? WHERE id=? AND deleted_at IS NULL", deletedAt, id);
        return cards;
    }

    /** 恢复资料：只恢复与资料同一时刻被删除的卡片，避免误伤单独删掉的卡。 */
    public void restore(long id) {
        guard.requireReady();
        List<String> at = jdbc.queryForList(
                "SELECT deleted_at FROM sources WHERE id=? AND deleted_at IS NOT NULL", String.class, id);
        if (at.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE sources SET deleted_at=NULL WHERE id=?", id);
        jdbc.update("UPDATE cards SET deleted_at=NULL WHERE source_id=? AND deleted_at=?", id, at.get(0));
    }

    /** 废纸篓里的资料（30 天保留期由前端按 deleted_at 计算）。 */
    public List<TrashRow> listTrash() {
        guard.requireReady();
        return jdbc.query("""
                SELECT id, title, deleted_at
                  FROM sources
                 WHERE deleted_at IS NOT NULL
                 ORDER BY deleted_at DESC
                """, (rs, rowNum) -> new TrashRow(
                rs.getLong("id"), rs.getString("title"), rs.getString("deleted_at")));
    }

    /**
     * 真删整个资料：连同其下所有卡片一起物理删除（不走废纸篓）。
     *
     * <p>调用顺序很重要——必须先查 card ids，再删 FTS / reviews / cards / sources，
     * 这样即使中途回滚也不会留下悬挂引用。</p>
     *
     * @return 实际删除的卡片数；资料不存在时返回 -1
     */
    public int hardDelete(long sourceId) {
        guard.requireReady();
        Integer src = jdbc.queryForObject("SELECT COUNT(*) FROM sources WHERE id=?", Integer.class, sourceId);
        if (src == null || src == 0) return -1;

        // 先拿所有卡 id（包括软删的）
        List<Long> cardIds = jdbc.query(
                "SELECT id FROM cards WHERE source_id=?",
                (rs, rowNum) -> rs.getLong("id"), sourceId);

        // 级联删 FTS 索引（rowid = card id）
        if (!cardIds.isEmpty()) {
            var placeholders = cardIds.stream().map(id -> "?").collect(java.util.stream.Collectors.joining(","));
            jdbc.update("DELETE FROM cards_fts WHERE rowid IN (" + placeholders + ")", cardIds.toArray());
        }

        // 删 reviews / card_idempotency（都靠 card_id 外键）
        jdbc.update("DELETE FROM reviews WHERE card_id IN (SELECT id FROM cards WHERE source_id=?)", sourceId);
        jdbc.update("DELETE FROM card_idempotency WHERE card_id IN (SELECT id FROM cards WHERE source_id=?)", sourceId);

        // 删卡片本体 + 资料本体
        jdbc.update("DELETE FROM cards WHERE source_id=?", sourceId);
        jdbc.update("DELETE FROM sources WHERE id=?", sourceId);

        return cardIds.size();
    }
}

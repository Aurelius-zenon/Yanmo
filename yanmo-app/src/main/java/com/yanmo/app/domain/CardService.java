package com.yanmo.app.domain;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 卡片写入用例：幂等 + 事务 + 自动排程。
 *
 * <h2>为什么需要幂等键</h2>
 * <p>用户点“确认入匣”时，网络可能抖动：客户端重试、浏览器重复提交、
 * 甚至代理层自动重放，都会让同一个请求到达两次。
 * 如果不做幂等，用户会得到两张一模一样的卡片，复习时被同一个知识点“打两遍”。</p>
 *
 * <p>幂等键由调用方生成（Python：{@code sha256(threadId|轮次|front)}），
 * 含义是“这一次保存动作”。Java 侧额外记录内容哈希：
 * 同一个键但内容不同 → 说明调用方复用了键（bug），按契约返回 409 CONFLICT，
 * 让问题暴露出来，而不是悄悄覆盖。</p>
 *
 * <h2>事务边界</h2>
 * <p>一次保存要写三处：cards、cards_fts、card_idempotency，还要给新卡插一条待复习。
 * 任何一步失败都必须整体回滚，否则会出现“卡片存在但搜不到”“卡片存在但永远不复习”
 * 这类难以察觉的脏数据。</p>
 */
@Service
public class CardService {

    private final CardRepository cards;
    private final ReviewRepository reviews;
    private final SourceRepository sources;
    private final KnowledgeGraphService kg;
    private final JdbcTemplate jdbc;

    public CardService(CardRepository cards, ReviewRepository reviews,
                       SourceRepository sources, KnowledgeGraphService kg,
                       JdbcTemplate jdbc) {
        this.cards = cards;
        this.reviews = reviews;
        this.sources = sources;
        this.kg = kg;
        this.jdbc = jdbc;
    }

    @Transactional
    public CreateCardResult create(CreateCardCommand cmd) {
        if (cmd.idempotencyKey() == null || cmd.idempotencyKey().isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "缺少幂等键");
        }
        if (!sources.exists(cmd.sourceId())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "sourceId 不存在：" + cmd.sourceId());
        }

        String contentHash = hash(cmd);
        List<Map<String, Object>> hits = jdbc.queryForList(
                "SELECT card_id, content_hash FROM card_idempotency WHERE idem_key=?",
                cmd.idempotencyKey());
        if (!hits.isEmpty()) {
            Map<String, Object> row = hits.get(0);
            String existingHash = String.valueOf(row.get("content_hash"));
            if (!existingHash.equals(contentHash)) {
                throw new ApiException(ErrorCode.CONFLICT, "幂等键已被不同的卡片内容使用");
            }
            long existingCardId = ((Number) row.get("card_id")).longValue();
            return new CreateCardResult(existingCardId, false);
        }

        String chapter = (cmd.chapter() == null || cmd.chapter().isBlank()) ? "未分类" : cmd.chapter();
        String cardType = (cmd.cardType() == null || cmd.cardType().isBlank()) ? "feynman" : cmd.cardType();

        long cardId = cards.insert(cmd.sourceId(), chapter, cardType,
                cmd.front(), cmd.back(), cmd.page(), cmd.back());

        jdbc.update("INSERT INTO card_idempotency (idem_key, content_hash, card_id, created_at) VALUES (?,?,?,?)",
                cmd.idempotencyKey(), contentHash, cardId, Times.nowLocalIso());

        // 新卡立刻进入待复习队列（与 Python 侧 schedule_new_card 语义一致）
        reviews.insertPending(cardId);

        // ── KG 增量写入（同事务） ─────────────────────────────────────
        // mind 来自 condense-mind-card spec 的 network 部分；
        // Python 侧未实现凝神时 cmd.mind() 为 null，kgService 自动跳过。
        // 任何数据库层异常都会触发整体回滚（卡片 + KG 一起回滚），
        // 保证 REQ-KG-01 的「同事务」语义。
        if (cmd.mind() != null) {
            kg.incrementFromMind(cmd.mind(), cardId, cmd.sourceId(), cmd.page());
        }

        return new CreateCardResult(cardId, true);
    }

    // ── M3：硬删卡片 ──────────────────────────────────────────────

    /**
     * 真删一张卡片（不经过废纸篓）。
     *
     * <p>同事务级联清理：cards + FTS + reviews + card_idempotency → KG 五表。
     * 软删不动 KG（可恢复）；硬删彻底清理。</p>
     *
     * @return true 删成功；false 卡片不存在
     */
    @Transactional
    public boolean hardDelete(long cardId) {
        Long sourceId = cards.hardDelete(cardId);
        if (sourceId == null) return false;

        // 级联清理关联表
        jdbc.update("DELETE FROM reviews WHERE card_id=?", cardId);
        jdbc.update("DELETE FROM card_idempotency WHERE card_id=?", cardId);

        // KG 五表级联：card_node + edge + 孤立节点 + bump 快照
        kg.purgeCardImpact(cardId, sourceId);
        return true;
    }

    /**
     * 内容指纹：只要“用户最终确认要背的内容”有一处不同，哈希就不同。
     *
     * <p>用 \u0001 做分隔符，避免 ("ab","c") 与 ("a","bc") 这类拼接歧义。</p>
     */
    private String hash(CreateCardCommand cmd) {
        String joined = String.join("\u0001",
                nullToEmpty(cmd.front()),
                nullToEmpty(cmd.back()),
                nullToEmpty(cmd.chapter()),
                String.valueOf(cmd.sourceId()),
                String.valueOf(cmd.page()));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(joined.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 是 JDK 必备算法，走到这里说明运行环境被裁剪过
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}

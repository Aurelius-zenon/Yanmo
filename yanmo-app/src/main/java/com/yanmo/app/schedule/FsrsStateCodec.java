package com.yanmo.app.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code reviews.fsrs_state} 的 JSON 编解码 —— 与 py-fsrs 的 {@code Card.to_dict()} 同构。
 *
 * <p>落地格式（字段名必须逐字一致，否则 Python 读不出来）：</p>
 * <pre>
 * {"card_id":1,"state":1,"step":0,"stability":0.212,"difficulty":6.4133,
 *  "due":"2026-01-01T08:01:00+00:00","last_review":"2026-01-01T08:00:00+00:00"}
 * </pre>
 *
 * <p>时间统一输出为 <b>UTC + 显式偏移</b>（{@code +00:00}），
 * 因为 FSRS 的状态是“绝对时刻”，与用户所在时区无关；
 * 而 reviews 表的 scheduled_at / reviewed_at 仍是本地时间（见 {@code domain.Times}）。</p>
 */
public final class FsrsStateCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** {@code xxx} 在零偏移时输出 "+00:00"，与 Python {@code isoformat()} 完全一致。 */
    private static final DateTimeFormatter UTC_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    private FsrsStateCodec() {
    }

    public static String toJson(FsrsCard card) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("card_id", card.cardId());
        map.put("state", card.state());
        map.put("step", card.step());
        map.put("stability", card.stability());
        map.put("difficulty", card.difficulty());
        map.put("due", format(card.due()));
        map.put("last_review", format(card.lastReview()));
        try {
            return MAPPER.writeValueAsString(map);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化 fsrs_state 失败", ex);
        }
    }

    /**
     * 反序列化；内容为空/损坏时退回“全新卡片”，保证一次坏数据不会永久卡住复习。
     */
    public static FsrsCard fromJson(String json, long cardId) {
        if (json == null || json.isBlank()) {
            return FsrsCard.newCard(cardId, Instant.now());
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            Integer step = node.path("step").isNull() || node.path("step").isMissingNode()
                    ? null : node.path("step").asInt();
            Double stability = node.path("stability").isNull() || node.path("stability").isMissingNode()
                    ? null : node.path("stability").asDouble();
            Double difficulty = node.path("difficulty").isNull() || node.path("difficulty").isMissingNode()
                    ? null : node.path("difficulty").asDouble();
            return new FsrsCard(
                    cardId,
                    node.path("state").asInt(FsrsState.LEARNING.code()),
                    step,
                    stability,
                    difficulty,
                    parseInstant(node.path("due").asText(null)),
                    parseInstant(node.path("last_review").asText(null))
            );
        } catch (JsonProcessingException ex) {
            return FsrsCard.newCard(cardId, Instant.now());
        }
    }

    private static String format(Instant instant) {
        return instant == null ? null
                : UTC_FORMAT.format(instant.atOffset(java.time.ZoneOffset.UTC));
    }

    /**
     * 宽容解析：兼容 {@code Z}、{@code +00:00}、以及历史遗留的“无时区本地时间”。
     */
    static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (RuntimeException ignored) {
            // 继续尝试下一种格式
        }
        try {
            return Instant.parse(text);
        } catch (RuntimeException ignored) {
            // 继续尝试下一种格式
        }
        return LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant();
    }
}

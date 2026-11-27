package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.integration.AiClient;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 晨课引文：每天一句。
 *
 * <p>为什么要 Java 代理，而不是让浏览器直连 AI：AI 只认内部令牌，
 * 浏览器没有也不该有。放在这里，顺带做当天缓存——刷新晨课不必重复烧模型。</p>
 */
@RestController
@RequestMapping("/api")
public class QuoteController {

    private final AiClient aiClient;

    /** 只留当天的一条：日期变了就整体替换，避免无界增长。 */
    private final Map<String, JsonNode> cache = new ConcurrentHashMap<>();

    public QuoteController(AiClient aiClient) {
        this.aiClient = aiClient;
    }

    @GetMapping("/quote")
    public OkEnvelope<JsonNode> quote(Authentication authentication) {
        String traceId = TraceContext.get();
        String day = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();

        JsonNode cached = cache.get(day);
        if (cached != null) {
            return OkEnvelope.of(cached, traceId);
        }

        String userId = authentication == null ? "owner" : authentication.getName();
        JsonNode upstream = aiClient.getJson("/internal/v1/quote", "day=" + day, userId, traceId);
        JsonNode data = upstream.path("data");
        if (data.path("text").asText("").isBlank()) {
            throw new ApiException(ErrorCode.AI_UNAVAILABLE, "今日引文暂不可用");
        }

        cache.clear();
        cache.put(day, data);
        return OkEnvelope.of(data, traceId);
    }
}

package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.yanmo.app.api.dto.ChatRequest;
import com.yanmo.app.api.dto.FeynmanSessionDetailView;
import com.yanmo.app.api.dto.FeynmanSessionView;
import com.yanmo.app.api.dto.SaveCardRequest;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.domain.FeynmanSessionRow;
import com.yanmo.app.domain.FeynmanSessionService;
import com.yanmo.app.integration.AiClient;
import com.yanmo.app.integration.StreamRelay;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 费曼学习接口（BFF）：浏览器 → Java → Python AI。
 *
 * <h2>为什么要在 Java 再代理一层，而不是让浏览器直连 AI？</h2>
 * <ol>
 *   <li><b>安全</b>：AI 的内部令牌绝不下发到浏览器（前端只持有用户 JWT）；</li>
 *   <li><b>边界</b>：AI 服务不暴露端口（Compose 里只 {@code expose} 不 {@code ports}）；</li>
 *   <li><b>治理</b>：限流、熔断、traceId、错误文案统一在门面层做。</li>
 * </ol>
 *
 * <h2>流式为什么要“不缓冲、不解析”</h2>
 * <p>只要 Java 把整个响应读完再转发，用户就会等完整段生成结束才看到第一个字。
 * 因此这里拿到 {@link InputStream} 就直接交给 {@link StreamRelay} 逐块写出去；
 * 帧格式由 AI 侧负责，Java 只保证“字节原样 + 结束补帧”。</p>
 */
@RestController
@RequestMapping("/api/feynman")
public class FeynmanController {

    private static final Logger log = LoggerFactory.getLogger(FeynmanController.class);

    /** 上游流“多久没数据”判死；与 application.yml 的 stream-idle-timeout-ms 对应。 */
    private final long streamIdleTimeoutMs;
    private final AiClient aiClient;
    private final FeynmanSessionService feynmanSessions;

    public FeynmanController(AiClient aiClient,
                             FeynmanSessionService feynmanSessions,
                             com.yanmo.app.config.YanmoProperties props) {
        this.aiClient = aiClient;
        this.feynmanSessions = feynmanSessions;
        this.streamIdleTimeoutMs = Math.max(5000, props.ai().streamIdleTimeoutMs());
    }

    /**
     * 流式对话：返回 {@code application/x-ndjson}。
     *
     * <p>注意返回类型是 {@link StreamingResponseBody} 而不是 {@code String}：
     * 前者让 Spring MVC 把写响应的动作交给异步线程，读多少写多少；
     * 后者会把整个响应当成一个对象（也就等于缓冲）。</p>
     */
    @PostMapping(value = "/chat", produces = "application/x-ndjson;charset=UTF-8")
    public ResponseEntity<StreamingResponseBody> chat(@Valid @RequestBody ChatRequest request,
                                                      Authentication authentication) {
        validateChatRequest(request);
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();

        HttpResponse<InputStream> upstream = aiClient.openStream(
                "/internal/v1/feynman/chat", request, userId, traceId);

        StreamingResponseBody body = outputStream -> {
            // 异步线程里 MDC 不会自动延续，手动补上，日志才不会丢 traceId
            TraceContext.set(traceId);
            try (InputStream in = upstream.body()) {
                StreamRelay.relay(in, outputStream, streamIdleTimeoutMs);
            } finally {
                TraceContext.clear();
            }
        };

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson;charset=UTF-8"))
                .header("Cache-Control", "no-cache")
                // 告诉 Nginx：别缓冲这路响应（没有 Nginx 时也无害）
                .header("X-Accel-Buffering", "no")
                .body(body);
    }

    /**
     * 两段式保存卡片。
     *
     * <p>Java 只透传，返回 AI 的 {@code data} 原样（前端已按这个形状实现：
     * 第一次拿 {@code preview}，第二次拿 {@code cardId}）。</p>
     */
    @PostMapping("/save-card")
    public OkEnvelope<JsonNode> saveCard(@Valid @RequestBody SaveCardRequest request,
                                         Authentication authentication) {
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();
        JsonNode upstream = aiClient.postJson("/internal/v1/feynman/save-card", request, userId, traceId);
        return OkEnvelope.of(upstream.path("data"), traceId);
    }

    /** 会话轮次（供前端选择要保存哪几轮）。 */
    @GetMapping("/history")
    public OkEnvelope<JsonNode> history(@RequestParam String threadId,
                                        Authentication authentication) {
        if (!threadId.matches("^feynman:\\d+:\\d+$")) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "threadId 格式应为 feynman:{sourceId}:{page}");
        }
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();
        String query = "threadId=" + URLEncoder.encode(threadId, StandardCharsets.UTF_8);
        JsonNode upstream = aiClient.getJson("/internal/v1/feynman/history", query, userId, traceId);
        return OkEnvelope.of(upstream.path("data"), traceId);
    }

    /** 某份资料下已保存的费曼卡片（双向链接的“文档 → 卡片”方向）。 */
    @GetMapping("/cards")
    public OkEnvelope<JsonNode> cards(@RequestParam long sourceId, Authentication authentication) {
        if (sourceId <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "sourceId 必须大于 0");
        }
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();
        JsonNode upstream = aiClient.getJson("/internal/v1/feynman/cards", "sourceId=" + sourceId, userId, traceId);
        return OkEnvelope.of(upstream.path("data"), traceId);
    }

    /**
     * 本卷旧谈列表（右栏「旧谈 · 本卷」）。
     *
     * <p>数据直接读 Java 主库，不再绕 AI：会话轮次本就由 Java 独占写入，
     * 列表只是同一张表的倒序查询，绕一圈只会多一个故障点。</p>
     */
    @GetMapping("/sessions")
    public OkEnvelope<List<FeynmanSessionView>> sessions(@RequestParam long sourceId,
                                                         @RequestParam(defaultValue = "20") int limit) {
        List<FeynmanSessionView> list = feynmanSessions.listBySource(sourceId, limit).stream()
                .map(FeynmanSessionView::of)
                .toList();
        return OkEnvelope.of(list);
    }

    /**
     * 单段旧谈的完整轮次。
     *
     * <p>返回 404 而不是空数组：点开一条「已经不存在的旧谈」应当提示，
     * 而不是渲染一个空对话让用户对着空白页发问。</p>
     */
    @GetMapping("/sessions/{threadId}")
    public OkEnvelope<FeynmanSessionDetailView> session(@PathVariable String threadId) {
        FeynmanSessionRow session = feynmanSessions.requireSession(threadId);
        return OkEnvelope.of(FeynmanSessionDetailView.of(session, feynmanSessions.turns(threadId)));
    }

    /**
     * 请求体组合校验（单字段约束已在 record 上；跨字段规则写在这里）。
     */
    private void validateChatRequest(ChatRequest request) {
        if ("document".equals(request.mode())) {
            List<Long> sourceIds = request.sourceIds();
            if (sourceIds == null || sourceIds.isEmpty()) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "文档模式至少选择一份资料");
            }
        }
        log.debug("feynman_chat threadId={} mode={}", request.threadId(), request.mode());
    }
}

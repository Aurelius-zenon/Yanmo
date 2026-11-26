package com.yanmo.app.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.config.YanmoProperties;
import com.yanmo.app.security.InternalTokenFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 调用 Python AI 服务（yanmo-ai，默认 127.0.0.1:8090）的客户端。
 *
 * <h2>为什么用 JDK 自带 HttpClient，而不是 WebClient/RestTemplate？</h2>
 * <ul>
 *   <li><b>流式可控</b>：{@code BodyHandlers.ofInputStream()} 拿到的是“还没读完的流”，
 *       配合 {@code StreamingResponseBody} 可以逐块转发并 flush；
 *       RestTemplate 默认会缓冲整个响应（一缓冲，流式就退化成“等 30 秒一次性出现”）；</li>
 *   <li><b>零额外依赖</b>：WebFlux/Reactor 会引入另一套异步模型，
 *       与 Servlet MVC 混用时容易踩“到底跑在哪个线程池”的坑。</li>
 * </ul>
 *
 * <h2>出站必带三个头</h2>
 * <ul>
 *   <li>{@code X-Internal-Token}：AI 侧的唯一凭据；</li>
 *   <li>{@code X-User-Id}：从用户 JWT 的 subject 来，便于将来多用户审计；</li>
 *   <li>{@code X-Trace-Id}：把同一次请求的两端日志串起来。</li>
 * </ul>
 *
 * <h2>错误映射</h2>
 * <p>对浏览器只暴露三种可行动的信息：</p>
 * <ol>
 *   <li>422：参数问题（把上游文案透出，用户能自己改）；</li>
 *   <li>409：保存确认过期（提示重新发起）；</li>
 *   <li>其它一律 503 AI_UNAVAILABLE（不泄漏内部路径/堆栈，日志里留真相）。</li>
 * </ol>
 */
@Component
public class AiClient {

    private static final Logger log = LoggerFactory.getLogger(AiClient.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String token;
    private final Duration headerTimeout;
    private final Duration readTimeout;
    private final SimpleCircuitBreaker breaker = new SimpleCircuitBreaker(5, Duration.ofSeconds(30));

    public AiClient(YanmoProperties props, ObjectMapper mapper) {
        YanmoProperties.Ai ai = props.ai();
        this.mapper = mapper;
        this.baseUrl = trimTrailingSlash(ai.baseUrl());
        // AI 专用 token 优先；未单独配置时复用全局内部令牌（本地开发常见）
        String configured = (ai.token() == null || ai.token().isBlank()) ? props.internalToken() : ai.token();
        this.token = configured == null ? "" : configured;
        this.headerTimeout = Duration.ofMillis(Math.max(500, ai.connectTimeoutMs()));
        this.readTimeout = Duration.ofMillis(Math.max(1000, ai.readTimeoutMs()));
        this.http = HttpClient.newBuilder()
                .connectTimeout(headerTimeout)
                // 强制 HTTP/1.1：JDK 默认会尝试 h2c 升级，uvicorn 不支持，
                // 会在 Python 侧刷出 "Unsupported upgrade request" 的噪音日志
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        log.info("AiClient baseUrl={} tokenConfigured={}", baseUrl, !token.isBlank());
    }

    /**
     * 发起流式请求并返回“尚未读取的响应体”。
     *
     * <p>调用方负责关闭流；本方法只保证“拿到响应头”。</p>
     */
    public HttpResponse<InputStream> openStream(String path, Object payload,
                                                String userId, String traceId) {
        breaker.assertAvailable();
        HttpRequest request = newRequest(path, userId, traceId)
                .header("Accept", "application/x-ndjson")
                .timeout(readTimeout)
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(payload), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 == 2) {
                breaker.recordSuccess();
                return response;
            }
            String body = readLimited(response.body());
            throw mapUpstreamError(response.statusCode(), body, path);
        } catch (IOException ex) {
            breaker.recordFailure();
            throw connectionError(ex, path);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            breaker.recordFailure();
            throw new ApiException(ErrorCode.AI_UNAVAILABLE, "请求被中断，请重试");
        }
    }

    /** 非流式 POST（save-card 等）。 */
    public JsonNode postJson(String path, Object payload, String userId, String traceId) {
        return exchangeJson("POST", path, writeJson(payload), userId, traceId);
    }

    /** 非流式 GET。 */
    public JsonNode getJson(String path, String query, String userId, String traceId) {
        return exchangeJson("GET", path + (query == null || query.isBlank() ? "" : "?" + query),
                null, userId, traceId);
    }

    /**
     * 触发 AI 为指定资料建向量索引（{@code POST /internal/v1/rag/index}）。
     *
     * <p>AI 收到后会<b>回调</b> Java 的 {@code /internal/v1/documents/{id}/text} 取全文，
     * 再切块、嵌入、写 vec.db——所以调用前必须先在 app.db 里把 sources 行写好。
     * 返回的 JSON 是平铺字段：{@code {ok, chunks, failed, embedded, ...}}。</p>
     *
     * @param force 为 true 时即使已有缓存也重建（一般导入用 false）
     */
    public JsonNode indexSource(long sourceId, boolean force, String userId, String traceId) {
        return postJson("/internal/v1/rag/index", new IndexRequest(sourceId, force), userId, traceId);
    }

    /** 与 agents/schemas.IndexRequest 对齐：字段名 sourceId / force。 */
    private record IndexRequest(long sourceId, boolean force) {
    }

    /** 健康检查：不经过熔断器（探活本身就该无视熔断状态）。 */
    public boolean healthy() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/v1/health"))
                    .timeout(Duration.ofSeconds(2))
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /** 健康检查里顺便取 AI 的 llm 状态（configured/missing）。 */
    public JsonNode healthBody() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/internal/v1/health"))
                    .timeout(Duration.ofSeconds(2))
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? mapper.readTree(response.body()) : null;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    public boolean circuitOpen() {
        return breaker.isOpen();
    }

    // ── 内部实现 ─────────────────────────────────────────────────────────────

    private JsonNode exchangeJson(String method, String path, String body,
                                  String userId, String traceId) {
        breaker.assertAvailable();
        HttpRequest.Builder builder = newRequest(path, userId, traceId)
                .header("Accept", "application/json")
                .timeout(readTimeout);
        if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        try {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw mapUpstreamError(response.statusCode(), response.body(), path);
            }
            breaker.recordSuccess();
            return mapper.readTree(response.body());
        } catch (IOException ex) {
            breaker.recordFailure();
            throw connectionError(ex, path);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            breaker.recordFailure();
            throw new ApiException(ErrorCode.AI_UNAVAILABLE, "请求被中断，请重试");
        }
    }

    private HttpRequest.Builder newRequest(String path, String userId, String traceId) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json; charset=utf-8")
                .header(InternalTokenFilter.HEADER, token)
                .header(InternalTokenFilter.USER_HEADER, userId == null || userId.isBlank() ? "owner" : userId)
                .header(TraceContext.HEADER, traceId == null || traceId.isBlank() ? TraceContext.newId() : traceId);
    }

    private String writeJson(Object payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (IOException ex) {
            throw new IllegalStateException("序列化上游请求失败", ex);
        }
    }

    private ApiException connectionError(IOException ex, String path) {
        log.warn("AI 调用失败 path={} type={} detail={}", path, ex.getClass().getSimpleName(), ex.getMessage());
        if (ex instanceof HttpTimeoutException) {
            return new ApiException(ErrorCode.AI_TIMEOUT, ErrorCode.AI_TIMEOUT.defaultMessage());
        }
        return new ApiException(ErrorCode.AI_UNAVAILABLE, ErrorCode.AI_UNAVAILABLE.defaultMessage());
    }

    /**
     * 上游错误 → 对外错误。
     *
     * <p>只透出“用户能行动”的信息；其余细节写日志。</p>
     */
    private ApiException mapUpstreamError(int status, String body, String path) {
        String upstreamMessage = extractMessage(body);
        log.warn("AI 上游错误 status={} path={} message={}", status, path, upstreamMessage);
        if (status == 422) {
            return new ApiException(ErrorCode.VALIDATION_FAILED,
                    upstreamMessage == null ? "请求参数不被上游接受" : upstreamMessage);
        }
        if (status == 409) {
            return new ApiException(ErrorCode.CONFLICT,
                    upstreamMessage == null ? "确认已过期，请重新发起保存" : upstreamMessage);
        }
        if (status == 401 || status == 403) {
            // 内部令牌不一致是“部署配置问题”，不该让用户看到；日志里已经记了真相
            return new ApiException(ErrorCode.AI_UNAVAILABLE, ErrorCode.AI_UNAVAILABLE.defaultMessage());
        }
        return new ApiException(ErrorCode.AI_UNAVAILABLE, ErrorCode.AI_UNAVAILABLE.defaultMessage());
    }

    /** 兼容两种上游错误形状：{@code {"detail":{"message":..}}} 与 {@code {"error":{"message":..}}}。 */
    private String extractMessage(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode detail = root.path("detail");
            if (detail.isObject()) {
                String message = detail.path("message").asText(null);
                if (message != null) {
                    return message;
                }
            }
            if (detail.isTextual()) {
                return detail.asText();
            }
            String message = root.path("error").path("message").asText(null);
            return message;
        } catch (IOException ex) {
            return null;
        }
    }

    /** 读取错误响应体（限长，避免异常响应把内存打满）。 */
    private String readLimited(InputStream input) {
        try (InputStream in = input) {
            byte[] bytes = in.readNBytes(4096);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "";
        }
    }

    private static String trimTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "http://127.0.0.1:8090";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}

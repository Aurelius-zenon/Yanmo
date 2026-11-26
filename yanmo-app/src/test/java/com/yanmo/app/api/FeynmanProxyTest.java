package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式代理测试：用 JDK 内置 HttpServer 当“假的 AI 服务”。
 *
 * <h2>为什么必须起真端口</h2>
 * <p>MockMvc 会在内存里把响应收完，看不出“有没有逐块 flush”。
 * 只有走真实 TCP + 分块传输，才能验证 Java 没有缓冲整个流。</p>
 *
 * <h2>验证点</h2>
 * <ol>
 *   <li>帧内容逐字节透传；</li>
 *   <li>出站三个头（内部令牌 / 用户 id / traceId）确实带上了；</li>
 *   <li>上游断流（没发 done）时，Java 补 error + done，前端不会卡死。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FeynmanProxyTest {

    private static final TestDatabase.Fixture FIXTURE = TestDatabase.create();

    private static final HttpServer STUB;
    private static final int STUB_PORT;
    private static final AtomicReference<String> LAST_INTERNAL_TOKEN = new AtomicReference<>();
    private static final AtomicReference<String> LAST_USER_ID = new AtomicReference<>();
    private static final AtomicReference<String> LAST_TRACE_ID = new AtomicReference<>();

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/internal/v1/feynman/chat", FeynmanProxyTest::handleChat);
            STUB.setExecutor(Executors.newCachedThreadPool());
            STUB.start();
            STUB_PORT = STUB.getAddress().getPort();
        } catch (IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static void handleChat(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        LAST_INTERNAL_TOKEN.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
        LAST_USER_ID.set(exchange.getRequestHeaders().getFirst("X-User-Id"));
        LAST_TRACE_ID.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));

        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);

        try (OutputStream out = exchange.getResponseBody()) {
            if (requestBody.contains("TRUNCATE")) {
                // 模拟上游崩溃：只发两帧就断开，没有 done
                writeFrame(out, "{\"type\": \"start\", \"traceId\": \"stub-trace\", \"threadId\": \"feynman:1:2\"}");
                writeFrame(out, "{\"type\": \"token\", \"text\": \"说到一半\"}");
                return;
            }
            writeFrame(out, "{\"type\": \"start\", \"traceId\": \"stub-trace\", \"threadId\": \"feynman:1:2\"}");
            writeFrame(out, "{\"type\": \"token\", \"text\": \"你提到\"}");
            writeFrame(out, "{\"type\": \"token\", \"text\": \"了可逆\"}");
            writeFrame(out, "{\"type\": \"done\", \"usage\": null, \"elapsedMs\": 12}");
        }
    }

    private static void writeFrame(OutputStream out, String frame) throws IOException {
        out.write((frame + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("yanmo.db-path", () -> FIXTURE.dbFile().toString());
        registry.add("yanmo.cache-dir", () -> FIXTURE.cacheDir().toString());
        registry.add("yanmo.app-password", () -> "test-password");
        registry.add("yanmo.jwt-secret", () -> "test-jwt-secret");
        registry.add("yanmo.internal-token", () -> "stub-internal-token");
        registry.add("yanmo.ai.base-url", () -> "http://127.0.0.1:" + STUB_PORT);
        registry.add("yanmo.ai.stream-idle-timeout-ms", () -> "5000");
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void seed() {
        TestDatabase.seed(FIXTURE);
    }

    @Test
    void streams_frames_and_forwards_internal_headers() throws Exception {
        String token = login();
        String body = """
                {"threadId":"feynman:1:2","message":"讲讲可逆","mode":"freechat"}
                """;

        HttpResponse<InputStream> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/feynman/chat"))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .header("X-Trace-Id", "trace-from-client")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());

        assertEquals(200, response.statusCode());
        assertEquals("application/x-ndjson;charset=UTF-8", response.headers().firstValue("Content-Type").orElse(""));
        assertTrue(response.headers().firstValue("X-Trace-Id").orElse("").length() >= 8);

        String stream = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(stream.startsWith("{\"type\": \"start\""), stream);
        assertTrue(stream.contains("\"text\": \"了可逆\""), stream);
        assertTrue(stream.trim().endsWith("{\"type\": \"done\", \"usage\": null, \"elapsedMs\": 12}"), stream);

        // 出站头：内部令牌不能是用户 JWT，用户 id 来自 subject，traceId 透传客户端
        assertEquals("stub-internal-token", LAST_INTERNAL_TOKEN.get());
        assertEquals("owner", LAST_USER_ID.get());
        assertEquals("trace-from-client", LAST_TRACE_ID.get());
    }

    @Test
    void truncated_upstream_gets_error_and_done_appended() throws Exception {
        String token = login();
        String body = """
                {"threadId":"feynman:1:2","message":"TRUNCATE","mode":"freechat"}
                """;

        HttpResponse<InputStream> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/feynman/chat"))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream());

        String stream = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(stream.contains("\"code\":\"INTERNAL\""), stream);
        assertTrue(stream.endsWith("{\"type\":\"done\",\"usage\":null,\"elapsedMs\":0}\n"), stream);
    }

    @Test
    void chat_without_jwt_is_401() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/feynman/chat"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"threadId\":\"feynman:1:2\",\"message\":\"hi\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
        JsonNode root = mapper.readTree(response.body());
        assertEquals("UNAUTHORIZED", root.path("error").path("code").asText());
    }

    private String login() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"test-password\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(response.body()).path("data").path("token").asText();
    }
}

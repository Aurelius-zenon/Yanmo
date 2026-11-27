package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导入 ↔ 索引的契约测试（J5-1）。
 *
 * <h2>它锁住的是什么</h2>
 * <p>导入链路跨两个服务：Java 写 {@code sources} 行后，调
 * {@code POST /internal/v1/rag/index} 让 AI 建索引。这个出站请求的
 * <b>方法、路径、三个头、请求体字段名</b>，以及 AI 平铺响应的
 * <b>字段名（chunks / failed）</b>，都是跨语言契约——任何一端改名，
 * 只要没有测试守着，就会在运行时静默降级（索引悄悄不生效）。</p>
 *
 * <h2>为什么用真端口而不是 MockMvc</h2>
 * <p>MockMvc 根本不发出站请求；这里要验证的正是「Java 发出去的那一段」。
 * 用 JDK 自带 {@link HttpServer} 起一个假 AI，能抓到完整的请求行/头/体，
 * 与 {@code FeynmanProxyTest} 的打桩方式保持一致，且不引入新依赖。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RagIndexContractTest {

    private static final TestDatabase.Fixture FIXTURE = TestDatabase.create();

    private static final HttpServer STUB;
    private static final int STUB_PORT;

    // 打桩点：记录最近一次收到的请求，供断言使用
    private static final AtomicReference<String> LAST_METHOD = new AtomicReference<>();
    private static final AtomicReference<String> LAST_PATH = new AtomicReference<>();
    private static final AtomicReference<String> LAST_INTERNAL_TOKEN = new AtomicReference<>();
    private static final AtomicReference<String> LAST_TRACE_ID = new AtomicReference<>();
    private static final AtomicReference<String> LAST_USER_ID = new AtomicReference<>();
    private static final AtomicReference<String> LAST_BODY = new AtomicReference<>();
    // 控制本次桩返回“全部成功”还是“部分失败”
    private static final AtomicInteger FAILED_OVERRIDE = new AtomicInteger(0);

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/internal/v1/rag/index", RagIndexContractTest::handleIndex);
            STUB.setExecutor(Executors.newCachedThreadPool());
            STUB.start();
            STUB_PORT = STUB.getAddress().getPort();
        } catch (IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static void handleIndex(HttpExchange exchange) throws IOException {
        LAST_METHOD.set(exchange.getRequestMethod());
        LAST_PATH.set(exchange.getRequestURI().getPath());
        LAST_INTERNAL_TOKEN.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
        LAST_TRACE_ID.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
        LAST_USER_ID.set(exchange.getRequestHeaders().getFirst("X-User-Id"));
        LAST_BODY.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

        int failed = FAILED_OVERRIDE.get();
        // 形状与 agents/routes/rag.py 的真实返回一致：平铺字段，不是 {ok, data}
        String body = "{\"ok\":true,\"sourceId\":1,\"chunks\":4,\"embedded\":4,\"failed\":" + failed + "}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("yanmo.db-path", () -> FIXTURE.dbFile().toString());
        registry.add("yanmo.cache-dir", () -> FIXTURE.cacheDir().toString());
        registry.add("yanmo.app-password", () -> "test-password");
        registry.add("yanmo.jwt-secret", () -> "test-jwt-secret");
        registry.add("yanmo.internal-token", () -> "stub-internal-token");
        // 把 AI 指向我们的桩服务
        registry.add("yanmo.ai.base-url", () -> "http://127.0.0.1:" + STUB_PORT);
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void reset() {
        TestDatabase.seed(FIXTURE);
        FAILED_OVERRIDE.set(0);
        LAST_METHOD.set(null);
        LAST_PATH.set(null);
        LAST_BODY.set(null);
    }

    @Test
    void import_sends_documented_index_request_and_maps_flat_response() throws Exception {
        String token = login();

        String responseBody = multipartImport(token, "契约验证.md", "# 标题\n正文");
        JsonNode data = mapper.readTree(responseBody).path("data");
        String jobId = data.path("jobId").asText();
        assertFalse(jobId.isBlank(), "上传必须立刻返回任务 id");

        // 索引在后台跑：等任务结束再断言出站请求与映射结果
        JsonNode job = waitForJob(token, jobId);

        // ── 1) Java 出站请求形状（对应 contracts/openapi-ai.yaml · IndexRequest）──
        assertEquals("POST", LAST_METHOD.get(), "必须是 POST");
        assertEquals("/internal/v1/rag/index", LAST_PATH.get(), "路径不能漂移");
        assertEquals("stub-internal-token", LAST_INTERNAL_TOKEN.get(), "内部令牌必须带上");
        assertNotNull(LAST_TRACE_ID.get(), "traceId 必须透传，便于跨服务排查");
        assertFalse(LAST_TRACE_ID.get().isBlank());

        JsonNode outbound = mapper.readTree(LAST_BODY.get());
        assertTrue(outbound.path("sourceId").isNumber(), "字段名必须是 sourceId（驼峰）");
        assertFalse(outbound.path("force").asBoolean(true), "导入默认 force=false");

        // ── 2) AI 平铺响应 → 任务视图的映射 ──
        assertEquals("done", job.path("status").asText());
        assertEquals(true, job.path("indexed").asBoolean(), "failed=0 时应标记已索引");
        assertEquals(4, job.path("chunks").asInt(), "chunks 要透出来");
        assertTrue(job.path("error").isNull(), "成功时不该有错误信息");
    }

    @Test
    void partial_index_failure_is_reported_not_swallowed() throws Exception {
        FAILED_OVERRIDE.set(1);
        String token = login();

        JsonNode data = mapper.readTree(multipartImport(token, "部分失败.md", "内容")).path("data");
        JsonNode job = waitForJob(token, data.path("jobId").asText());

        // 资料仍然导入成功（资料已入库），但 indexed=false 且给出原因——这是“不掩盖失败”
        assertEquals("failed", job.path("status").asText());
        assertEquals(false, job.path("indexed").asBoolean());
        assertTrue(job.path("error").asText().contains("1"), "错误信息应说明失败数量");
    }

    // ── 工具方法 ─────────────────────────────────────────────────────────────

    /** 轮询后台研磨任务直到结束（导入接口改为立即返回）。 */
    private JsonNode waitForJob(String token, String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/documents/import-jobs"))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            for (JsonNode job : mapper.readTree(response.body()).path("data")) {
                if (jobId.equals(job.path("jobId").asText())
                        && !"running".equals(job.path("status").asText())) {
                    return job;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("后台研磨任务未在 5 秒内结束: " + jobId);
    }

    private String login() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"test-password\"}"))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(response.body()).path("data").path("token").asText();
    }

    /** 手搓 multipart 请求体：不引第三方库，验证的正是浏览器会发的那种格式。 */
    private String multipartImport(String token, String filename, String content) throws Exception {
        String boundary = "----yanmoContract" + System.nanoTime();
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: text/markdown\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"subject\"\r\n\r\n"
                + "契约测试\r\n"
                + "--" + boundary + "--\r\n";

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/documents/import"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "导入应成功：" + response.body());
        return response.body();
    }
}

package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.testsupport.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端到端接口测试（MockMvc + 真实 SQLite 临时库）。
 *
 * <p>覆盖范围：
 * <ul>
 *   <li>登录 / JWT 401；</li>
 *   <li>对外资料接口与内部接口的“两道门”（JWT vs 内部令牌）；</li>
 *   <li>卡片幂等写入 + 中文全文检索；</li>
 *   <li>复习排程的闭环（新卡进入待复习 → 评分后消失并排出下一次）；</li>
 *   <li>统一错误信封与参数校验。</li>
 * </ul></p>
 *
 * <p>AI 服务被指向一个不可达端口（127.0.0.1:1）：
 * 这样能验证“AI 缺席时主站依然可用”，且测试不依赖外部进程。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class ApiIntegrationTest {

    private static final TestDatabase.Fixture FIXTURE = TestDatabase.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("yanmo.db-path", () -> FIXTURE.dbFile().toString());
        registry.add("yanmo.cache-dir", () -> FIXTURE.cacheDir().toString());
        registry.add("yanmo.app-password", () -> "test-password");
        registry.add("yanmo.jwt-secret", () -> "test-jwt-secret");
        registry.add("yanmo.internal-token", () -> "test-internal-token");
        registry.add("yanmo.ai.base-url", () -> "http://127.0.0.1:1");
        registry.add("yanmo.ai.connect-timeout-ms", () -> "300");
        registry.add("yanmo.ai.read-timeout-ms", () -> "500");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        TestDatabase.seed(FIXTURE);
        token = login("test-password");
    }

    // ── 认证 ─────────────────────────────────────────────────────────────────

    @Test
    void login_returns_jwt() throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"test-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode root = mapper.readTree(body);
        assertEquals(720 * 60, root.path("data").path("expiresIn").asLong());
        assertTrue(root.path("traceId").asText().length() >= 8);
    }

    @Test
    void login_with_wrong_password_is_401() throws Exception {
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void api_without_token_is_401_with_www_authenticate() throws Exception {
        mvc.perform(get("/api/documents"))
                .andExpect(status().isUnauthorized())
                .andExpect(status().isUnauthorized())
                .andExpect(result -> assertNotNull(result.getResponse().getHeader("WWW-Authenticate")))
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void api_with_broken_token_is_401() throws Exception {
        mvc.perform(get("/api/documents").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    // ── 资料 ─────────────────────────────────────────────────────────────────

    @Test
    void documents_list_and_text() throws Exception {
        mvc.perform(get("/api/documents").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].title").value("英语笔记"));

        mvc.perform(get("/api/documents").param("subject", "数学")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));

        mvc.perform(get("/api/documents/1/text").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pageCount").value(2))
                .andExpect(jsonPath("$.data.text").value(org.hamcrest.Matchers.containsString("逆矩阵的求法")));

        mvc.perform(get("/api/documents/1/text").param("page", "1")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.text").value(org.hamcrest.Matchers.containsString("可逆矩阵")))
                .andExpect(jsonPath("$.data.text").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("求法"))));
    }

    @Test
    void unknown_document_is_404() throws Exception {
        mvc.perform(get("/api/documents/999/text").header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    // ── 内部接口 ─────────────────────────────────────────────────────────────

    @Test
    void internal_api_requires_internal_token() throws Exception {
        mvc.perform(get("/internal/v1/sources"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void internal_sources_and_document_pages() throws Exception {
        mvc.perform(get("/internal/v1/sources").header("X-Internal-Token", "test-internal-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].title").isNotEmpty());

        mvc.perform(get("/internal/v1/documents/1/page/2").header("X-Internal-Token", "test-internal-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.text").value(org.hamcrest.Matchers.containsString("求法")));
    }

    // ── 卡片与复习 ───────────────────────────────────────────────────────────

    @Test
    void create_card_is_idempotent() throws Exception {
        String payload = """
                {"front":"什么是可逆矩阵","back":"存在矩阵 B 使 AB=BA=I","chapter":"第三章",
                 "sourceId":1,"page":2,"idempotencyKey":"idem-key-000000001"}
                """;

        String first = mvc.perform(post("/internal/v1/cards")
                        .header("X-Internal-Token", "test-internal-token")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        String second = mvc.perform(post("/internal/v1/cards")
                        .header("X-Internal-Token", "test-internal-token")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(false))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        long firstId = mapper.readTree(first).path("data").path("cardId").asLong();
        long secondId = mapper.readTree(second).path("data").path("cardId").asLong();
        assertEquals(firstId, secondId);
    }

    @Test
    void reused_idempotency_key_with_different_content_is_409() throws Exception {
        mvc.perform(post("/internal/v1/cards")
                        .header("X-Internal-Token", "test-internal-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"front":"A","back":"B","sourceId":1,"page":1,"idempotencyKey":"idem-key-000000002"}
                                """))
                .andExpect(status().isOk());

        mvc.perform(post("/internal/v1/cards")
                        .header("X-Internal-Token", "test-internal-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"front":"A","back":"C","sourceId":1,"page":1,"idempotencyKey":"idem-key-000000002"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CONFLICT"));
    }

    @Test
    void search_finds_chinese_card() throws Exception {
        createCard("什么是可逆矩阵", "存在矩阵 B 使 AB=BA=I", "idem-key-000000003");

        mvc.perform(get("/internal/v1/cards/search").param("q", "逆矩阵")
                        .header("X-Internal-Token", "test-internal-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].front").value("什么是可逆矩阵"));

        mvc.perform(get("/internal/v1/cards/search").param("q", "量子力学")
                        .header("X-Internal-Token", "test-internal-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void review_flow_clears_due_and_schedules_next() throws Exception {
        long cardId = createCard("什么是可逆矩阵", "存在矩阵 B 使 AB=BA=I", "idem-key-000000004");

        mvc.perform(get("/api/cards/due").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(cardId));

        String body = mvc.perform(post("/api/reviews")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardId\":" + cardId + ",\"rating\":3,\"elapsedMs\":4200}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stability").value(org.hamcrest.Matchers.greaterThan(0.0)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertTrue(mapper.readTree(body).path("data").path("due").asText().length() >= 16);

        // 评分后：这张卡不再“到期”，下一次排程已经写入
        mvc.perform(get("/api/cards/due").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void review_with_invalid_rating_is_422() throws Exception {
        mvc.perform(post("/api/reviews")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardId\":1,\"rating\":5}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void feynman_bad_thread_id_is_422() throws Exception {
        mvc.perform(get("/api/feynman/history").param("threadId", "bad-thread")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void feynman_chat_with_ai_down_is_503_envelope() throws Exception {
        mvc.perform(post("/api/feynman/chat")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"threadId\":\"feynman:1:2\",\"message\":\"你好\",\"mode\":\"freechat\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error.code").value("AI_UNAVAILABLE"))
                .andExpect(jsonPath("$.error.traceId").isNotEmpty());
    }

    @Test
    void document_mode_without_sources_is_422() throws Exception {
        mvc.perform(post("/api/feynman/chat")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"threadId\":\"feynman:1:2\",\"message\":\"你好\",\"mode\":\"document\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("资料")));
    }

    @Test
    void healthz_reports_db_ok_and_ai_down() throws Exception {
        mvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.app").value("ok"))
                .andExpect(jsonPath("$.db").value("ok"))
                .andExpect(jsonPath("$.ai").value("down"))
                .andExpect(jsonPath("$.llm").value("unknown"));
    }

    // ── 资料导入（J4-4）───────────────────────────────────────────────────────

    @Test
    void cards_due_joins_subject_and_source_title() throws Exception {
        // 验证 listDue 的 JOIN：卡片本身只存 source_id，subject/sourceTitle 来自 sources 表
        createCard("什么是可逆矩阵", "存在矩阵 B 使 AB=BA=I", "idem-key-due-join");
        mvc.perform(get("/api/cards/due").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].subject").value("数学"))
                .andExpect(jsonPath("$.data[0].sourceTitle").value("演示资料"));
    }

    @Test
    void import_markdown_succeeds_even_when_ai_down() throws Exception {
        // AI 被指向 127.0.0.1:1（不可达）→ 后台索引必然失败，但资料必须立刻入库（降级策略）
        MockMultipartFile md = new MockMultipartFile("file", "my-notes.md",
                "text/markdown", "# 标题\n正文内容".getBytes(StandardCharsets.UTF_8));

        String response = mvc.perform(multipart("/api/documents/import")
                        .file(md)
                        .param("subject", "操作系统")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.sourceId").isNumber())
                .andExpect(jsonPath("$.data.title").value("my-notes"))
                .andExpect(jsonPath("$.data.subject").value("操作系统"))
                .andExpect(jsonPath("$.data.pageCount").value(1))
                .andExpect(jsonPath("$.data.jobId").isNotEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        // 资料库列表从 2 份种子变成 3 份：落库同步完成，不等索引
        mvc.perform(get("/api/documents").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));

        // 后台任务很快以 failed 收尾（AI 不可达），原因可见，资料仍可用
        String jobId = mapper.readTree(response).path("data").path("jobId").asText();
        JsonNode job = waitForJob(jobId);
        assertEquals("failed", job.path("status").asText());
        assertTrue(!job.path("indexed").asBoolean());
        assertTrue(job.path("error").asText("").length() > 0, "失败原因要能透给前端");
    }

    @Test
    void import_pdf_is_422() throws Exception {
        MockMultipartFile pdf = new MockMultipartFile("file", "slides.pdf",
                "application/pdf", "%PDF-1.4 fake".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/documents/import")
                        .file(pdf)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void import_without_token_is_401() throws Exception {
        MockMultipartFile md = new MockMultipartFile("file", "x.md",
                "text/markdown", "hi".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/documents/import").file(md))
                .andExpect(status().isUnauthorized());
    }

    // ── 工具方法 ─────────────────────────────────────────────────────────────

    /** 轮询后台任务直到结束（导入接口不再同步等索引）。 */
    private JsonNode waitForJob(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/documents/import-jobs")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            for (JsonNode job : mapper.readTree(body).path("data")) {
                if (jobId.equals(job.path("jobId").asText())
                        && !"running".equals(job.path("status").asText())) {
                    return job;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("后台研磨任务未在 5 秒内结束: " + jobId);
    }

    private String login(String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body).path("data").path("token").asText();
    }

    private long createCard(String front, String back, String idempotencyKey) throws Exception {
        String body = mvc.perform(post("/internal/v1/cards")
                        .header("X-Internal-Token", "test-internal-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of(
                                "front", front, "back", back, "chapter", "第三章",
                                "sourceId", 1, "page", 2, "idempotencyKey", idempotencyKey))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body).path("data").path("cardId").asLong();
    }
}

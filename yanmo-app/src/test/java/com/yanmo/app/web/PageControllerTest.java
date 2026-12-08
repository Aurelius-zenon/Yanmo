package com.yanmo.app.web;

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
import java.nio.file.Paths;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 页面层测试（J4）：验证 SSR 壳 + 静态资源复用 + 登录闭环在真实 Spring 上下文里成立。
 *
 * <p>关键断言：
 * <ul>
 *   <li>页面 HTML 在“开放链”里无需登录即可拿到（数据仍由 /api/** 守卫）；</li>
 *   <li>{@code /static/reader-panel.js} 由外部 {@code ui/static} 目录提供——
 *       证明 S4 的 JS 被复用而非拷贝，且浏览器请求能落到它；</li>
 *   <li>登录拿 token 后能调 {@code /api/documents}——整条“页面→JWT→API”链路打通。</li>
 * </ul></p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class PageControllerTest {

    private static final TestDatabase.Fixture FIXTURE = TestDatabase.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("yanmo.db-path", () -> FIXTURE.dbFile().toString());
        registry.add("yanmo.cache-dir", () -> FIXTURE.cacheDir().toString());
        registry.add("yanmo.app-password", () -> "test-password");
        registry.add("yanmo.jwt-secret", () -> "test-jwt-secret");
        registry.add("yanmo.internal-token", () -> "test-internal-token");
        registry.add("yanmo.ai.base-url", () -> "http://127.0.0.1:1");
        // 显式给绝对路径，避免 surefire 工作目录差异导致找不到 ui/static
        registry.add("yanmo.static-dir",
                () -> Paths.get(System.getProperty("user.dir"), "..", "ui", "static")
                        .toAbsolutePath().normalize().toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        TestDatabase.seed(FIXTURE);
    }

    @Test
    void pages_are_served_without_auth() throws Exception {
        mvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yanmo_token")));

        mvc.perform(get("/"))
                .andExpect(status().isOk())
                // 书案（旧站水墨首页）的三个稳定锚点：破冰起子、书库抽屉、取数脚本
                .andExpect(content().string(containsString("每日心流起子")))
                .andExpect(content().string(containsString("library-grid")))
                .andExpect(content().string(containsString("/static/home-page.js")));

        // Thymeleaf 把 sourceId 注入 body 的 data-source-id
        mvc.perform(get("/reader/7"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source-id=\"7\"")))
                .andExpect(content().string(containsString("/static/reader-panel.js")));

        // J4-4：复习页与导入页同样走 SSR 壳（开放链，无需登录）
        // 复习页已换成旧站水墨版：脚本是 review-page.js，卡片由 /api/cards/due 取
        mvc.perform(get("/review"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/static/review-page.js")))
                // 旧站水墨版的稳定锚点（卡片舞台），替代旧文案断言
                .andExpect(content().string(containsString("rv-stage")));

        mvc.perform(get("/import"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/static/import-panel.js")));
    }

    @Test
    void static_js_is_served_from_python_ui_dir() throws Exception {
        // 这条断言证明 WebConfig 的外部目录映射生效：reader-panel.js 来自 ui/static，而非 classpath
        mvc.perform(get("/static/reader-panel.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("feynman")));

        mvc.perform(get("/static/feynman-stream.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("createChatStream")));

        // J4-4 新增的两个面板脚本也来自同一外部目录
        mvc.perform(get("/static/review-panel.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("cards/due")));

        mvc.perform(get("/static/import-panel.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("documents/import")));
    }

    @Test
    void unmigrated_page_route_is_404_not_500() throws Exception {
        // J4-5 绞杀期语义：尚未迁移的页面（仍在 Python ui/ 上）在 Java 侧应是干净的 404，
        // 而不是被 Spring 静态资源兜底抛 NoResourceFoundException 后误报 500。
        // 同样覆盖 /favicon.ico（浏览器每次都会请求）。
        mvc.perform(get("/search"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        // /tracker 已迁移到 Java 水墨页，不再是 404 绞杀态
        mvc.perform(get("/tracker"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/static/tracker-page.js")));

        mvc.perform(get("/favicon.ico"))
                .andExpect(status().isNotFound());
    }

    @Test
    void login_then_documents_api_flow() throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"test-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = mapper.readTree(body).path("data").path("token").asText();

        mvc.perform(get("/api/documents").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        // 拿到正文，确认阅读页 JS 能取到内容
        mvc.perform(get("/api/documents/1/text").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.text").isNotEmpty());
    }
}

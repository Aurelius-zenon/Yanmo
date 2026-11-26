package com.yanmo.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.db.DatabaseGuard;
import com.yanmo.app.integration.AiClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 聚合健康检查：{@code GET /healthz}。
 *
 * <p>设计口径（与契约一致）：<b>即使 AI 挂了也返回 200</b>，只是把 {@code ai} 标成 down。
 * 因为健康检查的语义是“报告状态”，不是“判断整站是否可用”；
 * 如果 AI 一挂就返回 500，容器编排会把整个主服务反复重启，反而让主站也不可用。
 * 主站需要做到“AI 缺席仍能看文档、复习卡片”。</p>
 *
 * @param app     主站状态：ok / degraded
 * @param db      数据库状态：ok / down
 * @param ai      AI 服务状态：ok / down / degraded
 * @param llm     模型配置：configured / missing / unknown
 * @param version 版本号
 * @param traceId 便于排查
 */
record Health(String app, String db, String ai, String llm, String version, String traceId) {
}

@RestController
public class HealthController {

    private static final String VERSION = "1.0.0";

    private final DatabaseGuard databaseGuard;
    private final AiClient aiClient;

    public HealthController(DatabaseGuard databaseGuard, AiClient aiClient) {
        this.databaseGuard = databaseGuard;
        this.aiClient = aiClient;
    }

    @GetMapping("/healthz")
    public Health health() {
        boolean dbReady = databaseGuard.ready();
        JsonNode aiHealth = aiClient.healthBody();

        String app = dbReady ? "ok" : "degraded";
        String db = dbReady ? "ok" : "down";
        String ai;
        String llm;
        if (aiHealth == null) {
            ai = "down";
            llm = "unknown";
        } else {
            ai = aiClient.circuitOpen() ? "degraded" : "ok";
            // AI 服务的健康体有两层：{"ok":true,"data":{...}}，业务字段在 data 里
            llm = aiHealth.path("data").path("llm").asText(
                    aiHealth.path("llm").asText("unknown"));
        }

        return new Health(app, db, ai, llm, VERSION, TraceContext.get());
    }
}

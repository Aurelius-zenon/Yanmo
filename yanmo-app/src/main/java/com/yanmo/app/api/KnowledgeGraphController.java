package com.yanmo.app.api;

import com.yanmo.app.api.dto.SubGraphView;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.domain.KnowledgeGraphQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 知识图谱 BFF：前端 → Java → SQLite。
 *
 * <p>图谱数据由 Java 独占写入（M1 CardService.create() 同事务），
 * 查询也是 Java 直接读 SQLite，不绕 AI 服务——这和旧谈列表同理：
 * 数据本就属于 Java，绕一圈只会多一个故障点。</p>
 */
@RestController
@RequestMapping("/api/knowledge-graph")
public class KnowledgeGraphController {

    private final KnowledgeGraphQueryService queryService;

    public KnowledgeGraphController(KnowledgeGraphQueryService queryService) {
        this.queryService = queryService;
    }

    /**
     * 某份资料的子图（节点 + 边 + 锚点）。
     *
     * <p>空态：资料无卡片 / 有卡片但无 KG 数据 → 返回空结构，HTTP 200。
     * 前端拿到空结构时隐藏「脉络 · 本卷」区块（M2 规格）。</p>
     *
     * <p>快照懒重建：首次查询 / version 不一致时从 kg_* 表聚合重建 payload_json。
     * 重建失败降级只 nodes+edges 无 anchors，仍返回 200。</p>
     */
    @GetMapping("/source/{sourceId}")
    public OkEnvelope<SubGraphView> subGraph(@PathVariable long sourceId) {
        if (sourceId <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "sourceId 必须大于 0");
        }
        String traceId = TraceContext.get();
        SubGraphView view = queryService.getSubGraph(sourceId);
        return OkEnvelope.of(view, traceId);
    }
}

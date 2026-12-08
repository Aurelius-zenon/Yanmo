package com.yanmo.app.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 内部创建卡片请求（对应契约 {@code CreateCardRequest}）。
 *
 * @param front          正面
 * @param back           背面
 * @param chapter        章节
 * @param sourceId       所属资料（必须 > 0；AI 侧已拦一次，这里再拦一次是纵深防御）
 * @param page           页码
 * @param cardType       类型，缺省 feynman
 * @param idempotencyKey 幂等键（Python 计算）
 */
public record CreateCardRequest(
        @NotBlank(message = "不能为空") @Size(max = 1000, message = "最多 1000 字")
        String front,

        @NotBlank(message = "不能为空") @Size(max = 4000, message = "最多 4000 字")
        String back,

        @Size(max = 100, message = "最多 100 字")
        String chapter,

        @Min(value = 1, message = "必须大于 0")
        long sourceId,

        @Min(value = 0, message = "不能为负")
        int page,

        String cardType,

        @NotBlank(message = "不能为空") @Size(min = 16, max = 128, message = "长度 16~128")
        String idempotencyKey,

        /**
         * 可选：凝神 mind JSON（来自 condense-mind-card spec）。
         *
         * <p>Python 侧未实现凝神时不传此字段（null），KG 写入自动跳过；
         * 实现后传完整 mind JSON，Java 同事务增量解析并写 kg 表。
         *
         * <p>用 Object 接收——Jackson 自动把 JSON object 反序列化为
         * LinkedHashMap，方便 KnowledgeGraphService 做通用解析。
         */
        Object mind
) {
}

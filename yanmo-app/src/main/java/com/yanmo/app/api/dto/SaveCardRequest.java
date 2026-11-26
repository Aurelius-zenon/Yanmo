package com.yanmo.app.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.util.List;

/**
 * 保存卡片请求（两段式 HITL）。
 *
 * <p>字段是 AI 侧实际使用的集合：第一次不带 confirm 拿预览，
 * 第二次带 confirm=true 落库。Java 只做“形状体检 + 透传”，
 * 不在这里重复业务判断（否则同一套规则要在两个服务里各写一遍）。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SaveCardRequest(
        @NotBlank(message = "不能为空")
        @Pattern(regexp = "^feynman:\\d+:\\d+$", message = "格式应为 feynman:{sourceId}:{page}")
        String threadId,

        @Min(value = 1, message = "必须大于 0")
        Long sourceId,

        Integer page,

        /** AI 侧现行字段：要保存的轮次下标。 */
        List<Integer> roundIndices,

        /** 契约字段（保留兼容）。 */
        List<String> roundIds,

        Boolean confirm
) {
}

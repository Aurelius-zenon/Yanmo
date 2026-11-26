package com.yanmo.app.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 费曼对话请求（转发给 AI 服务，字段与 {@code contracts/openapi-ai.yaml · ChatRequest} 对齐）。
 *
 * <p>{@code @JsonInclude(NON_NULL)}：Java 重新序列化转发时，
 * null 字段必须“不出现”而不是“传 null”。
 * Python 侧 Pydantic 对 {@code sourceIds: list[int] = []} 收到 null 会直接 422，
 * 这个坑只有在真正联调时才会暴露。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatRequest(
        /** 会话 id：{@code feynman:{sourceId}:{page}}；留空时由 AI 侧按规则兜底生成。 */
        @Pattern(regexp = "^feynman:\\d+:\\d+$", message = "格式应为 feynman:{sourceId}:{page}")
        String threadId,

        @NotBlank(message = "不能为空")
        @Size(max = 4000, message = "最多 4000 字")
        String message,

        /** freechat / document；为空按 freechat 处理。 */
        @Pattern(regexp = "^(freechat|document)$", message = "只能是 freechat 或 document")
        String mode,

        /** document 模式下要检索的资料 id 列表（至少 1 个）。 */
        List<Long> sourceIds,

        /** 当前页码（从 1 开始）。 */
        Integer page
) {
}

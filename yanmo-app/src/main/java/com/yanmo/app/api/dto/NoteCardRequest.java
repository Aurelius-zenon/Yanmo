package com.yanmo.app.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 浏览器侧创建「摘录卡」的请求。
 *
 * <p>为什么不接收 {@code idempotencyKey}：这个接口只服务静思摘录，
 * 键由服务端按内容算（见 CardController），客户端无法通过重放制造重复卡。</p>
 *
 * @param front    正面摘句（用户可改）
 * @param back     背面：原文 + 出处 + 批注
 * @param chapter  章节标签，可空
 * @param sourceId 所属资料
 * @param page     出处页码（从 1 开始）
 * @param cardType 只允许 excerpt
 */
public record NoteCardRequest(
        @NotBlank @Size(max = 2000) String front,
        @NotBlank @Size(max = 8000) String back,
        @Size(max = 80) String chapter,
        @Min(1) long sourceId,
        @Min(0) int page,
        @Pattern(regexp = "excerpt", message = "cardType 只允许 excerpt") String cardType
) {
}

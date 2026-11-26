package com.yanmo.app.api.dto;

/**
 * 内部接口用的精简资料项（契约 {@code /internal/v1/sources} 只要求 id 与 title）。
 *
 * <p>为什么不多给点字段？AI 服务只需要“遍历哪些 sourceId 去拉正文”，
 * 返回大对象只会让跨服务协议变脆。</p>
 */
public record SourceOption(long id, String title) {
}

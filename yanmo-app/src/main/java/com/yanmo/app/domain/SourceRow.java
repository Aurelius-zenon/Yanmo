package com.yanmo.app.domain;

/**
 * 资料行（对应 app.db 的 {@code sources} 表）。
 *
 * @param id         资料 id（AI 的 threadId 用它拼：feynman:{sourceId}:{page}）
 * @param path       相对 data/ 的文件路径（{@code __manual__} 表示“手工录入”）
 * @param title      标题
 * @param subject    科目（如 数学/英语）
 * @param pageCount  页数（Markdown 资料固定为 1）
 * @param importedAt 导入时间（本地时间 ISO 字符串）
 * @param favorite   是否已收藏（收匣）
 */
public record SourceRow(
        long id,
        String path,
        String title,
        String subject,
        int pageCount,
        String importedAt,
        boolean favorite
) {
}

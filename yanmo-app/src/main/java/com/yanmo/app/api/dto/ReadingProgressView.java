package com.yanmo.app.api.dto;

import com.yanmo.app.domain.ReadingProgressRow;

/**
 * 阅读进度视图（对应契约 {@code ReadingProgress}）。
 *
 * <p>字段名与前端 {@code reader-doc.js} 里的 camelCase 保持一致，
 * 避免再写一层映射时出现 page_number / pageNumber 两套命名。</p>
 */
public record ReadingProgressView(
        long sourceId,
        int pageNumber,
        int blockAnchor,
        double scrollRatio,
        String mode,
        String updatedAt
) {

    public static ReadingProgressView of(ReadingProgressRow row) {
        return new ReadingProgressView(row.sourceId(), row.pageNumber(), row.blockAnchor(),
                row.scrollRatio(), row.mode(), row.updatedAt());
    }
}

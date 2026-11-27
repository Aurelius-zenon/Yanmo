package com.yanmo.app.api.dto;

import com.yanmo.app.domain.SourceRow;

/**
 * 资料视图（对应契约 {@code Document}）。
 *
 * <p>注意：不返回 {@code path}——文件系统路径属于内部实现，
 * 暴露给前端只会增加被误用的可能（也方便攻击者构造路径穿越尝试）。</p>
 */
public record DocumentView(
        long id,
        String title,
        String subject,
        int pageCount,
        String importedAt,
        boolean favorite
) {

    public static DocumentView of(SourceRow row) {
        return new DocumentView(row.id(), row.title(), row.subject(), row.pageCount(),
                row.importedAt(), row.favorite());
    }
}

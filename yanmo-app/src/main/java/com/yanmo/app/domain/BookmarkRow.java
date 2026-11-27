package com.yanmo.app.domain;

/**
 * 一条自定义书签（“我的书签”）。
 *
 * @param anchorIdx 创建时正文块的下标；正文重排版后可能位移，靠 quote 兜底找回
 * @param quote     用户钉住时选中的原文，可为空（只钉位置时）
 */
public record BookmarkRow(
        long id,
        long sourceId,
        int anchorIdx,
        String quote,
        String title,
        String createdAt
) {
}

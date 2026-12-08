package com.yanmo.app.domain;

/**
 * 一篇资料的阅读位置（{@code reading_progress} 的一行）。
 *
 * <p>为什么不直接以「页码」为唯一标识？
 * 页码是前端按纸宽算出来的：换个窗口宽度、或资料重新导入，页码就会漂移。
 * 因此真实锚点是 {@code blockAnchor}（正文块下标），页码只作为锚点失效时的兜底，
 * {@code scrollRatio} 只在滚动模式下用来恢复卷内大致位置。</p>
 *
 * @param pageNumber  上次停留的页码（从 0 开始，与前端一致）
 * @param blockAnchor 上次停留位置对应的正文块下标
 * @param scrollRatio 滚动模式下的卷内比例，0–1；翻页模式恒为 0
 * @param mode        阅读方式：{@code page} | {@code scroll}
 * @param updatedAt   最后写入时间（本地 ISO 字符串，见 {@link Times}）
 */
public record ReadingProgressRow(
        long sourceId,
        int pageNumber,
        int blockAnchor,
        double scrollRatio,
        String mode,
        String updatedAt
) {
}

package com.yanmo.app.domain;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 阅读进度：读取 + 规范化后写入。
 *
 * <p>为什么校验放在 Service 而不是 Controller？
 * 前端传来的位置来自浏览器布局，天然可能出现负页码、越界比例、未知模式
 * （旧缓存、手改 localStorage、多端分辨率差异）。这些值一旦直接落库，
 * 下次打开就会渲染到不存在的页。把「清洗」收在一处，
 * Controller 只负责协议、Repository 只负责 SQL。</p>
 */
@Service
public class ReadingProgressService {

    /** 与前端 {@code reader-doc.js} 的两种阅读方式保持一一对应。 */
    private static final String MODE_PAGE = "page";
    private static final String MODE_SCROLL = "scroll";

    private final ReadingProgressRepository progress;
    private final SourceRepository sources;

    public ReadingProgressService(ReadingProgressRepository progress, SourceRepository sources) {
        this.progress = progress;
        this.sources = sources;
    }

    /** 读进度；资料不存在抛 404，资料存在但没读过返回空。 */
    public Optional<ReadingProgressRow> find(long sourceId) {
        requireSource(sourceId);
        return progress.find(sourceId);
    }

    /**
     * 写入进度并回读规范化后的行。
     *
     * <p>越界值一律 clamp 而不是报 422：续读是「锦上添花」的功能，
     * 为一次滚动事件返回错误只会让前端反复重试，收益为负。</p>
     */
    public ReadingProgressRow save(long sourceId,
                                   Integer pageNumber,
                                   Integer blockAnchor,
                                   Double scrollRatio,
                                   String mode) {
        requireSource(sourceId);

        int page = pageNumber == null ? 0 : Math.max(0, pageNumber);
        int anchor = blockAnchor == null ? 0 : Math.max(0, blockAnchor);
        // NaN 用 != 自身判断；不用 Double.isFinite 是为了兼容老 JDK 的直觉写法
        double ratio = (scrollRatio == null || scrollRatio.isNaN()) ? 0 : scrollRatio;
        ratio = Math.min(1, Math.max(0, ratio));
        String normalizedMode = MODE_SCROLL.equals(mode) ? MODE_SCROLL : MODE_PAGE;
        // 翻页模式没有「卷内比例」的概念，清零避免下次误用上一次滚动模式的残留值
        if (MODE_PAGE.equals(normalizedMode)) {
            ratio = 0;
        }

        ReadingProgressRow row = new ReadingProgressRow(
                sourceId, page, anchor, ratio, normalizedMode, Times.nowLocalIso());
        progress.upsert(row);
        return row;
    }

    private void requireSource(long sourceId) {
        if (!sources.exists(sourceId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "资料不存在：" + sourceId);
        }
    }
}

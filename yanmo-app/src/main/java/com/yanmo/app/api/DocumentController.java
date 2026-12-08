package com.yanmo.app.api;

import com.yanmo.app.api.dto.DocumentView;
import com.yanmo.app.api.dto.FavoriteRequest;
import com.yanmo.app.api.dto.ReadingProgressView;
import com.yanmo.app.api.dto.SaveProgressRequest;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.DocumentText;
import com.yanmo.app.domain.DocumentTextService;
import com.yanmo.app.domain.ReadingProgressRow;
import com.yanmo.app.domain.ReadingProgressService;
import com.yanmo.app.domain.SourceRepository;
import com.yanmo.app.domain.SourcePurgeService;
import com.yanmo.app.domain.Times;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 资料接口：列表 + 正文（可按页）。
 *
 * <p>它与 {@code /internal/v1/documents/...} 的区别只在“谁能调”：
 * 这里要用户 JWT（浏览器用），那里要内部令牌（AI 用）。
 * 数据逻辑完全复用 {@link DocumentTextService}，不写第二份。</p>
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final SourceRepository sources;
    private final DocumentTextService documentText;
    private final ReadingProgressService readingProgress;
    private final SourcePurgeService purgeService;

    public DocumentController(SourceRepository sources, DocumentTextService documentText,
                              ReadingProgressService readingProgress, SourcePurgeService purgeService) {
        this.sources = sources;
        this.documentText = documentText;
        this.readingProgress = readingProgress;
        this.purgeService = purgeService;
    }

    @GetMapping
    public OkEnvelope<List<DocumentView>> list(@RequestParam(required = false) String subject) {
        return OkEnvelope.of(sources.list(subject).stream().map(DocumentView::of).toList());
    }

    /**
     * 文档正文。
     *
     * @param page 页码；缺省返回全文
     */
    @GetMapping("/{id}/text")
    public OkEnvelope<DocumentText> text(@PathVariable long id,
                                         @RequestParam(required = false) Integer page) {
        DocumentText text = (page == null) ? documentText.fullText(id) : documentText.pageText(id, page);
        return OkEnvelope.of(text);
    }

    /** 收匣：收藏 / 取消收藏。 */
    @PostMapping("/{id}/favorite")
    public OkEnvelope<Void> favorite(@PathVariable long id, @RequestBody FavoriteRequest request) {
        sources.setFavorite(id, request.favorite());
        return OkEnvelope.of(null);
    }

    /** 收匣：移入废纸篓（连同其下卡片）；返回一并删除的卡片数。 */
    @DeleteMapping("/{id}")
    public OkEnvelope<Integer> remove(@PathVariable long id) {
        return OkEnvelope.of(sources.softDelete(id, Times.nowLocalIso()));
    }

    /** 收匣：从废纸篓还回。 */
    @PostMapping("/{id}/restore")
    public OkEnvelope<Void> restore(@PathVariable long id) {
        sources.restore(id);
        return OkEnvelope.of(null);
    }

    /**
     * 彻底销毁：真删整份资料（不走废纸篓），同事务级联清理 cards + reviews + FTS + KG 五表。
     *
     * <p>软删（DELETE /documents/{id}）只是给资料及其下卡片打 deleted_at 标记，
     * 一切可恢复。本端点是"真删"，数据不可恢复。</p>
     *
     * @return 删除的卡片数；资料不存在返回 -1
     */
    @DeleteMapping("/{id}/purge")
    public OkEnvelope<Integer> purge(@PathVariable long id) {
        return OkEnvelope.of(purgeService.hardDelete(id));
    }

    /**
     * 续读：读取上次阅读位置。
     *
     * <p>没读过返回 404 {@code READING_PROGRESS_NOT_FOUND} 而不是空对象：
     * 前端据此区分「首次打开」与「服务异常」——前者静默从卷首开始，
     * 后者才提示并回退 localStorage。</p>
     */
    @GetMapping("/{id}/progress")
    public OkEnvelope<ReadingProgressView> progress(@PathVariable long id) {
        ReadingProgressRow row = readingProgress.find(id)
                .orElseThrow(() -> new ApiException(ErrorCode.READING_PROGRESS_NOT_FOUND));
        return OkEnvelope.of(ReadingProgressView.of(row));
    }

    /** 续读：保存阅读位置（UPSERT，同一资料只留一行）。 */
    @PutMapping("/{id}/progress")
    public OkEnvelope<ReadingProgressView> saveProgress(@PathVariable long id,
                                                        @RequestBody(required = false) SaveProgressRequest request) {
        SaveProgressRequest body = request == null
                ? new SaveProgressRequest(null, null, null, null)
                : request;
        ReadingProgressRow saved = readingProgress.save(
                id, body.pageNumber(), body.blockAnchor(), body.scrollRatio(), body.mode());
        return OkEnvelope.of(ReadingProgressView.of(saved));
    }
}

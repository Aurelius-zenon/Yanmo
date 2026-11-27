package com.yanmo.app.api;

import com.yanmo.app.api.dto.DocumentView;
import com.yanmo.app.api.dto.FavoriteRequest;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.DocumentText;
import com.yanmo.app.domain.DocumentTextService;
import com.yanmo.app.domain.SourceRepository;
import com.yanmo.app.domain.Times;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

    public DocumentController(SourceRepository sources, DocumentTextService documentText) {
        this.sources = sources;
        this.documentText = documentText;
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
}

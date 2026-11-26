package com.yanmo.app.api;

import com.yanmo.app.api.dto.DocumentView;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.DocumentText;
import com.yanmo.app.domain.DocumentTextService;
import com.yanmo.app.domain.SourceRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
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
}

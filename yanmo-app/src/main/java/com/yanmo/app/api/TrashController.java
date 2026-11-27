package com.yanmo.app.api;

import com.yanmo.app.api.dto.TrashItem;
import com.yanmo.app.api.dto.TrashView;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.CardRepository;
import com.yanmo.app.domain.SourceRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 收匣 · 废纸篓：一次返回被软删除的书籍与卡片。
 *
 * <p>删除与恢复没有放在这里，而是各自挂在 resource 自己的
 * {@code /api/documents/{id}}、{@code /api/cards/{id}} 上——
 * 这样“删除一本书”仍然由书籍接口负责级联，语义不会分散。</p>
 */
@RestController
@RequestMapping("/api/trash")
public class TrashController {

    private final SourceRepository sources;
    private final CardRepository cards;

    public TrashController(SourceRepository sources, CardRepository cards) {
        this.sources = sources;
        this.cards = cards;
    }

    @GetMapping
    public OkEnvelope<TrashView> list() {
        return OkEnvelope.of(new TrashView(
                sources.listTrash().stream()
                        .map(r -> new TrashItem(r.id(), r.title(), r.deletedAt())).toList(),
                cards.listTrash().stream()
                        .map(r -> new TrashItem(r.id(), r.title(), r.deletedAt())).toList()));
    }
}

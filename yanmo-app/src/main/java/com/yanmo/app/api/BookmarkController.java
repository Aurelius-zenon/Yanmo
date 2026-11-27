package com.yanmo.app.api;

import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.BookmarkRepository;
import com.yanmo.app.domain.BookmarkRow;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 「我的书签」：在正文里钉一条自定义目录。
 *
 * <p>与自动目录（前端按标题生成）的区别：书签属于用户，可以任意命名、修改、删除，
 * 锚点是正文块下标，翻页/滚动两种阅读模式下都能跳回去。</p>
 */
@RestController
@RequestMapping("/api")
public class BookmarkController {

    private final BookmarkRepository bookmarks;

    public BookmarkController(BookmarkRepository bookmarks) {
        this.bookmarks = bookmarks;
    }

    public record BookmarkView(long id, long sourceId, int anchorIdx, String quote, String title, String createdAt) {
        static BookmarkView of(BookmarkRow row) {
            return new BookmarkView(row.id(), row.sourceId(), row.anchorIdx(), row.quote(), row.title(), row.createdAt());
        }
    }

    public record CreateRequest(int anchorIdx, String quote, String title) {
    }

    public record RenameRequest(String title) {
    }

    @GetMapping("/documents/{sourceId}/bookmarks")
    public OkEnvelope<List<BookmarkView>> list(@PathVariable long sourceId) {
        return OkEnvelope.of(bookmarks.list(sourceId).stream().map(BookmarkView::of).toList());
    }

    @PostMapping("/documents/{sourceId}/bookmarks")
    public OkEnvelope<BookmarkView> create(@PathVariable long sourceId, @RequestBody CreateRequest request) {
        String quote = request.quote() == null ? "" : request.quote().trim();
        String title = normalizeTitle(request.title(), quote);
        long id = bookmarks.create(sourceId, Math.max(0, request.anchorIdx()), quote, title);
        BookmarkRow row = bookmarks.list(sourceId).stream()
                .filter(b -> b.id() == id)
                .findFirst()
                .orElse(new BookmarkRow(id, sourceId, Math.max(0, request.anchorIdx()), quote, title, ""));
        return OkEnvelope.of(BookmarkView.of(row));
    }

    @PatchMapping("/bookmarks/{id}")
    public OkEnvelope<Void> rename(@PathVariable long id, @RequestBody RenameRequest request) {
        String title = normalizeTitle(request.title(), "");
        bookmarks.rename(id, title);
        return OkEnvelope.of(null);
    }

    @DeleteMapping("/bookmarks/{id}")
    public OkEnvelope<Void> delete(@PathVariable long id) {
        bookmarks.delete(id);
        return OkEnvelope.of(null);
    }

    /** 没写标题时，用选中的原文截 12 字兜底，避免列表里出现空条目。 */
    private static String normalizeTitle(String title, String quote) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            t = quote.length() > 12 ? quote.substring(0, 12) + "…" : quote;
        }
        return t.isEmpty() ? "书签" : t;
    }
}

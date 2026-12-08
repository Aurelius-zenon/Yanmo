package com.yanmo.app.api;

import com.yanmo.app.api.dto.CardView;
import com.yanmo.app.api.dto.FavoriteRequest;
import com.yanmo.app.api.dto.NoteCardRequest;
import com.yanmo.app.api.dto.ReviewRequest;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.CardRepository;
import com.yanmo.app.domain.CardService;
import com.yanmo.app.domain.CreateCardCommand;
import com.yanmo.app.domain.CreateCardResult;
import com.yanmo.app.domain.ReviewRepository;
import com.yanmo.app.domain.ReviewResult;
import com.yanmo.app.domain.ReviewService;
import com.yanmo.app.domain.Times;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 卡片与复习接口：待复习列表 + 提交评分。
 *
 * <p>评分逻辑全部在 {@link ReviewService}（FSRS）里；
 * 控制器只做参数校验和形状转换——保持“薄控制器”，
 * 这样算法可以脱离 HTTP 单测，接口改版也不用动算法。</p>
 */
@RestController
@RequestMapping("/api")
@Validated
public class CardController {

    private final ReviewRepository reviews;
    private final ReviewService reviewService;
    private final CardService cardService;
    private final CardRepository cards;

    public CardController(ReviewRepository reviews, ReviewService reviewService,
                          CardService cardService, CardRepository cards) {
        this.reviews = reviews;
        this.reviewService = reviewService;
        this.cardService = cardService;
        this.cards = cards;
    }

    /** 待复习卡片：只返回“已到期”的（scheduled_at <= now）。 */
    @GetMapping("/cards/due")
    public OkEnvelope<List<CardView>> due(@RequestParam(defaultValue = "20")
                                          @Min(1) @Max(200) int limit) {
        List<CardView> cards = reviews.listDue(Times.nowLocalIso(), limit)
                .stream().map(CardView::of).toList();
        return OkEnvelope.of(cards);
    }

    /** 提交一次评分，返回新的到期时间与 FSRS 参数。 */
    @PostMapping("/reviews")
    public OkEnvelope<ReviewResult> review(@Valid @RequestBody ReviewRequest request) {
        int elapsed = request.elapsedMs() == null ? 0 : request.elapsedMs();
        return OkEnvelope.of(reviewService.submit(request.cardId(), request.rating(), elapsed));
    }

    /**
     * 创建「摘录卡」（静思 → 结丹入匣）。
     *
     * <p>幂等键由服务端按内容算：同一段摘录、同一出处、同一批注重复提交时，
     * 第二次会命中已有卡片而不是再插一张。这样浏览器双击、网络重放都不会产生重复卡。</p>
     */
    @PostMapping("/cards")
    public OkEnvelope<CreateCardResult> createExcerpt(@Valid @RequestBody NoteCardRequest request) {
        String joined = request.sourceId() + "\u0001" + request.page() + "\u0001"
                + request.cardType() + "\u0001" + request.front().trim() + "\u0001" + request.back().trim();
        String key = "web:" + sha256(joined).substring(0, 40);

        CreateCardResult result = cardService.create(new CreateCardCommand(
                request.front().trim(),
                request.back().trim(),
                request.chapter(),
                request.sourceId(),
                request.page(),
                request.cardType(),
                key));
        return OkEnvelope.of(result);
    }

    /** 收匣：收藏 / 取消收藏。 */
    @PostMapping("/cards/{id}/favorite")
    public OkEnvelope<Void> favorite(@PathVariable long id, @RequestBody FavoriteRequest request) {
        cards.setFavorite(id, request.favorite());
        return OkEnvelope.of(null);
    }

    /** 收匣：移入废纸篓（只软删，复习历史保留）。 */
    @DeleteMapping("/cards/{id}")
    public OkEnvelope<Void> remove(@PathVariable long id) {
        cards.softDelete(id, Times.nowLocalIso());
        return OkEnvelope.of(null);
    }

    /** 收匣：从废纸篓还回。 */
    @PostMapping("/cards/{id}/restore")
    public OkEnvelope<Void> restore(@PathVariable long id) {
        cards.restore(id);
        return OkEnvelope.of(null);
    }

    /**
     * 彻底销毁：真删卡片（不走废纸篓），同事务级联清理 FTS + 复习历史 + KG 五表。
     *
     * <p>软删（DELETE /cards/{id}）只是给卡片打 deleted_at 标记，
     * 复习历史和 KG 数据都保留——恢复后一切照旧。
     * 本端点是"真删"，数据不可恢复。</p>
     */
    @DeleteMapping("/cards/{id}/purge")
    public OkEnvelope<Boolean> purge(@PathVariable long id) {
        return OkEnvelope.of(cardService.hardDelete(id));
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256；走到这里说明运行环境被裁剪，属于致命配置错误
            throw new IllegalStateException("缺少 SHA-256 实现", e);
        }
    }
}

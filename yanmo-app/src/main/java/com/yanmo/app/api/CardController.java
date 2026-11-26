package com.yanmo.app.api;

import com.yanmo.app.api.dto.CardView;
import com.yanmo.app.api.dto.ReviewRequest;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.ReviewRepository;
import com.yanmo.app.domain.ReviewResult;
import com.yanmo.app.domain.ReviewService;
import com.yanmo.app.domain.Times;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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

    public CardController(ReviewRepository reviews, ReviewService reviewService) {
        this.reviews = reviews;
        this.reviewService = reviewService;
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
}

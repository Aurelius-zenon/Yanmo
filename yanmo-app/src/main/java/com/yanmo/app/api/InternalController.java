package com.yanmo.app.api;

import com.yanmo.app.api.dto.CardView;
import com.yanmo.app.api.dto.CreateCardRequest;
import com.yanmo.app.api.dto.FeynmanTurnCountView;
import com.yanmo.app.api.dto.FeynmanTurnsView;
import com.yanmo.app.api.dto.SaveFeynmanTurnRequest;
import com.yanmo.app.api.dto.SourceOption;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.CardRepository;
import com.yanmo.app.domain.CardService;
import com.yanmo.app.domain.CreateCardCommand;
import com.yanmo.app.domain.CreateCardResult;
import com.yanmo.app.domain.DocumentText;
import com.yanmo.app.domain.DocumentTextService;
import com.yanmo.app.domain.FeynmanSessionService;
import com.yanmo.app.domain.SourceRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 内部接口：供 Python AI 服务调用（{@code X-Internal-Token} 由过滤器统一校验）。
 *
 * <h2>为什么“卡片写入”只有这一个入口</h2>
 * <p>契约规定 app.db 的唯一写者是 Java。AI 侧即使在生成卡片，
 * 也必须先请用户确认，再调这里落库——这样“模型写数据”永远隔着一道人审。
 * 同时所有写入都带幂等键，重试不会产生重复卡片。</p>
 */
@RestController
@RequestMapping("/internal/v1")
@Validated
public class InternalController {

    private final SourceRepository sources;
    private final CardRepository cards;
    private final CardService cardService;
    private final DocumentTextService documentTextService;
    private final FeynmanSessionService feynmanSessions;

    public InternalController(SourceRepository sources, CardRepository cards,
                              CardService cardService, DocumentTextService documentTextService,
                              FeynmanSessionService feynmanSessions) {
        this.sources = sources;
        this.cards = cards;
        this.cardService = cardService;
        this.documentTextService = documentTextService;
        this.feynmanSessions = feynmanSessions;
    }

    /** 资料清单：AI 全量重建索引时枚举 sourceId。 */
    @GetMapping("/sources")
    public OkEnvelope<List<SourceOption>> sources() {
        return OkEnvelope.of(sources.list(null).stream()
                .map(row -> new SourceOption(row.id(), row.title()))
                .toList());
    }

    /** 全文（建索引时用）。 */
    @GetMapping("/documents/{id}/text")
    public OkEnvelope<DocumentText> documentText(@PathVariable long id) {
        return OkEnvelope.of(documentTextService.fullText(id));
    }

    /** 单页文本（工具 {@code read_source_page} 的落点）。 */
    @GetMapping("/documents/{id}/page/{n}")
    public OkEnvelope<DocumentText> documentPage(@PathVariable long id, @PathVariable int n) {
        return OkEnvelope.of(documentTextService.pageText(id, n));
    }

    /** 卡片落库（幂等）：HITL 确认后由 AI 调用。 */
    @PostMapping("/cards")
    public OkEnvelope<CreateCardResult> createCard(@Valid @RequestBody CreateCardRequest request) {
        CreateCardCommand command = new CreateCardCommand(
                request.front(),
                request.back(),
                request.chapter(),
                request.sourceId(),
                request.page(),
                request.cardType(),
                request.idempotencyKey(),
                request.mind());
        return OkEnvelope.of(cardService.create(command));
    }

    /** 卡片列表：AI 侧“文档 → 卡片”双向链接与前端复习页共用。 */
    @GetMapping("/cards")
    public OkEnvelope<List<CardView>> listCards(@RequestParam(required = false) Long sourceId,
                                                @RequestParam(required = false) String type,
                                                @RequestParam(defaultValue = "50")
                                                @Min(1) @Max(200) int limit) {
        if (sourceId == null) {
            // 目前没有“全库列卡”的需求，显式要求 sourceId，避免误拉全表
            return OkEnvelope.of(List.of());
        }
        return OkEnvelope.of(cards.listBySource(sourceId, type, limit)
                .stream().map(CardView::of).toList());
    }

    /** FTS5 检索：工具 {@code search_cards} 的落点。 */
    @GetMapping("/cards/search")
    public OkEnvelope<List<CardView>> searchCards(
            @RequestParam @Size(min = 1, max = 200, message = "长度 1~200") String q,
            @RequestParam(defaultValue = "5") @Min(1) @Max(50) int limit) {
        return OkEnvelope.of(cards.search(q, limit).stream().map(CardView::of).toList());
    }

    /**
     * 费曼会话落轮（幂等）：AI 在一轮回答正常结束后调用。
     *
     * <p>为什么由 AI 主动推、而不是 Java 去拉？
     * 只有 AI 知道「这一轮是否正常结束、是否被客户端中断」；
     * Java 去拉无法区分「回答到一半」与「回答完」，会把半截答案存进历史。</p>
     */
    @PostMapping("/feynman/turns")
    public OkEnvelope<FeynmanTurnCountView> appendFeynmanTurn(
            @RequestBody SaveFeynmanTurnRequest request) {
        int turnCount = feynmanSessions.appendTurn(
                request.threadId(), request.sourceId(), request.page(), request.seq(),
                request.question(), request.answer());
        return OkEnvelope.of(new FeynmanTurnCountView(turnCount));
    }

    /**
     * 会话轮次（冷启动回填用）：AI 进程重启后从这里恢复上下文。
     *
     * <p>没聊过也返回 200 + 空数组，而不是 404：
     * 冷启动检查的语义是「有没有可回填的轮次」，空集是正常结果，
     * 让调用方为「新会话」单独写一条异常分支只会增加漏判。</p>
     */
    @GetMapping("/feynman/sessions/{threadId}/turns")
    public OkEnvelope<FeynmanTurnsView> feynmanTurns(@PathVariable String threadId) {
        return OkEnvelope.of(FeynmanTurnsView.of(feynmanSessions.turns(threadId)));
    }
}

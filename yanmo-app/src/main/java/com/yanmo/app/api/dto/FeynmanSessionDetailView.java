package com.yanmo.app.api.dto;

import com.yanmo.app.domain.FeynmanSessionRow;
import com.yanmo.app.domain.FeynmanTurnRow;

import java.util.List;

/**
 * 单段旧谈的完整内容：会话摘要 + 全部轮次。
 *
 * <p>为什么合成一个对象返回，而不是让前端先查摘要再查轮次？
 * 点击旧谈是一次「打开」动作，两次往返之间用户可能已经切页；
 * 一次返回能保证「打开的这段会话」与「渲染的轮次」属于同一 thread。</p>
 */
public record FeynmanSessionDetailView(
        FeynmanSessionView session,
        List<FeynmanTurnView> turns
) {

    public static FeynmanSessionDetailView of(FeynmanSessionRow session, List<FeynmanTurnRow> turns) {
        return new FeynmanSessionDetailView(
                FeynmanSessionView.of(session),
                turns.stream().map(FeynmanTurnView::of).toList());
    }
}

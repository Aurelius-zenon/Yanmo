package com.yanmo.app.api.dto;

import com.yanmo.app.domain.FeynmanTurnRow;

import java.util.List;

/**
 * 某会话的轮次集合：{@code {turns:[...]}}。
 *
 * <p>为什么包一层对象而不是直接返回数组？
 * 会话级信息（如后续要加的「回填是否完成」）可以平滑加在这里，
 * 不必把响应从数组改成对象而破坏既有调用方。</p>
 */
public record FeynmanTurnsView(List<FeynmanTurnView> turns) {

    public static FeynmanTurnsView of(List<FeynmanTurnRow> rows) {
        return new FeynmanTurnsView(rows.stream().map(FeynmanTurnView::of).toList());
    }
}

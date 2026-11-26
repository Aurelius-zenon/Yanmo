package com.yanmo.app.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 复习评分请求。
 *
 * @param cardId    卡片 id
 * @param rating    1=Again 2=Hard 3=Good 4=Easy
 * @param elapsedMs 作答耗时（毫秒），可空
 */
public record ReviewRequest(
        @NotNull(message = "不能为空") @Min(value = 1, message = "必须大于 0")
        Long cardId,

        @NotNull(message = "不能为空") @Min(value = 1, message = "最小 1") @Max(value = 4, message = "最大 4")
        Integer rating,

        @Min(value = 0, message = "不能为负")
        Integer elapsedMs
) {
}

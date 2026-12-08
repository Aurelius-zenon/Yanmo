package com.yanmo.app.api.dto;

/**
 * 内部接口「落一轮问答」的请求体（AI → Java）。
 *
 * <p>为什么字段全用包装类型？
 * 缺字段与「值为 0」必须区分：sourceId=0 是合法的 freechat 会话，
 * 而没传 sourceId 是调用方 bug。包装类型让二者在 Service 里分得清。</p>
 *
 * @param threadId 会话标识，必须与 sourceId/page 自洽
 * @param sourceId 资料 id（freechat 为 0）
 * @param page     页码（从 0 开始）
 * @param seq      轮次序号（从 1 开始，重复提交幂等）
 * @param question 用户提问原文
 * @param answer   模型完整回答
 */
public record SaveFeynmanTurnRequest(
        String threadId,
        Long sourceId,
        Integer page,
        Integer seq,
        String question,
        String answer
) {
}

package com.yanmo.app.common;

/**
 * 失败信封：{@code {"ok": false, "error": {"code", "message", "traceId"}}}。
 *
 * <p>三条硬约束（来自 {@code contracts/error-codes.md}）：
 * 1. {@code message} 面向用户，不含堆栈/SQL/密钥/内部路径；
 * 2. 堆栈只进日志与 Sentry，靠 traceId 关联；
 * 3. 形状不可变——前后端与 Python 三端共用同一套解析。</p>
 */
public record ErrorEnvelope(boolean ok, Error error) {

    /**
     * @param code    机器可读的错误码（{@link ErrorCode} 的枚举名）
     * @param message 人话文案
     * @param traceId 关联日志的 id
     */
    public record Error(String code, String message, String traceId) {
    }

    public static ErrorEnvelope of(ErrorCode code) {
        return of(code, code.defaultMessage());
    }

    public static ErrorEnvelope of(ErrorCode code, String message) {
        return new ErrorEnvelope(false, new Error(code.name(), message, TraceContext.get()));
    }

    public static ErrorEnvelope of(ErrorCode code, String message, String traceId) {
        return new ErrorEnvelope(false, new Error(code.name(), message, traceId));
    }
}

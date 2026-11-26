package com.yanmo.app.common;

import org.springframework.http.HttpStatus;

/**
 * 错误码枚举 —— {@code contracts/error-codes.md} 的 Java 镜像。
 *
 * <p>为什么用枚举而不是字符串常量？
 * 枚举把“code / HTTP 状态 / 默认文案”绑成一个整体，写错一个字母编译期就报错；
 * 而字符串常量只能靠自觉，最终会出现 {@code VALIDATION_FAIL} 这种拼写幽灵。</p>
 *
 * <p>约定：{@code name()} 就是响应体里的 {@code error.code}，
 * 因此枚举名必须是全大写下划线，且**不得复用语义**（见 error-codes.md §5）。</p>
 */
public enum ErrorCode {

    /** 参数校验失败（必填缺失、长度越界、格式不符）。 */
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_ENTITY, "参数校验失败"),

    /** 未认证或凭证过期：缺 Authorization、签名非法、exp 已过。 */
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "登录已过期，请重新登录"),

    /** 已认证但无权访问：内部令牌不匹配、跨用户资源。 */
    FORBIDDEN(HttpStatus.FORBIDDEN, "没有访问权限"),

    /** 资源不存在。 */
    NOT_FOUND(HttpStatus.NOT_FOUND, "资源不存在"),

    /** 幂等键冲突但内容不一致：提示用户刷新后重试。 */
    CONFLICT(HttpStatus.CONFLICT, "数据已变化，请刷新后重试"),

    /** AI 服务不可达 / 熔断打开。 */
    AI_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "学习助手暂时不可用，请稍后重试"),

    /** 读超时（流式 60s 无数据）。 */
    AI_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "生成超时，请重试"),

    /** 上游模型限流（本期仅透传）。 */
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试"),

    /** 未分类异常：日志里有堆栈，用户只看到 traceId。 */
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR, "服务出了点问题，请稍后重试");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}

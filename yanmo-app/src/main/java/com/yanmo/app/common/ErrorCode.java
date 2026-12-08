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

    /**
     * 该资料还没有阅读进度（首次打开）。
     *
     * <p>为什么不复用 {@link #NOT_FOUND}？前端需要区分「资料不存在」（应报错）
     * 与「还没读过」（应从卷首开始，静默降级）。</p>
     */
    READING_PROGRESS_NOT_FOUND(HttpStatus.NOT_FOUND, "尚未有阅读记录"),

    /**
     * 指定的费曼会话不存在（旧谈列表被点开但已被清理/从未落库）。
     *
     * <p>与 {@link #READING_PROGRESS_NOT_FOUND} 同理：前端需要区分
     * 「这段旧谈没了」（刷新列表即可）与「服务异常」（提示重试）。</p>
     */
    FEYNMAN_SESSION_NOT_FOUND(HttpStatus.NOT_FOUND, "该对话不存在或已被清理"),

    /**
     * 知识图谱快照重建失败（查询子图时 version 不一致需要重建，但聚合 SQL 或 JSON 序列化抛异常）。
     *
     * <p>为什么加这个码而不是让它变成 INTERNAL？前端需要区分
     * 「图谱暂时不可用（降级隐藏脉络面板）」与「阅读器本身挂了（提示重试）」。</p>
     */
    KG_SNAPSHOT_REBUILD_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "知识图谱暂时不可用，稍后自动恢复"),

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

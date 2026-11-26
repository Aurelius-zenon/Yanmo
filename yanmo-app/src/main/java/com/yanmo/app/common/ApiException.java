package com.yanmo.app.common;

/**
 * 业务异常：携带“错误码 + 面向用户的文案”。
 *
 * <p>它和 {@link RuntimeException} 的区别只有一个：知道自己是“可预期错误”。
 * 全局异常处理器据此把 401/403/404/409/422/503 分别映射成正确的 HTTP 状态，
 * 而把未捕获的异常统一按 500 INTERNAL 处理（不泄露堆栈给用户）。</p>
 *
 * <p>为什么继承 RuntimeException 而不是受检异常？
 * 业务代码里几乎每一层都会抛，受检异常会迫使每层 {@code throws} 或包装，
 * 结果是满屏 try/catch 却没有真正处理任何东西（典型的“异常噪音”）。</p>
 */
public class ApiException extends RuntimeException {

    private final ErrorCode code;

    public ApiException(ErrorCode code) {
        this(code, code.defaultMessage());
    }

    public ApiException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ApiException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}

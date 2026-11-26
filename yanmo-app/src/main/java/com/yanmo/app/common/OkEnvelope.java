package com.yanmo.app.common;

/**
 * 成功信封：{@code {"ok": true, "data": ..., "traceId": "..."}}。
 *
 * <p>为什么所有接口都套一层信封，而不是直接返回 data？
 * 前端只需要写一份“先看 ok，再取 data 或 error”的解包逻辑；
 * 若有的接口裸返回数组、有的返回对象，调用方就得为每个接口写特例，
 * 时间一长必然出现“某个接口忘了判 ok”的线上事故。</p>
 *
 * @param ok      恒为 true（常量字段让前端可以早期分支）
 * @param data    业务数据，可为 null
 * @param traceId 便于用户报错时提供
 * @param <T>     业务数据类型
 */
public record OkEnvelope<T>(boolean ok, T data, String traceId) {

    public static <T> OkEnvelope<T> of(T data) {
        return new OkEnvelope<>(true, data, TraceContext.get());
    }

    /**
     * 显式指定 traceId 的版本。
     *
     * <p>用于“异步线程里已经不在原请求线程”的场景：
     * StreamingResponseBody 的回调跑在 MVC 的异步线程池，MDC 不会自动延续，
     * 由调用方把发起请求时的 traceId 传进来更可靠。</p>
     */
    public static <T> OkEnvelope<T> of(T data, String traceId) {
        return new OkEnvelope<>(true, data, traceId);
    }
}

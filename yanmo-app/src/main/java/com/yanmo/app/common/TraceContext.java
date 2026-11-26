package com.yanmo.app.common;

import org.slf4j.MDC;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * traceId 上下文：一次请求的“身份证”。
 *
 * <p>为什么需要它？
 * 双服务架构下，一次“问 AI 一句话”会横跨浏览器 → Java → Python → 模型。
 * 出问题时只看 Java 日志无法定位是哪一环节慢/错；把同一个 traceId 写进：
 * <ul>
 *   <li>HTTP 响应头 {@code X-Trace-Id}（前端报错时能抄给开发者）</li>
 *   <li>日志 MDC（Java 每行日志自动带上）</li>
 *   <li>出站请求头 {@code X-Trace-Id}（Python 侧继续往下传）</li>
 * </ul>
 * 三者串起来，文件之间就有了“共同语言”。</p>
 *
 * <p>实现上借助 SLF4J 的 MDC（ThreadLocal 的 Map），
 * 因此必须在请求结束时 {@link #clear()}，否则线程池复用会把 traceId 串到下一个请求。</p>
 */
public final class TraceContext {

    /** MDC 的 key 与日志 pattern 中的 %X{traceId} 对应。 */
    public static final String MDC_KEY = "traceId";

    /** 响应/请求头名称。 */
    public static final String HEADER = "X-Trace-Id";

    /**
     * 只接受“安全的” traceId 字符集。
     * 为什么限制？traceId 会被写进日志与响应头，若原样转发用户提供的任意字符串，
     * 会出现日志注入（换行伪造日志）与响应头注入。
     */
    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private TraceContext() {
    }

    /**
     * 生成新的 traceId：16 位十六进制，足够单机唯一，又不至于让日志太长。
     */
    public static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /**
     * 采用上游传来的 traceId（若合法），否则新建。
     *
     * <p>“透传优先”让跨服务链路自然串起来：Java 收到 Python/网关的 id 就不再另起炉灶。</p>
     */
    public static String adopt(String incoming) {
        return (incoming != null && SAFE.matcher(incoming).matches()) ? incoming : newId();
    }

    public static void set(String traceId) {
        MDC.put(MDC_KEY, traceId);
    }

    /** 当前线程的 traceId；没有则返回空串（日志 pattern 的默认值靠 :- 语法兜底）。 */
    public static String get() {
        String value = MDC.get(MDC_KEY);
        return value == null ? "" : value;
    }

    public static void clear() {
        MDC.remove(MDC_KEY);
    }
}

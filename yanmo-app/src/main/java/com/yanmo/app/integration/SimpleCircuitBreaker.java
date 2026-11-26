package com.yanmo.app.integration;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;

import java.time.Duration;
import java.time.Instant;

/**
 * 轻量熔断器：连续失败 N 次后“打开”，在窗口期内直接拒绝，窗口过后放行探测。
 *
 * <h2>为什么自己写而不引入 Resilience4j？</h2>
 * <p>本项目的熔断需求只有一条：<b>AI 服务挂掉时不要拖着用户干等</b>。
 * Resilience4j 功能强大（舱壁、限流、指标、Spring 集成），但对单人项目来说
 * 依赖面与学习成本都偏高。这里用一个约 60 行、可单测的状态机表达同样的语义：
 * <pre>
 *   CLOSED --(连续失败 N 次)--> OPEN --(窗口到期)--> HALF_OPEN --(成功)--> CLOSED
 *                                                       └──(失败)--> OPEN
 * </pre>
 * 语义简化：不统计“半开时允许几个请求”，一次探测失败就重新打开。</p>
 *
 * <h2>线程安全</h2>
 * <p>用 {@code synchronized} 保护：熔断器是“低频写、高频读”的对象，
 * 锁竞争可忽略，换来的是不会有“计数丢失/重复打开”的竞态。</p>
 */
public class SimpleCircuitBreaker {

    private final int failureThreshold;
    private final Duration openDuration;

    private int consecutiveFailures;
    private Instant openedAt;

    public SimpleCircuitBreaker(int failureThreshold, Duration openDuration) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDuration = openDuration;
    }

    /**
     * 请求前调用：熔断中直接抛 503，避免继续打一个已知故障的服务。
     *
     * @throws ApiException AI_UNAVAILABLE
     */
    public synchronized void assertAvailable() {
        if (isOpenInternal()) {
            throw new ApiException(ErrorCode.AI_UNAVAILABLE, "学习助手暂时不可用（熔断中），请稍后重试");
        }
    }

    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        openedAt = null;
    }

    public synchronized void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            openedAt = Instant.now();
            consecutiveFailures = 0;
        }
    }

    /** 仅用于测试与健康检查展示。 */
    public synchronized boolean isOpen() {
        return isOpenInternal();
    }

    private boolean isOpenInternal() {
        return openedAt != null && Instant.now().isBefore(openedAt.plus(openDuration));
    }
}

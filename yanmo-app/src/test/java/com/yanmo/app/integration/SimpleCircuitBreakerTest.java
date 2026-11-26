package com.yanmo.app.integration;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 熔断器状态机测试。 */
class SimpleCircuitBreakerTest {

    @Test
    void opens_after_threshold_failures() {
        SimpleCircuitBreaker breaker = new SimpleCircuitBreaker(2, Duration.ofSeconds(30));
        breaker.recordFailure();
        assertFalse(breaker.isOpen());
        breaker.recordFailure();
        assertTrue(breaker.isOpen());

        ApiException ex = assertThrows(ApiException.class, breaker::assertAvailable);
        assertEquals(ErrorCode.AI_UNAVAILABLE, ex.code());
    }

    @Test
    void success_resets_failure_count() {
        SimpleCircuitBreaker breaker = new SimpleCircuitBreaker(2, Duration.ofSeconds(30));
        breaker.recordFailure();
        breaker.recordSuccess();
        breaker.recordFailure();
        assertFalse(breaker.isOpen(), "成功后计数应归零");
    }

    @Test
    void allows_traffic_again_after_window() throws InterruptedException {
        SimpleCircuitBreaker breaker = new SimpleCircuitBreaker(1, Duration.ofMillis(30));
        breaker.recordFailure();
        assertTrue(breaker.isOpen());
        Thread.sleep(60);
        assertDoesNotThrow(breaker::assertAvailable, "窗口到期后应放行探测请求");
    }

    @Test
    void failure_after_half_open_reopens() throws InterruptedException {
        SimpleCircuitBreaker breaker = new SimpleCircuitBreaker(1, Duration.ofMillis(30));
        breaker.recordFailure();
        Thread.sleep(60);
        breaker.assertAvailable();
        breaker.recordFailure();
        assertTrue(breaker.isOpen());
    }
}

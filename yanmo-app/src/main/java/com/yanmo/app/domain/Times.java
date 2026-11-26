package com.yanmo.app.domain;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * 时间格式约定 —— 与 Python 侧 {@code datetime.now().isoformat()} 保持可互读。
 *
 * <p>为什么统一“本地时间 + 无时区后缀”？
 * app.db 是两套服务共享的既有数据，历史行都是本地 naive ISO 字符串。
 * 如果 Java 突然写入带 {@code +08:00} 的值，Python 侧 {@code fromisoformat}
 * 读到的就是 aware datetime，和 naive 值比较会直接抛 TypeError。
 * 因此“存本地、算用 UTC”是本项目的铁律：
 * <ul>
 *   <li>写库：本地时间字符串（本类）</li>
 *   <li>FSRS 计算：瞬时时间（{@link java.time.Instant}），与 py-fsrs 一致用 UTC</li>
 * </ul></p>
 */
public final class Times {

    private Times() {
    }

    /** 当前本地时间，精确到毫秒（Python 的微秒精度对本场景没有意义）。 */
    public static String nowLocalIso() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    /** 指定时刻的本地 ISO 字符串。 */
    public static String toLocalIso(LocalDateTime time) {
        return time.truncatedTo(ChronoUnit.MILLIS).toString();
    }
}

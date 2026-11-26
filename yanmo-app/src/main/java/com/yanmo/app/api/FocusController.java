package com.yanmo.app.api;

import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.domain.FocusRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.DayOfWeek;
import java.time.LocalDate;

/**
 * 首页「学时小计」用的专注统计。
 *
 * <p>口径：今日 = 本地零点起；本周 = 本周一零点起；本月 = 本月 1 日零点起。
 * 与旧站一致（旧站也是 SQLite 本地时间），这样从旧站迁移过来数字不会跳动。</p>
 */
@RestController
@RequestMapping("/api/focus")
public class FocusController {

    private final FocusRepository focus;

    public FocusController(FocusRepository focus) {
        this.focus = focus;
    }

    public record FocusStats(long todayMs, long weekMs, long monthMs) {
    }

    @GetMapping("/stats")
    public OkEnvelope<FocusStats> stats() {
        LocalDate today = LocalDate.now();
        LocalDate monday = today.with(DayOfWeek.MONDAY);
        LocalDate firstOfMonth = today.withDayOfMonth(1);
        return OkEnvelope.of(new FocusStats(
                focus.sumSince(startOf(today)),
                focus.sumSince(startOf(monday)),
                focus.sumSince(startOf(firstOfMonth))));
    }

    private static String startOf(LocalDate date) {
        // 与旧站写入格式对齐：2026-11-26T00:00（ISO，无时区）。SQLite 字符串比较即可定序。
        return date.atStartOfDay().toString();
    }
}

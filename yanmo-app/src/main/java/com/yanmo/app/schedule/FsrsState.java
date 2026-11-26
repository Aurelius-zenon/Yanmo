package com.yanmo.app.schedule;

/**
 * FSRS 卡片状态（与 py-fsrs 的 {@code State} 数值一致）。
 *
 * <p>三个状态对应三种排程逻辑：
 * <ul>
 *   <li>{@link #LEARNING}：新卡/学习步。间隔是“分钟级”（1 分钟、10 分钟）；
 *       走完学习步才升入 Review；</li>
 *   <li>{@link #REVIEW}：长期复习。间隔按稳定性算“天级”；</li>
 *   <li>{@link #RELEARNING}：复习时忘了，回到 10 分钟后再来一次。</li>
 * </ul>
 * 数值必须与 Python 端持久化的 {@code fsrs_state} 完全一致，否则读取旧数据会错位。</p>
 */
public enum FsrsState {

    LEARNING(1),
    REVIEW(2),
    RELEARNING(3);

    private final int code;

    FsrsState(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static FsrsState fromCode(int code) {
        for (FsrsState state : values()) {
            if (state.code == code) {
                return state;
            }
        }
        throw new IllegalArgumentException("未知状态：" + code);
    }
}

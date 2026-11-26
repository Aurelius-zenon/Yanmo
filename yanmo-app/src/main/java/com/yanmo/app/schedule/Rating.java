package com.yanmo.app.schedule;

/**
 * 复习评分（1~4），与 {@code contracts/fsrs-params.json · ratingMapping} 一致。
 *
 * <p>为什么用枚举而不是 int？
 * FSRS 的公式里到处是“rating == 2 才有 hard penalty”这类判定，
 * 写 {@code rating == 2} 时读者要回头查表；写 {@code Rating.HARD} 则自解释。</p>
 */
public enum Rating {

    /** 完全忘记。 */
    AGAIN(1),
    /** 想起来了但很吃力。 */
    HARD(2),
    /** 正常回忆。 */
    GOOD(3),
    /** 秒答，太简单。 */
    EASY(4);

    private final int code;

    Rating(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static Rating fromCode(int code) {
        for (Rating rating : values()) {
            if (rating.code == code) {
                return rating;
            }
        }
        throw new IllegalArgumentException("未知评分：" + code);
    }
}

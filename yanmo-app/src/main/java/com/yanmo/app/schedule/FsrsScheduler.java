package com.yanmo.app.schedule;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * FSRS-6 调度器 —— 纯计算，无数据库、无 Spring 依赖（除了注入参数）。
 *
 * <h2>FSRS 在算什么？</h2>
 * <p>FSRS 把“一张卡片的记忆状态”抽象成两个数：
 * <ul>
 *   <li><b>稳定性 S</b>：记忆能保持多久（单位：天）。S 越大，下次复习可以隔越久；</li>
 *   <li><b>难度 D</b>（1~10）：这个知识点对你有多难。D 越大，复习后 S 增长越慢。</li>
 * </ul>
 * 每次评分后：
 * <ol>
 *   <li>用“当前可提取概率 R” + 评分，推出新的 S（记住→变长；忘记→变短）；</li>
 *   <li>用评分更新 D（越简单，D 越小，但会向均值回落，避免“一次秒答就永久变简单”）；</li>
 *   <li>用新 S 反推“下次间隔 = 让留存率降到 desiredRetention 所需的天数”。</li>
 * </ol></p>
 *
 * <h2>为什么逐行照抄 py-fsrs？</h2>
 * <p>契约要求 Java 与 Python 对同一输入的输出误差 ≤ 1e-6
 * （{@code contracts/fsrs-golden.jsonl} 500 条用例）。
 * 任何“我觉得这样更好”的微调都会让两端算出不同的到期日，
 * 最终表现为“同一天在网页上显示该复习，在 Python 脚本里却不用”。
 * 因此本类的注释只解释含义，公式严格对齐 py-fsrs 6.x。</p>
 *
 * <h2>为什么没有 fuzzing（随机抖动）？</h2>
 * <p>契约里 {@code enableFuzzing=false}：随机抖动会让结果不可复现，
 * 既无法做黄金用例比对，也不利于排查问题。防扎堆交给前端的分批展示。</p>
 */
@Component
public class FsrsScheduler {

    /** 稳定性下限：再小也保留 0.001 天，避免除零与 pow(0, 负数)。 */
    private static final double STABILITY_MIN = 0.001;

    private static final double MIN_DIFFICULTY = 1.0;
    private static final double MAX_DIFFICULTY = 10.0;

    private final FsrsParams params;
    private final double decay;
    private final double factor;

    public FsrsScheduler(FsrsParams params) {
        this.params = params;
        this.decay = params.decay();
        this.factor = params.factor();
    }

    /**
     * 核心入口：给定卡片旧状态 + 本次评分 + 复习时刻，返回新状态。
     *
     * @param card       旧状态（不可变，不会被修改）
     * @param rating     用户评分
     * @param reviewedAt 本次复习时刻（UTC）
     */
    public FsrsCard review(FsrsCard card, Rating rating, Instant reviewedAt) {
        FsrsState state = card.stateEnum();
        Double stability = card.stability();
        Double difficulty = card.difficulty();
        Integer step = card.step();

        // 距离上次复习过了几个“整天”。Python 的 timedelta.days 向下取整，
        // 所以这里用 floorDiv（Math.floorDiv(-3600, 86400) == -1，与 Python 一致）
        long daysSinceLast = card.lastReview() == null ? -1 : floorDays(card.lastReview(), reviewedAt);

        Instant due;
        switch (state) {
            case LEARNING -> {
                int currentStep = step == null ? 0 : step;
                if (stability == null || difficulty == null) {
                    // 首次复习：S/D 由评分直接初始化（w[0..3] 就是四种评分的初始稳定性）
                    stability = initialStability(rating);
                    difficulty = initialDifficulty(rating, true);
                } else if (daysSinceLast >= 0 && daysSinceLast < 1) {
                    // 同一天内重复复习：走“短期记忆”公式，而不是长期遗忘曲线
                    stability = shortTermStability(stability, rating);
                    difficulty = nextDifficulty(difficulty, rating);
                } else {
                    stability = nextStability(difficulty, stability, retrievability(card, reviewedAt), rating);
                    difficulty = nextDifficulty(difficulty, rating);
                }

                // 学习步已走完（或用的是“没有学习步”的配置）→ 升入 Review
                boolean finishedSteps = params.learningStepsSeconds().length == 0
                        || (currentStep >= params.learningStepsSeconds().length && rating != Rating.AGAIN);

                if (finishedSteps) {
                    state = FsrsState.REVIEW;
                    step = null;
                    due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                } else if (rating == Rating.AGAIN) {
                    step = 0;
                    due = reviewedAt.plusSeconds(params.learningStepsSeconds()[0]);
                } else if (rating == Rating.HARD) {
                    // Hard：停在原步；但第 0 步要给出“介于两档之间”的间隔
                    due = reviewedAt.plus(learningStepInterval(currentStep, params.learningStepsSeconds()), ChronoUnit.MILLIS);
                } else if (rating == Rating.GOOD) {
                    if (currentStep + 1 == params.learningStepsSeconds().length) {
                        state = FsrsState.REVIEW;
                        step = null;
                        due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                    } else {
                        step = currentStep + 1;
                        due = reviewedAt.plusSeconds(params.learningStepsSeconds()[currentStep + 1]);
                    }
                } else { // EASY：直接毕业
                    state = FsrsState.REVIEW;
                    step = null;
                    due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                }
            }
            case REVIEW -> {
                requireState(stability, difficulty, state);
                if (daysSinceLast >= 0 && daysSinceLast < 1) {
                    stability = shortTermStability(stability, rating);
                } else {
                    stability = nextStability(difficulty, stability, retrievability(card, reviewedAt), rating);
                }
                difficulty = nextDifficulty(difficulty, rating);

                if (rating == Rating.AGAIN && params.relearningStepsSeconds().length > 0) {
                    // 忘了：进入重学，10 分钟后再来一次（不直接算天级间隔）
                    state = FsrsState.RELEARNING;
                    step = 0;
                    due = reviewedAt.plusSeconds(params.relearningStepsSeconds()[0]);
                } else {
                    due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                }
            }
            case RELEARNING -> {
                requireState(stability, difficulty, state);
                int currentStep = step == null ? 0 : step;
                if (daysSinceLast >= 0 && daysSinceLast < 1) {
                    stability = shortTermStability(stability, rating);
                } else {
                    stability = nextStability(difficulty, stability, retrievability(card, reviewedAt), rating);
                }
                difficulty = nextDifficulty(difficulty, rating);

                boolean finishedSteps = params.relearningStepsSeconds().length == 0
                        || (currentStep >= params.relearningStepsSeconds().length && rating != Rating.AGAIN);

                if (finishedSteps) {
                    state = FsrsState.REVIEW;
                    step = null;
                    due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                } else if (rating == Rating.AGAIN) {
                    step = 0;
                    due = reviewedAt.plusSeconds(params.relearningStepsSeconds()[0]);
                } else if (rating == Rating.HARD) {
                    due = reviewedAt.plus(relearningStepInterval(currentStep, params.relearningStepsSeconds()), ChronoUnit.MILLIS);
                } else if (rating == Rating.GOOD) {
                    if (currentStep + 1 == params.relearningStepsSeconds().length) {
                        state = FsrsState.REVIEW;
                        step = null;
                        due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                    } else {
                        step = currentStep + 1;
                        due = reviewedAt.plusSeconds(params.relearningStepsSeconds()[currentStep + 1]);
                    }
                } else { // EASY
                    state = FsrsState.REVIEW;
                    step = null;
                    due = reviewedAt.plus(nextIntervalDays(stability), ChronoUnit.DAYS);
                }
            }
            default -> throw new IllegalStateException("未知状态：" + state);
        }

        return new FsrsCard(card.cardId(), state.code(), step, stability, difficulty, due, reviewedAt);
    }

    /**
     * 可提取概率 R：现在还记得的概率（0~1）。
     *
     * <pre>R(t, S) = (1 + FACTOR · t / S) ^ DECAY</pre>
     *
     * <p>t 只取“整天”，与 py-fsrs 的 {@code (now - last_review).days} 一致。</p>
     */
    public double retrievability(FsrsCard card, Instant at) {
        if (card.lastReview() == null || card.stability() == null || card.stability() <= 0) {
            return 0.0;
        }
        long elapsedDays = Math.max(0, floorDays(card.lastReview(), at));
        return Math.pow(1 + factor * elapsedDays / card.stability(), decay);
    }

    // ── 内部公式（严格对齐 py-fsrs/src/fsrs/scheduler.py） ──────────────────

    private double initialStability(Rating rating) {
        return Math.max(params.weights()[rating.code() - 1], STABILITY_MIN);
    }

    private double initialDifficulty(Rating rating, boolean clamp) {
        double value = params.weights()[4] - Math.exp(params.weights()[5] * (rating.code() - 1)) + 1;
        return clamp ? clampDifficulty(value) : value;
    }

    /**
     * 难度更新：线性阻尼 + 向均值回归。
     *
     * <p>两个机制各解决一个问题：
     * <ul>
     *   <li>线性阻尼 {@code (10-D)·Δ/9}：D 接近 10 时改动幅度自然变小，不会越界；</li>
     *   <li>均值回归 {@code w[7]}：长期看 D 会被拉回“Easy 的初始难度”，
     *       防止“连续几次秒答 → D 永久钉死在 1”；w[7] 很小（0.001）所以影响温和。</li>
     * </ul></p>
     */
    private double nextDifficulty(double difficulty, Rating rating) {
        double arg1 = initialDifficulty(Rating.EASY, false);
        double delta = -(params.weights()[6] * (rating.code() - 3));
        double arg2 = difficulty + (10.0 - difficulty) * delta / 9.0;
        double next = params.weights()[7] * arg1 + (1 - params.weights()[7]) * arg2;
        return clampDifficulty(next);
    }

    private double nextStability(double difficulty, double stability, double retrievability, Rating rating) {
        double value;
        if (rating == Rating.AGAIN) {
            value = nextForgetStability(difficulty, stability, retrievability);
        } else {
            value = nextRecallStability(difficulty, stability, retrievability, rating);
        }
        return Math.max(value, STABILITY_MIN);
    }

    /** 记住时的稳定性增长：难度越低、当前 R 越低（越接近遗忘），增长越多。 */
    private double nextRecallStability(double difficulty, double stability, double retrievability, Rating rating) {
        double hardPenalty = rating == Rating.HARD ? params.weights()[15] : 1.0;
        double easyBonus = rating == Rating.EASY ? params.weights()[16] : 1.0;
        return stability * (1
                + Math.exp(params.weights()[8])
                * (11 - difficulty)
                * Math.pow(stability, -params.weights()[9])
                * (Math.exp((1 - retrievability) * params.weights()[10]) - 1)
                * hardPenalty
                * easyBonus);
    }

    /**
     * 忘记时的稳定性：取“长期公式”与“短期上限”的较小者。
     *
     * <p>短期上限 {@code S / e^(w17·w18)} 保证“刚刚复习完就点了 Again”时，
     * 稳定性不会反而大幅上升（那显然不合理）。</p>
     */
    private double nextForgetStability(double difficulty, double stability, double retrievability) {
        double longTerm = params.weights()[11]
                * Math.pow(difficulty, -params.weights()[12])
                * (Math.pow(stability + 1, params.weights()[13]) - 1)
                * Math.exp((1 - retrievability) * params.weights()[14]);
        double shortTermCap = stability / Math.exp(params.weights()[17] * params.weights()[18]);
        return Math.min(longTerm, shortTermCap);
    }

    /** 同一天内的重复复习：记忆提升有限，且评分越低提升越少。 */
    private double shortTermStability(double stability, Rating rating) {
        double increase = Math.exp(params.weights()[17] * (rating.code() - 3 + params.weights()[18]))
                * Math.pow(stability, -params.weights()[19]);
        if (rating != Rating.AGAIN) {
            increase = Math.max(increase, 1.0); // 只要不是“忘了”，稳定性不应下降
        }
        return Math.max(stability * increase, STABILITY_MIN);
    }

    /**
     * 由稳定性反推“下次复习间隔（整天）”。
     *
     * <p>思路：希望到下次复习时可提取概率恰好等于 desiredRetention，
     * 把 R(t,S)=retention 反解出 t。</p>
     *
     * <p>注意用 {@link Math#rint} 而不是 {@link Math#round}：
     * Python 的 {@code round()} 是“银行家舍入”（2.5 → 2），
     * {@code Math.round(2.5)} 却是 3。黄金用例对 due 逐字符比对，
     * 差一天就会让 500 条用例挂掉几十条——这是跨语言移植最典型的坑之一。</p>
     */
    long nextIntervalDays(double stability) {
        double days = (stability / factor) * (Math.pow(params.desiredRetention(), 1.0 / decay) - 1.0);
        long interval = (long) Math.rint(days);
        interval = Math.max(interval, 1);
        return Math.min(interval, params.maxIntervalDays());
    }

    /**
     * Hard 在学习步上的间隔（毫秒）。
     *
     * <p>规则与 py-fsrs 相同：
     * 只有 1 个学习步时用 1.5 倍；有多个学习步且在第 0 步时取前两步的平均；
     * 其他情况原地等待当前步。</p>
     */
    private long learningStepInterval(int step, int[] steps) {
        if (step == 0 && steps.length == 1) {
            return Math.round(steps[0] * 1.5 * 1000L);
        }
        if (step == 0 && steps.length >= 2) {
            return Math.round((steps[0] + steps[1]) / 2.0 * 1000L);
        }
        return steps[Math.min(step, steps.length - 1)] * 1000L;
    }

    private long relearningStepInterval(int step, int[] steps) {
        return learningStepInterval(step, steps);
    }

    private static long floorDays(Instant from, Instant to) {
        return Math.floorDiv(Duration.between(from, to).getSeconds(), 86400L);
    }

    private static double clampDifficulty(double value) {
        return Math.min(Math.max(value, MIN_DIFFICULTY), MAX_DIFFICULTY);
    }

    private static void requireState(Double stability, Double difficulty, FsrsState state) {
        if (stability == null || difficulty == null) {
            throw new IllegalStateException(state + " 状态的卡片缺少 stability/difficulty");
        }
    }
}

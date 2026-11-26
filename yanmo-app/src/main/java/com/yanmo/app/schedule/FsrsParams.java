package com.yanmo.app.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;

/**
 * FSRS-6 参数（21 个权重 + 期望留存率 + 学习步）。
 *
 * <p>参数是“跨语言契约”的一部分：{@code fsrs-params.json}
 * 由 Python 的 py-fsrs 导出，Java 与 Python 都读它。
 * 这样调参（未来用 Optimizer 训练）只需改一处，不会出现
 * “Python 用新参数、Java 用旧参数，同一张卡两侧算出不同到期日”的灾难。</p>
 *
 * <p>Java 侧的副本放在 {@code src/main/resources/contracts/}，
 * 来源是同仓库的 {@code contracts/fsrs-params.json}（由 J2-1 的脚本生成）。
 * 之所以打进 classpath 而不是运行时读外部路径：部署时（jar/compose）
 * 不必再挂载一个目录，减少“配置文件没带进去”的启动事故。</p>
 *
 * @param weights               w[0..20]
 * @param desiredRetention      期望留存率（0.9 = 希望复习时 90% 记得）
 * @param learningStepsSeconds  学习步（秒）：默认 [60, 600] 即 1 分钟、10 分钟
 * @param relearningStepsSeconds 重学步（秒）：默认 [600]
 * @param maxIntervalDays       最大间隔（天）
 */
public record FsrsParams(
        double[] weights,
        double desiredRetention,
        int[] learningStepsSeconds,
        int[] relearningStepsSeconds,
        int maxIntervalDays
) {

    /**
     * FSRS-6 默认参数。
     *
     * <p>保留一份内置副本的意义：契约文件丢失/未挂载时服务仍能工作，
     * 只是会打 WARN 提醒“你正在用内置参数，可能与契约不一致”。</p>
     */
    public static final double[] DEFAULT_WEIGHTS = {
            0.212, 1.2931, 2.3065, 8.2956,
            6.4133,
            0.8334,
            3.0194,
            0.001,
            1.8722,
            0.1666,
            0.796,
            1.4835,
            0.0614,
            0.2629,
            1.6483,
            0.6014,
            1.8729,
            0.5425,
            0.0912,
            0.0658,
            0.1542
    };

    public static FsrsParams defaults() {
        return new FsrsParams(DEFAULT_WEIGHTS.clone(), 0.9, new int[]{60, 600}, new int[]{600}, 36500);
    }

    /**
     * 从契约 JSON 读取；文件缺失或格式不对时由调用方回退默认值。
     *
     * @throws IOException 表示“读不到/读不懂”，调用方应记录日志后使用 {@link #defaults()}
     */
    public static FsrsParams load(InputStream input, ObjectMapper mapper) throws IOException {
        JsonNode root = mapper.readTree(input);
        JsonNode params = root.path("parameters");
        if (!params.isArray() || params.size() != 21) {
            throw new IOException("parameters 必须是 21 个数字");
        }
        double[] weights = new double[21];
        for (int i = 0; i < 21; i++) {
            weights[i] = params.get(i).asDouble();
        }
        return new FsrsParams(
                weights,
                root.path("desiredRetention").asDouble(0.9),
                intArray(root.path("learningStepsSeconds"), new int[]{60, 600}),
                intArray(root.path("relearningStepsSeconds"), new int[]{600}),
                root.path("maximumIntervalDays").asInt(36500)
        );
    }

    private static int[] intArray(JsonNode node, int[] fallback) {
        if (!node.isArray() || node.isEmpty()) {
            return fallback;
        }
        int[] values = new int[node.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = node.get(i).asInt();
        }
        return values;
    }

    /**
     * 遗忘曲线衰减率：{@code DECAY = -w[20]}（负数）。
     *
     * <p>公式来自 FSRS-6：{@code R(t,S) = (1 + FACTOR·t/S)^DECAY}。</p>
     */
    public double decay() {
        return -weights[20];
    }

    /**
     * 遗忘曲线缩放因子：{@code FACTOR = 0.9^(1/DECAY) - 1}。
     *
     * <p>它的作用是让“稳定性 = S 天”时留存率恰好等于 0.9（期望留存率的基准点）。</p>
     */
    public double factor() {
        return Math.pow(0.9, 1.0 / decay()) - 1.0;
    }
}

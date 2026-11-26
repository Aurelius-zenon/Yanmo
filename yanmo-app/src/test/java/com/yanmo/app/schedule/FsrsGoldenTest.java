package com.yanmo.app.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FSRS-6 跨语言一致性测试：逐条跑 {@code contracts/fsrs-golden.jsonl} 的 500 条用例。
 *
 * <h2>为什么这个测试是“准出门禁”</h2>
 * <p>黄金用例由 Python 的 py-fsrs 生成（{@code scripts/gen_fsrs_golden.py}）。
 * Java 实现只要有一处公式/舍入与 py-fsrs 不同，这里就会红。
 * 它把“两个语言算出同一张卡的到期日”从口头约定变成了可执行事实。</p>
 *
 * <h2>容差 1e-6 的来历</h2>
 * <p>contracts/fsrs-params.json 里 {@code floatTolerance=1e-6}：
 * 同为 IEEE-754 双精度，{@code exp/pow} 的实现差异在 1e-15 量级，
 * 1e-6 足以吸收“幂运算顺序不同”带来的尾数差异，又不会放过任何真实的公式错误。</p>
 */
class FsrsGoldenTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final double TOLERANCE = 1e-6;

    /** 黄金用例文件：随测试资源一起打包，避免依赖开发者本机的绝对路径。 */
    private static Path goldenFile() {
        try {
            return Path.of(FsrsGoldenTest.class.getClassLoader()
                    .getResource("contracts/fsrs-golden.jsonl").toURI());
        } catch (Exception ex) {
            throw new IllegalStateException("缺少黄金用例文件 contracts/fsrs-golden.jsonl", ex);
        }
    }

    private static FsrsParams params() throws IOException {
        try (var input = FsrsGoldenTest.class.getClassLoader()
                .getResourceAsStream("contracts/fsrs-params.json")) {
            if (input == null) {
                throw new IOException("缺少 contracts/fsrs-params.json");
            }
            return FsrsParams.load(input, MAPPER);
        }
    }

    /**
     * 把 JSONL 解析成参数化测试的输入流。
     *
     * <p>用 {@code Stream} 而不是一次性 List，JUnit 会为每个元素生成独立的测试用例，
     * IDE 里能一条条看到哪条挂了。</p>
     */
    static Stream<GoldenCase> goldenCases() throws IOException {
        Path file = goldenFile();
        assertTrue(Files.isRegularFile(file), "缺少黄金用例文件：" + file);
        List<GoldenCase> cases = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank()) {
                continue;
            }
            cases.add(parse(line));
        }
        return cases.stream();
    }

    private static GoldenCase parse(String line) throws IOException {
        JsonNode root = MAPPER.readTree(line);
        JsonNode in = root.path("input");
        JsonNode out = root.path("expected");

        FsrsCard card = new FsrsCard(
                1L,
                in.path("state").asInt(),
                in.path("step").isNull() ? null : in.path("step").asInt(),
                in.path("stability").isNull() ? null : in.path("stability").asDouble(),
                in.path("difficulty").isNull() ? null : in.path("difficulty").asDouble(),
                instant(in.path("due")),
                in.path("lastReview").isNull() ? null : instant(in.path("lastReview"))
        );

        return new GoldenCase(
                root.path("id").asText(),
                card,
                Rating.fromCode(in.path("rating").asInt()),
                instant(in.path("reviewedAt")),
                out.path("state").asInt(),
                out.path("step").isNull() ? null : out.path("step").asInt(),
                out.path("stability").asDouble(),
                out.path("difficulty").asDouble(),
                instant(out.path("due"))
        );
    }

    private static Instant instant(JsonNode node) {
        return OffsetDateTime.parse(node.asText()).toInstant();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldenCases")
    void matchesPyFsrs(GoldenCase testCase) throws IOException {
        FsrsScheduler scheduler = new FsrsScheduler(params());
        FsrsCard result = scheduler.review(testCase.card(), testCase.rating(), testCase.reviewedAt());

        assertEquals(testCase.expectedState(), result.state(), testCase.id() + " state");
        assertEquals(testCase.expectedStep(), result.step(), testCase.id() + " step");
        assertEquals(testCase.expectedStability(), result.stability(), TOLERANCE, testCase.id() + " stability");
        assertEquals(testCase.expectedDifficulty(), result.difficulty(), TOLERANCE, testCase.id() + " difficulty");
        assertEquals(testCase.expectedDue(), result.due(), testCase.id() + " due");
    }

    /** 用例条数兜底：文件被误删/截断时要立刻发现，而不是“跑 0 条全绿”。 */
    @Test
    void goldenFileHasFiveHundredCases() throws IOException {
        assertEquals(500, goldenCases().count());
    }

    /** 一条用例的完整输入/期望输出。 */
    record GoldenCase(
            String id,
            FsrsCard card,
            Rating rating,
            Instant reviewedAt,
            int expectedState,
            Integer expectedStep,
            double expectedStability,
            double expectedDifficulty,
            Instant expectedDue
    ) {
    }
}

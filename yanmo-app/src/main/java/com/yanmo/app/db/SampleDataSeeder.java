package com.yanmo.app.db;

import com.yanmo.app.config.YanmoProperties;
import com.yanmo.app.domain.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 首次启动播种器：当 {@code sources} 表为空时，写入一份示例 markdown 资料，
 * 让“打开浏览器就有东西可读、可对话”，不用先跑 Python 导入流程。
 *
 * <h2>为什么放在启动期（CommandLineRunner）而不是接口里</h2>
 * <p>示例数据是“环境准备”，不是“业务动作”。放在启动期一次做完，
 * 所有接口都能假设库里至少有一份资料；{@code DatabaseGuard} 的 {@code @PostConstruct}
 * 先于本类执行，所以表结构一定已体检通过。</p>
 *
 * <h2>幂等保证</h2>
 * <ul>
 *   <li>只有 {@code COUNT(sources) == 0} 才播种——已有任意资料时直接跳过；</li>
 *   <li>整个播种包在 try/catch 里：失败只打 warn，不阻止服务启动（示例数据是锦上添花）。</li>
 * </ul>
 *
 * <p>生产部署把 {@code yanmo.seed-sample=false} 关掉即可。</p>
 */
@Component
public class SampleDataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(SampleDataSeeder.class);

    /** 相对 data 目录的路径，与 DocumentTextService 的解析规则一致（dataDir.resolve(path)）。 */
    private static final String SAMPLE_PATH = "sample/feynman-demo.md";

    private final JdbcTemplate jdbc;
    private final YanmoProperties props;

    public SampleDataSeeder(JdbcTemplate jdbc, YanmoProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @Override
    public void run(String... args) {
        if (!props.seedSample()) {
            return;
        }
        try {
            // 两步解耦：先确保示例资料存在（拿到 id），再据此播种示例复习卡。
            // 历史 bug：原本把“卡片播种”放在 sources==0 的分支里，一旦库里已有任何资料
            // （比如用户先导入了文档），整张 run() 提前 return，示例复习卡永远不会被播种，
            // 导致复习页“开箱为空”。现在只要示例资料在，卡片就保证被补上。
            long sourceId = ensureSampleSource();
            if (sourceId > 0) {
                seedSampleCards(sourceId);
            }
        } catch (Exception ex) {
            // 播种失败不影响主站启动：用户仍能登录，只是没有示例资料/卡片
            log.warn("示例资料播种失败（不影响启动）：{}", ex.getMessage());
        }
    }

    /**
     * 确保示例资料存在，返回其 source id；返回 0 表示“用户已有自己的资料且无示例资料”，跳过播种。
     *
     * <p>三种情况：
     * <ol>
     *   <li>示例资料已存在（按 path 匹配）→ 直接复用其 id；</li>
     *   <li>库里有其它资料但没有示例资料 → 不打扰用户的库，返回 0；</li>
     *   <li>空库 → 写示例 markdown 文件 + 插入 sources 行，返回新 id。</li>
     * </ol></p>
     */
    private long ensureSampleSource() throws IOException {
        List<Long> existing = jdbc.queryForList(
                "SELECT id FROM sources WHERE path = ? ORDER BY id LIMIT 1", Long.class, SAMPLE_PATH);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM sources", Integer.class);
        if (total != null && total > 0) {
            log.info("已有 {} 份资料（无示例资料），跳过示例播种", total);
            return 0L;
        }
        // 空库：写示例 md 文件（与 DocumentTextService 的解析路径规则一致）
        Path dataDir = Path.of(props.dbPath()).toAbsolutePath().normalize().getParent();
        Path mdFile = dataDir.resolve(SAMPLE_PATH);
        Files.createDirectories(mdFile.getParent());
        Files.writeString(mdFile, SAMPLE_MARKDOWN);

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO sources (path, title, subject, page_count, space_id, imported_at)
                    VALUES (?, ?, ?, 1, 'default', ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, SAMPLE_PATH);
            ps.setString(2, "费曼学习法演示文稿");
            ps.setString(3, "学习方法");
            ps.setString(4, Times.nowLocalIso());
            return ps;
        }, keyHolder);
        long sourceId = keyHolder.getKey() != null ? keyHolder.getKey().longValue() : 1L;
        log.info("已播种示例资料：{}", mdFile);
        return sourceId;
    }

    /**
     * 示例正文：足够支撑一次费曼对话与检索演示。
     * 选用“费曼技巧讲费曼技巧”这种自指主题，方便对照检验 RAG 召回是否命中。
     */
    static final String SAMPLE_MARKDOWN = String.join("\n",
            "# 费曼学习法",
            "",
            "理查德·费曼是诺贝尔物理学奖得主，他的学习法可以用一句话概括：",
            "**如果你不能用简单的话把一个概念讲给外行听，说明你还没有真正理解它。**",
            "",
            "## 四步法",
            "",
            "1. **选择一个概念**：拿一张白纸，在顶部写下你想学的主题。",
            "2. **假装讲给孩子听**：用最朴素的语言解释它，就像对方只有 12 岁。",
            "   遇到讲不清楚的地方，就是你的知识缺口。",
            "3. **回头补漏**：回到教材，把卡住的地方重新学一遍，直到能流畅地讲出来。",
            "4. **简化与类比**：把解释再压缩，用一个生活中的类比替代术语。",
            "",
            "## 为什么有效",
            "",
            "费曼技巧的本质是**主动回忆 + 输出倒逼输入**。",
            "阅读时你以为自己懂了，是因为文字就在眼前；",
            "合上书再讲一遍，大脑必须真正检索并重组知识，检索不到的地方立刻暴露。",
            "",
            "研究表明，主动检索的记忆留存率远高于反复阅读，这也是间隔重复（FSRS）",
            "与费曼输出结合使用的原因：前者负责“不忘”，后者负责“真懂”。",
            "",
            "## 常见误区",
            "",
            "- 只在脑子里“想一遍”而不说出口：模糊感会骗过你，必须真的讲出来。",
            "- 用术语解释术语：用“认知负荷”解释“认知负荷”等于没解释。",
            "- 跳过补漏直接简化：地基没打好就装修，楼会塌。"
    );

    /**
     * 播种 3 张与示例资料配套的到期卡片，让复习页开箱可练。
     * 只在 cards 表为空时执行；scheduled_at 设为 2 小时前，确保 listDue 能查到。
     */
    private void seedSampleCards(long sourceId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM cards", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        String dueAt = LocalDateTime.now().minusHours(2).withNano(0).toString();
        for (Object[] card : SAMPLE_CARDS) {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO cards (source_id, chapter, card_type, front, back,
                                           page_number, context_snippet, space_id, created_at)
                        VALUES (?, ?, 'basic', ?, ?, 1, ?, 'default', ?)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, sourceId);
                ps.setString(2, (String) card[0]);
                ps.setString(3, (String) card[1]);
                ps.setString(4, (String) card[2]);
                ps.setString(5, (String) card[3]);
                ps.setString(6, Times.nowLocalIso());
                return ps;
            }, kh);
            long cardId = kh.getKey() != null ? kh.getKey().longValue() : 0L;
            // 待复习记录：reviewed_at 为 NULL 且 scheduled_at 已到 → 会被 listDue 查出
            jdbc.update("""
                    INSERT INTO reviews (card_id, rating, scheduled_at, reviewed_at,
                                         stability, difficulty, elapsed_ms, space_id, fsrs_state)
                    VALUES (?, 0, ?, NULL, 1.0, 5.0, 0, 'default', 'learning')
                    """, cardId, dueAt);
        }
        log.info("已播种 3 张示例复习卡（sourceId={}）", sourceId);
    }

    /** {chapter, front, back, context_snippet} —— 内容与示例 markdown 对齐。 */
    private static final Object[][] SAMPLE_CARDS = {
            {"四步法", "费曼学习法的四步法是什么？",
                    "1. 选择一个概念；2. 假装讲给孩子听；3. 回头补漏；4. 简化与类比。",
                    "出自示例资料「四步法」一节"},
            {"为什么有效", "为什么「合上书再讲一遍」比反复阅读更有效？",
                    "阅读时文字就在眼前，会产生「我懂了」的错觉；合上书后大脑必须真正检索并重组知识，检索不到的缺口立刻暴露。",
                    "出自示例资料「为什么有效」一节"},
            {"常见误区", "费曼学习法有哪些常见误区？",
                    "只在脑子里想而不说出口；用术语解释术语；跳过补漏直接简化。",
                    "出自示例资料「常见误区」一节"},
    };
}

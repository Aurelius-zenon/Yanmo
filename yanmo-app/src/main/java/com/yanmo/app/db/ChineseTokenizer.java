package com.yanmo.app.db;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 中文分词器 —— Java 侧的“够用版”实现，服务于 SQLite FTS5。
 *
 * <h2>问题背景</h2>
 * <p>SQLite 自带的 unicode61 分词器把一段连续汉字当成**一个** token：
 * “可逆矩阵”整体就是一个词。于是搜“逆矩阵”永远搜不到“可逆矩阵”——
 * 中文检索必须在应用层先切词，再写进 FTS 表（Python 侧用 jieba，见 search/tokenizer.py）。</p>
 *
 * <h2>本实现的选择：字符 n-gram</h2>
 * <p>Java 侧不引入 jieba（跨语言词典一致性、体积、维护成本都是坑）。
 * 改用“字符级 n-gram”：把一个汉字串拆成所有 1~4 字的连续片段：
 * <pre>
 *   "可逆矩阵" → 可 逆 矩 阵 可逆 逆矩 矩阵 可逆矩 逆矩阵 可逆矩阵
 * </pre>
 * 这样无论查询是“逆矩阵”“矩阵”还是“可逆”，都能命中。
 * 代价是索引会膨胀约 4 倍，且召回偏宽（依赖 FTS5 的 rank 排序兜底）——
 * 对个人学习工具这个取舍是划算的。</p>
 *
 * <h2>兼容性说明</h2>
 * <p>Python 侧历史数据是 jieba 切词写入的。jieba 的每个词（如“可逆”“矩阵”）
 * 都是 n-gram 集合的子集，因此用本分词器**做查询**仍能命中老数据；
 * 反之，Java 新写入的卡片在 Python 侧用 jieba 查询时也能命中常见词。
 * 若未来要严格一致，应把分词收敛为单一服务（或迁移到 FTS5 trigram 分词器）。</p>
 */
public final class ChineseTokenizer {

    /** 单个汉字串最多生成 4 字片段：覆盖绝大多数中文词长，再多收益递减。 */
    private static final int MAX_GRAM = 4;

    /** 查询侧最多取 32 个 token：防止用户粘贴长文导致 FTS 查询语句爆炸。 */
    private static final int MAX_QUERY_TOKENS = 32;

    private ChineseTokenizer() {
    }

    /**
     * 生成“写入索引”的文本（token 之间用空格分隔，交给 FTS5 的默认分词器）。
     */
    public static String forIndex(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Set<String> tokens = new LinkedHashSet<>();
        forEachRun(text, (run, cjk) -> {
            if (cjk) {
                for (int n = 1; n <= Math.min(MAX_GRAM, run.length()); n++) {
                    for (int i = 0; i + n <= run.length(); i++) {
                        tokens.add(run.substring(i, i + n));
                    }
                }
            } else {
                tokens.add(run.toLowerCase());
            }
        });
        return String.join(" ", tokens);
    }

    /**
     * 生成 FTS5 的 MATCH 表达式：{@code "可逆" OR "逆矩" OR "矩阵"}。
     *
     * <p>为什么用 OR 而不是空格（AND）？
     * 查询串里往往混着问句（“什么是逆矩阵？”），AND 会要求每个碎片都出现，
     * 结果是一问就空。OR 保证召回，排序交给 {@code ORDER BY rank}。</p>
     *
     * <p>每个 token 都用双引号包成 FTS5 字符串字面量，
     * 这样可以安全处理来自用户的特殊字符（避免把 {@code - * ( )} 当成语法）。</p>
     *
     * @return 可直接作为 MATCH 参数；无有效 token 时返回 {@code null}
     */
    public static String forQuery(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Set<String> tokens = new LinkedHashSet<>();
        forEachRun(text, (run, cjk) -> {
            if (cjk) {
                if (run.length() == 1) {
                    tokens.add(run);
                    return;
                }
                // 查询只用 2-gram：1-gram 噪音太大（“的”“了”），3/4-gram 容易切不中
                for (int i = 0; i + 2 <= run.length(); i++) {
                    tokens.add(run.substring(i, i + 2));
                }
            } else {
                tokens.add(run.toLowerCase());
            }
        });
        if (tokens.isEmpty()) {
            return null;
        }
        List<String> quoted = new ArrayList<>();
        for (String token : tokens) {
            if (quoted.size() >= MAX_QUERY_TOKENS) {
                break;
            }
            quoted.add("\"" + token.replace("\"", "") + "\"");
        }
        return String.join(" OR ", quoted);
    }

    /** 判断是否属于 CJK（汉字）范围：基本区 + 扩展 A + 兼容区。 */
    static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }

    /**
     * 把文本切成“汉字串 / 非汉字串”，逐段回调。
     * 非汉字串（英文单词、数字）原样保留并转小写。
     */
    private static void forEachRun(String text, RunConsumer consumer) {
        StringBuilder run = new StringBuilder();
        Boolean currentCjk = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // 只把“字母/数字”当作词；标点、空白、emoji 都是分隔符。
            // 否则中文问号“？”会被当成一个英文 token 塞进 FTS 查询，把 MATCH 语法搞乱。
            if (!Character.isLetterOrDigit(c)) {
                flush(run, currentCjk, consumer);
                currentCjk = null;
                continue;
            }
            boolean cjk = isCjk(c);
            if (currentCjk != null && currentCjk != cjk) {
                flush(run, currentCjk, consumer);
            }
            currentCjk = cjk;
            run.append(c);
        }
        flush(run, currentCjk, consumer);
    }

    private static void flush(StringBuilder run, Boolean cjk, RunConsumer consumer) {
        if (run.isEmpty() || cjk == null) {
            if (!run.isEmpty()) {
                run.setLength(0);
            }
            return;
        }
        consumer.accept(run.toString(), cjk);
        run.setLength(0);
    }

    @FunctionalInterface
    private interface RunConsumer {
        void accept(String run, boolean cjk);
    }
}

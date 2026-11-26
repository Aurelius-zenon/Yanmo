package com.yanmo.app.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中文 n-gram 分词器测试。
 *
 * <p>这些断言是“Java 索引”与“Java 查询”之间的契约：
 * 只要写入时生成了 n-gram，查询就一定能命中同一段文字。
 * 跨语言（Python jieba 索引）的兼容性属于已知取舍，见类注释。</p>
 */
class ChineseTokenizerTest {

    @Test
    void index_contains_bigrams_and_full_run() {
        String indexed = ChineseTokenizer.forIndex("可逆矩阵");
        assertTrue(indexed.contains("可逆"), indexed);
        assertTrue(indexed.contains("逆矩"), indexed);
        assertTrue(indexed.contains("矩阵"), indexed);
        assertTrue(indexed.contains("可逆矩阵"), indexed);
        // 单字也在索引里：短查询（一个字）也能命中
        assertTrue(indexed.contains("矩"), indexed);
    }

    @Test
    void query_uses_bigrams_or_expression() {
        assertEquals("\"逆矩\" OR \"矩阵\"", ChineseTokenizer.forQuery("逆矩阵"));
    }

    @Test
    void mixed_text_indexes_latin_words_lowercase() {
        String indexed = ChineseTokenizer.forIndex("Fibonacci 数列");
        assertTrue(indexed.contains("fibonacci"), indexed);
        assertTrue(indexed.contains("数列"), indexed);
    }

    @Test
    void blank_input_is_handled() {
        assertEquals("", ChineseTokenizer.forIndex("   "));
        assertNull(ChineseTokenizer.forQuery(""));
        assertNull(ChineseTokenizer.forQuery(null));
    }

    @Test
    void single_char_query_is_kept() {
        assertEquals("\"矩\"", ChineseTokenizer.forQuery("矩"));
    }

    @Test
    void punctuation_does_not_break_match_expression() {
        // 问句里的标点不应变成 FTS 语法；每个 token 都被引号包裹
        String match = ChineseTokenizer.forQuery("什么是逆矩阵？");
        assertFalse(match.contains("？"));
        assertEquals("\"什么\" OR \"么是\" OR \"是逆\" OR \"逆矩\" OR \"矩阵\"", match);
    }
}

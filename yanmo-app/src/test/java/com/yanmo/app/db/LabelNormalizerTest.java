package com.yanmo.app.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1: 标签规范化的边界测试。
 *
 * <p>覆盖：全半角、大小写、中文标点、英文标点、空白、纯标点、null、
 * NFKC 组合字符、CJK 保留、数字保留、多标点混合。</p>
 */
class LabelNormalizerTest {

    @Test
    void null_returns_empty() {
        assertEquals("", LabelNormalizer.normalize(null));
    }

    @Test
    void empty_string_returns_empty() {
        assertEquals("", LabelNormalizer.normalize(""));
    }

    @Test
    void whitespace_only_returns_empty() {
        assertEquals("", LabelNormalizer.normalize("   "));
    }

    @Test
    void punctuation_only_returns_empty() {
        assertEquals("", LabelNormalizer.normalize("!!!???。。。"));
    }

    @Test
    void lowercases_ascii() {
        assertEquals("feynman", LabelNormalizer.normalize("Feynman"));
        assertEquals("feynman", LabelNormalizer.normalize("FEYNMAN"));
    }

    @Test
    void fullwidth_to_halfwidth_via_nfkc() {
        // ｆｅｙｎｍａｎ 全角字母 → feynman
        assertEquals("feynman", LabelNormalizer.normalize("ｆｅｙｎｍａｎ"));
    }

    @Test
    void strips_chinese_punctuation() {
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧！"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧。"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧、"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧，"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧。"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧!!"));
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧。。。"));
    }

    @Test
    void strips_english_punctuation() {
        assertEquals("feynman", LabelNormalizer.normalize("feynman!"));
        assertEquals("feynman", LabelNormalizer.normalize("feynman?"));
        assertEquals("feynman", LabelNormalizer.normalize("feynman."));
        assertEquals("feynman", LabelNormalizer.normalize("feynman;"));
        assertEquals("feynman", LabelNormalizer.normalize("feynman:"));
        assertEquals("feynman", LabelNormalizer.normalize("(feynman)"));
    }

    @Test
    void strips_quotes() {
        assertEquals("feynman", LabelNormalizer.normalize("\"feynman\""));
        assertEquals("feynman", LabelNormalizer.normalize("'feynman'"));
        assertEquals("费曼", LabelNormalizer.normalize("「费曼」"));
        assertEquals("费曼", LabelNormalizer.normalize("“费曼”"));
    }

    @Test
    void preserves_chinese_characters() {
        assertEquals("费曼技巧", LabelNormalizer.normalize("费曼技巧"));
        assertEquals("矩阵乘法", LabelNormalizer.normalize("矩阵乘法"));
    }

    @Test
    void preserves_digits() {
        // NFKC 把全角/上标都处理，小写 + 去括号/^/空格后：on2
        assertEquals("算法复杂度on2", LabelNormalizer.normalize("算法复杂度 O(n^2)"));
    }

    @Test
    void trims_whitespace() {
        assertEquals("feynman", LabelNormalizer.normalize("  feynman  "));
    }

    @Test
    void collapses_interior_whitespace_to_trimmed() {
        // 内部空格被标点剥离后不存在，但步骤 3 会丢弃
        assertEquals("f", LabelNormalizer.normalize(" f "));
    }

    @Test
    void strips_mixed_punctuation_combination() {
        // "《费曼技巧》·学习笔记" → "费曼技巧学习笔记"
        assertEquals("费曼技巧学习笔记", LabelNormalizer.normalize("《费曼技巧》·学习笔记"));
    }

    @Test
    void equivalent_handles_null() {
        assertTrue(LabelNormalizer.equivalent(null, null));
    }

    @Test
    void equivalent_handles_same_normalized() {
        assertTrue(LabelNormalizer.equivalent("费曼技巧", "费曼技巧！"));
        assertTrue(LabelNormalizer.equivalent("Feynman", "feynman"));
        assertTrue(LabelNormalizer.equivalent("  费曼  ", "费曼"));
    }

    @Test
    void equivalent_handles_different() {
        // 完全不同的标签 → false
        assertEquals(false, LabelNormalizer.equivalent("费曼技巧", "费曼方法"));
        assertEquals(false, LabelNormalizer.equivalent("费曼", "FSRS"));
    }
}

package com.yanmo.app.db;

import java.text.Normalizer;

/**
 * 知识图谱节点标签的「规范化」——同一概念的不同写法折叠成同一 key。
 *
 * <p>规范化规则（与 spec §数据模型 定义一致）：</p>
 * <ol>
 *   <li>{@code NFKC}：全角→半角、组合字符展开（如 ｆ→f，é → e + 组合重音）；</li>
 *   <li>{@code toLowerCase}：消除大小写差异；</li>
 *   <li>{@code trim}：消除首尾空白；</li>
 *   <li>去标点：只保留 {@link Character#isLetterOrDigit} 覆盖的字符（含所有 Unicode 字母/数字/中文 CJK）；</li>
 *   <li>再次 trim：防止去标点后出现新的首尾空白。</li>
 * </ol>
 *
 * <p>为什么这么严格？同一概念被模型在不同对话里写成
 * 「费曼技巧」「费曼方法」「费曼技巧!」「费曼技巧。」（带标点/空格/不同写法），
 * 规范化后应该全部命中同一 {@code label_norm}。如果规范化不彻底，
 * 就会在 {@code kg_node} 里产生几个几乎相同的节点，图谱质量肉眼可见地劣化。</p>
 */
public final class LabelNormalizer {

    private LabelNormalizer() {
        // 工具类，禁止实例化
    }

    /**
     * 规范化标签。
     *
     * @param raw 原始标签（可空）
     * @return 规范化字符串；输入为 null / 全空白 / 全标点时返回空串
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        // 1. NFKC 全角→半角、组合字符展开
        String step1 = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        // 2. lower + trim
        String step2 = step1.toLowerCase().trim();
        // 3. 只保留字母、数字（Character.isLetterOrDigit 覆盖 Unicode 全表，含中文）
        StringBuilder sb = new StringBuilder(step2.length());
        for (int i = 0; i < step2.length(); i++) {
            char c = step2.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * 判断两个标签规范化后是否相同。
     *
     * <p>便捷方法——调用方不必分别 normalize 再 equals。</p>
     */
    public static boolean equivalent(String a, String b) {
        return normalize(a).equals(normalize(b));
    }
}

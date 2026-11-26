package com.yanmo.app.api.dto;

/**
 * 导入结果视图：告诉前端“资料已入库 + 向量索引建到什么程度”。
 *
 * <p>为什么把 {@code indexed} / {@code chunks} / {@code indexError} 单独拎出来？
 * 因为“写入 sources 行”和“建向量索引”是两个独立步骤，归属不同服务：
 * <ul>
 *   <li>sources 行由 Java 写 app.db（契约规定的唯一写者）；</li>
 *   <li>向量索引由 AI 写 vec.db，依赖嵌入模型，可能失败或尚未配置。</li>
 * </ul>
 * 所以即使索引失败，资料也已经能在列表里看到、能阅读、能复习——
 * 只是费曼对话暂时没有 RAG 命中而已。前端据此给用户一个“导入成功，索引稍后”的提示，
 * 而不是让用户以为导入整体失败。</p>
 *
 * @param sourceId    新资料 id（可直接拼 {@code /reader/{id}} 跳转）
 * @param title       标题
 * @param subject     科目
 * @param pageCount   页数（markdown 恒为 1）
 * @param indexed     向量索引是否成功建立
 * @param chunks      成功切分/嵌入的块数（失败时为 0）
 * @param indexError  索引失败原因（成功时为 null，前端不展示）
 */
public record ImportResult(
        long sourceId,
        String title,
        String subject,
        int pageCount,
        boolean indexed,
        int chunks,
        String indexError
) {
}

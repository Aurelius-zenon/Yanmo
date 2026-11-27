package com.yanmo.app.api.dto;

/**
 * 后台研磨任务视图：上传一返回就能拿到，之后由前端轮询 {@code /api/documents/import-jobs} 看进展。
 *
 * <p>为什么要拆出“任务”这一层？
 * 导入其实有两段：<b>落盘 + 写 sources 行</b>（毫秒级，同步完成）和
 * <b>建向量索引</b>（要等 AI 切块/嵌入，几十秒都可能）。后者不该让浏览器干等——
 * 页面一刷新或一跳转，旧实现里的那条 HTTP 请求就断了。改成后台任务后，
 * 用户收下文件即可离开，完成时再由全站提示告知。</p>
 *
 * @param jobId      任务 id（前端据此去重、只提示一次）
 * @param sourceId   资料 id（已落库，可立即阅读）
 * @param title      标题
 * @param subject    科目
 * @param pageCount  页数（markdown 恒为 1）
 * @param status     {@code running} / {@code done} / {@code failed}
 * @param indexed    向量索引是否建成（running 时恒为 false）
 * @param chunks     成功切分/嵌入的块数
 * @param error      索引失败原因（成功或进行中为 null）
 * @param createdAt  任务创建时间（本地 ISO）
 * @param finishedAt 任务结束时间（未结束为 null）
 */
public record ImportJobView(
        String jobId,
        long sourceId,
        String title,
        String subject,
        int pageCount,
        String status,
        boolean indexed,
        int chunks,
        String error,
        String createdAt,
        String finishedAt
) {
}

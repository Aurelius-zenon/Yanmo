package com.yanmo.app.api;

import com.yanmo.app.api.dto.ImportJobView;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.domain.ImportService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 资料导入接口（BFF）：浏览器上传 markdown → Java 落 sources 行 → 转入后台建向量索引。
 *
 * <p>这个接口是“app.db 归 Java、vec.db 归 AI”所有权边界的活教材：
 * Java 在这里完成<b>文件落盘 + sources 行写入</b>（app.db 唯一写者），
 * 然后把建索引交给后台线程（vec.db 唯一写者仍是 AI，AI 回调 Java 取全文）。</p>
 *
 * <p>接口是<b>立即返回</b>的：返回体里的 {@code status=running} 表示索引还在后台跑。
 * 前端用 {@link #listJobs()} 轮询进度；即便用户切页或刷新，后台任务也不受影响。</p>
 *
 * <p>鉴权：{@code /api/**} 走 JWT 守卫；未登录会先被过滤器挡成 401，
 * 前端 {@code import-panel.js} 捕获后跳 {@code /login}。</p>
 */
@RestController
@RequestMapping("/api/documents")
public class ImportController {

    private final ImportService importService;

    public ImportController(ImportService importService) {
        this.importService = importService;
    }

    /**
     * 上传一个 markdown/txt 文件并转入后台研磨。
     *
     * @param file    表单字段名 {@code file}
     * @param subject 可选科目标签；为空时 ImportService 给默认值
     * @return 已创建的后台任务（含 sourceId，可立即阅读）
     */
    @PostMapping(value = "/import", consumes = "multipart/form-data")
    public OkEnvelope<ImportJobView> importDocument(@RequestParam("file") MultipartFile file,
                                                    @RequestParam(value = "subject", required = false) String subject,
                                                    Authentication authentication) {
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();
        ImportJobView job = importService.importMarkdown(file, subject, userId, traceId);
        return OkEnvelope.of(job);
    }

    /**
     * 当前后台研磨任务列表（新→旧）。前端全站轮询它：
     * 有 {@code running} 就继续等，出现 {@code done/failed} 就弹提示。
     */
    @GetMapping("/import-jobs")
    public OkEnvelope<List<ImportJobView>> listJobs() {
        return OkEnvelope.of(importService.listJobs());
    }
}

package com.yanmo.app.api;

import com.yanmo.app.api.dto.ImportResult;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.domain.ImportService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 资料导入接口（BFF）：浏览器上传 markdown → Java 落 sources 行 → 触发 AI 建向量索引。
 *
 * <p>这个接口是“app.db 归 Java、vec.db 归 AI”所有权边界的活教材：
 * Java 在这里完成<b>文件落盘 + sources 行写入</b>（app.db 唯一写者），
 * 然后委托 AI 去建向量索引（vec.db 唯一写者），AI 再回调 Java 取全文。
 * 任何一边都不直连对方的数据库。</p>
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
     * 上传一个 markdown/txt 文件并导入。
     *
     * @param file  表单字段名 {@code file}
     * @param subject 可选科目标签；为空时 ImportService 给默认值
     */
    @PostMapping(value = "/import", consumes = "multipart/form-data")
    public OkEnvelope<ImportResult> importDocument(@RequestParam("file") MultipartFile file,
                                                   @RequestParam(value = "subject", required = false) String subject,
                                                   Authentication authentication) {
        String traceId = TraceContext.get();
        String userId = authentication == null ? "owner" : authentication.getName();
        ImportResult result = importService.importMarkdown(file, subject, userId, traceId);
        return OkEnvelope.of(result);
    }
}

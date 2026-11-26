package com.yanmo.app.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.yanmo.app.api.dto.ImportResult;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.config.YanmoProperties;
import com.yanmo.app.integration.AiClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * 导入编排：把一个上传的 markdown 文件变成“可阅读 + 可复习 + 可 RAG”的资料。
 *
 * <h2>所有权边界（本类的核心学习点）</h2>
 * <p>一次导入要写两个数据库，但它们分属两个服务：</p>
 * <ul>
 *   <li>{@code app.db}（sources 行）→ <b>只能 Java 写</b>，走 {@link SourceRepository#create}；</li>
 *   <li>{@code vec.db}（切块 + 嵌入 + 向量索引）→ <b>只能 AI 写</b>，走 AI 的 {@code /internal/v1/rag/index}。</li>
 * </ul>
 * <p>AI 建索引时并不直连 app.db，而是<b>回调</b> Java 的 {@code /internal/v1/documents/{id}/text}
 * 取全文再切块——这样 AI 永远是 app.db 的“只读消费者”，不会出现两个服务抢写一张表。</p>
 *
 * <h2>降级策略</h2>
 * <p>向量索引不是导入成功的前置条件：嵌入模型可能没配、AI 可能宕机。
 * 本方法捕获所有 AI 侧异常，返回 {@code indexed=false} 但 {@code sourceId} 已生成，
 * 让用户立刻能看到/读到资料，索引稍后（重启 AI 或手动触发）再补。</p>
 */
@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);

    private final SourceRepository sources;
    private final AiClient aiClient;
    private final Path dataDir;

    public ImportService(SourceRepository sources, AiClient aiClient, YanmoProperties props) {
        this.sources = sources;
        this.aiClient = aiClient;
        // 与 DocumentTextService 保持同一套 data/ 解析：db 文件所在目录就是 data/
        this.dataDir = Path.of(props.dbPath()).toAbsolutePath().normalize().getParent();
    }

    /**
     * 导入一个 markdown/txt 文件。
     *
     * @param file    上传的文件（仅接受 .md/.markdown/.txt）
     * @param subject 科目标签；为空时用默认值
     * @param userId  当前用户（透传给 AI 做 trace 关联，不做行级隔离）
     * @param traceId 链路 id
     */
    public ImportResult importMarkdown(MultipartFile file, String subject, String userId, String traceId) {
        // 1) 基本校验：空文件 / 非文本类型 → 422
        if (file == null || file.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "请选择要上传的文件");
        }
        String original = file.getOriginalFilename();
        if (original == null || original.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "文件名不能为空");
        }
        if (!isAllowed(original)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "只支持 Markdown / 纯文本文件（.md / .markdown / .txt），PDF 请在 Python 端导入");
        }

        // 2) 落盘到 data/imports/，存相对路径（与 DocumentTextService 的解析规则对齐）
        String title = stripExtension(original);
        String slug = toSlug(original);
        Path importsDir = dataDir.resolve("imports");
        Path saved = importsDir.resolve(slug);
        try {
            Files.createDirectories(importsDir);
            // transferTo 对相对路径不友好，这里用 Files.write 直接写字节，确定性更强
            Files.write(saved, file.getBytes());
        } catch (IOException ex) {
            throw new ApiException(ErrorCode.INTERNAL, "保存上传文件失败：" + ex.getMessage(), ex);
        }
        String relPath = dataDir.relativize(saved).toString().replace('\\', '/');

        // 3) 写 sources 行（Java 是 app.db 唯一写者）——markdown 视作 1 页
        String subjectFinal = (subject == null || subject.isBlank()) ? "导入资料" : subject.trim();
        long sourceId = sources.create(relPath, title, subjectFinal, 1,
                LocalDateTime.now().withNano(0).toString());
        log.info("资料已入库 sourceId={} path={} traceId={}", sourceId, relPath, traceId);

        // 4) 触发 AI 建向量索引；失败不回滚 sources 行（资料已可阅读）
        boolean indexed = false;
        int chunks = 0;
        String indexError = null;
        try {
            JsonNode result = aiClient.indexSource(sourceId, false, userId, traceId);
            int failed = result.path("failed").asInt(0);
            chunks = result.path("chunks").asInt(0);
            if (failed > 0) {
                indexError = "AI 报告 " + failed + " 个资料索引失败";
                log.warn("索引部分失败 sourceId={} failed={} traceId={}", sourceId, failed, traceId);
            } else {
                indexed = true;
            }
        } catch (ApiException ex) {
            // AI 不可达 / 熔断 / 未配模型 → 记录原因，照常返回资料信息
            indexError = ex.getMessage();
            log.warn("索引触发失败（资料仍可用）sourceId={} code={} traceId={}",
                    sourceId, ex.code(), traceId);
        } catch (RuntimeException ex) {
            indexError = ex.getMessage();
            log.warn("索引触发异常（资料仍可用）sourceId={} traceId={}", sourceId, traceId, ex);
        }

        return new ImportResult(sourceId, title, subjectFinal, 1, indexed, chunks, indexError);
    }

    /** 仅接受纯文本类扩展名；PDF 依赖 PyMuPDF，留 Python 端导入（Won't-do）。 */
    private static boolean isAllowed(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt");
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /**
     * 文件名 → 安全 slug：只保留字母数字汉字与 {@code -_.}，其余替换成 {@code _}。
     * 防止文件名里的 {@code ../}、空格、特殊字符造成路径越权或 URL 编码问题。
     */
    private static String toSlug(String name) {
        String base = stripExtension(name);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '-' || ch == '_' || ch == '.') {
                sb.append(ch);
            } else {
                sb.append('_');
            }
        }
        String slug = sb.length() == 0 ? "doc" : sb.toString();
        // 加时间戳避免同名覆盖（同名资料是合法的）
        return slug + "-" + System.currentTimeMillis() + extensionOf(name);
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot).toLowerCase(Locale.ROOT) : "";
    }
}

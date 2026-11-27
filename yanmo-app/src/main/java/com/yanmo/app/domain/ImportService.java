package com.yanmo.app.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.yanmo.app.api.dto.ImportJobView;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.config.YanmoProperties;
import com.yanmo.app.integration.AiClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
 * <h2>为什么索引要放到后台</h2>
 * <p>建索引依赖 AI 切块与嵌入，慢的时候要几十秒。旧实现让浏览器一直挂着这条 HTTP 请求：
 * 等待久、切页/刷新还会把请求掐断。现在上传只做两件快事——<b>落盘 + 写 sources 行</b>，
 * 然后立刻返回一个任务 id；索引交给单线程后台执行，页面可以随时离开，
 * 完成后再由前端轮询任务表弹提示。</p>
 *
 * <h2>降级策略</h2>
 * <p>向量索引不是导入成功的前置条件：嵌入模型可能没配、AI 可能宕机。
 * 后台任务捕获所有 AI 侧异常，任务以 {@code failed} 结束但资料（sourceId）始终可用，
 * 用户能立刻看到/读到资料，索引之后可再补。</p>
 */
@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);

    /** 已完成任务在内存里保留多久：够用户切页回来看到提示，又不会无限堆积。 */
    private static final Duration FINISHED_TTL = Duration.ofMinutes(30);

    private final SourceRepository sources;
    private final AiClient aiClient;
    private final Path dataDir;

    /** 任务表：单机单用户，内存足够；服务重启会丢“进行中”的状态，但资料本身已落库。 */
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    /** 单线程：避免同时向 AI 压多个索引请求（本地嵌入模型扛不住并发）。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yanmo-ingest");
        t.setDaemon(true);
        return t;
    });

    public ImportService(SourceRepository sources, AiClient aiClient, YanmoProperties props) {
        this.sources = sources;
        this.aiClient = aiClient;
        // 与 DocumentTextService 保持同一套 data/ 解析：db 文件所在目录就是 data/
        this.dataDir = Path.of(props.dbPath()).toAbsolutePath().normalize().getParent();
    }

    /**
     * 收下一个 markdown/txt 文件：同步落盘 + 写 sources 行，随即转入后台建索引。
     *
     * @param file    上传的文件（仅接受 .md/.markdown/.txt）
     * @param subject 科目标签；为空时用默认值
     * @param userId  当前用户（透传给 AI 做 trace 关联，不做行级隔离）
     * @param traceId 链路 id
     * @return 已创建的后台任务（此时 status=running）
     */
    public ImportJobView importMarkdown(MultipartFile file, String subject, String userId, String traceId) {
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

        // 4) 建索引转入后台：立刻把任务交出去，浏览器无需等待
        Job job = new Job(UUID.randomUUID().toString(), sourceId, title, subjectFinal, 1);
        jobs.put(job.id, job);
        worker.submit(() -> indexInBackground(job, userId, traceId));
        return job.view();
    }

    /** 当前内存里的任务（新→旧）；已结束超过 {@link #FINISHED_TTL} 的顺手清掉。 */
    public List<ImportJobView> listJobs() {
        long cutoff = System.currentTimeMillis() - FINISHED_TTL.toMillis();
        jobs.entrySet().removeIf(e -> {
            Job job = e.getValue();
            return job.finishedAtMillis > 0 && job.finishedAtMillis < cutoff;
        });
        return jobs.values().stream()
                .sorted(Comparator.comparingLong((Job j) -> j.createdAtMillis).reversed())
                .map(Job::view)
                .toList();
    }

    /** 后台线程：调 AI 建索引，把结果写回任务表。异常只降级，不让资料“导入失败”。 */
    private void indexInBackground(Job job, String userId, String traceId) {
        TraceContext.set(traceId);
        try {
            JsonNode result = aiClient.indexSource(job.sourceId, false, userId, traceId);
            int failed = result.path("failed").asInt(0);
            int chunks = result.path("chunks").asInt(0);
            if (failed > 0) {
                String error = "AI 报告 " + failed + " 个资料索引失败";
                job.finish(false, chunks, error);
                log.warn("索引部分失败 sourceId={} failed={} traceId={}", job.sourceId, failed, traceId);
            } else {
                job.finish(true, chunks, null);
                log.info("索引完成 sourceId={} chunks={} traceId={}", job.sourceId, chunks, traceId);
            }
        } catch (ApiException ex) {
            // AI 不可达 / 熔断 / 未配模型 → 记录原因，资料照常阅读
            job.finish(false, 0, ex.getMessage());
            log.warn("索引触发失败（资料仍可用）sourceId={} code={} traceId={}",
                    job.sourceId, ex.code(), traceId);
        } catch (RuntimeException ex) {
            job.finish(false, 0, ex.getMessage());
            log.warn("索引触发异常（资料仍可用）sourceId={} traceId={}", job.sourceId, traceId, ex);
        } finally {
            TraceContext.clear();
        }
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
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

    /** 一个后台研磨任务；字段在后台线程与请求线程间共享，读写统一加锁。 */
    private static final class Job {

        final String id;
        final long sourceId;
        final String title;
        final String subject;
        final int pageCount;
        final long createdAtMillis = System.currentTimeMillis();
        final String createdAt = LocalDateTime.now().withNano(0).toString();

        private String status = "running";
        private boolean indexed;
        private int chunks;
        private String error;
        private String finishedAt;
        private long finishedAtMillis;

        Job(String id, long sourceId, String title, String subject, int pageCount) {
            this.id = id;
            this.sourceId = sourceId;
            this.title = title;
            this.subject = subject;
            this.pageCount = pageCount;
        }

        synchronized void finish(boolean indexed, int chunks, String error) {
            this.status = indexed ? "done" : "failed";
            this.indexed = indexed;
            this.chunks = chunks;
            this.error = error;
            this.finishedAt = LocalDateTime.now().withNano(0).toString();
            this.finishedAtMillis = System.currentTimeMillis();
        }

        synchronized ImportJobView view() {
            return new ImportJobView(id, sourceId, title, subject, pageCount,
                    status, indexed, chunks, error, createdAt, finishedAt);
        }
    }
}

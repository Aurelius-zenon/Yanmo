package com.yanmo.app.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.config.YanmoProperties;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 文档正文读取：优先复用 Python 侧的解析缓存，其次读纯文本资料。
 *
 * <h2>为什么不重新解析 PDF？</h2>
 * <p>Python 侧导入时已经把 PDF 解析成结构化元素并落盘：
 * {@code data/cache/{sourceId}/odl_elements.json}（见 ingest/cache.py）。
 * Java 再引入 PDFBox 解析一遍，会出现“两套解析结果不一致”的问题
 * （同一个 PDF，PyMuPDF 与 PDFBox 的换行/连字处理不同）。
 * 复用缓存 = 单一解析事实来源，也省掉一个重量级依赖。</p>
 *
 * <h2>降级路径</h2>
 * <ol>
 *   <li>有缓存 → 按 page 归组元素，拼成正文；</li>
 *   <li>无缓存但是 .md / .txt → 直接读文件，视作第 1 页；</li>
 *   <li>都没有 → 404 NOT_FOUND（提示尚未解析，而不是返回空字符串让 AI 胡编）。</li>
 * </ol>
 */
@Service
public class DocumentTextService {

    private final SourceRepository sources;
    private final ObjectMapper mapper;
    private final Path cacheDir;
    private final Path dataDir;

    public DocumentTextService(SourceRepository sources, ObjectMapper mapper, YanmoProperties props) {
        this.sources = sources;
        this.mapper = mapper;
        this.cacheDir = Path.of(props.cacheDir()).toAbsolutePath().normalize();
        // 资料路径相对 data/ 存储；data/ 是 db 文件所在目录
        this.dataDir = Path.of(props.dbPath()).toAbsolutePath().normalize().getParent();
    }

    /** 全文（所有页按序拼接）。 */
    public DocumentText fullText(long sourceId) {
        SourceRow source = requireSource(sourceId);
        List<Element> elements = loadElements(sourceId);
        if (!elements.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Element element : elements) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append(element.content());
            }
            return new DocumentText(sourceId, null, source.pageCount(), sb.toString());
        }
        String plain = readPlainText(source);
        if (plain != null) {
            return new DocumentText(sourceId, null, 1, plain);
        }
        throw new ApiException(ErrorCode.NOT_FOUND, "该资料暂无可用文本（尚未解析）");
    }

    /**
     * 单页文本（工具 {@code read_source_page} 的落点）。
     *
     * <p>页码超出范围时返回该页的空文本而不是 404：
     * 模型偶尔会猜一个不存在的页码，返回“空页”能让它自己纠正，
     * 而 404 会让一次正常对话直接中断。</p>
     */
    public DocumentText pageText(long sourceId, int page) {
        SourceRow source = requireSource(sourceId);
        List<Element> elements = loadElements(sourceId);
        if (!elements.isEmpty()) {
            String text = elements.stream()
                    .filter(e -> e.page() == page)
                    .map(Element::content)
                    .reduce((a, b) -> a + "\n\n" + b)
                    .orElse("");
            return new DocumentText(sourceId, page, source.pageCount(), text);
        }
        String plain = readPlainText(source);
        if (plain != null) {
            return new DocumentText(sourceId, page, 1, page == 1 ? plain : "");
        }
        throw new ApiException(ErrorCode.NOT_FOUND, "该资料暂无可用文本（尚未解析）");
    }

    private SourceRow requireSource(long sourceId) {
        return sources.find(sourceId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "资料不存在：" + sourceId));
    }

    /**
     * 读取并解析结构缓存。
     *
     * <p>缓存可能损坏（进程被杀、磁盘满），这里把 JSON 错误降级为“无缓存”，
     * 而不是把整个资料页打成 500。</p>
     */
    private List<Element> loadElements(long sourceId) {
        Path file = cacheDir.resolve(String.valueOf(sourceId)).resolve("odl_elements.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            JsonNode array = root.path("elements");
            List<Element> elements = new ArrayList<>();
            for (JsonNode node : array) {
                String content = node.path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                elements.add(new Element(node.path("page").asInt(1), content));
            }
            // 缓存顺序未必与页码一致（ODL 会重排容器元素），按页稳定排序
            elements.sort(Comparator.comparingInt(Element::page));
            return elements;
        } catch (IOException | RuntimeException ex) {
            return List.of();
        }
    }

    /**
     * 读取纯文本资料（Markdown / txt）。
     *
     * <p>安全：{@code sources.path} 来自数据库，理论上可信；但为防御
     * “恶意/误配置的路径”导致越权读文件（../../etc/passwd），
     * 这里仍然做一次“解析后必须仍在 data/ 目录内”的校验。</p>
     */
    private String readPlainText(SourceRow source) {
        String path = source.path();
        if (path == null || path.isBlank() || "__manual__".equals(path)) {
            return null;
        }
        String lower = path.toLowerCase();
        if (!(lower.endsWith(".md") || lower.endsWith(".txt") || lower.endsWith(".markdown"))) {
            return null;
        }
        Path resolved = dataDir.resolve(path).normalize();
        if (!resolved.startsWith(dataDir) || !Files.isRegularFile(resolved)) {
            return null;
        }
        try {
            return Files.readString(resolved, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return null;
        }
    }

    /** 缓存里的一个结构化元素（段落/标题/表格文本）。 */
    private record Element(int page, String content) {
    }
}

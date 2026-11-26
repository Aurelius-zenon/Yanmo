package com.yanmo.app.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 在 Servlet 过滤器 / Spring Security 回调里手写错误信封。
 *
 * <p>为什么不能直接抛 {@link ApiException}？
 * 全局异常处理器（{@code @RestControllerAdvice}）只在 DispatcherServlet 内部生效。
 * 而认证过滤器、内部令牌过滤器都在“进入 Spring MVC 之前”执行，
 * 那里抛出的异常会变成容器默认的 500 HTML 页——既不符合信封契约，也会泄露堆栈细节。
 * 因此这些位置必须自己把 JSON 写进响应。</p>
 */
public final class ErrorWriter {

    private ErrorWriter() {
    }

    public static void write(HttpServletResponse response, ObjectMapper mapper,
                             ErrorCode code, String message) throws IOException {
        // 已经提交（比如流式响应写了一半）就不能再改状态码，只能放弃
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(code.status().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        if (code == ErrorCode.UNAUTHORIZED) {
            // RFC 6750：401 必须告诉客户端“用 Bearer 方案”
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        mapper.writeValue(response.getOutputStream(), ErrorEnvelope.of(code, message));
        response.flushBuffer();
    }
}

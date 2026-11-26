package com.yanmo.app.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * traceId 过滤器：为每个请求建立“身份证”，并保证线程复用时不串号。
 *
 * <p>执行顺序很重要：{@code Ordered.HIGHEST_PRECEDENCE} 保证它跑在
 * Spring Security 过滤器链之前，这样连 401/403 的日志也带上 traceId。</p>
 *
 * <p>{@link OncePerRequestFilter} 解决“转发/包含（forward/include）时过滤器重复执行”
 * 的问题——它用 request attribute 做幂等，不会给同一请求生成两个 id。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // 上游（网关 / Python / curl 调试）可能已经带了 id，能沿用就沿用
        String traceId = TraceContext.adopt(request.getHeader(TraceContext.HEADER));
        TraceContext.set(traceId);
        response.setHeader(TraceContext.HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            // 必须清理：Tomcat 的线程是复用的，不清理会把 id 带给下一个毫不相干的请求
            TraceContext.clear();
        }
    }
}

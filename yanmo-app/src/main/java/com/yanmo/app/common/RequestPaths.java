package com.yanmo.app.common;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 请求路径工具。
 *
 * <p>为什么不用 {@code request.getServletPath()}？
 * 它在“真实 Tomcat + 根路径映射”下通常是完整路径，
 * 但在 MockMvc（测试）或某些容器配置下可能是空串。
 * 认证过滤器一旦读不到路径，就会“以为这不是受保护接口”而放行——
 * 这种 bug 在单测里表现为“明明有 token 却 401 / 没 token 却 200”，非常难查。
 * 因此统一用 {@code requestURI} 去掉 contextPath，语义最稳定。</p>
 */
public final class RequestPaths {

    private RequestPaths() {
    }

    public static String of(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (uri == null) {
            return "";
        }
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }
}

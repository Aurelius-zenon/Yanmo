package com.yanmo.app.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.ErrorWriter;
import com.yanmo.app.common.TraceContext;
import com.yanmo.app.config.YanmoProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部接口守卫：{@code /internal/v1/**} 必须携带正确的 {@code X-Internal-Token}。
 *
 * <h2>为什么内部接口还要鉴权？</h2>
 * <p>“内网”不等于“可信”。容器编排里一个配置失误就可能把 8090/8080 暴露到公网；
 * 而内部接口能读写卡片、能拉全文——它比对外接口更敏感。
 * 共享令牌是最小成本的防线（生产环境还应叠加网络策略/双向 TLS）。</p>
 *
 * <h2>为什么用 MessageDigest.isEqual 而不是 {@code equals}？</h2>
 * <p>{@code String.equals} 一旦发现第一个不同字符就返回，攻击者可以靠
 * 响应时间差逐字节猜出令牌（时序攻击）。{@code MessageDigest.isEqual}
 * 对全部字节做定长比较，耗时与内容无关。</p>
 *
 * <h2>未配置令牌时？</h2>
 * <p>一律拒绝（fail closed）。绝不能出现“没配就放行”——
 * 那是把安全开关默认打到了最危险的一侧。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class InternalTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalTokenFilter.class);

    public static final String HEADER = "X-Internal-Token";
    public static final String USER_HEADER = "X-User-Id";
    public static final String USER_ATTRIBUTE = "internalUserId";

    private final String configuredToken;
    private final ObjectMapper mapper;

    public InternalTokenFilter(YanmoProperties props, ObjectMapper mapper) {
        this.configuredToken = props.internalToken();
        this.mapper = mapper;
        if (configuredToken == null || configuredToken.isBlank()) {
            log.warn("INTERNAL_TOKEN 未配置：所有 /internal/v1/** 请求将被拒绝");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !com.yanmo.app.common.RequestPaths.of(request).startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (configuredToken == null || configuredToken.isBlank()) {
            ErrorWriter.write(response, mapper, ErrorCode.FORBIDDEN, "内部接口未配置鉴权令牌");
            return;
        }
        String provided = request.getHeader(HEADER);
        if (provided == null || !constantTimeEquals(configuredToken, provided)) {
            log.warn("内部令牌校验失败 path={} traceId={}", request.getRequestURI(), TraceContext.get());
            ErrorWriter.write(response, mapper, ErrorCode.FORBIDDEN, "内部接口鉴权失败");
            return;
        }
        // 透传调用方身份：Python 侧会把 X-User-Id 带过来，后续审计/多用户时用得上
        String userId = request.getHeader(USER_HEADER);
        request.setAttribute(USER_ATTRIBUTE, userId == null ? "" : userId);
        chain.doFilter(request, response);
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}

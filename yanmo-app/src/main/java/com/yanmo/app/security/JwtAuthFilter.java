package com.yanmo.app.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.ErrorWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * JWT 认证过滤器：把 {@code Authorization: Bearer xxx} 翻译成 Spring Security 的认证对象。
 *
 * <p>放在 {@code UsernamePasswordAuthenticationFilter} 之前，
 * 后续的授权判断（{@code anyRequest().authenticated()}）就能直接用
 * {@link SecurityContextHolder} 里的结果，不需要每个 Controller 自己解析 token。</p>
 *
 * <p>注意：本过滤器只负责“认证”（你是谁），不负责“授权”（能不能访问）。
 * 缺 token 时**不写响应**，让 Spring Security 的 EntryPoint 统一返回 401 信封——
 * 这样“无 token”和“token 错误”两条路径的响应完全一致，不会泄露差异。</p>
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final ObjectMapper mapper;

    public JwtAuthFilter(JwtService jwtService, ObjectMapper mapper) {
        this.jwtService = jwtService;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = com.yanmo.app.common.RequestPaths.of(request);
        // 登录接口本身不需要 token；其余 /api/** 都要
        return !path.startsWith("/api/") || "/api/auth/login".equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || header.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        if (!header.startsWith("Bearer ")) {
            ErrorWriter.write(response, mapper, ErrorCode.UNAUTHORIZED, "认证方式应为 Bearer");
            return;
        }
        String token = header.substring("Bearer ".length()).trim();
        try {
            String subject = jwtService.verifyAndGetSubject(token);
            var authentication = new UsernamePasswordAuthenticationToken(
                    subject, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            chain.doFilter(request, response);
        } catch (ApiException ex) {
            // 校验失败：清掉可能残留的上下文，并写统一信封（含 WWW-Authenticate）
            SecurityContextHolder.clearContext();
            ErrorWriter.write(response, mapper, ex.code(), ex.getMessage());
        }
    }
}

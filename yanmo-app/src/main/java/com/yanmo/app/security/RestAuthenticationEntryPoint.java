package com.yanmo.app.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.ErrorWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 401 出口：未认证请求统一返回错误信封。
 *
 * <p>Spring Security 默认会重定向到登录页或返回空 403，
 * 这对“纯 API + fetch”的前端毫无意义。这里改成 JSON 信封，
 * 并带上 {@code WWW-Authenticate: Bearer}（RFC 6750 要求）。</p>
 */
@Component
public class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper mapper;

    public RestAuthenticationEntryPoint(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        ErrorWriter.write(response, mapper, ErrorCode.UNAUTHORIZED, "请先登录");
    }
}

package com.yanmo.app.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.ErrorWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 403 出口：已认证但无权限时返回错误信封。
 *
 * <p>当前只有单一角色 ROLE_USER，理论上不会触发；
 * 但保留它与 EntryPoint 对称，等将来加“只读访客”角色时不用临时补代码。</p>
 */
@Component
public class RestAccessDeniedHandler implements AccessDeniedHandler {

    private final ObjectMapper mapper;

    public RestAccessDeniedHandler(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        ErrorWriter.write(response, mapper, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
    }
}

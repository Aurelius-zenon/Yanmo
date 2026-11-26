package com.yanmo.app.api;

import com.yanmo.app.api.dto.LoginRequest;
import com.yanmo.app.api.dto.LoginResponse;
import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.common.OkEnvelope;
import com.yanmo.app.config.YanmoProperties;
import com.yanmo.app.security.JwtService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 登录：口令换 JWT。
 *
 * <p>单人应用没有“用户表”，口令来自环境变量 {@code APP_PASSWORD}。
 * 比对使用 {@link MessageDigest#isEqual}（定长比较），避免时序侧信道。</p>
 *
 * <p>未配置口令时返回 500 而非“放行”：这是 fail closed。
 * 本地开发忘了配，看到明确报错比“任何人都能进”安全得多。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final YanmoProperties props;
    private final JwtService jwtService;

    public AuthController(YanmoProperties props, JwtService jwtService) {
        this.props = props;
        this.jwtService = jwtService;
    }

    @PostMapping("/login")
    public OkEnvelope<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        String expected = props.appPassword();
        if (expected == null || expected.isBlank()) {
            throw new ApiException(ErrorCode.INTERNAL, "服务未配置登录口令（APP_PASSWORD）");
        }
        if (!constantTimeEquals(expected, request.password())) {
            // 日志只记“失败”，绝不记录用户输入的口令
            log.warn("登录失败：口令不匹配");
            throw new ApiException(ErrorCode.UNAUTHORIZED, "口令不正确");
        }
        String token = jwtService.issue(JwtService.SUBJECT);
        return OkEnvelope.of(new LoginResponse(token, jwtService.expireSeconds()));
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}

package com.yanmo.app.security;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.config.YanmoProperties;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** JWT 签发/校验测试：正常、篡改、过期、弱口令四种情况。 */
class JwtServiceTest {

    private static YanmoProperties props(String secret, long minutes) {
        return new YanmoProperties(null, null, null, secret, minutes, null, null, null, false);
    }

    @Test
    void issue_then_verify_round_trip() {
        JwtService service = new JwtService(props("unit-test-secret", 60));
        String token = service.issue(JwtService.SUBJECT);

        assertEquals(JwtService.SUBJECT, service.verifyAndGetSubject(token));
        assertEquals(3600, service.expireSeconds());
    }

    @Test
    void weak_secret_is_derived_not_rejected() {
        // 只有 3 个字符的口令：HS256 需要 32 字节密钥，必须靠 SHA-256 派生
        JwtService service = new JwtService(props("abc", 60));
        String token = service.issue(JwtService.SUBJECT);
        assertEquals(JwtService.SUBJECT, service.verifyAndGetSubject(token));
    }

    @Test
    void tampered_token_is_401() {
        JwtService service = new JwtService(props("unit-test-secret", 60));
        String token = service.issue(JwtService.SUBJECT);
        String tampered = token.substring(0, token.length() - 2) + "xx";

        ApiException ex = assertThrows(ApiException.class, () -> service.verifyAndGetSubject(tampered));
        assertEquals(ErrorCode.UNAUTHORIZED, ex.code());
    }

    @Test
    void expired_token_is_401() throws Exception {
        String secret = "unit-test-secret";
        JwtService service = new JwtService(props(secret, 60));

        // 用同样的密钥派生规则手工造一个“已过期”的 token
        byte[] keyBytes = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        String expired = Jwts.builder()
                .subject(JwtService.SUBJECT)
                .issuedAt(Date.from(Instant.now().minusSeconds(7200)))
                .expiration(Date.from(Instant.now().minusSeconds(3600)))
                .signWith(Keys.hmacShaKeyFor(keyBytes), Jwts.SIG.HS256)
                .compact();

        ApiException ex = assertThrows(ApiException.class, () -> service.verifyAndGetSubject(expired));
        assertEquals(ErrorCode.UNAUTHORIZED, ex.code());
    }

    @Test
    void token_signed_with_other_secret_is_401() {
        JwtService issuer = new JwtService(props("secret-a", 60));
        JwtService verifier = new JwtService(props("secret-b", 60));

        String token = issuer.issue(JwtService.SUBJECT);
        assertThrows(ApiException.class, () -> verifier.verifyAndGetSubject(token));
    }
}

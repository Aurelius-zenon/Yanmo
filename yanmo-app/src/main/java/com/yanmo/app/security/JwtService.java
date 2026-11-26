package com.yanmo.app.security;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import com.yanmo.app.config.YanmoProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;

/**
 * JWT 签发与校验（HS256）。
 *
 * <h2>为什么用 JWT 而不是 Session？</h2>
 * <p>前端是“静态页面 + fetch”，没有同源表单跳转；JWT 放在
 * {@code Authorization: Bearer} 头里最直接，也天然适配将来的移动端。
 * 代价是“无法即时踢人”——本项目单人使用，接受这个取舍。</p>
 *
 * <h2>三个容易踩的坑</h2>
 * <ol>
 *   <li><b>密钥长度</b>：HS256 要求密钥至少 256 位。用户填的口令可能只有 6 位，
 *       直接当密钥会抛 {@code WeakKeyException}。这里统一做一次 SHA-256 派生，
 *       任何长度的口令都能得到 32 字节密钥。</li>
 *   <li><b>必须校验 exp</b>：jjwt 的 {@code parseSignedClaims} 默认会检查过期，
 *       但这里仍显式再判一次——安全代码不能依赖“库的默认行为”，
 *       因为不同版本/配置下默认值可能变化（S8 的 D5 关卡就是这类缺陷）。</li>
 *   <li><b>算法固定</b>：验签只接受 HS256；绝不接受 token 头里自带的 alg
 *       （否则就是经典的 alg=none / 算法混淆攻击）。</li>
 * </ol>
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    /** 登录主体：单人应用固定为 "owner"，将来接多用户时换成用户 id。 */
    public static final String SUBJECT = "owner";

    private final SecretKey key;
    private final long expireSeconds;

    public JwtService(YanmoProperties props) {
        this.key = Keys.hmacShaKeyFor(deriveKey(props.jwtSecret()));
        long minutes = props.jwtExpireMinutes() <= 0 ? 720 : props.jwtExpireMinutes();
        this.expireSeconds = minutes * 60;
    }

    @PostConstruct
    void warnIfEphemeral() {
        log.info("JWT 有效期: {} 秒（重启后旧 token 是否仍有效取决于密钥来源）", expireSeconds);
    }

    /** 签发令牌。 */
    public String issue(String subject) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(subject)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expireSeconds)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * 校验并取出 subject。
     *
     * @throws ApiException 401：签名非法、格式错误、已过期
     */
    public String verifyAndGetSubject(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            Date expiration = claims.getExpiration();
            if (expiration == null) {
                throw new ApiException(ErrorCode.UNAUTHORIZED, "登录凭证缺少有效期");
            }
            if (expiration.toInstant().isBefore(Instant.now())) {
                throw new ApiException(ErrorCode.UNAUTHORIZED, "登录已过期，请重新登录");
            }
            String subject = claims.getSubject();
            if (subject == null || subject.isBlank()) {
                throw new ApiException(ErrorCode.UNAUTHORIZED, "登录凭证缺少主体");
            }
            return subject;
        } catch (ExpiredJwtException ex) {
            throw new ApiException(ErrorCode.UNAUTHORIZED, "登录已过期，请重新登录");
        } catch (JwtException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.UNAUTHORIZED, "登录凭证无效");
        }
    }

    public long expireSeconds() {
        return expireSeconds;
    }

    /**
     * 密钥派生：SHA-256(secret) → 32 字节。
     *
     * <p>为空时生成一次性随机密钥：服务能启动（便于本地开发），
     * 但重启后所有旧 token 失效——这是“安全的默认值”，
     * 比“没配密钥就用硬编码默认值”安全得多。</p>
     */
    private static byte[] deriveKey(String secret) {
        if (secret == null || secret.isBlank()) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            log.warn("JWT_SECRET 未配置：已生成一次性随机密钥，重启后需重新登录");
            return random;
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}

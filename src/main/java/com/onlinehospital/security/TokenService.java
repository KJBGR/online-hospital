package com.onlinehospital.security;

import com.onlinehospital.domain.enums.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * 访问令牌：HMAC-SHA256 签名的自包含 token。
 *
 * 没有引 JWT 库 —— 这里需要的只是「服务端签发、服务端校验、不可伪造」，
 * 一个 HMAC 就够了。引一个库来生成三段 base64 不划算。
 *
 * 格式：{@code v1.<base64url(payload)>.<base64url(hmac)>}，payload 为 {@code userId:role:expEpochSecond}。
 * 版本前缀是为了将来换算法时能识别旧 token 并给出明确拒绝，而不是当成「签名不对」。
 */
@Component
public class TokenService {

    private static final Logger log = LoggerFactory.getLogger(TokenService.class);
    private static final String VERSION = "v1";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final byte[] secret;
    private final Duration ttl;
    private final boolean ephemeralSecret;

    public TokenService(@Value("${app.security.token-secret:}") String configuredSecret,
                        @Value("${app.security.token-ttl-hours:12}") long ttlHours) {
        if (configuredSecret == null || configuredSecret.isBlank()) {
            // 没配就随机生成：服务重启后旧 token 全部失效。开发期可接受，
            // 但必须吼一声 —— 否则「每次重启都要重新登录」会被当成玄学问题查半天。
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.secret = random;
            this.ephemeralSecret = true;
            log.warn("app.security.token-secret 未配置，已生成临时密钥；服务重启后所有 token 将失效。"
                    + "生产环境必须通过环境变量 TOKEN_SECRET 配置。");
        } else {
            this.secret = configuredSecret.getBytes(StandardCharsets.UTF_8);
            this.ephemeralSecret = false;
        }
        this.ttl = Duration.ofHours(ttlHours);
    }

    public boolean isEphemeralSecret() {
        return ephemeralSecret;
    }

    public Duration ttl() {
        return ttl;
    }

    public String issue(Long userId, UserRole role) {
        long expiresAt = Instant.now().plus(ttl).getEpochSecond();
        String payload = userId + ":" + role.name() + ":" + expiresAt;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return VERSION + "." + encodedPayload + "." + sign(encodedPayload);
    }

    /**
     * 校验并解出身份。任何一步不对都返回 empty —— 调用方一律按未登录处理，
     * 不区分「过期」和「签名错」（对客户端没有意义，对攻击者是有用的信息）。
     */
    public Optional<CurrentUser> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !VERSION.equals(parts[0])) {
            return Optional.empty();
        }
        String encodedPayload = parts[1];
        String expectedSignature = sign(encodedPayload);

        // 定长比较，不用 String.equals —— 后者短路返回，会泄漏签名前缀。
        if (!MessageDigest.isEqual(expectedSignature.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }

        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(encodedPayload), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }

        String[] fields = payload.split(":");
        if (fields.length != 3) {
            return Optional.empty();
        }
        try {
            Long userId = Long.valueOf(fields[0]);
            UserRole role = UserRole.valueOf(fields[1]);
            long expiresAt = Long.parseLong(fields[2]);
            if (Instant.now().getEpochSecond() >= expiresAt) {
                return Optional.empty();
            }
            return Optional.of(new CurrentUser(userId, role));
        } catch (IllegalArgumentException ex) {
            // Long.valueOf 的 NumberFormatException、UserRole.valueOf 的
            // IllegalArgumentException 都是它的子类，捕一个就够
            return Optional.empty();
        }
    }

    private String sign(String encodedPayload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            byte[] raw = mac.doFinal(encodedPayload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception ex) {
            // Mac 的这两个异常只会在算法名/密钥非法时出现，属于配置错误，
            // 不该被当成「校验失败」吞掉
            throw new IllegalStateException("HMAC 计算失败", ex);
        }
    }
}

package com.onlinehospital.security;

import com.onlinehospital.domain.enums.UserRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class TokenServiceTest {

    private final TokenService tokenService = new TokenService("unit-test-secret-key", 12);

    @Test
    @DisplayName("签发后可校验回同一个身份")
    void roundTrip() {
        String token = tokenService.issue(42L, UserRole.DOCTOR);

        Optional<CurrentUser> verified = tokenService.verify(token);

        assertThat(verified).isPresent();
        assertThat(verified.get().userId()).isEqualTo(42L);
        assertThat(verified.get().role()).isEqualTo(UserRole.DOCTOR);
    }

    @Test
    @DisplayName("换密钥后旧 token 失效 —— 签名真的在校验")
    void tokenFromAnotherSecretIsRejected() {
        String foreignToken = new TokenService("a-completely-different-secret", 12)
                .issue(42L, UserRole.ADMIN);

        assertThat(tokenService.verify(foreignToken)).isEmpty();
    }

    @Test
    @DisplayName("改一个字节的 payload（提权）就被拒")
    void tamperedPayloadIsRejected() {
        String token = tokenService.issue(42L, UserRole.PATIENT);
        String[] parts = token.split("\\.");

        // 把角色从 PATIENT 改成 ADMIN，重新编码但沿用原签名。
        // 过期时间给一个真在未来很久的值，确保这条被拒的**唯一**理由是签名不对，
        // 而不是「碰巧也过期了」—— 否则这个用例什么都没证明。
        long farFuture = java.time.Instant.now().plusSeconds(86_400).getEpochSecond();
        String forgedPayload = "42:ADMIN:" + farFuture;
        String forged = parts[0] + "."
                + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(forgedPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + "." + parts[2];

        assertThat(tokenService.verify(forged)).isEmpty();
    }

    @Test
    @DisplayName("过期 token 被拒")
    void expiredTokenIsRejected() {
        String expired = new TokenService("unit-test-secret-key", 0).issue(42L, UserRole.PATIENT);

        assertThat(tokenService.verify(expired)).isEmpty();
    }

    @Test
    @DisplayName("畸形输入不抛异常，一律按未登录处理")
    void malformedInputsReturnEmpty() {
        assertThat(tokenService.verify(null)).isEmpty();
        assertThat(tokenService.verify("")).isEmpty();
        assertThat(tokenService.verify("garbage")).isEmpty();
        assertThat(tokenService.verify("v2.abc.def")).isEmpty();
        assertThat(tokenService.verify("v1.!!!.???")).isEmpty();
        assertThat(tokenService.verify("v1." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("not-a-valid-payload".getBytes()) + ".sig")).isEmpty();
    }

    @Test
    @DisplayName("未配置密钥时走临时密钥，且明确标记出来")
    void blankSecretFallsBackToEphemeral() {
        TokenService ephemeral = new TokenService("  ", 12);

        assertThat(ephemeral.isEphemeralSecret()).isTrue();
        assertThat(ephemeral.verify(ephemeral.issue(1L, UserRole.ADMIN))).isPresent();
    }
}

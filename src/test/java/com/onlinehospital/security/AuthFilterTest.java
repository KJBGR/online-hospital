package com.onlinehospital.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * AuthFilter 白名单的语义。
 *
 * 这条规则值得单独钉住，因为它的失败模式是**静默越权**而不是报错：
 * PermissionAspect 的切点只匹配带 @RequireRole 的方法/类，所以在被 filter 跳过的路径下，
 * 一个忘了写 @RequireRole 的新接口是彻底匿名的 —— 没有 401、没有 403，谁都能调。
 *
 * 原先白名单写的是 {@code startsWith("/api/auth/")}，于是 /api/auth/me 也落在里面，
 * 令牌从来没被解析过，带着合法令牌也是 401。这一组用例把「精确路径 + 默认需要身份」
 * 这个决定固定下来，而不是靠一条下游的 401/200 去间接发现它。
 */
class AuthFilterTest {

    private final AuthFilter filter = new AuthFilter(mock(TokenService.class));

    @Test
    @DisplayName("只有凭据入口和健康检查被跳过")
    void onlyTheCredentialEntryPointsAreSkipped() {
        assertThat(skipped("/api/auth/login")).as("登录必须匿名可达").isTrue();
        assertThat(skipped("/api/auth/register")).as("注册必须匿名可达").isTrue();
        assertThat(skipped("/error")).isTrue();
        assertThat(skipped("/actuator/health")).isTrue();
    }

    @Test
    @DisplayName("/api/auth/me 不能被跳过 —— 它需要身份，跳过就等于恒 401")
    void meIsNotSkipped() {
        assertThat(skipped("/api/auth/me")).isFalse();
    }

    @Test
    @DisplayName("/api/auth/ 下的新路径默认需要身份，而不是默认匿名")
    void anyNewAuthPathDefaultsToRequiringIdentity() {
        // 这条是本类的重点：将来往 /api/auth/ 下加接口，若又用前缀白名单，
        // 它会连同「需要身份」这件事一起被跳过。精确匹配让失败方向落在安全一侧。
        assertThat(skipped("/api/auth/anything-added-later")).isFalse();
    }

    @Test
    @DisplayName("业务路径一律不跳过")
    void businessPathsAreNeverSkipped() {
        assertThat(skipped("/api/appointments")).isFalse();
        assertThat(skipped("/api/consultations/1/messages")).isFalse();
        assertThat(skipped("/api/prescriptions/1/review")).isFalse();
    }

    private boolean skipped(String path) {
        return filter.shouldNotFilter(new MockHttpServletRequest("GET", path));
    }
}

package com.onlinehospital.security;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.enums.UserRole;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * 权限切面的核心不变量：**默认拒绝**。
 *
 * 这一组用例的存在理由是上一个项目的一次真实事故 —— 用 @Before + if/else-if
 * 枚举「已知角色」，两个分支都不命中时切面正常返回，等于放行，
 * 于是新增角色静默拿到全部管理权限。下面的用例把「新增角色不会自动通过」
 * 钉死在测试里：将来谁把实现改回 @Before 或加分支，这几条会立刻红。
 */
class PermissionAspectTest {

    private final PermissionAspect aspect = new PermissionAspect();

    @AfterEach
    void tearDown() {
        CurrentUserHolder.clear();
    }

    /** 被测目标。方法上的注解就是准入白名单。 */
    public static class Fixture {

        @RequireRole({UserRole.DOCTOR})
        public String doctorOnly() {
            return "ok";
        }

        @RequireRole({UserRole.DOCTOR, UserRole.PHARMACIST})
        public String doctorOrPharmacist() {
            return "ok";
        }

        /** 空数组 = 只要求已登录，不限角色 */
        @RequireRole
        public String anyLoggedIn() {
            return "ok";
        }
    }

    @Test
    @DisplayName("未登录一律 401，即使该方法不限角色")
    void anonymousIsRejected() throws Throwable {
        CurrentUserHolder.clear();
        assertThatThrownBy(() -> aspect.enforce(joinPoint("anyLoggedIn")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
    }

    @Test
    @DisplayName("角色不在白名单内一律 403")
    void roleOutsideWhitelistIsRejected() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(1L, UserRole.PATIENT));
        assertThatThrownBy(() -> aspect.enforce(joinPoint("doctorOnly")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("管理员不因「级别高」自动通过白名单 —— 白名单就是白名单")
    void adminDoesNotBypassWhitelist() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(1L, UserRole.ADMIN));
        assertThatThrownBy(() -> aspect.enforce(joinPoint("doctorOnly")))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("白名单内的角色正常执行")
    void allowedRoleProceeds() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(1L, UserRole.PHARMACIST));
        assertThat(aspect.enforce(joinPoint("doctorOrPharmacist"))).isEqualTo("ok");
    }

    @Test
    @DisplayName("空数组放开所有已登录角色，但仍拦未登录")
    void emptyWhitelistMeansLoggedInOnly() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(1L, UserRole.PATIENT));
        assertThat(aspect.enforce(joinPoint("anyLoggedIn"))).isEqualTo("ok");
    }

    @Test
    @DisplayName("未被 proceed 放行的调用，目标方法一次也不会被调到")
    void deniedCallNeverReachesTarget() throws Throwable {
        CurrentUserHolder.set(new CurrentUser(1L, UserRole.PATIENT));
        ProceedingJoinPoint pjp = joinPoint("doctorOnly");

        assertThatThrownBy(() -> aspect.enforce(pjp)).isInstanceOf(BizException.class);
        // 这是「默认拒绝」最直接的证据：拒绝时业务方法根本没跑
        verify(pjp, never()).proceed();
    }

    // 声明 Throwable 而非 Exception：ProceedingJoinPoint.proceed() 抛的是 Throwable
    private ProceedingJoinPoint joinPoint(String methodName) throws Throwable {
        Method method = Fixture.class.getMethod(methodName);
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(method);

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getSignature()).thenReturn(signature);
        when(pjp.getTarget()).thenReturn(new Fixture());
        when(pjp.proceed()).thenReturn("ok");
        return pjp;
    }
}

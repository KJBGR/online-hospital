package com.onlinehospital.security;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.enums.UserRole;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/**
 * 角色准入切面。
 *
 * 结构上只可能有两个出口：抛异常，或者 proceed()。
 * 没有第三条「跳过校验继续执行」的路径 —— 这正是 @Around 而非 @Before 的理由：
 * @Before 方法正常返回的语义是「放行」，漏写一个分支就是静默越权；
 * @Around 不调 proceed() 就等于不放行，漏写的后果是拒绝（安全的那个方向）。
 */
@Aspect
@Component
public class PermissionAspect {

    private static final Logger log = LoggerFactory.getLogger(PermissionAspect.class);

    @Around("@annotation(com.onlinehospital.security.RequireRole) "
            + "|| @within(com.onlinehospital.security.RequireRole)")
    public Object enforce(ProceedingJoinPoint joinPoint) throws Throwable {
        RequireRole requireRole = resolveAnnotation(joinPoint);
        if (requireRole == null) {
            // 注解在方法上没找到、类上也找不到 —— 说明切点表达式和注解用法不一致。
            // 这种「我不确定该不该管」的时刻，按拒绝处理并留下 error 日志，
            // 而不是放行：放行的话这个不一致会一直没人发现。
            log.error("无法解析 @RequireRole，按拒绝处理: {}", joinPoint.getSignature());
            throw new BizException(ErrorCode.FORBIDDEN);
        }

        CurrentUser user = CurrentUserHolder.find().orElse(null);
        if (user == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }

        UserRole[] allowed = requireRole.value();
        if (allowed.length == 0) {
            // 空数组 = 只要求登录
            return joinPoint.proceed();
        }

        if (!user.is(allowed)) {
            log.warn("权限拒绝: user={} role={} 需要={} 调用={}",
                    user.userId(), user.role(), Arrays.toString(allowed), joinPoint.getSignature().toShortString());
            throw new BizException(ErrorCode.FORBIDDEN,
                    "权限不足，需要 " + Arrays.toString(allowed) + " 角色");
        }
        return joinPoint.proceed();
    }

    private RequireRole resolveAnnotation(ProceedingJoinPoint joinPoint) {
        // 先按实现类的方法找，再按接口/父类的方法找，最后看类上的注解
        RequireRole onMethod = AnnotationUtils.findAnnotation(
                ((org.aspectj.lang.reflect.MethodSignature) joinPoint.getSignature()).getMethod(), RequireRole.class);
        if (onMethod != null) {
            return onMethod;
        }
        return AnnotationUtils.findAnnotation(joinPoint.getTarget().getClass(), RequireRole.class);
    }
}

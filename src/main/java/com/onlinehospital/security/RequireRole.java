package com.onlinehospital.security;

import com.onlinehospital.domain.enums.UserRole;

import java.lang.annotation.*;

/**
 * 声明式角色准入。
 *
 * 语义是**白名单**：写谁就是谁，没写的一律拒 —— 包括将来新增的角色。
 * 这是从上一个项目里学到的：用 if (isNormal()) ... else if (isAnonymous()) ...
 * 这种「枚举已知情形」的写法，新增一个角色时两个分支都不命中，
 * 切面正常返回就等于放行，新角色静默拿到全部权限。
 *
 * 这里配的 PermissionAspect 用 @Around，只有显式 proceed() 才放行，
 * 没有「什么都不做就返回」的路径 —— 默认拒绝是结构性的，不靠记得写 else。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RequireRole {

    /** 允许的角色。空数组 = 只要求「已登录」，不限角色。 */
    UserRole[] value() default {};
}

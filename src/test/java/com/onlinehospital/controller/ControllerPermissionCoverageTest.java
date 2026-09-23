package com.onlinehospital.controller;

import com.onlinehospital.security.AuthFilter;
import com.onlinehospital.security.RequireRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 结构性测试：controller 包下每个 HTTP handler 要么带 {@link RequireRole}，
 * 要么它的路径明确列在 {@link AuthFilter} 的匿名白名单里。
 *
 * <b>为什么这条要靠反射断言，而不是靠人记得写。</b>
 * {@code PermissionAspect} 的切点是 {@code @annotation || @within} —— 切点本身只在
 * 注解存在时命中。所以「忘写注解」的后果不是被拒，而是**这个方法根本不被拦截**：
 * 匿名请求也能打进来，而且不留任何日志。这与切面内部那套「默认拒绝」的结构性保证
 * 恰好相反，是整套权限设计里唯一一处靠约定兜住的地方。
 *
 * <b>为什么不引一个 @Public 注解来标记例外。</b>
 * 那会让「哪些接口是公开的」有两处真相：AuthFilter 的白名单一份、注解一份。
 * AuthFilter 的 javadoc 里写着这个仓库刻意避免过这件事（{@code /api/auth/me}
 * 就是撞在「前缀白名单」上恒定 401 的那个 bug）。所以这里反过来 ——
 * 测试去读 AuthFilter 的那份白名单，不新增第二份。
 */
class ControllerPermissionCoverageTest {

    private static final String CONTROLLER_PACKAGE = "com.onlinehospital.controller";

    @Test
    @DisplayName("每个 handler 要么带 @RequireRole，要么路径在 AuthFilter 的匿名白名单里")
    void everyHandlerIsEitherGuardedOrDeliberatelyAnonymous() {
        List<String> unguarded = new ArrayList<>();

        for (Class<?> controller : scanControllers()) {
            for (Method handler : handlersOf(controller)) {
                if (resolveRequireRole(controller, handler) != null) {
                    continue;
                }
                List<String> paths = pathsOf(controller, handler);
                boolean allAnonymous = !paths.isEmpty() && paths.stream().allMatch(AuthFilter::isAnonymousPath);
                if (!allAnonymous) {
                    unguarded.add(controller.getSimpleName() + "#" + handler.getName()
                            + " -> " + paths);
                }
            }
        }

        assertThat(unguarded)
                .as("""
                        这些 handler 既没有 @RequireRole，路径也不在 AuthFilter 的匿名白名单里。
                        PermissionAspect 的切点是 @annotation || @within，没注解 = 不被拦截 = 匿名可调，
                        且不留日志。给方法补上注解（只要求「已登录」就写空的 @RequireRole），
                        确实要公开就把它加进 AuthFilter.ANONYMOUS_PATHS —— 那是唯一一份白名单。""")
                .isEmpty();
    }

    @Test
    @DisplayName("不允许在类上写空的 @RequireRole —— 那会让将来新增的接口默认对任何登录用户开放")
    void noClassLevelBlanketGrant() {
        List<String> offenders = new ArrayList<>();

        for (Class<?> controller : scanControllers()) {
            RequireRole onClass = AnnotatedElementUtils.findMergedAnnotation(controller, RequireRole.class);
            // 类级注解本身不禁止（写死具体角色是安全的），禁止的是「空数组」这种兜底式放行：
            // 它让新增接口不需要做任何决定就获得了一个访问级别。
            if (onClass != null && onClass.value().length == 0) {
                offenders.add(controller.getSimpleName());
            }
        }

        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("扫描真的生效了 —— 扫不到任何控制器时不能让上面两条空跑成绿")
    void scanningActuallyFindsTheControllers() {
        Set<String> names = new TreeSet<>();
        scanControllers().forEach(c -> names.add(c.getSimpleName()));

        assertThat(names).contains("AuthController", "ScheduleController",
                "AppointmentController", "ConsultationController",
                "PrescriptionController", "DrugController");
    }

    @Test
    @DisplayName("匿名白名单里的类级前缀不会被误判成「已公开」—— 逐个 handler 判，不按前缀放行")
    void anonymousPathsAreExactNotPrefixes() {
        // 白名单用的是精确匹配，这条把那个语义钉住：任何一个白名单路径拼接出来的
        // 子路径（例如 /api/auth/login/extra）都不该被当成公开的。
        assertThat(AuthFilter.isAnonymousPath("/api/auth/login")).isTrue();
        assertThat(AuthFilter.isAnonymousPath("/api/auth/login/extra")).isFalse();
        assertThat(AuthFilter.isAnonymousPath("/api/auth/me")).isFalse();
    }

    private static Set<Class<?>> scanControllers() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        Set<Class<?>> controllers = new TreeSet<>((a, b) -> a.getName().compareTo(b.getName()));
        for (BeanDefinition definition : scanner.findCandidateComponents(CONTROLLER_PACKAGE)) {
            controllers.add(load(definition.getBeanClassName()));
        }
        return controllers;
    }

    private static Class<?> load(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException ex) {
            throw new IllegalStateException("扫到的控制器加载不了: " + className, ex);
        }
    }

    /** 带映射注解的方法就是这个控制器对外暴露的全部入口。 */
    private static List<Method> handlersOf(Class<?> controller) {
        List<Method> handlers = new ArrayList<>();
        for (Method method : controller.getDeclaredMethods()) {
            if (AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class) != null) {
                handlers.add(method);
            }
        }
        return handlers;
    }

    /**
     * 拼出 handler 的对外路径：类上的 @RequestMapping 前缀 + 方法上的映射值。
     *
     * 用 {@code path()} 而不是 {@code value()}：{@code @GetMapping("/x")} 里的 {@code "/x"}
     * 落在 value 上，而合并注解做了别名解析后两者会一致 —— 这里两个都取一遍是为了
     * 不依赖那个别名解析的行为细节（它随 Spring 版本变过）。
     */
    private static List<String> pathsOf(Class<?> controller, Method handler) {
        List<String> prefixes = mappingsOf(AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class));
        List<String> suffixes = mappingsOf(AnnotatedElementUtils.findMergedAnnotation(handler, RequestMapping.class));

        List<String> prefixesOrRoot = prefixes.isEmpty() ? List.of("") : prefixes;
        List<String> suffixesOrRoot = suffixes.isEmpty() ? List.of("") : suffixes;

        List<String> paths = new ArrayList<>();
        for (String prefix : prefixesOrRoot) {
            for (String suffix : suffixesOrRoot) {
                paths.add(normalize(prefix + suffix));
            }
        }
        return paths;
    }

    private static List<String> mappingsOf(RequestMapping mapping) {
        if (mapping == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>(List.of(mapping.path()));
        for (String value : mapping.value()) {
            if (!values.contains(value)) {
                values.add(value);
            }
        }
        return values;
    }

    /** 去掉重复斜杠与尾斜杠，让 {@code "/api/auth/" + "/login"} 归一成 {@code "/api/auth/login"}。 */
    private static String normalize(String path) {
        String normalized = path.replaceAll("/{2,}", "/");
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "/" : normalized;
    }

    private static RequireRole resolveRequireRole(Class<?> controller, Method handler) {
        RequireRole onMethod = AnnotatedElementUtils.findMergedAnnotation(handler, RequireRole.class);
        return onMethod != null
                ? onMethod
                : AnnotatedElementUtils.findMergedAnnotation(controller, RequireRole.class);
    }
}

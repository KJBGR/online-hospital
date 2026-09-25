package com.onlinehospital.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 路由表契约：把 {@code /api/} 下的每一个 {@code 方法 + 路径} 冻结下来。
 *
 * <h2>这个测试抓的到底是什么</h2>
 *
 * 「路径写错」—— 前端 {@code api.ts} 里那一堆 URL 字符串，改错了不会编译不过、
 * 不会类型不符，只会在运行时变成一个 404（而 404 在修好之前曾经还是 500，见
 * {@link ApiErrorMappingHttpTest}）。控制器上的 {@code @RequestMapping} 被改名、
 * 路径里的 {@code {id}} 占位符被换掉、某个方法被误删 —— 三种都只会在这里红。
 *
 * <p><b>但这张表是快照，不是真理。</b>它红的时候有两种可能，必须自己分清：
 * ① 有人手滑改了路由 —— 那就是它要抓的 bug；② 路由是**有意**改的 ——
 * 那就把下面这张表一起改掉，并在同一个提交里改掉前端。它拦不住「两边一起改错」，
 * 只拦得住「悄悄改了一边」。别把它当成前端编译期的替代品。
 *
 * <p>表从容器里的 {@link RequestMappingHandlerMapping} 读，而不是从注解反射读 ——
 * 反射读出来的是「声明的样子」，这里读出来的是 Spring 真正会去匹配的样子
 * （类级前缀拼好了、方法条件解出来了）。两者不一致的时候，生效的是后者。
 *
 * <p>闸门重复写的原因见 {@link DevInfraHttpSupport}：{@code @EnabledIf} 不被继承。
 */
@EnabledIf("mysqlReachable")
class ApiRouteTableTest extends DevInfraHttpSupport {

    /**
     * 冻结的路由表。44 条，来自 11 个控制器。
     *
     * <p>按字符串排序，一行一条，改动时的 diff 才读得出来。
     */
    private static final String EXPECTED = """
            GET /api/appointments/mine
            GET /api/appointments/{id}
            GET /api/auth/me
            GET /api/consultations/doctor-queue
            GET /api/consultations/mine
            GET /api/consultations/{id}
            GET /api/consultations/{id}/events
            GET /api/consultations/{id}/messages
            GET /api/consultations/{id}/verify
            GET /api/dead-letters
            GET /api/dead-letters/counts
            GET /api/departments
            GET /api/drugs
            GET /api/drugs/{id}
            GET /api/drugs/{id}/interactions
            GET /api/notifications
            GET /api/notifications/unread-count
            GET /api/prescriptions/consultation/{consultationId}
            GET /api/prescriptions/ocr/patient/{patientId}
            GET /api/prescriptions/ocr/{id}
            GET /api/prescriptions/ocr/{id}/image
            GET /api/prescriptions/pending
            GET /api/prescriptions/{id}
            GET /api/schedules
            GET /api/schedules/{id}
            GET /api/triage/suggestion
            POST /api/appointments
            POST /api/appointments/{id}/cancel
            POST /api/appointments/{id}/pay
            POST /api/auth/login
            POST /api/auth/register
            POST /api/consultations
            POST /api/consultations/{id}/cancel
            POST /api/consultations/{id}/join
            POST /api/consultations/{id}/messages
            POST /api/dead-letters/{id}/discard
            POST /api/dead-letters/{id}/replay
            POST /api/drugs/interaction-graph
            POST /api/notifications/{id}/read
            POST /api/prescriptions
            POST /api/prescriptions/ocr
            POST /api/prescriptions/{id}/dispense
            POST /api/prescriptions/{id}/review
            POST /api/schedules
            """;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    @DisplayName("路由表冻结：44 条 /api/ 路由，多一条少一条都不行")
    void theRouteTableIsExactlyWhatTheFrontendCalls() {
        Set<String> actual = actualRoutes();
        Set<String> expected = new TreeSet<>();
        EXPECTED.lines().map(String::trim).filter(line -> !line.isEmpty()).forEach(expected::add);

        // 分区报告差异。整张表一次打出来读不动，要说清是「谁不见了」和「谁冒出来了」
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        Set<String> unexpected = new TreeSet<>(actual);
        unexpected.removeAll(expected);

        assertThat(missing)
                .as("这些路由在前端还在调，但应用里已经没有处理器了（被改名或删掉了）")
                .isEmpty();
        assertThat(unexpected)
                .as("这些是新增/改名的路由。是有意的话，请把 EXPECTED 与前端一起改掉")
                .isEmpty();
        assertThat(actual).hasSize(44);
    }

    /**
     * 守卫的守卫。
     *
     * <p>上面那条断言「两边零差异」。它有一个只在一侧出问题时才成立的盲区：
     * 若 {@link #EXPECTED} 被谁清空（整段删掉、注释掉），而扫描又恰好失效，
     * 那就是两个空集相比 —— 永远绿。所以这里分别把两侧的最小事实各自钉住：
     * 扫描侧必须真的扫到 {@code /api/} 路由，期望侧必须真的有 44 行。
     */
    @Test
    @DisplayName("扫描侧与期望侧各自独立地非空 —— 两个空集相比是「零差异」的")
    void neitherSideOfTheComparisonCanBeSilentlyEmpty() {
        assertThat(actualRoutes()).as("扫描侧").isNotEmpty();
        assertThat(EXPECTED.lines().map(String::trim).filter(line -> !line.isEmpty()).count())
                .as("期望侧：EXPECTED 被清空了，上一条测试就会退化成「空 == 空」")
                .isEqualTo(44);

        // 11 个控制器，任何一个整体消失都该在这里体现。
        // 一级路径只有 10 条，因为 PrescriptionOcrController 与 PrescriptionController 共用 /api/prescriptions
        assertThat(actualRoutes().stream().map(route -> route.split(" ")[1].split("/")[2]).distinct().toList())
                .as("挂载在 /api/ 下的一级路径")
                .containsExactlyInAnyOrder("appointments", "auth", "consultations", "dead-letters",
                        "departments", "drugs", "notifications", "prescriptions", "schedules", "triage");

        // 过滤器真的在过滤：/error 是 Spring 自己的，不该混进这张表
        assertThat(actualRoutes()).allMatch(route -> route.split(" ")[1].startsWith("/api/"));
    }

    /**
     * 从映射里读出真正的路由集合，形如 {@code "GET /api/schedules/{id}"}。
     *
     * <p>只保留 {@code /api/} 前缀：{@code /error} 与 actuator 的端点不在前端的调用面上，
     * 把它们算进来会让这张表随依赖版本漂。
     */
    private Set<String> actualRoutes() {
        Set<String> routes = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, ?> entry : handlerMapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/api/")) {
                    continue;
                }
                for (RequestMethod method : methods) {
                    routes.add(method.name() + " " + pattern);
                }
            }
        }
        return routes;
    }
}

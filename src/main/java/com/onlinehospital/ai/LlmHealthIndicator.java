package com.onlinehospital.ai;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 把「模型现在能不能用」变成一个可以随时问的状态，出现在 {@code /actuator/health} 的 {@code llm} 栏。
 *
 * <b>它不发网络请求。</b> 它读的是 {@link LlmClient} 缓存的最近一次真实调用结果。
 * 做成「每次被问就探测一次」的话，健康检查就从观察手段变成了流量来源 ——
 * 探测失败还会被记成一次真实失败，于是健康检查自己制造它要报告的那个故障。
 * 代价是**它只反映最近一次调用**：服务刚起来还没调用过时，报的是 {@code ready}（未知），不是「好」。
 *
 * <b>为什么状态是 DOWN 而不是 UP+detail。</b> 这个应用不依赖模型也能出审方结论
 * （本地三维照跑，语义维度转 ERROR 交人工 —— 模型**被配置关掉**时更是直接记 SKIPPED，
 * 连 ERROR 都不是），所以把整体 health 拉成 DOWN 不会导致重启 ——
 * 本仓库的 docker-compose 里没有应用自身的服务，没有人拿它做存活探针。
 * 在这个前提下，一个配了却用不了的模型依赖就是「不健康」，含糊成 UP 只会让
 * 「模型其实一直是坏的」这件事只能靠翻日志发现。
 *
 * 三种 DOWN 的成因分得很清（{@code state} 字段），因为它们要人做的事不一样：
 * {@code misconfigured} 改配置、{@code degraded} 查原因、{@code disabled} 其实是正常的。
 */
@Component
public class LlmHealthIndicator implements HealthIndicator {

    private final LlmClient llmClient;

    public LlmHealthIndicator(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    @Override
    public Health health() {
        if (!llmClient.enabled()) {
            // 关着是预期状态，不是故障。写清楚「调用全走降级」，
            // 免得有人看到模型没动静以为坏了。
            return Health.up()
                    .withDetail("state", "disabled")
                    .withDetail("note", "app.llm.enabled=false，模型调用全部跳过（预期状态，非故障）")
                    .build();
        }
        if (!llmClient.configured()) {
            return Health.down()
                    .withDetail("state", "misconfigured")
                    .withDetail("reason", "NO_API_KEY")
                    .withDetail("note", "app.llm.enabled=true 但 app.llm.api-key 为空，模型一定调不通；"
                            + "配置错误不会自愈，重试没有意义")
                    .build();
        }

        LlmUnavailableException failure = llmClient.lastFailure();
        if (failure != null) {
            Health.Builder down = Health.down()
                    .withDetail("state", "degraded")
                    .withDetail("reason", failure.reason().name())
                    .withDetail("message", failure.getMessage())
                    .withDetail("retryable", failure.retryable());
            put(down, "httpStatus", failure.httpStatus());
            put(down, "lastSuccessAt", text(llmClient.lastSuccessAt()));
            return down.build();
        }
        Health.Builder up = Health.up()
                // ready 只说「配置齐全且最近一次调用没失败」。上一次成功之前的 ready
                // 不代表验证过 —— 没调用过就没有证据。
                .withDetail("state", "ready");
        put(up, "model", llmClient.model());
        put(up, "lastSuccessAt", text(llmClient.lastSuccessAt()));
        return up.build();
    }

    /**
     * 只在有值时才写这一栏。
     *
     * {@code Health.Builder.withDetail(key, null)} 会直接抛 {@code IllegalArgumentException}
     * —— 于是「模型没被限流过」或「还没成功过一次」这种正常状态会让整个 /health 变成 500。
     * 健康检查自己崩掉，比它少报一栏严重得多。
     */
    private static void put(Health.Builder builder, String key, Object value) {
        if (value != null) {
            builder.withDetail(key, value);
        }
    }

    private static String text(java.time.Instant instant) {
        return instant == null ? null : instant.toString();
    }
}

package com.onlinehospital.ai;

/**
 * 一次模型调用的结果。
 *
 * <b>{@code finishReason} 与 {@code latencyMs} 不是装饰。</b> 少了它们，「模型返回的 JSON 解析不了」
 * 会有两种完全不同的成因 —— 输出被 token 上限截断（{@code finish_reason=length}）与模型压根没按
 * 格式答 —— 而在只看 {@code text} 的代码里这两者长得一模一样，排障时只能靠猜。
 *
 * {@code totalTokens} 可为 null：不是每个兼容端点都回 usage。用 {@link Integer} 而不是 {@code int}，
 * 是因为 0 在这里会被读成「这次没花 token」，而「不知道」和「零」是两件事。
 */
public record LlmReply(String text, String model, String finishReason, long latencyMs, Integer totalTokens) {

    /** {@code finish_reason} 取值之一：输出撞上 token 上限被截断。 */
    public static final String FINISH_LENGTH = "length";

    /** 输出被截断。此时 {@code text} 是半截话，任何按 JSON 解析的调用方都注定失败。 */
    public boolean truncated() {
        return FINISH_LENGTH.equals(finishReason);
    }
}

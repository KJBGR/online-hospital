package com.onlinehospital.ai;

/**
 * 模型调用没能返回一个可用结果。
 *
 * <b>存在这个类的理由是「不能返回空字符串」。</b> 外部服务挂了的时候，最省事的写法是
 * 返回 {@code ""} 或 {@code null}，让调用方「当作没查到风险」继续走。那在审方系统里
 * 就是最坏的一类错：模型不可用被读成「模型看过了、没问题」，处方照常放行。
 * 抛异常逼着每一个调用方明确回答「模型没结论时我怎么办」。
 *
 * {@code reason} 是给日志和 {@code /health} 用的。刻意分得比「成功/失败」细：
 * {@code DISABLED}（配置关着的）与 {@code TIMEOUT}（真的调挂了）在排障时是完全不同的
 * 两件事，而 {@code HTTP_ERROR} 配 429（被限流，等等就好）与配 401（key 失效，得改配置）
 * 要人做的事也不一样。混成一句话就分不出来了。
 */
public class LlmUnavailableException extends RuntimeException {

    public enum Reason {
        /** {@code app.llm.enabled=false}。这是**预期状态**，不是故障 */
        DISABLED,
        /** 开着但没配 key。这是配置错误，必须在启动日志里就看得出来 */
        NO_API_KEY,
        /** 有响应但状态码非 2xx */
        HTTP_ERROR,
        /** 连上了但读超时 —— 模型太慢，或者我们给的时间太短 */
        TIMEOUT,
        /** 压根没连上（域名解析不了、连接被拒、连接被重置）—— 地址或网络的问题 */
        UNREACHABLE,
        /** 响应体读不出来（不是 JSON、缺 choices、content 不是文本） */
        MALFORMED_RESPONSE,
        /** 响应能读，但里面的内容不是我们要的结构（模型没按格式回答） */
        UNPARSEABLE
    }

    private final Reason reason;
    private final Integer httpStatus;

    public LlmUnavailableException(Reason reason, String message) {
        this(reason, null, message, null);
    }

    public LlmUnavailableException(Reason reason, String message, Throwable cause) {
        this(reason, null, message, cause);
    }

    public LlmUnavailableException(Reason reason, Integer httpStatus, String message) {
        this(reason, httpStatus, message, null);
    }

    public LlmUnavailableException(Reason reason, Integer httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.httpStatus = httpStatus;
    }

    public Reason reason() {
        return reason;
    }

    /** 只有 {@link Reason#HTTP_ERROR} 才有值。其余情况为 null —— 不要用 0 表示「没有」。 */
    public Integer httpStatus() {
        return httpStatus;
    }

    /**
     * 值不值得重试。**这个判断放在异常上，是因为它只取决于失败的性质，与调用方无关**，
     * 而且 {@link LlmClient} 自己也用它决定要不要再投一次。
     *
     * 不重试的两类：配置错（key 没配/失效）与请求错（400）。重试它们只是把同一个确定性失败
     * 多花两倍时间，还会让日志里出现三条一模一样的行，看起来像是「偶发」。
     */
    public boolean retryable() {
        return switch (reason) {
            case TIMEOUT, UNREACHABLE, MALFORMED_RESPONSE -> true;
            // 429 是被限流：等一会儿大概率能过。5xx 是对方自己的问题，也值得再试。
            case HTTP_ERROR -> httpStatus != null && (httpStatus == 429 || httpStatus >= 500);
            case DISABLED, NO_API_KEY, UNPARSEABLE -> false;
        };
    }
}

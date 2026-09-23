package com.onlinehospital.security;

import java.lang.annotation.*;

/**
 * 令牌桶限流。由 {@link RateLimitAspect} 执行，判定在 Redis 的 Lua 里完成。
 *
 * <b>{@code @Target(METHOD)} 是刻意的。</b>写成 {@code TYPE} 也能编译，
 * 但类级限流意味着整个控制器的所有接口共用一个桶 —— 用户查一次列表就把提交动作的
 * 额度用掉了，而这种耦合在日志上完全看不出来。只允许写在方法上，
 * 写错位置直接编译不过，不留下一个「看着生效其实没有」的注解。
 *
 * <b>{@code usage} 没有默认值，也是刻意的。</b>桶按 {@code usage:identity} 分键，
 * usage 就是「哪一类动作」这一维。给它一个默认值会让所有忘写的接口挤进同一个桶，
 * 而这正好是最不该发生的一种耦合（登录被限 → 挂号也用不了）。
 * 强制每个使用者写下用途名，等于强制他为自己的接口选一个额度池。
 *
 * <b>已知的能力边界，别把它当万能锁用：</b>
 *  {@code Subject.IP} 依赖 {@code X-Forwarded-For} / {@code remoteAddr}，
 *  两者在客户端直连时都能伪造或轮换，所以 IP 维度挡得住误操作与低成本的脚本，
 *  挡不住铁了心的攻击者。真正不可伪造的维度是 {@code Subject.USER}（登录后才拿得到），
 *  所以业务接口一律用 USER。要防住账号维度的爆破，得再加一层「按账号计失败次数」的
 *  计数与锁定 —— 那是另一件事，本注解不做，也不该假装它做了。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimit {

    /** 桶的归属维度。 */
    enum Subject {
        /** 按当前登录用户。未登录时退化为按 IP —— 见切面里的说明。 */
        USER,
        /** 按客户端 IP。用于还没有身份可言的入口（登录、注册）。 */
        IP
    }

    /**
     * 用途名，进桶键。同一个接口的额度池用同一个名字；
     * 不同接口即使同一个人调，也必须用不同的名字。
     */
    String usage();

    /** 突发上限。桶满时允许在瞬间打满这么多次，之后按 {@link #refillPerSecond()} 匀速恢复。 */
    int capacity() default 20;

    /** 每秒补充的令牌数。可以小于 1（例如 0.2 表示 5 秒一个）。 */
    double refillPerSecond() default 5;

    Subject by() default Subject.USER;
}

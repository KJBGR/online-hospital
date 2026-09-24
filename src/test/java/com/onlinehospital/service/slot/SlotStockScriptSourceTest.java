package com.onlinehospital.service.slot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Field;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 号源那两段 Lua 的**脚本源**必须是字符串，不能是 classpath 资源。
 *
 * <h2>这条为什么值得单独一个测试类</h2>
 *
 * {@code DefaultRedisScript.setLocation(Resource)} 与 {@code RedisScript.of(String)}
 * 用起来一模一样 —— 都能跑、结果都对、单测全绿。差别只藏在 {@code getSha1()} 里：
 * Resource 源不缓存 sha1，于是<b>每次</b> {@code execute} 都重新打开 classpath 文件、
 * 读完、再算一遍 SHA1。2026-09-24 实测，同一轮同一条件下单次开销差 120 µs
 * （Resource 源 120.6 µs vs String 源 0.1 µs，倒序重跑仍然如此），
 * 整条 {@code tryReserve} 因此慢 1.62 倍。
 *
 * <p>也就是说：这个缺陷**没有任何功能症状**，只有并发能力被悄悄削掉一截。
 * 靠 review 看不出来，靠集成测试也看不出来（结果全对，只是慢），
 * 所以只能由一条盯着「sha1 是不是缓存住的」的测试来守。
 *
 * <h2>为什么这里可以用计时断言</h2>
 *
 * 平时反对计时断言（会飘）。这里可以，是因为两边差<b>三个数量级</b>：
 * String 源 200 次约 20 µs，Resource 源 200 次约 24 ms。阈值取 5 ms ——
 * 离两侧都还有一到两个数量级的余量，机器再忙也不会误报，而真回退了一定报红。
 */
class SlotStockScriptSourceTest {

    /** 顺序敏感：先预热再计时，否则量到的是类加载与解释执行。 */
    private static final int WARMUP = 50;

    private static final int TIMED = 200;

    /**
     * String 源 200 次约 20 µs，Resource 源 200 次约 24 ms。5 ms 落在两者中间且各留一个数量级。
     */
    private static final long BUDGET_MICROS = 5_000;

    @Test
    @DisplayName("两段脚本的 getSha1() 都是缓存住的 —— 不该每次 execute 都重读一遍 lua 文件")
    void scriptSha1IsCachedInsteadOfRereadFromClasspath() throws Exception {
        // 构造函数不碰 redis（它只把两段脚本读进来），这里传 null 是刻意的：
        // 这条测试不该因为 Redis 没起而跳过 —— 它要守的正是构造这段代码。
        SlotStockService service = new SlotStockService(null);

        for (String field : List.of("reserveScript", "releaseScript")) {
            RedisScript<Long> script = field(service, field);

            assertThat(script.getSha1())
                    .as("%s 的 sha1 应当是 40 位十六进制 —— 说明脚本确实被读进来了", field)
                    .hasSize(40)
                    .matches("[0-9a-f]{40}");

            for (int i = 0; i < WARMUP; i++) {
                script.getSha1();
            }
            long start = System.nanoTime();
            for (int i = 0; i < TIMED; i++) {
                script.getSha1();
            }
            long micros = (System.nanoTime() - start) / 1_000;

            assertThat(micros)
                    .as("%s 的 getSha1() 调用 %d 次花了 %d µs（预算 %d µs）—— "
                            + "超了说明脚本源又退回 ClassPathResource，每次 execute 都在重读文件",
                            field, TIMED, micros, BUDGET_MICROS)
                    .isLessThan(BUDGET_MICROS);
        }
    }

    @SuppressWarnings("unchecked")
    private static RedisScript<Long> field(SlotStockService service, String name) throws Exception {
        Field declared = SlotStockService.class.getDeclaredField(name);
        declared.setAccessible(true);
        return (RedisScript<Long>) declared.get(service);
    }
}

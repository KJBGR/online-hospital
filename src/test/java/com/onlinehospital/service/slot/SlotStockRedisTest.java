package com.onlinehospital.service.slot;

import com.onlinehospital.config.RedisKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 号源库存的算术验证：**真 Redis、真 Lua**。
 *
 * 这个类不能被杀掉换成 mock。号源这条路里唯一有含量的东西就是那两段脚本 ——
 * 「GET 判断再 DECRBY」之所以安全，全靠它们在 Redis 里原子执行；换成两个客户端命令、
 * 或者换成替身，测的就是自己写的那几行 if，而不是真正决定放不放号的代码。
 *
 * <b>这里验的是「不超卖」这个断言本身，而不是它的分支逻辑。</b>
 * {@code ReservationServiceTest} 用替身覆盖的是「Redis 说 XXX 之后走哪条路」；
 * 剩下的问题 —— 100 个线程同时抢 10 个号会不会卖出 11 个 —— 只有真并发能回答，
 * 而它恰恰是这个模块存在的全部理由。
 *
 * 不启 Spring 上下文（那要 MySQL），只连 Redis。没有 Redis 时整个类跳过。
 */
@EnabledIf("redisReachable")
class SlotStockRedisTest {

    private static final String HOST = env("REDIS_HOST", "localhost");
    private static final int PORT = Integer.parseInt(env("REDIS_PORT", "16379"));

    /** 排班 id 从一个很大的基数往上走：真排班是 V3 种子里的小整数，撞不上。 */
    private static final AtomicLong SCHEDULE_SEQ = new AtomicLong(900_000_000L + Math.abs(System.nanoTime() % 1_000_000L));

    private static final List<Long> USED_SCHEDULES = new ArrayList<>();

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static SlotStockService stock;

    static boolean redisReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, PORT), 300);
            return true;
        } catch (IOException ex) {
            System.err.printf("跳过号源并发集成测试：Redis %s:%d 连不上%n", HOST, PORT);
            return false;
        }
    }

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(HOST, PORT);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        // 构造器会去 classpath 读两个 .lua —— 这一句顺带证明脚本真的打进了包
        stock = new SlotStockService(redis);
        warmUpTheScriptCache();
    }

    /**
     * 单线程先空跑一次，把两段脚本送进 Redis 的脚本缓存。
     *
     * 不先做这一步，第一批并发线程里会有人拿到 {@code NOSCRIPT}（EVALSHA 打不中缓存），
     * 而 {@code tryReserve} 把它当 Redis 故障吞成 {@code UNAVAILABLE} ——
     * 于是「第一个用例的首批线程」和「后面的用例」测的不是同一件事。
     * 这跟脚本本身无关，纯粹是测试自己制造的一次性窗口，就地在测试里关掉。
     */
    private static void warmUpTheScriptCache() {
        long scheduleId = unusedSchedule();
        stock.warmUp(scheduleId, 1, 1);
        stock.tryReserve(scheduleId, 1);
        stock.release(scheduleId, 1);
    }

    @AfterAll
    static void disconnect() {
        if (redis != null) {
            USED_SCHEDULES.forEach(id -> redis.delete(List.of(
                    RedisKeys.slotStock(id), RedisKeys.slotTotal(id))));
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    @DisplayName("100 个线程同时抢 10 个号：恰好卖出 10 个，剩 0，一个都没多卖")
    void concurrentReservesNeverOversell() throws Exception {
        long scheduleId = warm(10);

        Race race = raceReserving(scheduleId, 100, 1);

        assertThat(race.outcomes()).as("不许出现连不上/未预热 —— 那说明这次测的不是并发").containsOnly(
                SlotStockService.Outcome.DECREMENTED, SlotStockService.Outcome.SOLD_OUT);
        assertThat(race.succeeded()).as("库存 10 就该卖 10 个").isEqualTo(10);
        assertThat(race.soldOut()).isEqualTo(90);
        // 每个成功者拿到的剩余量必须各不相同：重复的数字意味着两个线程读到了同一份库存
        assertThat(race.remainingValues()).as("10 次成功应当拿到 9…0 这十个互不相同的余量")
                .containsExactlyInAnyOrder(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        assertThat(stock.currentStock(scheduleId)).contains(0);
    }

    @Test
    @DisplayName("只剩 1 个号、64 个线程抢：恰好 1 个成功，余量从不为负")
    void theLastSlotGoesToExactlyOneCaller() throws Exception {
        long scheduleId = warm(1);

        Race race = raceReserving(scheduleId, 64, 1);

        assertThat(race.succeeded()).as("最尖的那个形状：一个号只能给一个人").isEqualTo(1);
        assertThat(race.soldOut()).isEqualTo(63);
        assertThat(race.remainingValues()).containsExactly(0L);
        assertThat(stock.currentStock(scheduleId)).contains(0);
    }

    @Test
    @DisplayName("未预热时不扣、也不建键 —— 建了就等于用一个错误的基线顶掉了 DB")
    void aColdKeyIsLeftCold() {
        long scheduleId = unusedSchedule();

        SlotStockService.ReserveResult result = stock.tryReserve(scheduleId, 1);

        assertThat(result.outcome()).as("-1 的语义是「转 DB 兜底」，不是「卖完了」")
                .isEqualTo(SlotStockService.Outcome.NOT_WARMED);
        assertThat(result.remaining()).isEqualTo(-1);
        assertThat(redis.hasKey(RedisKeys.slotStock(scheduleId)))
                .as("脚本若在这里 DECRBY，键会从 0 涨起来，之后所有请求都会看到 0 并按售罄处理")
                .isFalse();
    }

    @Test
    @DisplayName("并发归还不会把号源补过头：余量卡在 total 上，重跑回收任务也造不出号")
    void concurrentReleasesStopAtTheCap() throws Exception {
        long scheduleId = warm(1, 10);

        // 5 次归还各 3 个，而总容量只有 10：1→4→7→10 之后第 4 次就该被上界挡下。
        // 串行算得出来，所以这里断言的是**确定值**而不是「不超过」。
        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Callable<Boolean>> tasks = IntStream.range(0, threads)
                    .<Callable<Boolean>>mapToObj(i -> () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return stock.release(scheduleId, 3);
                    })
                    .toList();
            List<Future<Boolean>> futures = pool.invokeAll(tasks);
            long released = futures.stream().filter(f -> Boolean.TRUE.equals(get(f))).count();

            assertThat(released).as("1 + 3×3 = 10，第 4 次就该撞上界").isEqualTo(3);
        } finally {
            pool.shutdownNow();
        }
        assertThat(stock.currentStock(scheduleId)).as("上界是 total，不能补出第 11 个号").contains(10);
    }

    @Test
    @DisplayName("归还到未预热的排班上：不归还也不建键，交给 DB 说话")
    void releasingAColdKeyIsARefusal() {
        long scheduleId = unusedSchedule();

        assertThat(stock.release(scheduleId, 1)).isFalse();
        assertThat(redis.hasKey(RedisKeys.slotStock(scheduleId))).isFalse();
    }

    @Test
    @DisplayName("扣减与归还交错：余量始终落在 [0, total] 内，且账能对上")
    void interleavedReserveAndReleaseStaysConsistent() throws Exception {
        int total = 10;
        int start = 8;
        long scheduleId = warm(start, total);
        int threads = 40;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Callable<Boolean>> tasks = IntStream.range(0, threads)
                    .<Callable<Boolean>>mapToObj(i -> () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        if (i % 2 == 0) {
                            return stock.tryReserve(scheduleId, 1).succeeded();
                        }
                        return stock.release(scheduleId, 1);
                    })
                    .toList();
            List<Future<Boolean>> futures = pool.invokeAll(tasks);
            long reserves = 0;
            long releases = 0;
            for (int i = 0; i < futures.size(); i++) {
                if (Boolean.TRUE.equals(get(futures.get(i)))) {
                    if (i % 2 == 0) {
                        reserves++;
                    } else {
                        releases++;
                    }
                }
            }

            long expected = start - reserves + releases;
            assertThat(stock.currentStock(scheduleId))
                    .as("起始 %d，成功扣 %d 次、成功还 %d 次", start, reserves, releases)
                    .contains((int) expected);
            assertThat(expected).isBetween(0L, (long) total);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- 辅助

    private record Race(List<SlotStockService.Outcome> outcomes, List<Long> remainingValues) {

        long succeeded() {
            return outcomes.stream().filter(o -> o == SlotStockService.Outcome.DECREMENTED).count();
        }

        long soldOut() {
            return outcomes.stream().filter(o -> o == SlotStockService.Outcome.SOLD_OUT).count();
        }
    }

    /** 所有线程在栅栏上对齐后同时开抢 —— 不排队的话并发窗口就没了。 */
    private static Race raceReserving(long scheduleId, int threads, int count) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Callable<SlotStockService.ReserveResult>> tasks = IntStream.range(0, threads)
                    .<Callable<SlotStockService.ReserveResult>>mapToObj(i -> () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return stock.tryReserve(scheduleId, count);
                    })
                    .toList();

            List<SlotStockService.Outcome> outcomes = new ArrayList<>(threads);
            List<Long> remaining = new ArrayList<>();
            for (Future<SlotStockService.ReserveResult> future : pool.invokeAll(tasks)) {
                SlotStockService.ReserveResult result = get(future);
                outcomes.add(result.outcome());
                if (result.outcome() == SlotStockService.Outcome.DECREMENTED) {
                    remaining.add(result.remaining());
                }
            }
            return new Race(outcomes, remaining);
        } finally {
            pool.shutdownNow();
        }
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get();
        } catch (Exception ex) {
            throw new IllegalStateException("并发任务本身失败了 —— 那不是被测行为", ex);
        }
    }

    /** 预热一个本次运行专属的排班，并记下来供收尾清理。 */
    private static long warm(int remaining) {
        return warm(remaining, remaining);
    }

    private static long warm(int remaining, int total) {
        long scheduleId = unusedSchedule();
        assertThat(stock.warmUp(scheduleId, remaining, total)).isTrue();
        return scheduleId;
    }

    /** 只分配 id、不建键：给「未预热」那批用例用。 */
    private static long unusedSchedule() {
        long scheduleId = SCHEDULE_SEQ.incrementAndGet();
        USED_SCHEDULES.add(scheduleId);
        return scheduleId;
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}

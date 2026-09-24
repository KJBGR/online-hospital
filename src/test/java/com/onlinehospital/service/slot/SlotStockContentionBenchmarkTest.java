package com.onlinehospital.service.slot;

import com.onlinehospital.config.RedisKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.RedisConnectionUtils;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
 * 号源抢购的**容量**测量：并发度扫描下的吞吐与延迟分布。
 *
 * <h2>和 {@link SlotStockRedisTest} 的分工</h2>
 *
 * 那个类证的是正确性（100 线程抢 10 个号，恰好卖出 10 个）。这个类证不了任何正确性，
 * 它只回答一个问题：<b>这一段每秒能扛多少、P99 是多少</b>。
 *
 * <h2>拦截率不是性能指标 —— 这是本次测量最重要的一条结论</h2>
 *
 * 目标库存设成总请求数的 {@value #STOCK_DIVISOR} 分之一，拦截率就<b>必然</b>逼近
 * {@code 1 - 1/}{@value #STOCK_DIVISOR}，与代码快慢毫无关系：它量的是「我们把库存设成了多少」。
 * 把库存从 2000 改成 200，拦截率立刻从 90% 变成 99% —— 一个能靠改配置随意拨动的数字，
 * 不该出现在性能结论里。
 *
 * <p>所以下面报的是<b>吞吐</b>（req/s，分母是真墙钟时间）与<b>延迟分位</b>，
 * 拦截率只作为一行说明保留，让人看得见「这一档里有多少请求走了快路径、多少走了成功路径」——
 * 因为这两条路的成本完全不同（成功要写 Redis、售罄只读一个整数）。
 *
 * <h2>这层量的是什么、不是什么</h2>
 *
 * <ul>
 *   <li><b>是</b>：{@code SlotStockService.tryReserve} → 真 Redis → 真 Lua 的单次往返，
 *       以及<b>服务端</b>（Redis 内部计时、不含传输）每次脚本执行花多少。</li>
 *   <li><b>不是</b>：整个下单接口的容量。不含 HTTP/Tomcat、JWT、限流器、MySQL 写入、Kafka 投递 ——
 *       那些各有各的量级，把它们混进一个数字里只会得到一个既不能归因也不能复现的数。</li>
 * </ul>
 *
 * <h2>⚠ 本机的主机侧吞吐测不出东西 —— 这是实测结论，不是推测</h2>
 *
 * 开发机上 Redis 跑在 Docker 里，{@code localhost:16379} 是 Docker Desktop **发布端口**，
 * 主机↔容器要过一次端口转发代理。2026-09-24 实测（仅 TCP 往返，不含任何应用代码）：
 *
 * <pre>
 * 主机 → localhost:16379 裸 PING     avg 1068 µs  P50 1052 µs  min 341 µs
 * 容器内 redis-benchmark (c=50)      SET 175901 req/s   GET 160256 req/s
 * 主机 → 容器 IP 172.20.0.3:6379     连不上（Docker Desktop WSL2 后端不暴露容器 IP）
 * </pre>
 *
 * 于是「主机侧吞吐」量的是那个代理：**一次往返的地板就有 0.3–1 ms**，
 * 并发越高代理排队越狠。本类仍打印主机侧吞吐，但它是<b>测量环境的属性，不是被测代码的属性</b>，
 * 不能写进任何结论。真正可归因的只有服务端那一列 —— 它的计时发生在 Redis 进程内。
 *
 * <p>要拿到主机侧的真数字，得让压测客户端和 Redis 在同一个网络里跑（同 compose 网络内的容器），
 * 而不是把端口发布到主机上再连回来。
 *
 * <h2>为什么默认不跑</h2>
 *
 * 它要几十秒、会把 Redis 打满、且每次数字都有抖动 —— 作为门禁只会变成一条「偶尔红一下」的测试。
 * 用 {@code BENCH=1} 显式开，与两个真模型探针（{@code LLM_PROBE=1}）同一个约定。
 *
 * <pre>
 * BENCH=1 mvn -o test -Dtest=SlotStockContentionBenchmarkTest
 * </pre>
 *
 * 结果同时写到 {@code target/slot-contention-benchmark.txt}（UTF-8）——
 * 控制台经管道会把中文糊掉，读文件才可靠。
 */
@EnabledIf("benchmarkEnabled")
class SlotStockContentionBenchmarkTest {

    private static final String HOST = env("REDIS_HOST", "localhost");
    private static final int PORT = Integer.parseInt(env("REDIS_PORT", "16379"));

    /** 并发度档位。1 是基线（纯 RTT），后面看它怎么随竞争退化。 */
    private static final int[] CONCURRENCY_LEVELS = {1, 8, 32, 128, 256};

    /** 每一档的总请求数。各档相同，吞吐才有可比性。 */
    private static final int REQUESTS_PER_LEVEL = 20_000;

    /** 库存 = 总请求数 / 这个数。见类头「拦截率不是性能指标」。 */
    private static final int STOCK_DIVISOR = 10;

    /** 分层对照里每一行的计时次数。行数多、且要跑两轮，所以比并发扫描的单档小。 */
    private static final int CALLS_PER_PATH = 2_000;

    /** 分层对照里每一行的预热次数。 */
    private static final int WARMUP_PER_PATH = 500;

    /** 脚本源 A/B 的并发度。取中档：太低看不出竞争，太高两个臂都会被代理拖成同一个数。 */
    private static final int ARM_CONCURRENCY = 128;

    /** 脚本源 A/B 每一臂每一轮的请求数。 */
    private static final int REQUESTS_PER_ARM = 64_000;

    private static final Path REPORT = Path.of("target", "slot-contention-benchmark.txt");

    /** 排班 id 从很大的基数往上走：真排班是 V3 种子里的小整数，撞不上。 */
    private static final AtomicLong SCHEDULE_SEQ =
            new AtomicLong(910_000_000L + Math.abs(System.nanoTime() % 1_000_000L));

    private static final List<Long> USED_SCHEDULES = new ArrayList<>();

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static SlotStockService stockService;

    static boolean benchmarkEnabled() {
        if (!"1".equals(env("BENCH", ""))) {
            System.err.println("跳过号源容量压测：未设置 BENCH=1（它会打满 Redis 并持续几十秒）");
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, PORT), 300);
            return true;
        } catch (IOException ex) {
            System.err.printf("跳过号源容量压测：Redis %s:%d 连不上%n", HOST, PORT);
            return false;
        }
    }

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(HOST, PORT);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        stockService = new SlotStockService(redis);

        // 脚本缓存预热 + JIT 预热。不先做这一步，第一档量到的是
        // 「EVALSHA 首次打不中 + 解释执行」的混合体，而它会被当成「并发 1 的基线」。
        long scheduleId = unusedSchedule();
        stockService.warmUp(scheduleId, 10, 10);
        for (int i = 0; i < 5_000; i++) {
            stockService.tryReserve(scheduleId, 1);
        }
    }

    @AfterAll
    static void disconnect() {
        if (redis != null) {
            USED_SCHEDULES.forEach(id ->
                    redis.delete(List.of(RedisKeys.slotStock(id), RedisKeys.slotTotal(id))));
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    @DisplayName("调用路径对照：一次往返的时间花在哪一层，以及脚本源是不是每次都在重读")
    void callPathBreakdown() throws Exception {
        String scriptText = new String(new ClassPathResource("lua/slot_reserve.lua")
                .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        long scheduleId = unusedSchedule();
        // 库存给足，全程走「扣减成功」这条最贵的路径，不掺售罄快路径
        warm(scheduleId, 5_000_000);

        String key = RedisKeys.slotStock(scheduleId);
        List<String> keys = List.of(key);
        byte[] scriptBytes = scriptText.getBytes(StandardCharsets.UTF_8);
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        byte[] argBytes = "1".getBytes(StandardCharsets.UTF_8);

        // 两个脚本对象，唯一差别是脚本源。左边 = 应用当前的构造方式。
        // 构造方式**逐行照抄** SlotStockService 的构造函数 —— 要测的就是生产那一份
        DefaultRedisScript<Long> classPathSourced = new DefaultRedisScript<>();
        classPathSourced.setLocation(new ClassPathResource("lua/slot_reserve.lua"));
        classPathSourced.setResultType(Long.class);
        RedisScript<Long> stringSourced = RedisScript.of(scriptText, Long.class);

        RedisConnection raw = redis.getConnectionFactory().getConnection();

        Map<String, Call> calls = new LinkedHashMap<>();
        calls.put("RedisTemplate.get                  纯 RTT 对照（量的是 Docker 端口转发的地板）",
                () -> redis.opsForValue().get(key));
        calls.put("底层 connection.eval             绕过 template，Redis 真实上界",
                () -> raw.scriptingCommands().eval(scriptBytes, ReturnType.INTEGER, 1, keyBytes, argBytes));
        calls.put("RedisScript.of(String) + execute  脚本源是字符串（sha1 算一次就留住）",
                () -> redis.execute(stringSourced, keys, "0"));
        calls.put("DefaultRedisScript(ClassPathResource) + execute  旧写法，每次都重读 lua 文件",
                () -> redis.execute(classPathSourced, keys, "0"));
        calls.put("SlotStockService.tryReserve      当前用法（2026-09-24 起脚本源已改为字符串）",
                () -> stockService.tryReserve(scheduleId, 0));
        calls.put("DefaultRedisScript(ClassPathResource).getSha1()  缺陷就在这一行",
                () -> classPathSourced.getSha1());
        calls.put("RedisScript.of(String).getSha1()  对照：字符串源的同一次调用",
                () -> stringSourced.getSha1());

        Map<String, PathCost[]> rounds = new LinkedHashMap<>();
        try {
            // 跑两轮，第二轮**倒序**。若「靠后的行总是更慢」，那是 JIT/顺序效应；
            // 倒序后仍然慢的行，才是真的慢。单轮单序的分层表不足以下结论。
            for (var row : calls.entrySet()) {
                rounds.put(row.getKey(), new PathCost[]{cost(row.getKey(), CALLS_PER_PATH, row.getValue()), null});
            }
            List<Map.Entry<String, Call>> reversed = new ArrayList<>(calls.entrySet());
            Collections.reverse(reversed);
            for (var row : reversed) {
                rounds.get(row.getKey())[1] = cost(row.getKey(), CALLS_PER_PATH, row.getValue());
            }
        } finally {
            RedisConnectionUtils.releaseConnection(raw, redis.getConnectionFactory());
            redis.delete(List.of(key, RedisKeys.slotTotal(scheduleId)));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("调用路径对照（单线程串行，库存充足，全程走扣减成功路径）\n");
        sb.append("轮1 = 表内自上而下；轮2 = 倒序重跑。两轮都慢的行才是真慢。\n\n");
        sb.append(String.format("%-58s %-11s %-11s %-9s %-9s%n",
                "调用方式", "轮1 平均(µs)", "轮2 平均(µs)", "轮1 P99", "轮2 P99"));
        for (var entry : rounds.entrySet()) {
            PathCost a = entry.getValue()[0];
            PathCost b = entry.getValue()[1];
            sb.append(String.format("%-58s %-11.1f %-11.1f %-9.3f %-9.3f%n",
                    entry.getKey(), a.avgMicros(), b.avgMicros(), a.p99Millis(), b.p99Millis()));
        }
        String report = sb.toString();
        Files.createDirectories(REPORT.getParent());
        Files.writeString(Path.of("target", "call-path-breakdown.txt"), report, StandardCharsets.UTF_8);
        System.out.println(report);
    }

    private record PathCost(String label, int calls, double avgMicros, double p99Millis) {
    }    @FunctionalInterface
    private interface Call {
        void run() throws Exception;
    }

    private PathCost cost(String label, int calls, Call call) throws Exception {
        for (int i = 0; i < WARMUP_PER_PATH; i++) {
            call.run();   // 预热：脚本缓存与 JIT 都进到位再开始计时
        }
        long[] samples = new long[calls];
        for (int i = 0; i < calls; i++) {
            long start = System.nanoTime();
            call.run();
            samples[i] = System.nanoTime() - start;
        }
        Arrays.sort(samples);
        long sum = 0;
        for (long sample : samples) {
            sum += sample;
        }
        return new PathCost(label, calls, sum / (double) calls / 1_000.0,
                samples[(int) (samples.length * 0.99) - 1] / 1_000_000.0);
    }

    @Test
    @DisplayName("脚本源在并发下的代价：同一档并发、同一段脚本，两种脚本源轮流跑")
    void scriptSourceCostUnderConcurrency() throws Exception {
        String scriptText = readScript();
        DefaultRedisScript<Long> oldWay = new DefaultRedisScript<>();
        oldWay.setLocation(new ClassPathResource("lua/slot_reserve.lua"));
        oldWay.setResultType(Long.class);
        RedisScript<Long> newWay = RedisScript.of(scriptText, Long.class);

        String resourceArm = "ClassPathResource 源（缺陷版）";
        String stringArm = "String 源（修复版）";
        Map<String, Arm> arms = new LinkedHashMap<>();
        arms.put(resourceArm, new Arm());
        arms.put(stringArm, new Arm());

        // 两轮，第二轮把两种写法的顺序对调（ClassPath → String → String → ClassPath）。
        // 若「谁先跑谁吃亏」，两轮的结果会互相打架；只有两轮都指向同一边，差的才是脚本源本身。
        runArm(resourceArm, oldWay, arms);
        runArm(stringArm, newWay, arms);
        runArm(stringArm, newWay, arms);
        runArm(resourceArm, oldWay, arms);

        StringBuilder sb = new StringBuilder();
        sb.append("脚本源 A/B（并发 ").append(ARM_CONCURRENCY)
                .append("，每种写法每轮 ").append(REQUESTS_PER_ARM).append(" 次）\n");
        sb.append("两臂唯一差别是脚本源：同一段脚本文本、同一档并发、同样的线程数与请求数。");
        sb.append("库存给足，全程走扣减成功路径。\n");
        sb.append("顺序：ClassPathResource → String → String → ClassPathResource\n\n");
        sb.append(String.format("%-30s %-15s %-15s%n", "脚本源", "第 1 次(req/s)", "第 2 次(req/s)"));
        arms.forEach((label, arm) -> sb.append(String.format("%-30s %-15.0f %-15.0f%n",
                label, arm.rps[0], arm.rps[1])));

        Arm resource = arms.get(resourceArm);
        Arm string = arms.get(stringArm);
        sb.append(String.format("%nString 源 / Resource 源 = %.2f×（第 1 次）  %.2f×（第 2 次）%n",
                string.rps[0] / resource.rps[0], string.rps[1] / resource.rps[1]));

        String report = sb.toString();
        Files.createDirectories(REPORT.getParent());
        Files.writeString(Path.of("target", "script-source-ab.txt"), report, StandardCharsets.UTF_8);
        System.out.println(report);
    }

    /** 一种写法跑过的两轮吞吐。 */
    private static final class Arm {
        private final double[] rps = new double[2];
        private int filled;
    }

    /**
     * 一种脚本源在一档并发下的吞吐。**只换脚本源，别的一个字都不换** ——
     * 两臂共用同一段脚本文本、同一档并发、同样的线程数与请求数。
     */
    private void runArm(String label, RedisScript<Long> script, Map<String, Arm> arms) throws Exception {
        int perThread = REQUESTS_PER_ARM / ARM_CONCURRENCY;
        long scheduleId = unusedSchedule();
        warm(scheduleId, REQUESTS_PER_ARM * 2);   // 库存给足，两臂都全程走扣减成功
        List<String> keys = List.of(RedisKeys.slotStock(scheduleId));

        ExecutorService pool = Executors.newFixedThreadPool(ARM_CONCURRENCY);
        long elapsed;
        try {
            CyclicBarrier barrier = new CyclicBarrier(ARM_CONCURRENCY);
            List<Callable<Void>> tasks = IntStream.range(0, ARM_CONCURRENCY).<Callable<Void>>mapToObj(thread -> () -> {
                barrier.await(30, TimeUnit.SECONDS);
                for (int i = 0; i < perThread; i++) {
                    redis.execute(script, keys, "1");
                }
                return null;
            }).toList();

            long start = System.nanoTime();
            List<Future<Void>> futures = pool.invokeAll(tasks);
            elapsed = System.nanoTime() - start;
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        Arm arm = arms.get(label);
        arm.rps[arm.filled++] = perThread * ARM_CONCURRENCY / (elapsed / 1_000_000_000.0);
    }

    private static String readScript() throws IOException {
        try (var in = new ClassPathResource("lua/slot_reserve.lua").getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("并发度扫描：吞吐与 P50/P99 随竞争怎么变，且每一档都不超卖")
    void throughputAndLatencyAcrossConcurrencyLevels() throws Exception {
        Map<Integer, Level> levels = new LinkedHashMap<>();
        for (int concurrency : CONCURRENCY_LEVELS) {
            levels.put(concurrency, measure(concurrency));
        }

        // 每一档都仍然不许超卖 —— 压测不该以「放弃正确性」为前提
        for (Level level : levels.values()) {
            assertThat(level.succeeded())
                    .as("并发 %d：库存 %d 就该卖 %d 个", level.concurrency(), level.stock(), level.stock())
                    .isEqualTo(level.stock());
            assertThat(level.unexpected())
                    .as("并发 %d：出现了 UNAVAILABLE/NOT_WARMED —— 这一档量的就不是并发了", level.concurrency())
                    .isZero();
        }

        // 这里**刻意不对主机侧吞吐下任何断言**：那个数由 Docker Desktop 的端口转发决定
        // （见类头），拿它当门禁等于给测量环境立规矩，不是给代码立规矩。
        // 能断言的是服务端那一列 —— 它的计时发生在 Redis 进程内，与传输无关。
        for (Level level : levels.values()) {
            assertThat(level.scriptCalls())
                    .as("并发 %d：Redis 只记到 %d 次脚本调用，但这一档发了 %d 个请求 —— 差太多说明有别人的流量混进来，该档不能归因",
                            level.concurrency(), level.scriptCalls(), level.requests())
                    .isBetween((long) (level.requests() * 0.9), (long) (level.requests() * 1.1));
            assertThat(level.serverMicrosPerCall())
                    .as("并发 %d：Redis 侧没记到脚本耗时，这一档的服务端数字不可信", level.concurrency())
                    .isGreaterThan(0.0);
        }

        writeReport(levels);
    }

    // ------------------------------------------------------------------ 测量

    /** 一档的结果。 */
    private record Level(int concurrency,
                         int stock,
                         int requests,
                         long succeeded,
                         long soldOut,
                         long unexpected,
                         long elapsedNanos,
                         long[] latencies,
                         long scriptCalls,
                         long scriptUsec,
                         long scriptLoads) {

        double throughputPerSecond() {
            return requests / (elapsedNanos / 1_000_000_000.0);
        }

        double interceptRate() {
            return (double) soldOut / requests;
        }

        double percentile(double p) {
            long[] sorted = latencies.clone();
            Arrays.sort(sorted);
            int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1_000_000.0;
        }

        /** Redis 进程内计时的单次脚本开销。**不含主机↔容器传输**，所以它是这一档唯一可归因的数字。 */
        double serverMicrosPerCall() {
            return scriptCalls == 0 ? Double.NaN : scriptUsec / (double) scriptCalls;
        }
    }

    /**
     * Redis 侧的命令统计。**计时发生在 Redis 进程内**，不含主机↔容器那一次端口转发 ——
     * 本机那一段一次地板就有 0.3–1 ms，主机侧任何数字都被它盖住，只有这里能把成本归因到脚本本身。
     */
    private static Map<String, long[]> commandStats() {
        Properties stats = redis.execute(
                (RedisCallback<Properties>) connection -> connection.serverCommands().info("commandstats"));
        Map<String, long[]> parsed = new LinkedHashMap<>();
        if (stats == null) {
            return parsed;
        }
        for (String key : stats.stringPropertyNames()) {
            if (!key.startsWith("cmdstat_")) {
                continue;
            }
            long calls = 0;
            long usec = 0;
            for (String token : stats.getProperty(key).split(",")) {
                if (token.startsWith("calls=")) {
                    calls = Long.parseLong(token.substring("calls=".length()));
                } else if (token.startsWith("usec=")) {
                    usec = Long.parseLong(token.substring("usec=".length()));
                }
            }
            parsed.put(key.substring("cmdstat_".length()), new long[]{calls, usec});
        }
        return parsed;
    }

    /** 两档之间的增量：[脚本调用次数, Redis 内部耗时 µs, script load 次数]。 */
    private static long[] scriptDelta(Map<String, long[]> before, Map<String, long[]> after) {
        long[] sha = delta(before, after, "evalsha");
        long[] eval = delta(before, after, "eval");
        return new long[]{sha[0] + eval[0], sha[1] + eval[1], delta(before, after, "script")[0]};
    }

    private static long[] delta(Map<String, long[]> before, Map<String, long[]> after, String command) {
        long[] a = before.getOrDefault(command, new long[]{0, 0});
        long[] b = after.getOrDefault(command, new long[]{0, 0});
        return new long[]{b[0] - a[0], b[1] - a[1]};
    }

    private Level measure(int concurrency) throws Exception {
        int stock = REQUESTS_PER_LEVEL / STOCK_DIVISOR;
        long scheduleId = unusedSchedule();
        warm(scheduleId, stock);

        int perThread = REQUESTS_PER_LEVEL / concurrency;
        int total = perThread * concurrency;

        // 每个线程自己收自己的延迟：共享一个 AtomicLong 数组会让「记录」本身成为竞争点，
        // 在高并发档位上甚至可能盖过被测代码 —— 那就量成了「测量工具的开销」。
        List<long[]> perThreadLatencies = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            perThreadLatencies.add(new long[perThread]);
        }

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CyclicBarrier barrier = new CyclicBarrier(concurrency);
        long elapsed;
        long succeeded = 0;
        long soldOut = 0;
        long unexpected = 0;
        long[] scriptStats;
        Map<String, long[]> statsBefore = commandStats();
        try {
            List<Callable<long[]>> tasks = IntStream.range(0, concurrency)
                    .<Callable<long[]>>mapToObj(thread -> () -> {
                        long[] latencies = perThreadLatencies.get(thread);
                        barrier.await(30, TimeUnit.SECONDS);
                        long ok = 0;
                        long full = 0;
                        long bad = 0;
                        for (int i = 0; i < perThread; i++) {
                            long start = System.nanoTime();
                            SlotStockService.ReserveResult result = stockService.tryReserve(scheduleId, 1);
                            latencies[i] = System.nanoTime() - start;
                            switch (result.outcome()) {
                                case DECREMENTED -> ok++;
                                case SOLD_OUT -> full++;
                                default -> bad++;
                            }
                        }
                        return new long[]{ok, full, bad};
                    })
                    .toList();

            long wallStart = System.nanoTime();
            List<Future<long[]>> futures = pool.invokeAll(tasks);
            elapsed = System.nanoTime() - wallStart;
            for (Future<long[]> future : futures) {
                long[] counts = future.get();
                succeeded += counts[0];
                soldOut += counts[1];
                unexpected += counts[2];
            }
            scriptStats = scriptDelta(statsBefore, commandStats());
        } finally {
            pool.shutdownNow();
        }

        long[] latencies = new long[total];
        int cursor = 0;
        for (long[] chunk : perThreadLatencies) {
            System.arraycopy(chunk, 0, latencies, cursor, chunk.length);
            cursor += chunk.length;
        }

        // 压测把键留在 Redis 里会让下一次跑到同一个 id 时拿到错误的基线
        redis.delete(List.of(RedisKeys.slotStock(scheduleId), RedisKeys.slotTotal(scheduleId)));

        return new Level(concurrency, stock, total, succeeded, soldOut, unexpected, elapsed, latencies,
                scriptStats[0], scriptStats[1], scriptStats[2]);
    }

    private static void warm(long scheduleId, int stock) {
        stockService.warmUp(scheduleId, stock, stock);
    }

    private static long unusedSchedule() {
        long id = SCHEDULE_SEQ.incrementAndGet();
        USED_SCHEDULES.add(id);
        return id;
    }

    // ------------------------------------------------------------------ 输出

    private void writeReport(Map<Integer, Level> levels) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("号源库存扣减（真 Redis + 真 Lua）容量测量\n");
        sb.append("每档总请求 ").append(REQUESTS_PER_LEVEL)
                .append("，库存 ").append(REQUESTS_PER_LEVEL / STOCK_DIVISOR)
                .append("（= 总请求 / ").append(STOCK_DIVISOR).append("）\n");
        sb.append("不含 HTTP/JWT/限流/MySQL/Kafka；也不含服务端之外的任何东西\n");
        sb.append("\n");
        sb.append("⚠ 下面这张表的「吞吐(req/s)」与延迟量的是 Docker Desktop 的端口转发\n");
        sb.append("  （开发机 Redis 在容器里，localhost:16379 是发布端口，一次裸往返 0.3–1 ms），\n");
        sb.append("  它既不是 Redis 的容量、也不是这段脚本的容量。可归因的只有后面那张服务端表。\n");
        sb.append("\n");
        sb.append(String.format("%-8s %-9s %-9s %-10s %-13s %-9s %-9s %-9s%n",
                "并发", "请求数", "成功", "售罄", "吞吐(req/s)", "P50(ms)", "P99(ms)", "P999(ms)"));
        for (Level level : levels.values()) {
            sb.append(String.format("%-8d %-9d %-9d %-10d %-13.0f %-9.3f %-9.3f %-9.3f%n",
                    level.concurrency(), level.requests(), level.succeeded(), level.soldOut(),
                    level.throughputPerSecond(), level.percentile(50), level.percentile(99),
                    level.percentile(99.9)));
        }
        sb.append("\n售罄占比（= 1 - 1/").append(STOCK_DIVISOR)
                .append("，是库存比例的结果，不是性能）：");
        for (Level level : levels.values()) {
            sb.append(String.format(" 并发%d=%.1f%%", level.concurrency(), level.interceptRate() * 100));
        }
        sb.append("\n");

        sb.append("\n服务端（Redis 进程内计时，不含主机↔容器传输）—— 只有这一列能归因到脚本本身\n");
        sb.append(String.format("%-8s %-13s %-19s %-14s %-12s%n",
                "并发", "脚本调用数", "Redis 内部总耗时", "服务端 µs/次", "script load"));
        for (Level level : levels.values()) {
            sb.append(String.format("%-8d %-13d %-19s %-14.1f %-12d%n",
                    level.concurrency(), level.scriptCalls(),
                    String.format("%.1f ms", level.scriptUsec() / 1000.0),
                    level.serverMicrosPerCall(), level.scriptLoads()));
        }

        String report = sb.toString();
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report, StandardCharsets.UTF_8);
        System.out.println(report);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}

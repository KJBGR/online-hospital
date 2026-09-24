package com.onlinehospital.integration;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.service.slot.ReservationService;
import com.onlinehospital.service.slot.SlotStockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 挂号全链的并发验证：**真 MySQL + 真 Redis**，40 个线程抢 20 个号。
 *
 * {@code SlotStockRedisTest} 证明的是那两段 Lua 本身不超卖；这里要证明的是
 * <b>服务层没有从旁边绕过去</b> —— 比如某条分支只扣了 DB 没扣 Redis、或者
 * 兜底路径把 Redis 的原子性丢了。两件事不同：脚本对，不代表调用它的顺序对。
 *
 * <b>它量的是「一次都不许多卖」，不是「大概率不多卖」。</b>
 * 库存 20 就只能是 20，多一张单、少一张单、或者有人拿到 {@code SLOT_SOLD_OUT}
 * 之外的失败，都算红 —— 尤其别把「并发下的其它异常」当成售罄放过：
 * 那正是超卖被掩盖时的样子（DB 的 {@code CHECK (remaining_slots >= 0)} 会把它
 * 变成一个 DataIntegrityViolation，而它不等于「卖完了」）。
 *
 * 表里没有外键（{@code appointment.patient_id} 只是个数），所以不用造患者账号；
 * 每次跑用自己那一行 schedule，收尾删掉。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class ReservationConcurrencyIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    /** 高位 id 圈出本测试的自留地：V3 的医生是 1..3，别撞上。 */
    private static final long DOCTOR_ID = 900_501L;
    private static final long DEPARTMENT_ID = 1L;
    private static final long PATIENT_BASE = 900_700L;

    /** 2099 年：离 V3 种子那七天足够远，也不会被任何按日期扫的任务捡走。 */
    private static final LocalDate WORK_DATE = LocalDate.of(2099, 1, 1);

    private static final int SLOTS = 20;
    private static final int THREADS = 40;

    /** 15 分钟：整个用例跑完都不会有单到期，回收任务不会中途来改库存。 */
    private static final Duration HOLD = Duration.ofMinutes(15);

    private static final String RUN = Long.toString(System.nanoTime(), 36);

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> env("MYSQL_USER", "root"));
        registry.add("spring.datasource.password", () -> env("MYSQL_PASSWORD", "root123"));
        registry.add("spring.data.redis.port", () -> env("REDIS_PORT", "16379"));
        registry.add("xxl.job.enabled", () -> "false");
        // 连接池要够所有线程同时握着事务里的那根连接。默认 20 而线程是 40，
        // 那样一半线程会卡在「等连接」上，而它们等的是**测试自己造出来的**排队，
        // 不是被测的并发语义 —— 掐在 3s 的 connection-timeout 上就变成随机红。
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> String.valueOf(THREADS));
    }

    @Autowired
    private ReservationService reservationService;
    @Autowired
    private SlotStockService slotStockService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private StringRedisTemplate redis;

    private Long scheduleId;

    /**
     * 删掉本次跑出来的所有痕迹。
     *
     * 幂等键带了 {@code RUN}，schedule 是每次新插的一行 —— 所以这里删的都是
     * **本次跑自己造出来的**那些 id，不会碰到种子数据或别的测试。
     * 不删的话第二次跑会撞 {@code uk_schedule_doctor_slot} 和幂等键唯一键。
     */
    @AfterEach
    void cleanUp() {
        if (scheduleId == null) {
            return;
        }
        List<Long> appointmentIds = jdbcTemplate.queryForList(
                "SELECT id FROM appointment WHERE schedule_id = ?", Long.class, scheduleId);
        if (!appointmentIds.isEmpty()) {
            // 延迟队列是按挂号单 id 排的，删了行就得把队里的条目一起摘掉，
            // 否则回收任务会捞到一个查不到的 id，日志里多出一条无意义的告警。
            redis.opsForZSet().remove(RedisKeys.appointmentDelayQueue(),
                    appointmentIds.stream().map(String::valueOf).toArray());
        }
        jdbcTemplate.update("DELETE FROM appointment WHERE schedule_id = ?", scheduleId);
        jdbcTemplate.update("DELETE FROM schedule WHERE id = ?", scheduleId);
        redis.delete(RedisKeys.slotSeq(scheduleId));
        slotStockService.evict(scheduleId);
    }

    @Test
    @DisplayName("已预热：40 个线程抢 20 个号，只卖出 20 张单")
    void warmRedisPathNeverOversells() throws Exception {
        scheduleId = insertSchedule();
        assertThat(slotStockService.warmUp(scheduleId, SLOTS, SLOTS)).isTrue();

        List<Attempt> attempts = raceBookings(true);

        assertNoUnexpectedFailure(attempts);
        assertThat(successes(attempts)).as("库存 %d 就只能卖出 %d 个：%s", SLOTS, SLOTS, snapshot(attempts))
                .isEqualTo(SLOTS);
        assertThat(failuresWith(attempts, ErrorCode.SLOT_SOLD_OUT))
                .as("其余 %d 个应当且只应当是「已约满」", THREADS - SLOTS).isEqualTo(THREADS - SLOTS);

        assertNothingLeftBehind();
    }

    @Test
    @DisplayName("未预热：同一场争抢全部走「转 DB 兜底再重试」那条路，结果一样")
    void coldRedisPathNeverOversells() throws Exception {
        // 键不存在时每个线程都会先拿到 NOT_WARMED、各自调一次 warmUp、再重试。
        // warmUp 是 setIfAbsent，所以那 40 次并发预热里只有一个真的写进去了 ——
        // 若哪次没做到，后来者会用一个旧的基线把库存覆盖回去，号源就凭空多出来。
        scheduleId = insertSchedule();

        List<Attempt> attempts = raceBookings(true);

        assertNoUnexpectedFailure(attempts);
        assertThat(successes(attempts)).as("库存 %d 就只能卖出 %d 个：%s", SLOTS, SLOTS, snapshot(attempts))
                .isEqualTo(SLOTS);
        assertThat(failuresWith(attempts, ErrorCode.SLOT_SOLD_OUT)).isEqualTo(THREADS - SLOTS);

        assertNothingLeftBehind();
        assertThat(slotStockService.currentStock(scheduleId)).as("兜底路径也把 Redis 预热成了 0").contains(0);
    }

    @Test
    @DisplayName("最后一个号卖出去之前，排班状态必须还是 OPEN")
    void theScheduleOnlyClosesWhenTheLastSlotIsGone() {
        // 这条是上面那个缺陷的**精确形状**，也是它的回归防线。
        // tryConsumeSlot 里那句 CASE 曾经在「还剩 1 个号」时就把状态标成 FULL，
        // 而 WHERE 里 status = 'OPEN' 是并列条件 —— 最后一个号于是永远扣不动。
        // 并发用例要凑 40 个线程才看得出（且表现为「少卖一个」），这条 20 次串行就直说了。
        scheduleId = insertSchedule();
        assertThat(slotStockService.warmUp(scheduleId, SLOTS, SLOTS)).isTrue();

        for (int i = 0; i < SLOTS - 1; i++) {
            reservationService.book(scheduleId, PATIENT_BASE + i, idempotencyKey(i), HOLD);
        }

        assertThat(remainingSlots()).as("差一个就卖完，余量应当是 1").isEqualTo(1);
        assertThat(scheduleStatus())
                .as("还剩 %d 个号时状态就被标成 FULL —— 那这最后一个号再也卖不出去了", 1)
                .isEqualTo("OPEN");

        reservationService.book(scheduleId, PATIENT_BASE + SLOTS - 1, idempotencyKey(SLOTS - 1), HOLD);

        assertThat(remainingSlots()).as("最后一个号卖掉了，余量应当是 0").isZero();
        assertThat(scheduleStatus()).as("余量归零之后才该关").isEqualTo("FULL");
    }

    @Test
    @DisplayName("同一个患者并发点 40 次：只落一张单，且那 39 次失败两边都不留痕迹")
    void samePatientCannotHoldMoreThanOneSlot() throws Exception {
        // 幂等键各不相同，所以挡它的只剩「同患者同排班只能有一张占号单」。
        // 这一层原先只是 book 里一次 existsBy...（先查后插），并发下 40 次全过 ——
        // 2026-09-24 实测：落了 20 张单，把整个排班的号源全给了同一个人。
        // 现在这条规则由数据库的 uk_appt_active_patient 兜底，应用层那句查询退化成「友好路径」。
        scheduleId = insertSchedule();
        assertThat(slotStockService.warmUp(scheduleId, SLOTS, SLOTS)).isTrue();

        List<Attempt> attempts = raceBookings(false);

        assertNoRawFailure(attempts);
        assertThat(successes(attempts)).as("40 次并发里只该有 1 次成功：%s", snapshot(attempts)).isEqualTo(1);
        assertThat(failuresWith(attempts, ErrorCode.DUPLICATE_APPOINTMENT))
                .as("其余的必须被答成「请勿重复预约」(409)，而不是 500 —— 撞唯一键是业务失败，不是服务器故障")
                .isEqualTo(THREADS - 1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM appointment WHERE schedule_id = ? AND patient_id = ?",
                Integer.class, scheduleId, PATIENT_BASE))
                .as("同一患者只能占一个号").isEqualTo(1);

        // 最后这条才是补偿链的考点：那 39 次失败都已经走过「Redis 扣了、DB 也扣了」，
        // 之后才撞唯一键回滚。两边都必须回到 19 —— 少一个就是号源永久泄漏，
        // 而泄漏出来的号不会再被任何人看到（它不在任何一张单里）。
        assertThat(remainingSlots()).as("失败方的 DB 扣减必须随事务一起回滚").isEqualTo(SLOTS - 1);
        assertThat(slotStockService.currentStock(scheduleId))
                .as("失败方的 Redis 扣减必须被补偿还回来，否则每失败一次就漏一个号").contains(SLOTS - 1);
    }

    // ---------------------------------------------------------------- 断言

    /**
     * 失败时把三处账一起打出来。
     *
     * 只看「19 != 20」判断不了是 Redis 少卖了一个、还是 DB 少扣了一个、
     * 还是有人走了兜底路径却不自知 —— 这三者的修法完全不同，而重跑一次
     * 拿不到更多信息（现场已经被收尾清掉了）。所以把它挂在断言消息里。
     */
    private String snapshot(List<Attempt> attempts) {
        Map<String, Long> byOutcome = attempts.stream().collect(Collectors.groupingBy(
                a -> a.booked() ? "BOOKED" : String.valueOf(a.code()),
                LinkedHashMap::new, Collectors.counting()));
        Integer appointments = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM appointment WHERE schedule_id = ?", Integer.class, scheduleId);

        return "DB剩=%s/状态=%s 单数=%s Redis剩=%s 结果分布=%s".formatted(
                remainingSlots(), scheduleStatus(), appointments,
                slotStockService.currentStock(scheduleId), byOutcome);
    }

    private Integer remainingSlots() {
        return jdbcTemplate.queryForObject(
                "SELECT remaining_slots FROM schedule WHERE id = ?", Integer.class, scheduleId);
    }

    private String scheduleStatus() {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM schedule WHERE id = ?", String.class, scheduleId);
    }

    /**
     * 不许出现 BizException 之外的失败。
     *
     * 这一条比「卖出几张」更要紧：并发下的意外异常（容器抛的、约束翻译不了的）
     * 会被「反正是并发出错」糊过去，而它恰恰是超卖或状态错乱的典型外观。
     */
    private void assertNoRawFailure(List<Attempt> attempts) {
        List<Attempt> unexpected = attempts.stream().filter(a -> !a.booked() && a.code() == null).toList();
        assertThat(unexpected)
                .as("出现了 BizException 之外的失败 —— 这通常意味着有东西在你没预期的地方炸了：%s",
                        unexpected.stream().map(Attempt::detail).toList())
                .isEmpty();
    }

    private void assertNoUnexpectedFailure(List<Attempt> attempts) {
        assertNoRawFailure(attempts);

        List<Attempt> wrongCode = attempts.stream()
                .filter(a -> !a.booked() && a.code() != ErrorCode.SLOT_SOLD_OUT).toList();
        assertThat(wrongCode).as("失败原因不是「已约满」，而是 %s",
                wrongCode.stream().map(a -> a.code().toString()).toList()).isEmpty();
    }


    /** 三处账必须一起对上：DB 的库存、挂号单条数、Redis 的库存。 */
    private void assertNothingLeftBehind() {
        assertThat(jdbcTemplate.queryForObject(
                "SELECT remaining_slots FROM schedule WHERE id = ?", Integer.class, scheduleId))
                .as("DB 库存应当刚好扣完").isZero();

        List<Integer> seqNos = jdbcTemplate.queryForList(
                "SELECT seq_no FROM appointment WHERE schedule_id = ?", Integer.class, scheduleId);
        assertThat(seqNos)
                .as("挂号单条数 = 卖出去的号，多一张就是超卖").hasSize(SLOTS);
        assertThat(seqNos).as("排班内序号是 Redis INCR 发的，不该有重号（DB 那条唯一索引会先炸）")
                .doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, SLOTS).boxed().toList());

        assertThat(slotStockService.currentStock(scheduleId)).as("Redis 库存应当同时到 0，两边不许有一个落后")
                .contains(0);
    }

    // ---------------------------------------------------------------- 辅助

    /** 一次挂号尝试的结果。{@code code} 为 null 表示不是 BizException —— 那属于意外。 */
    private record Attempt(boolean booked, ErrorCode code, String detail) {
    }

    private static long successes(List<Attempt> attempts) {
        return attempts.stream().filter(Attempt::booked).count();
    }

    private static long failuresWith(List<Attempt> attempts, ErrorCode code) {
        return attempts.stream().filter(a -> !a.booked() && a.code() == code).count();
    }

    /**
     * 所有线程在栅栏上对齐后同时下单。
     *
     * @param distinctPatients false 时全部用同一个患者 id —— 用来问「同一个人并发点 40 次会怎样」
     */
    private List<Attempt> raceBookings(boolean distinctPatients) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        try {
            List<Callable<Attempt>> tasks = IntStream.range(0, THREADS)
                    .<Callable<Attempt>>mapToObj(i -> () -> {
                        long patientId = distinctPatients ? PATIENT_BASE + i : PATIENT_BASE;
                        String key = idempotencyKey(i);
                        barrier.await(10, TimeUnit.SECONDS);
                        try {
                            reservationService.book(scheduleId, patientId, key, HOLD);
                            return new Attempt(true, null, null);
                        } catch (BizException ex) {
                            return new Attempt(false, ex.errorCode(), ex.getMessage());
                        } catch (Exception ex) {
                            return new Attempt(false, null, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                        }
                    })
                    .toList();

            List<Attempt> attempts = new ArrayList<>(THREADS);
            for (Future<Attempt> future : pool.invokeAll(tasks)) {
                attempts.add(unwrap(future));
            }
            return attempts;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Attempt unwrap(Future<Attempt> future) {
        try {
            return future.get();
        } catch (Exception ex) {
            throw new IllegalStateException("线程池本身出错了 —— 那不是被测行为", ex);
        }
    }

    /** 幂等键带上 RUN 与 scheduleId：跨次运行、跨用例都不会撞 {@code uk_appt_idempotency}。 */
    private String idempotencyKey(int index) {
        return "it-%s-%d-%d".formatted(RUN, scheduleId, index);
    }

    /** 插一行只有本测试会碰的排班，返回自增主键，并把这个 id 在 Redis 里的残留清干净。 */
    private long insertSchedule() {
        jdbcTemplate.update("""
                INSERT INTO schedule (doctor_id, department_id, work_date, period, total_slots, remaining_slots)
                VALUES (?, ?, ?, 'AM', ?, ?)
                """, DOCTOR_ID, DEPARTMENT_ID, WORK_DATE, SLOTS, SLOTS);
        Long id = jdbcTemplate.queryForObject("""
                SELECT id FROM schedule WHERE doctor_id = ? AND work_date = ? AND period = 'AM'
                """, Long.class, DOCTOR_ID, WORK_DATE);
        assertThat(id).as("刚插进去的排班读不回来").isNotNull();

        // schedule.id 是**这个库自己的自增**，而 Redis 是所有库共用的一个 —— 两个 id 空间
        // 各自独立地发出同一批小整数，于是会撞车。撞车的具体形状：
        //
        //   1. 某行排班被删掉，它的 oh:slot:stock:<id> 还在（STOCK_TTL = 2 天，比行长得多）；
        //   2. 这个库的自增把同一个 id 发给一行**新的**排班；
        //   3. warmUp 用的是 setIfAbsent，撞上那条残留键直接返回 false。
        //
        // 实测：dev 库活着的 schedule 是 2..129 共 84 行，而 Redis 里正好躺着
        // 43, 68-70, 79-80, 85-89, 94-107, 112-118, 123-129 —— 就是 2..129 里缺掉的那 45 个 id。
        // 2026-09-24 本机 4/4 红就是这么来的：一个纯按迁移建出来的库 schedule id 只到 42，
        // 下一个正好是 43，而 43 的键还活着。CI 的 Redis 是全新的，所以那边一直绿。
        //
        // 收尾的 cleanUp 救不了这个 —— 它删的是**本测试自己**造的那几个 id，而残留键是别人的。
        // 比红更坏的是 coldRedisPathNeverOversells：有残留时它会**静默地**跑成热路径，
        // 用例照过，测的却不是它写的那件事（对照跑实测：埋键后它跟着红，而它是那批里唯一「通过」的）。
        //
        // 删的是这一行**刚拿到**的 id：它不可能属于任何活着的排班（自增不会发已存在的 id），
        // 所以只可能命中上面那种跨库残留。
        redis.delete(List.of(RedisKeys.slotStock(id), RedisKeys.slotTotal(id), RedisKeys.slotSeq(id)));
        return id;
    }

    @SuppressWarnings("unused")
    static boolean mysqlReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(MYSQL_HOST, Integer.parseInt(MYSQL_PORT)), 500);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}

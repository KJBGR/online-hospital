package com.onlinehospital.integration;

import com.onlinehospital.security.PasswordHasher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V3 种子账号与号源在**真 MySQL** 上的验证。
 *
 * 这一层必须跑真库，因为 V3 里三类错误单测都看不见：
 *   1. 口令哈希是**逐字转写**进迁移文件的长 base64 串。少一个字符、多一个 padding，
 *      SQL 照样执行成功、Flyway 照样报绿，直到有人真的去登录才发现。
 *      所以这里不比对字符串，而是把库里的值喂回 {@code PasswordHasher.matches()} ——
 *      参数（轮数/盐长/摘要长度）只要与 PasswordHasher 不一致，这条就红。
 *   2. 档案与号源都是 {@code INSERT ... SELECT}，**匹配不到行时静默插 0 行**。
 *   3. doctor_id 的语义（sys_user.id 而非 doctor_profile.id）没有外键约束兜着。
 *      下面那条 JOIN 本身就是断言：id 空间若错位，join 出来的行数是 0。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class V3SeedIntegrationTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    /**
     * 种子那 3 位医生的执业证号 —— 它们是「这批号源是 V3 灌的」唯一可靠的抓手。
     * <p>
     * 不用 {@code doctor_id IN (9,10,11)}：那串数字是 sys_user.id，正是本类要验的那条语义本身
     * （见 {@link #schedulesHangOffTheUserSpaceNotTheProfileSpace}）。用它当抓手，
     * id 空间一旦错位，断言会因为「查不到」而变红 —— 红的原因看着像「种子没跑」，
     * 而真正的原因在 SQL 的 JOIN 里。走 license_no 则与那条 JOIN 无关，两个断言各管一件事。
     */
    private static final String SEED_DOCTOR_LICENSES = "('1100000001','1100000002','1100000003')";

    /** 演示口令。与 V3 文件头写明的完全一致 —— 这里硬编码是刻意的，它就该是公开的。 */
    private static final Map<String, String> EXPECTED_PASSWORDS = Map.of(
            "admin", "Admin@123",
            "doctor1", "Doctor@123",
            "doctor2", "Doctor@123",
            "doctor3", "Doctor@123",
            "pharmacist", "Pharma@123",
            "patient1", "Patient@123",
            "patient2", "Patient@123");

    @DynamicPropertySource
    static void pointAtTheDevInfra(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%s/%s".formatted(MYSQL_HOST, MYSQL_PORT, MYSQL_DB)
                + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false");
        registry.add("spring.datasource.username", () -> env("MYSQL_USER", "root"));
        registry.add("spring.datasource.password", () -> env("MYSQL_PASSWORD", "root123"));
        registry.add("spring.data.redis.port", () -> env("REDIS_PORT", "16379"));
        registry.add("xxl.job.enabled", () -> "false");
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PasswordHasher passwordHasher;

    @Test
    @DisplayName("每个种子账号的口令都能被 PasswordHasher 验过 —— 转写错一个字符这里就红")
    void everySeededPasswordActuallyVerifies() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT username, password_hash FROM sys_user WHERE username IN "
                        + "('admin','doctor1','doctor2','doctor3','pharmacist','patient1','patient2')");

        assertThat(rows).as("V3 没跑，或账号名写错了").hasSize(EXPECTED_PASSWORDS.size());

        for (Map<String, Object> row : rows) {
            String username = String.valueOf(row.get("username"));
            String hash = String.valueOf(row.get("password_hash"));
            String raw = EXPECTED_PASSWORDS.get(username);

            assertThat(passwordHasher.matches(raw, hash))
                    .as("账号 %s 的种子哈希与 PasswordHasher 不一致（轮数/盐长/摘要长度或转写有误）", username)
                    .isTrue();
            // 反向也验一次：错的密码必须不通过，否则说明 matches 恒真
            assertThat(passwordHasher.matches(raw + "x", hash))
                    .as("账号 %s 用错误口令也能通过，说明哈希根本没被校验", username)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("角色与科室档案齐备，且档案挂在正确的科室上")
    void accountsAndProfilesAreWiredToTheRightDepartments() {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM department", Long.class)).isEqualTo(4L);

        Map<String, String> doctorDepartments = Map.of(
                "doctor1", "CARDIO",
                "doctor2", "RESP",
                "doctor3", "GASTRO");
        doctorDepartments.forEach((username, deptCode) -> {
            String actual = jdbcTemplate.queryForObject("""
                    SELECT d.code FROM doctor_profile p
                      JOIN sys_user u ON u.id = p.user_id
                      JOIN department d ON d.id = p.department_id
                     WHERE u.username = ?
                    """, String.class, username);
            assertThat(actual).as("医生 %s 的科室档案", username).isEqualTo(deptCode);
        });

        // 每个医生一行档案，且 user_id 真的指向一个 DOCTOR 角色 —— 不是随便一个用户
        Long mismatched = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM doctor_profile p
                  JOIN sys_user u ON u.id = p.user_id
                 WHERE u.role <> 'DOCTOR'
                """, Long.class);
        assertThat(mismatched).as("档案挂到了非医生账号上").isZero();
    }

    @Test
    @DisplayName("号源按 doctor_id = sys_user.id 关联 —— JOIN 出来的行数就是这条语义的断言")
    void schedulesHangOffTheUserSpaceNotTheProfileSpace() {
        // doctor_profile.id 与 sys_user.id 都从 1 起自增，混用在小数据集里会静默「看起来正常」。
        // 这条 SQL 只在 doctor_id 真的是 sys_user.id 时才能 join 出行。
        // 必须限定在 V3 自己那个放号窗口里。不限定的话，这条数的是**整张 schedule 表**，
        // 于是任何「发布排班」的测试（以及手工 smoke 留下的号池）都会把它顶红 ——
        // 2026-09-24 加 HTTP 链路测试时就是这么红的。它要断言的是种子那 42 行，
        // 不是「这个库里一共有多少号源」。
        LocalDate seededOn = seededOn();
        Long slots = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN """ + SEED_DOCTOR_LICENSES + """
                   AND s.work_date BETWEEN ? AND ?
                """, Long.class, seededOn.plusDays(1), seededOn.plusDays(7));
        // 3 位医生 × 7 天 × 上下午 = 42
        assertThat(slots).as("V3 的号源 INSERT ... SELECT 插了 0 行，或 doctor_id 用错了 id 空间").isEqualTo(42L);
    }

    @Test
    @DisplayName("号源从种子灌下的次日起算，容量与余量都在种子写下的那个范围内")
    void everySeededSlotStartsTomorrowAndHoldsAValidStock() {
        // 基准必须是「V3 是哪天跑的」，不能是 CURDATE()。
        //
        // 种子里是 DATE_ADD(CURDATE(), INTERVAL n.i DAY)（V3 文件头自己写着它「不是日期确定的」），
        // 所以这批号源的起点是**迁移执行那天**的次日，不是「今天」的次日。拿 CURDATE() 当基准，
        // 这份库第二天就会自己变红：2026-09-23 灌进去的种子，到 09-24 就从「明天起放号」
        // 变成了「今天也有 6 个池」—— 代码一个字没改，只是库里那份数据老了一天。
        // CI 每次都是空库所以看不见这条，长期存在的开发库必然会撞上（本仓库 2026-09-24 撞了）。
        LocalDate seededOn = seededOn();
        LocalDate windowFrom = seededOn.plusDays(1);
        LocalDate windowTo = seededOn.plusDays(7);

        // 下面三条都只数**种子那批**：3 位种子医生 ∩ 种子那 7 天。
        // 不这么框的话，数的是整张 schedule 表 —— 任何发布排班的测试（本仓库的 HTTP 链路测试
        // 会发 2030+ 的号池，手工 smoke 也留过）都会把它顶红，而它想说的其实只是「V3 灌下的那批」。
        // 2026-09-24 加 HTTP 契约测试时，这两条全局断言就是这么红的。
        LocalDate earliest = jdbcTemplate.queryForObject("""
                SELECT MIN(s.work_date) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN """ + SEED_DOCTOR_LICENSES, LocalDate.class);
        assertThat(earliest).as("种子应当从 %s 的次日开始放号", seededOn).isEqualTo(windowFrom);

        // 一条断言盖住原来两条：灌种子那天和更早都不许有号。
        // 「种子不放今天的号」原本是这个意思，只是「今天」得由种子的执行日期算，
        // 而不是由读这行字的人当时所在的今天算。
        Long tooEarly = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN """ + SEED_DOCTOR_LICENSES + " AND s.work_date <= ?",
                Long.class, seededOn);
        assertThat(tooEarly).as("种子放出了 %s 当天或更早的号源", seededOn).isZero();

        // 这条原来写的是「种子的每个池都是满的」（remaining_slots = total_slots）。
        // 那个说法只有「V3 刚跑完、且这个库从没被用过」才成立 —— 它不是种子的性质，
        // 而是「这份数据还没被用过」的证据。本仓库的 dev 库里就有 1 个种子号被真实付过款
        // （appointment 540 占着 schedule 43），于是这条断言在这台机器上恒红，
        // 而代码一个字都没错。要盯的是种子**写进去的那份库存本身对不对**：
        //   1. 容量就是种子里那个 20（V3 的 ON DUPLICATE KEY UPDATE total_slots = VALUES(...)
        //      会在重放时把 total 拉回 20 —— 若有人把池开大到 50 再重放，立刻是 50 > 20）；
        //   2. 余量落在 [0, total] 里，即没有超卖、也没有被写成负数。
        Long wrongCapacity = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN """ + SEED_DOCTOR_LICENSES + """
                   AND s.work_date BETWEEN ? AND ? AND s.total_slots <> 20
                """, Long.class, windowFrom, windowTo);
        assertThat(wrongCapacity).as("种子灌下的号源容量不是 20 —— 迁移被改过，或重放把 total 写歪了").isZero();

        Long outOfRange = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN """ + SEED_DOCTOR_LICENSES + """
                   AND s.work_date BETWEEN ? AND ?
                   AND (s.remaining_slots > s.total_slots OR s.remaining_slots < 0)
                """, Long.class, windowFrom, windowTo);
        assertThat(outOfRange).as("种子号源超卖或余量为负 —— 扣减/归还把库存写坏了").isZero();
    }

    /**
     * V3 是哪天跑的。种子的号源日期全部相对这个值算 —— 用它当基准，
     * 这份库放多久都不会自己变红（理由见 {@link #everySeededSlotStartsTomorrowAndHoldsAValidStock}）。
     */
    private LocalDate seededOn() {
        LocalDate seededOn = jdbcTemplate.queryForObject(
                "SELECT DATE(installed_on) FROM flyway_schema_history WHERE version = '3'", LocalDate.class);
        assertThat(seededOn).as("V3 没跑过，下面几条就无从谈起").isNotNull();
        return seededOn;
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

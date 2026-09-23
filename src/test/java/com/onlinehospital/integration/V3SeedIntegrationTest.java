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
        Long slots = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM schedule s
                  JOIN doctor_profile p ON p.user_id = s.doctor_id
                 WHERE p.license_no IN ('1100000001','1100000002','1100000003')
                """, Long.class);
        // 3 位医生 × 7 天 × 上下午 = 42
        assertThat(slots).as("V3 的号源 INSERT ... SELECT 插了 0 行，或 doctor_id 用错了 id 空间").isEqualTo(42L);
    }

    @Test
    @DisplayName("号源都在未来，且每个池都是满的")
    void everySeededSlotIsInTheFutureAndFull() {
        Long inThePast = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM schedule WHERE work_date < CURDATE()", Long.class);
        assertThat(inThePast).as("种子里出现了过去的号源").isZero();

        // 放号从明天起算，不含今天
        Long today = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM schedule WHERE work_date = CURDATE()", Long.class);
        assertThat(today).as("今天的号不该由种子放出来").isZero();

        Long partiallyConsumed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM schedule WHERE remaining_slots <> total_slots", Long.class);
        assertThat(partiallyConsumed).as("V3 刚跑完就有人动过号源，或种子重放把库存写歪了").isZero();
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

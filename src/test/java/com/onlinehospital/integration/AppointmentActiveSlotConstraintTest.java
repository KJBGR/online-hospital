package com.onlinehospital.integration;

import com.onlinehospital.domain.enums.AppointmentStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 「哪些状态算占着号源」这条规则被写在了两处，这个类逐状态地把它们对齐：
 *
 *   1. Java：{@code AppointmentStatus.holdsSlot()} —— 应用层判断与统计口径用
 *   2. SQL ：{@code V5__appointment_active_patient_uniqueness.sql} 里生成列
 *      {@code active_patient_id} 的 CASE —— 数据库层唯一键用
 *
 * 为什么必须有一条测试专门盯这件事：SQL 那侧引用不到 Java 枚举，只能硬编码状态名；
 * 而两处不一致的后果是**不报错**的 —— 新加一个中间状态却忘了改 CASE，那个状态的单子
 * {@code active_patient_id} 为 NULL，唯一键对它形同不存在，同一个患者就能拿同一个排班
 * 无限多张单（这正是 V5 要修的那个缺陷，只是换了个入口）。没有任何编译期或运行期信号。
 *
 * 断言的是**行为**而不是字符串：能占号的状态插第二条必须撞 {@code uk_appt_active_patient}，
 * 终态插第二条必须放行（取消过的人当然可以再约）。
 *
 * appointment 上没有外键，所以这里的 schedule_id 是一批高位假 id，用完删干净。
 */
@SpringBootTest
@EnabledIf("mysqlReachable")
class AppointmentActiveSlotConstraintTest {

    private static final String MYSQL_HOST = env("MYSQL_HOST", "localhost");
    private static final String MYSQL_PORT = env("MYSQL_PORT", "13306");
    private static final String MYSQL_DB = env("MYSQL_DATABASE", "online_hospital");

    /** 每个状态各占一个排班 id：互不干扰，且一眼能从库里看出是哪个状态留下的。 */
    private static final long SCHEDULE_BASE = 900_810L;
    private static final long PATIENT_ID = 900_811L;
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
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanUp() {
        for (long scheduleId : touchedSchedules()) {
            jdbcTemplate.update("DELETE FROM appointment WHERE schedule_id = ?", scheduleId);
        }
    }

    @Test
    @DisplayName("逐个状态对照：生成列认为能占号的状态，必须恰好是 holdsSlot() 的那些")
    void theGeneratedColumnAgreesWithTheEnum() {
        for (AppointmentStatus status : AppointmentStatus.values()) {
            long scheduleId = scheduleIdFor(status);

            long firstId = insert(scheduleId, status, 1);
            Object activePatientId = jdbcTemplate.queryForObject(
                    "SELECT active_patient_id FROM appointment WHERE id = ?", Object.class, firstId);

            if (status.holdsSlot()) {
                assertThat(activePatientId)
                        .as("状态 %s 在 Java 里 holdsSlot()=true，生成列却算出了 NULL —— "
                                + "唯一键对它不生效，同一个患者能拿无限多张这种单", status)
                        .isEqualTo(PATIENT_ID);
                assertThatThrownBy(() -> insert(scheduleId, status, 2))
                        .as("状态 %s 占着号源，同一个患者插第二条必须撞 uk_appt_active_patient", status)
                        .isInstanceOf(DataIntegrityViolationException.class);
            } else {
                assertThat(activePatientId)
                        .as("状态 %s 在 Java 里 holdsSlot()=false，生成列却让它占号了 —— "
                                + "取消/完成过的人再约会被唯一键挡住，而且这个错误永远解不开", status)
                        .isNull();
                insert(scheduleId, status, 2);
                assertThat(appointmentCount(scheduleId))
                        .as("状态 %s 是终态，同一个患者应当能再约（拿两张单）", status)
                        .isEqualTo(2);
            }
        }
    }

    /** 生效的唯一键必须真的挂在 (schedule_id, active_patient_id) 上，而不是别的列组合。 */
    @Test
    @DisplayName("唯一键的列顺序是 (schedule_id, active_patient_id)")
    void theUniqueKeyIsOnTheScheduleAndTheActivePatient() {
        List<String> columns = jdbcTemplate.queryForList("""
                SELECT COLUMN_NAME
                  FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA = DATABASE()
                   AND TABLE_NAME = 'appointment'
                   AND INDEX_NAME = 'uk_appt_active_patient'
                 ORDER BY SEQ_IN_INDEX
                """, String.class);

        assertThat(columns).containsExactly("schedule_id", "active_patient_id");
    }

    // ---------------------------------------------------------------- 辅助

    private static List<Long> touchedSchedules() {
        List<Long> ids = new ArrayList<>();
        for (AppointmentStatus status : AppointmentStatus.values()) {
            ids.add(scheduleIdFor(status));
        }
        return ids;
    }

    private static long scheduleIdFor(AppointmentStatus status) {
        return SCHEDULE_BASE + status.ordinal();
    }

    /**
     * 插一张单，返回自增主键。
     *
     * 全部走裸 JDBC：这里要的是数据库自己的判断，经过 JPA 只会多一层
     * 「第一次撞键就把 Session 弄坏」的干扰（见 AppointmentConflictProbe）。
     */
    private long insert(long scheduleId, AppointmentStatus status, int seqNo) {
        String key = "slot-%s-%d-%d".formatted(RUN, scheduleId, seqNo);
        jdbcTemplate.update("""
                INSERT INTO appointment
                    (schedule_id, patient_id, doctor_id, seq_no, status, idempotency_key, expires_at)
                VALUES (?, ?, 900812, ?, ?, ?, NOW(3))
                """, scheduleId, PATIENT_ID, seqNo, status.name(), key);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM appointment WHERE idempotency_key = ?", Long.class, key);
    }

    private int appointmentCount(long scheduleId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM appointment WHERE schedule_id = ?", Integer.class, scheduleId);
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

-- 「一个患者对同一个排班只能占一个号」这条规则，从应用层的一句话变成数据库的一条约束。
--
-- 起因是一处量出来的缺陷（2026-09-24，ReservationConcurrencyIntegrationTest）：
-- 40 个线程用同一个患者、**不同的幂等键**同时挂号，落了 20 张单 —— 排班总共只有 20 个号，
-- 全被一个人占了。ReservationService.book 里那句 existsByScheduleIdAndPatientIdAndStatusIn
-- 是先查后插，串行下成立，并发下两个请求会同时查到「没有」。
-- 这与 tryConsumeSlot 那句 `WHERE remaining_slots > 0` 是同一个教训：
-- **判断和写入必须落在同一条原子语句里**，否则并发下必然有一瞬间两边都以为自己是第一个。
--
-- 为什么不是 UNIQUE (schedule_id, patient_id)：
-- 挂号单会结束（CANCELLED / EXPIRED / COMPLETED），结束之后这个人当然可以再约 ——
-- 那样一条唯一键会把「取消过就不能再约」永久钉死。MySQL 没有条件唯一索引，
-- 标准做法是拿一个「只在该生效时才有值」的列去做唯一键：NULL 之间不算重复。
--
-- 为什么用生成列而不是普通列 + 代码维护：
-- 普通列要在每个状态迁移点更新（取消、超时回收、完成各一处），漏一处就是一条永远解不开的锁，
-- 而且**不报错**。生成列由 MySQL 自己按 status 求值，没有第二个写入方，也就没有漏写的可能。
--
-- ⚠️ 这个 CASE 里那三个状态必须与 AppointmentStatus.holdsSlot() 一致。
--    它们是一份规则的两处表述，而 SQL 这边没法引用 Java 枚举 ——
--    所以有一条测试（AppointmentActiveSlotConstraintTest）逐个状态地验它：
--    能占住号源的状态插第二条会撞唯一键，终态不会。改了枚举忘了改这里，那条测试会红。
ALTER TABLE appointment
    ADD COLUMN active_patient_id BIGINT
        GENERATED ALWAYS AS (
            CASE WHEN status IN ('PENDING_PAYMENT', 'BOOKED', 'CONSULTING')
                 THEN patient_id ELSE NULL END
        ) VIRTUAL,
    ADD UNIQUE KEY uk_appt_active_patient (schedule_id, active_patient_id);

-- 顺带补一个索引：existsBy... 那句查询此前是全表扫（appointment 上只有幂等键与
-- (schedule_id, seq_no) 两个唯一键，谓词里的 patient_id 没进索引）。
-- 并发挂号时它在每个请求的第一跳上执行，扫全表是把行锁的持有时间白白拉长。
CREATE INDEX idx_appt_schedule_patient ON appointment (schedule_id, patient_id);

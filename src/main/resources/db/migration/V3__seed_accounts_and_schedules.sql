-- 账号、科室、医生档案、号源。
--
-- 与 V2 的区别：V2 是**功能前置的参考数据**（图空了审方就永远查不出东西），
-- V3 是**能让人登进来把链路跑通的最小账号集**。没有它，/api/auth/login 没有可校验的对象，
-- 整套接口从外部一个都调不到。
--
-- ⚠️ 口令是**公开的演示口令**，哈希就写在这个文件里。这是刻意的：
-- 演示库必须能从零重建，且不能把口令藏在应用启动逻辑里（那样「种子到底跑了没」就说不清）。
-- 生产环境这套账号一条都不能要。
--
-- 哈希算法与 PasswordHasher 严格一致：PBKDF2WithHmacSHA256 / 120000 轮 / 16 字节盐 / 256 位。
-- 盐取 SHA-256(username) 的前 16 字节 —— 是**确定性**的，所以这个文件可重新生成、可复核。
-- 代价是同一用户名永远同一盐，生产必须换成每用户随机盐。
-- 正确性不靠肉眼比对：V3SeedIntegrationTest 会拿 PasswordHasher.matches() 逐个账号验一遍。
--
-- ⚠️ doctor_id 的语义在这里被**定死**：schedule.doctor_id / appointment.doctor_id /
-- consultation.doctor_id 全部是 **sys_user.id，不是 doctor_profile.id**。
-- V1 里这几列都没有外键，代码也没有任何一处把 doctor_profile.id 写进它们，
-- 于是「哪个 id」在此之前是未定义的。选 sys_user.id 的理由：
-- CurrentUser.userId() 就是 sys_user.id，「这张单是不是我的」必须同空间比较。
-- 这个坑值得单列：doctor_profile.id 与 sys_user.id 都从 1 开始自增，
-- 在小数据集里混用会**静默看起来正常**，等两边错位了才炸，且炸在权限判断上。
--
-- ⚠️ 下面所有引用前序行的语句都是 INSERT ... SELECT，
-- **匹配不到行时会静默插 0 行而 Flyway 报成功**。语句顺序（用户 → 档案 → 号源）不能动。
-- 行数断言在 V3SeedIntegrationTest 里。

-- ---------- 科室 ----------

INSERT INTO department (code, name, enabled)
VALUES ('CARDIO', '心血管内科', 1),
       ('RESP', '呼吸内科', 1),
       ('GASTRO', '消化内科', 1),
       ('ENDO', '内分泌科', 1)
ON DUPLICATE KEY UPDATE name = VALUES(name), enabled = VALUES(enabled);

-- ---------- 账号 ----------
-- 演示口令：admin=Admin@123 / doctor*=Doctor@123 / pharmacist=Pharma@123 / patient*=Patient@123

INSERT INTO sys_user (username, password_hash, real_name, phone, role, status)
VALUES ('admin', 'pbkdf2$120000$jGl25bVBBBW96Qi9Te4V3w==$6Jx+A8bry9PKnYQpLHp1QvZdzXDUAPaR4VdwZxr29Mo=',
        '系统管理员', '13800000001', 'ADMIN', 'ACTIVE'),
       ('doctor1', 'pbkdf2$120000$Xwqcf2JK/Hl5jmbX/oDC8A==$ZKKZ7vFst6+eDA8NS7JGrV2++72PFmgP1OidukVjLPo=',
        '张明', '13800000011', 'DOCTOR', 'ACTIVE'),
       ('doctor2', 'pbkdf2$120000$qLRmpd3us3lVbzAkPTvLcw==$kKU50xD/dollqh3GA0icdRLvl1wObTfJa3ZREceaxxM=',
        '李静', '13800000012', 'DOCTOR', 'ACTIVE'),
       ('doctor3', 'pbkdf2$120000$bZWJJeRFVG0b8/dYDU1hAg==$s1ytkoW//+xpJAZmA1JnZ8nAYuGN5QGV8Ra5G3GM08M=',
        '王强', '13800000013', 'DOCTOR', 'ACTIVE'),
       ('pharmacist', 'pbkdf2$120000$LpkmyvWjSzYl+fc1Z2gKRw==$QMA4dCmDGlEZWQQPSosMoNAffCXAwHxeDqqAXmNGUKY=',
        '陈静', '13800000021', 'PHARMACIST', 'ACTIVE'),
       ('patient1', 'pbkdf2$120000$09eyMvAw9cHDy9vNr4dmMA==$ATyi9q78MkjZ93WW2tDuHdzNMNAezLa3obzcRf4kt5g=',
        '刘伟', '13800000031', 'PATIENT', 'ACTIVE'),
       ('patient2', 'pbkdf2$120000$Nd0W1Yi9SOLUQQGZ/a47XQ==$hSaG5zg/1WmAywJohSSTsFS7vZFPej4Q5/NnrT5cku0=',
        '赵敏', '13800000032', 'PATIENT', 'ACTIVE')
ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash),
                        real_name = VALUES(real_name),
                        role = VALUES(role),
                        status = VALUES(status);

-- ---------- 医生档案 ----------
-- 一个 sys_user(role=DOCTOR) 对应一行。department_id 取上面刚插的科室。

INSERT INTO doctor_profile (user_id, department_id, title, specialty, license_no, prescription_quota)
SELECT u.id, d.id, 'CHIEF', '冠心病、高血压、心律失常', '1100000001', 5
FROM sys_user u, department d WHERE u.username = 'doctor1' AND d.code = 'CARDIO'
ON DUPLICATE KEY UPDATE department_id = VALUES(department_id), title = VALUES(title),
                        specialty = VALUES(specialty), prescription_quota = VALUES(prescription_quota);

INSERT INTO doctor_profile (user_id, department_id, title, specialty, license_no, prescription_quota)
SELECT u.id, d.id, 'ATTENDING', '慢阻肺、支气管哮喘、肺部感染', '1100000002', 5
FROM sys_user u, department d WHERE u.username = 'doctor2' AND d.code = 'RESP'
ON DUPLICATE KEY UPDATE department_id = VALUES(department_id), title = VALUES(title),
                        specialty = VALUES(specialty), prescription_quota = VALUES(prescription_quota);

INSERT INTO doctor_profile (user_id, department_id, title, specialty, license_no, prescription_quota)
SELECT u.id, d.id, 'ASSOCIATE_CHIEF', '消化性溃疡、幽门螺杆菌根除', '1100000003', 5
FROM sys_user u, department d WHERE u.username = 'doctor3' AND d.code = 'GASTRO'
ON DUPLICATE KEY UPDATE department_id = VALUES(department_id), title = VALUES(title),
                        specialty = VALUES(specialty), prescription_quota = VALUES(prescription_quota);

-- ---------- 号源 ----------
-- 从**明天**起 7 天 × 上下午，每位医生一个池，每池 20 个号。
--
-- ⚠️ 这里用 CURDATE() 相对生成，所以这个文件不是日期确定的：
-- 迁移跑完 7 天之后，这批号源全部变成过去时间，演示时「查不到可约号」。
-- 这是刻意的取舍 —— 排班是**有时效的运营数据**，不是参考数据：
-- 写死绝对日期只会让它凝固在迁移那一天，而相对生成至少让「刚建好的库」立刻可演示。
-- 补号走排班发布接口（POST /api/schedules，ADMIN），不靠再加一个迁移。
--
-- work_date 从明天起算，不含今天：今天的号在今天上午就已经不该放了。

-- ⚠️ 这里刻意多包了一层派生表，看着冗余，但它是**语法所必需**，别「简化」回去：
-- INSERT ... SELECT 的 SELECT 部分若以 JOIN 结尾，`ON DUPLICATE` 里的 ON 会被解析成
-- JOIN 的 ON <条件>，于是报 `syntax error ... near 'KEY UPDATE ...'`，报错点还落在 KEY 上，
-- 很容易被误读成「VALUES() 写法过时了」。
-- 2026-09-23 在 MySQL 8.0 上用探针复现并对比过三条写法：
--   裸写（JOIN 结尾）→ 1064 报错；给 SELECT 补一个 WHERE 收尾 → 能过；
--   包一层派生表 → 能过。选派生表，因为另一条路要写一个不起作用的 WHERE 来"收尾"，
--   那是个假动作，正是这个仓库一贯拒绝写的东西。
INSERT INTO schedule (doctor_id, department_id, work_date, period, total_slots, remaining_slots, status)
SELECT src.doctor_id, src.department_id, src.work_date, src.period,
       src.total_slots, src.remaining_slots, src.status
FROM (
    SELECT p.user_id                             AS doctor_id,
           p.department_id                       AS department_id,
           DATE_ADD(CURDATE(), INTERVAL n.i DAY) AS work_date,
           s.period                              AS period,
           20                                    AS total_slots,
           20                                    AS remaining_slots,
           'OPEN'                                AS status
    FROM doctor_profile p
    CROSS JOIN (SELECT 1 AS i UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
                UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7) n
    CROSS JOIN (SELECT 'AM' AS period UNION ALL SELECT 'PM') s
) AS src
-- 重复命中时**刻意不动 remaining_slots**：
-- 这一条是「被重复应用」的兜底，不是「重新播种」的开关。
-- 写成 remaining_slots = VALUES(remaining_slots) 就等于把已经卖出去的号悄悄还回库存，
-- 而且版本号不同步 —— 宁可什么都不做，也不要在库存上做「看起来更整洁」的举动。
ON DUPLICATE KEY UPDATE total_slots = VALUES(total_slots);

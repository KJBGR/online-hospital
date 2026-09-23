-- 互联网医院 AI 智能诊疗平台 —— 初始库表
--
-- 约定：
--   * 所有时间列 DATETIME(3)，统一东八区（容器与 JVM 都固定时区，见 docker-compose / application.yml）
--   * 状态类字段一律 VARCHAR + 应用侧枚举，不用 MySQL ENUM（加值要 DDL，改不动）
--   * 金额、剂量用 DECIMAL，不用 FLOAT
--   * 事件表 append-only：只 INSERT，不给 UPDATE/DELETE 留路径

-- ---------------------------------------------------------------- 用户与角色

CREATE TABLE sys_user (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    username      VARCHAR(64)  NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    real_name     VARCHAR(64)  NOT NULL,
    phone         VARCHAR(20)  NOT NULL,
    -- PATIENT / DOCTOR / PHARMACIST / ADMIN
    role          VARCHAR(20)  NOT NULL,
    status        VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_username (username),
    -- 身份证/手机号唯一由应用侧脱敏后走这里；手机号直接唯一
    UNIQUE KEY uk_user_phone (phone),
    KEY idx_user_role_status (role, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

CREATE TABLE department (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    code       VARCHAR(32) NOT NULL,
    name       VARCHAR(64) NOT NULL,
    -- 是否开通在线问诊
    enabled    TINYINT(1)  NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_dept_code (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- 医生档案：一个 sys_user(role=DOCTOR) 对应一行
CREATE TABLE doctor_profile (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    user_id       BIGINT       NOT NULL,
    department_id BIGINT       NOT NULL,
    -- 医师职称：RESIDENT / ATTENDING / ASSOCIATE_CHIEF / CHIEF
    title         VARCHAR(32)  NOT NULL,
    specialty     VARCHAR(255)          DEFAULT NULL,
    license_no    VARCHAR(64)  NOT NULL,
    -- 单次问诊可开具的处方上限，审方时的准入条件之一
    prescription_quota INT      NOT NULL DEFAULT 5,
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_doctor_user (user_id),
    UNIQUE KEY uk_doctor_license (license_no),
    KEY idx_doctor_dept (department_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 号源

-- 一个医生 × 一天 × 半天 = 一个排班（号源池）
CREATE TABLE schedule (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    doctor_id      BIGINT      NOT NULL,
    department_id  BIGINT      NOT NULL,
    work_date      DATE        NOT NULL,
    -- AM / PM
    period         VARCHAR(8)  NOT NULL,
    total_slots    INT         NOT NULL,
    -- 剩余号源。Redis 是主扣减路径，这里是权威值，靠 CAS 回写
    remaining_slots INT        NOT NULL,
    -- 乐观锁版本号，DB CAS 兜底用
    version        BIGINT      NOT NULL DEFAULT 0,
    -- OPEN / CLOSED / FULL
    status         VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_schedule_doctor_slot (doctor_id, work_date, period),
    KEY idx_schedule_dept_date (department_id, work_date, status),
    CONSTRAINT ck_schedule_remaining CHECK (remaining_slots >= 0 AND remaining_slots <= total_slots)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

CREATE TABLE appointment (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    schedule_id     BIGINT      NOT NULL,
    patient_id      BIGINT      NOT NULL,
    doctor_id       BIGINT      NOT NULL,
    -- 序号，同一排班内递增，由 Redis INCR 分配
    seq_no          INT         NOT NULL,
    -- PENDING_PAYMENT / BOOKED / CONSULTING / COMPLETED / CANCELLED / EXPIRED
    status          VARCHAR(24) NOT NULL,
    -- 幂等键：客户端重试时同一 key 只落一行。唯一索引是最后一道闸
    idempotency_key VARCHAR(64) NOT NULL,
    -- 待支付订单的过期时刻，延迟队列按这个时间投递回收消息
    expires_at      DATETIME(3)          DEFAULT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_appt_idempotency (idempotency_key),
    UNIQUE KEY uk_appt_schedule_seq (schedule_id, seq_no),
    KEY idx_appt_patient_status (patient_id, status),
    KEY idx_appt_expire (status, expires_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 问诊状态机

CREATE TABLE consultation (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    appointment_id  BIGINT      NOT NULL,
    patient_id      BIGINT      NOT NULL,
    doctor_id       BIGINT      NOT NULL,
    department_id   BIGINT      NOT NULL,
    -- CREATED / WAITING / IN_PROGRESS / PENDING_REVIEW / FINISHED / CANCELLED
    status          VARCHAR(24) NOT NULL,
    chief_complaint TEXT                 DEFAULT NULL,
    -- 最近一次状态迁移对应的 seq，读侧用它判断是否要回放事件补齐
    last_seq        BIGINT      NOT NULL DEFAULT 0,
    -- 乐观锁：状态迁移必须带 version 条件，防并发重复迁移
    version         BIGINT      NOT NULL DEFAULT 0,
    started_at      DATETIME(3)          DEFAULT NULL,
    finished_at     DATETIME(3)          DEFAULT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_consult_appointment (appointment_id),
    KEY idx_consult_doctor_status (doctor_id, status),
    KEY idx_consult_patient (patient_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- append-only 事件表。状态迁移的唯一真相源，consultation.status 只是它的投影。
-- 不给 UPDATE / DELETE 留路径：应用侧只有 INSERT，唯一约束保证 seq 不重。
CREATE TABLE consultation_event (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    consultation_id BIGINT      NOT NULL,
    -- 单个问诊内单调递增，从 1 开始
    seq             BIGINT      NOT NULL,
    -- CREATED / ASSIGNED / DOCTOR_JOINED / MESSAGE_SENT / PRESCRIPTION_ISSUED / REVIEW_DONE / FINISHED / CANCELLED
    event_type      VARCHAR(40) NOT NULL,
    -- 事件携带的数据，各 event_type 自解释
    payload         JSON        NOT NULL,
    actor_id        BIGINT               DEFAULT NULL,
    actor_role      VARCHAR(20)          DEFAULT NULL,
    -- 事件产生的时刻（业务时间），与 created_at（写入时间）区分
    occurred_at     DATETIME(3) NOT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_event_consult_seq (consultation_id, seq),
    KEY idx_event_type (event_type, occurred_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

CREATE TABLE consultation_message (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    consultation_id BIGINT      NOT NULL,
    sender_id       BIGINT      NOT NULL,
    sender_role     VARCHAR(20) NOT NULL,
    -- TEXT / IMAGE / SYSTEM
    content_type    VARCHAR(16) NOT NULL DEFAULT 'TEXT',
    content         TEXT        NOT NULL,
    -- 客户端消息 id，消费侧去重用
    client_msg_id   VARCHAR(64)          DEFAULT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_msg_consult (consultation_id, id),
    UNIQUE KEY uk_msg_client (consultation_id, client_msg_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 药品与相互作用图

CREATE TABLE drug (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    code             VARCHAR(32)  NOT NULL,
    name             VARCHAR(128) NOT NULL,
    generic_name     VARCHAR(128) NOT NULL,
    category         VARCHAR(64)  NOT NULL,
    spec             VARCHAR(64)  NOT NULL,
    -- 单日最大剂量，剂量维度审核用；单位见 dose_unit
    max_daily_dose   DECIMAL(10, 3)        DEFAULT NULL,
    dose_unit        VARCHAR(16)           DEFAULT NULL,
    -- 禁忌症关键词，适应症维度审核用
    contraindications JSON        NOT NULL,
    -- 是否处方药
    rx_only          TINYINT(1)   NOT NULL DEFAULT 1,
    created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_drug_code (code),
    KEY idx_drug_category (category)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- 药品相互作用有向图。
-- 有向是必须的：A→B 记「A 影响 B 的代谢」，反向的机制与严重度可以不同
-- （例如 CYP3A4 抑制剂 → 底物，和反过来不是一回事）。
CREATE TABLE drug_interaction (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    from_drug_id  BIGINT       NOT NULL,
    to_drug_id    BIGINT       NOT NULL,
    -- MINOR / MODERATE / MAJOR / CONTRAINDICATED
    severity      VARCHAR(20)  NOT NULL,
    -- 机制：CYP3A4_INHIBITION / QT_PROLONGATION / ...
    mechanism     VARCHAR(64)           DEFAULT NULL,
    description   VARCHAR(512) NOT NULL,
    -- 是否要求人工干预（MAJOR / CONTRAINDICATED 一般为 1）
    requires_action TINYINT(1) NOT NULL DEFAULT 0,
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_interaction_pair (from_drug_id, to_drug_id),
    KEY idx_interaction_from (from_drug_id, severity),
    -- 反向查询（谁影响了我）走这条
    KEY idx_interaction_to (to_drug_id, severity)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 处方与审方

CREATE TABLE prescription (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    consultation_id BIGINT      NOT NULL,
    doctor_id       BIGINT      NOT NULL,
    patient_id      BIGINT      NOT NULL,
    -- DRAFT / PENDING_REVIEW / APPROVED / REJECTED / DISPENSED
    status          VARCHAR(24) NOT NULL,
    -- 审方综合风险等级：NONE / LOW / MEDIUM / HIGH / BLOCK
    risk_level      VARCHAR(16)          DEFAULT NULL,
    review_summary  VARCHAR(1024)        DEFAULT NULL,
    -- 处方正文的二维码/编号，取药凭据
    prescription_no VARCHAR(32) NOT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_prescription_no (prescription_no),
    KEY idx_prescription_consult (consultation_id),
    KEY idx_prescription_status (status, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

CREATE TABLE prescription_item (
    id              BIGINT         NOT NULL AUTO_INCREMENT,
    prescription_id BIGINT         NOT NULL,
    drug_id         BIGINT         NOT NULL,
    -- 单次剂量
    dosage          DECIMAL(10, 3) NOT NULL,
    dosage_unit     VARCHAR(16)    NOT NULL,
    -- 频次：QD / BID / TID / QID / PRN，附带每日次数供剂量累加
    frequency       VARCHAR(16)    NOT NULL,
    times_per_day   INT            NOT NULL,
    duration_days   INT            NOT NULL,
    route           VARCHAR(24)    NOT NULL,
    quantity        INT            NOT NULL,
    created_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_item_prescription (prescription_id),
    KEY idx_item_drug (drug_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- 三维审核结果。一个处方最多三行（INTERACTION / DOSAGE / INDICATION），
-- 三个维度并行跑，各自落一行，互不阻塞。
CREATE TABLE prescription_review (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    prescription_id BIGINT      NOT NULL,
    -- INTERACTION / DOSAGE / INDICATION
    dimension       VARCHAR(20) NOT NULL,
    -- PASS / WARN / BLOCK / ERROR（ERROR 表示该维度本身跑失败，不等于通过）
    verdict         VARCHAR(16) NOT NULL,
    score           INT         NOT NULL DEFAULT 0,
    -- 逐条命中的明细
    detail          JSON        NOT NULL,
    -- 该维度的耗时，用于观察并行收益
    latency_ms      INT                  DEFAULT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_review_prescription_dim (prescription_id, dimension),
    KEY idx_review_verdict (verdict, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- 处方图片 OCR 结果（Qwen-VL 读处方/检验单）
CREATE TABLE prescription_ocr (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    consultation_id BIGINT               DEFAULT NULL,
    patient_id      BIGINT      NOT NULL,
    -- 原始图片的存储路径或 URL，不入库二进制
    image_ref       VARCHAR(512) NOT NULL,
    image_sha256    CHAR(64)    NOT NULL,
    -- PENDING / SUCCEEDED / FAILED
    status          VARCHAR(16) NOT NULL,
    -- 模型返回的结构化字段
    extracted       JSON                 DEFAULT NULL,
    raw_text        TEXT                 DEFAULT NULL,
    model           VARCHAR(64)          DEFAULT NULL,
    latency_ms      INT                  DEFAULT NULL,
    error_msg       VARCHAR(512)         DEFAULT NULL,
    created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    -- 同一张图重复上传直接命中，不去调模型
    KEY idx_ocr_sha (image_sha256),
    KEY idx_ocr_patient (patient_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 异步消息去重

-- Kafka 消费侧的第二层去重（第一层是 client_msg_id / 幂等键，
-- 第三层是业务表唯一索引）。同一个 message_id 只允许落一行。
CREATE TABLE consumed_message (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    message_id   VARCHAR(64)  NOT NULL,
    topic        VARCHAR(128) NOT NULL,
    consumer_group VARCHAR(128) NOT NULL,
    consumed_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_consumed (topic, consumer_group, message_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- Flyway 自身

-- Flyway 会自动建 flyway_schema_history，这里不重复建。

-- 站内通知与死信。两者都是「异步侧」的落地表：
--   notification —— 通知类消息的消费结果，可以丢（丢一条不影响任何正确性）
--   dead_letter  —— 重试耗尽的消息。**落库而不是只发到 DLT topic**，
--                   原因见下面那句注释。
--
-- 注意 consumed_message 不在这个脚本里：它在 V1 就建好了，
-- 本次只是给它接上第一个读者（此前零实现，是「看着做过了」的那类东西）。

-- ---------------------------------------------------------------- 站内通知

CREATE TABLE notification (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    -- 收件人。消息里只有一个 recipient_id —— 群发会被拆成多行，
    -- 因为「谁还没读」这件事必须按人记，一行多人就没法表达已读状态。
    recipient_id    BIGINT       NOT NULL,
    -- 冗余存一份角色：收件人的角色将来可能变（比如医生调岗），
    -- 而「这条通知当时是发给医生看的」是历史事实，不该被后来的变更改写。
    recipient_role  VARCHAR(20)  NOT NULL,
    -- CONSULTATION / PRESCRIPTION
    category        VARCHAR(32)  NOT NULL,
    -- 事件类型或业务动作名，如 DOCTOR_JOINED / REVIEW_DONE
    event_type      VARCHAR(40)  NOT NULL,
    title           VARCHAR(128) NOT NULL,
    content         VARCHAR(512) NOT NULL,
    -- ---- 幂等来源：这条通知是从哪条事件产生的 ----
    -- 与下面的 target_* **不是一回事**，故意分成两对列：
    --   source_* 回答「别重复插入」（唯一键用它）
    --   target_* 回答「点进去看哪条业务数据」（客户端用它）
    -- 把这两件事压进同一对列（比如都用 consultation_id）会踩到一个静默的坑：
    -- 同一个问诊里两张处方先后过审，第二条 REVIEW_DONE 通知会被唯一键当成重复而**被吞掉**，
    -- 日志上一切正常。所以幂等键取「事件行」这个粒度，而不是业务实体。
    source_type     VARCHAR(32)  NOT NULL,
    source_id       BIGINT       NOT NULL,
    -- 点进去看哪条业务数据
    target_type     VARCHAR(32)           DEFAULT NULL,
    target_id       BIGINT                DEFAULT NULL,
    read_at         DATETIME(3)           DEFAULT NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    -- 收件人 × 已读 × 时间：列表页就是「我的未读，最新的在前」，这条索引直接覆盖
    KEY idx_notification_inbox (recipient_id, read_at, created_at),
    -- 消息去重的第三层落点之一：同一条 Kafka 消息重复消费时，
    -- 这条唯一键让第二遍 INSERT 直接失败，而不是多出一条重复通知。
    -- 前两层（Redis SETNX、consumed_message）都可能失效或漏过，
    -- 这一层不会 —— 它是唯一有权威的那一层。
    UNIQUE KEY uk_notification_source (recipient_id, source_type, source_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 死信

-- 重试耗尽的消息落在这里。
--
-- 为什么不「只发到 xxx.DLT topic 就算完了」：一个没人读的 DLT 等于一个更隐蔽的丢弃点 ——
-- 消息确实没丢，但也没有任何人会知道它在那儿，直到有人想起去翻 Kafka。
-- 落库之后它出现在一个能被 SQL 查、能被接口列出来的地方，这才是「死信」该有的样子。
CREATE TABLE dead_letter (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    topic           VARCHAR(128) NOT NULL,
    consumer_group  VARCHAR(128) NOT NULL,
    -- 原消息的业务 key（处方 id / 问诊 id）。排障时先按它找，比按 message_id 找自然得多。
    message_key     VARCHAR(128)          DEFAULT NULL,
    message_id      VARCHAR(64)           DEFAULT NULL,
    -- 原消息体，原样保留。排查时要看的就是它，只留一个「处理失败」的计数没有意义。
    payload         JSON                  DEFAULT NULL,
    -- 最后一次失败的异常类名与消息。不存完整堆栈：堆栈进日志，这里要的是能一眼分类的那一栏。
    error_class     VARCHAR(255) NOT NULL,
    error_message   VARCHAR(1024)         DEFAULT NULL,
    attempts        INT          NOT NULL,
    -- PENDING / REPLAYED / DISCARDED —— 死信也有生命周期，不然这张表只增不减
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    replayed_at     DATETIME(3)           DEFAULT NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_dl_status_created (status, created_at),
    KEY idx_dl_key (message_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

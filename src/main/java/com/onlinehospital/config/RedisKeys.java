package com.onlinehospital.config;

/**
 * Redis 键名的唯一来源。
 *
 * 散着拼字符串的后果不是「不好看」，是「拼错了不报错」——
 * 写入用一个前缀、读取用另一个，功能表现为「缓存永远不命中」，
 * 而日志里一个字都不会说。
 *
 * 统一前缀 oh: 便于在一台共用实例上按前缀隔离与清理。
 */
public final class RedisKeys {

    private static final String PREFIX = "oh:";

    private RedisKeys() {
    }

    /** 号源剩余量。值是字符串数字，供 Lua 直接 tonumber。 */
    public static String slotStock(Long scheduleId) {
        return PREFIX + "slot:stock:" + scheduleId;
    }

    /** 号源总量。归还时的上界靠它，避免重复回收把号越还越多。 */
    public static String slotTotal(Long scheduleId) {
        return PREFIX + "slot:total:" + scheduleId;
    }

    /** 排班内序号计数器，INCR 分配 */
    public static String slotSeq(Long scheduleId) {
        return PREFIX + "slot:seq:" + scheduleId;
    }

    /** 预约幂等占位。SETNX 的第一层去重。 */
    public static String appointmentIdem(String idempotencyKey) {
        return PREFIX + "appt:idem:" + idempotencyKey;
    }

    /** 令牌桶限流。subject 为 userId 或 IP。 */
    public static String rateLimitBucket(String subject) {
        return PREFIX + "rl:bucket:" + subject;
    }

    /** 延迟队列：待回收的挂号单，score 为到期时间戳（毫秒）。 */
    public static String appointmentDelayQueue() {
        return PREFIX + "delay:appointment";
    }

    /**
     * 分诊结论缓存。入参是**归一化后症状的 sha256**，不是症状原文。
     *
     * 这里收哈希而不是收原文，是为了让本类保持它本来的职责 ——「键名的唯一来源」，
     * 不带哈希算法。哈希在 {@code TriageService} 里算，用 {@code Hashes.sha256Hex}。
     *
     * 键里放哈希而不是原文有两个理由，缺一不可：
     * <ul>
     *   <li>键名会被 {@code KEYS} / 监控 / 慢日志原样打印。患者自述属于业务数据，
     *       而这份缓存对同一症状是**全局共享**的 —— 用原文当键等于把它挂在一个到处都会被看到的位置。</li>
     *   <li>原文长度不受控（自述可以写几百字），哈希之后键长恒定。</li>
     * </ul>
     *
     * <p><b>缓存的是模型的结论，不是规则命中的结论。</b>规则命中本来就是零成本，
     * 缓存它只会多一次 Redis 往返和一个失效面 —— 见 {@code TriageService.suggest}。
     */
    public static String triageSymptom(String symptomHash) {
        return PREFIX + "triage:symptom:" + symptomHash;
    }

    /**
     * Kafka 消费去重，第一层（快路径）。
     *
     * 键里必须带 consumerGroup，与 {@code consumed_message} 表的唯一键
     * (topic, consumer_group, message_id) 保持同一组维度。
     * 少了它，同一个 topic 上的第二个消费组会永远收不到消息 ——
     * 一个组消费完就把键占了，另一个组看到键存在直接跳过。
     */
    public static String kafkaDedup(String topic, String consumerGroup, String messageId) {
        return PREFIX + "dedup:" + topic + ":" + consumerGroup + ":" + messageId;
    }

    // 这里曾经有一个 jobLock(jobName, shardIndex)，为「防同名分片任务重入」准备的。
    // 回收链实现完之后确认它没有读者，删掉了：那个位置的所有权由 DB 的 CAS 决定
    // （compareAndSetStatus 返回 1 才算数），同实例的重入由调度中心的阻塞策略
    // SERIAL_EXECUTION 挡住，跨实例的分片又天然不相交。
    // 再加一把不权威的锁只会让人以为多了一层保护 —— 正是「看着在用、其实没用」那类东西。
}

package com.onlinehospital.messaging;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Topic 名的唯一来源，以及它们的建topic声明。
 *
 * <b>为什么拆成两个 topic，而不是一个 topic 装所有异步消息。</b>
 * 拆分的依据不是「消息种类多」，而是<b>失败的处理方式不同</b>：
 *
 * <table>
 *   <tr><th>topic</th><th>key</th><th>重试</th><th>彻底失败的后果</th></tr>
 *   <tr><td>{@link #PRESCRIPTION_REVIEW}</td><td>prescriptionId</td>
 *       <td>4 次，指数退避 1s→8s</td>
 *       <td>患者拿不到药。必须最终成功。</td></tr>
 *   <tr><td>{@link #CONSULTATION_NOTIFY}</td><td>consultationId</td>
 *       <td>2 次，固定 500ms</td>
 *       <td>少一条站内提醒。功能不受影响。</td></tr>
 * </table>
 *
 * 合成一个 topic 的话，只能有一份重试配置：要么通知跟着审方一起慢退避（通知不重要却
 * 占着重试槽位、拖长失败消息的清理时间），要么审方跟着通知一起快速放弃（该救的不救）。
 * 两个方向的错都真实存在，所以拆开是必须的，不是洁癖。
 *
 * <b>key 一律取业务 id，不取随机值。</b> 同一个处方/问诊的事件必须落进同一个分区 ——
 * Kafka 只保证分区内有序，key 随机等于放弃了顺序保证，而「先收到 REVIEW_DONE 再收到
 * PRESCRIPTION_ISSUED」这种乱序在业务上就是错的。
 */
@Configuration
public class KafkaTopics {

    /** 处方审方重跑。生产者在审方没得出结论时投一条。 */
    public static final String PRESCRIPTION_REVIEW = "oh.prescription.review";

    /** 问诊状态变更通知。生产者在状态迁移提交后投一条。 */
    public static final String CONSULTATION_NOTIFY = "oh.consultation.notify";

    /**
     * 消费组。
     *
     * 之所以是常量而不是写在 @KafkaListener 里：去重表的唯一键含 consumer_group，
     * 而它必须与监听器上写的一字不差 —— 两处各写一次，改一处忘一处会让去重直接失效
     * （键不同 = 查不到已处理记录 = 每条消息都重做一遍）。
     */
    public static final String GROUP_REVIEW = "oh-review-worker";
    public static final String GROUP_NOTIFY = "oh-notify-worker";
    public static final String GROUP_DLT = "oh-dead-letter-archiver";

    /**
     * 死信 topic。
     *
     * 这两个常量必须存在，不能只靠 {@link #deadLetterOf} 算出来：{@code @KafkaListener}
     * 的 topics 属性要的是编译期常量。它们是用**同一个约定**在编译期算出来的
     * （{@code 业务 topic + ".DLT"}），所以不会与 deadLetterOf 分叉 ——
     * 这不是两处真相，是同一个规则的两次求值。
     */
    public static final String PRESCRIPTION_REVIEW_DLT = PRESCRIPTION_REVIEW + ".DLT";
    public static final String CONSULTATION_NOTIFY_DLT = CONSULTATION_NOTIFY + ".DLT";

    /** 死信 topic 的命名约定。Spring Kafka 的 DeadLetterPublishingRecoverer 默认就是 {@code <topic>.DLT}。 */
    public static String deadLetterOf(String topic) {
        return topic + ".DLT";
    }

    /**
     * 死信 topic → 原 topic。
     *
     * 归档器从 {@code record.topic()} 反查，而不是读消息头里的 {@code kafka_dlt-original-topic}：
     * 头里的值由别人写，可能缺失；这个映射在编译期就定死了，不可能读不到。
     * 认不出来的 topic 直接抛 —— 那说明有人加了 topic 却忘了在 {@link #consumerGroupOf} 一带登记，
     * 属于必须被发现的配置缺失，不是「尽力而为」的场景。
     */
    public static String originalTopicOf(String dltTopic) {
        if (PRESCRIPTION_REVIEW_DLT.equals(dltTopic)) {
            return PRESCRIPTION_REVIEW;
        }
        if (CONSULTATION_NOTIFY_DLT.equals(dltTopic)) {
            return CONSULTATION_NOTIFY;
        }
        throw new IllegalStateException("未知的死信 topic: " + dltTopic);
    }

    /** 业务 topic → 消费组。与监听器上用的组名是同一个常量，不会分叉。 */
    public static String consumerGroupOf(String topic) {
        if (PRESCRIPTION_REVIEW.equals(topic)) {
            return GROUP_REVIEW;
        }
        if (CONSULTATION_NOTIFY.equals(topic)) {
            return GROUP_NOTIFY;
        }
        throw new IllegalStateException("未知的 topic，新增 topic 时忘了在这里登记消费组: " + topic);
    }

    private static final int PARTITIONS = 3;

    @Bean
    public NewTopic prescriptionReviewTopic() {
        return TopicBuilder.name(PRESCRIPTION_REVIEW).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    public NewTopic consultationNotifyTopic() {
        return TopicBuilder.name(CONSULTATION_NOTIFY).partitions(PARTITIONS).replicas(1).build();
    }

    /**
     * 死信 topic 显式建出来，不靠「第一次失败时自动创建」。
     *
     * 自动创建的 topic 用的是 broker 的默认分区数与清理策略，与业务 topic 不一定一致；
     * 更要紧的是它只在真的出过事之后才存在 —— 而那时候人已经在救火了，
     * 不该再花时间确认「DLT 到底建出来没有、几个分区」。
     */
    @Bean
    public NewTopic prescriptionReviewDlt() {
        return TopicBuilder.name(deadLetterOf(PRESCRIPTION_REVIEW)).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    public NewTopic consultationNotifyDlt() {
        return TopicBuilder.name(deadLetterOf(CONSULTATION_NOTIFY)).partitions(PARTITIONS).replicas(1).build();
    }
}

package com.onlinehospital.messaging;

import com.onlinehospital.common.BizException;
import com.onlinehospital.messaging.payload.ConsultationNotificationEvent;
import com.onlinehospital.messaging.payload.ReviewTask;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.Map;

/**
 * 消费侧的三套容器工厂：两套重试策略，加上死信归档。
 *
 * <b>这个类就是「为什么要拆 Topic」这个问题的答案本身。</b>
 * 如果两个 topic 共用一套容器工厂，就只能有一份退避配置；而这两类消息的失败代价差着量级：
 * 审方任务丢不起（患者拿不到药），通知丢得起（少一条提醒）。于是拆成三个工厂，
 * 每个工厂的重试参数直接对着它那条业务链的代价来定。
 *
 * <b>连接参数一律从 {@link KafkaProperties} 取，不在这里硬编码。</b>
 * 自定义容器工厂有个很容易踩的坑：{@code application.yml} 里那些
 * {@code spring.kafka.consumer.*} 会被自动配置的工厂读走，而自定义的工厂读不到 ——
 * 于是 yml 里明明写着 {@code enable-auto-commit: false}，实际跑起来却是自动提交，
 * 而且没有任何地方会报错。这正是本仓库反复标记的「配置项看似生效、实则零读者」。
 * 所以这里 {@code buildConsumerProperties(SslBundles)} 把 Boot 解析好的整套参数拿过来做底，
 * 只覆盖每个工厂真正不同的那几项（group.id 与目标类型）。
 */
@Configuration
public class KafkaConsumerConfig {

    private final KafkaProperties kafkaProperties;
    private final SslBundles sslBundles;

    public KafkaConsumerConfig(KafkaProperties kafkaProperties, SslBundles sslBundles) {
        this.kafkaProperties = kafkaProperties;
        this.sslBundles = sslBundles;
    }

    // ------------------------------------------------------------------ 审方：不能丢

    /**
     * 审方任务的错误处理器。4 次重试，退避 1s → 8s。
     *
     * 重试预算给得比通知大一档，因为「审方一直没结论」的真实成因（图库抖动、
     * 模型调用超时、DB 短暂不可用）大多在秒级自愈；而它失败到底的代价是处方卡在待审。
     *
     * {@link BizException} 划为**不重试**：它是确定性的业务拒绝（处方不存在、状态不允许），
     * 重试 4 次只是白等 15 秒再进死信。让确定性的失败立刻进死信，是为了让死信表里
     * 躺着的是真需要人看的东西，而不是一堆注定失败的重试记录。
     *
     * 注意消费侧已经把「处方已不在待审」这一种当成成功了（见 PrescriptionReviewConsumer），
     * 所以能走到这里的 BizException 是真的需要人看的那种。
     */
    @Bean
    public DefaultErrorHandler reviewErrorHandler(KafkaTemplate<String, Object> kafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate);

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(4);
        backOff.setInitialInterval(1_000L);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(8_000L);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(BizException.class);
        return handler;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ReviewTask> reviewListenerFactory(
            DefaultErrorHandler reviewErrorHandler) {
        return factory(ReviewTask.class, reviewErrorHandler, KafkaTopics.GROUP_REVIEW, true);
    }

    // ------------------------------------------------------------------ 通知：可丢

    /**
     * 通知的错误处理器。2 次重试，固定 500ms。
     *
     * 之所以比审方短得多：这条链失败到底的后果只是少一条站内提醒 —— 用户重新打开问诊
     * 就能看到状态已经变了。为它花 15 秒退避、占住消费线程，是在用主流程的资源
     * 去救一件本来就不重要的事。
     */
    @Bean
    public DefaultErrorHandler notifyErrorHandler(KafkaTemplate<String, Object> kafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate);
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 2));
        handler.addNotRetryableExceptions(BizException.class);
        return handler;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ConsultationNotificationEvent> notifyListenerFactory(
            DefaultErrorHandler notifyErrorHandler) {
        return factory(ConsultationNotificationEvent.class, notifyErrorHandler, KafkaTopics.GROUP_NOTIFY, true);
    }

    // ------------------------------------------------------------------ 死信归档

    /**
     * 死信 topic 的容器工厂。payload 反序列化成 Map——
     * 归档器不该认识具体业务类型，否则每加一个 topic 都要改它，而它偏偏是那个
     * 「必须一直能工作」的组件。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Map> deadLetterListenerFactory() {
        // 死信归档没有再往下一层死信的地方。给它一个「重试 3 次后放弃并记 ERROR」的处理器：
        // 无路可退时的正确行为是大声失败，而不是无限重试。
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(1_000L, 3));
        // 关掉投递次数头。开着的话容器会在**归档这一跳**上写一个新值覆盖掉原来的 ——
        // 于是 dead_letter.attempts 永远记 1，而它看起来像个正常数据，谁也不会怀疑。
        // 真正要归档的是消息在业务消费者那边重试了几次，不是归档器自己第一次就成功的那一次。
        // 归档器自己不需要这个头：它的重试由上面的 FixedBackOff 管，不靠头里的次数。
        return factory(Map.class, handler, KafkaTopics.GROUP_DLT, false);
    }

    /**
     * @param payloadType 这个工厂只认的业务类型。用类型而不是 Class&lt;?&gt;，
     *                    是为了让「哪个监听器收哪种消息」在编译期就对得上
     * @param deliveryAttemptHeader 是否让容器把「第几次投递」写进 {@code kafka_deliveryAttempt} 头。
     *                    业务消费者要开（死信归档器靠它填 attempts）；读死信的那一个必须关，
     *                    否则它会把自己这一次投递的次数写上去，覆盖掉要归档的那个值
     */
    private <T> ConcurrentKafkaListenerContainerFactory<String, T> factory(
            Class<T> payloadType, DefaultErrorHandler errorHandler, String groupId,
            boolean deliveryAttemptHeader) {

        // 无参的 buildConsumerProperties() 已被标记移除，替代品要求显式传入 SslBundles。
        // 这里传容器里那个真的，而不是 null：本项目没配 spring.kafka.ssl.bundle，两者今天
        // 等价，但传 null 等于把「SSL bundle 走默认」钉死在代码里 —— 哪天 yml 里加上一个，
        // 只有这一处会静默地不生效，而它看起来和别处没有任何区别。
        Map<String, Object> props = new HashMap<>(kafkaProperties.buildConsumerProperties(sslBundles));
        // group.id 每个工厂不同，其余全部继承 Boot 从 yml 解析出来的那套。
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        // 目标类型显式声明。不依赖消息头里的 __TypeId__：那是一条隐式契约 ——
        // 生产端改个类名，消费端会在运行期反序列化失败，而编译期毫无提示。
        // 生产端也关掉了类型头的写入（见 application.yml），两边口径一致。
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, payloadType.getName());
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);

        // 不传反序列化器实例，让 Kafka 按 props 里的类名去建 —— 这样 yml 里的
        // key/value-deserializer 与 spring.json.trusted.packages 是真的在被读。
        ConsumerFactory<String, T> consumerFactory = new DefaultKafkaConsumerFactory<>(props);

        ConcurrentKafkaListenerContainerFactory<String, T> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);

        // ack 模式从 yml 读，不在这里写死：它是运维要调的东西。取值必须是 record，
        // 理由见 application.yml 里那一段注释。
        ContainerProperties containerProperties = factory.getContainerProperties();
        containerProperties.setAckMode(kafkaProperties.getListener().getAckMode());
        // 把投递次数写进 kafka_deliveryAttempt 头，死信归档器靠它填 attempts 字段。
        // 取值见参数说明：读死信的那个工厂必须关掉。
        containerProperties.setDeliveryAttemptHeader(deliveryAttemptHeader);

        return factory;
    }
}

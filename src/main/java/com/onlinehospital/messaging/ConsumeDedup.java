package com.onlinehospital.messaging;

import com.onlinehospital.config.RedisKeys;
import com.onlinehospital.repository.ConsumedMessageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;

/**
 * Kafka 消费侧的三层去重。**这是全套里最容易被做错的一处**，所以把每层挡什么、
 * 以及为什么只有第三层是权威，逐条写在这里。
 *
 * <table>
 *   <tr><th>层</th><th>实现</th><th>挡什么</th><th>会怎么失效</th></tr>
 *   <tr><td>一</td><td>Redis SETNX</td>
 *       <td>同一条消息被瞬时重复投递（at-least-once 的正常现象）</td>
 *       <td>Redis 主从切换、重启 → 键消失</td></tr>
 *   <tr><td>二</td><td>{@code consumed_message} 唯一键</td>
 *       <td>Redis 丢了之后仍然重复的消息</td>
 *       <td>保留期到了被清掉；跨库不适用（本仓库单库）</td></tr>
 *   <tr><td>三</td><td>业务表的唯一索引</td>
 *       <td><b>前两层全失效时的数据重复</b></td>
 *       <td>不失效 —— 它是数据库约束</td></tr>
 * </table>
 *
 * <b>只有第三层在保正确，前两层都是在省开销。</b> 这个区分不是措辞讲究：
 * 把它当「三层都在保正确」会导致有人觉得「有 Redis 去重就够了」，
 * 于是业务表上不留唯一键 —— 那才是真正会出重复数据的形态。
 *
 * <b>时序上有一条不能违反的约束：去重记录绝不能比业务结果更早落库。</b>
 * 先记「已处理」再做事，一旦做事失败，重投时会被自己记的那条挡掉 ——
 * 消息就这么静默丢了。所以这里的顺序是：
 * <pre>
 *   acquire()      → 第一层 SETNX（第二层顺便预检）
 *   业务处理        → 自己的事务，内含第三层唯一键
 *   markConsumed() → 第二层落库；失败只记日志，不回滚业务
 *   失败路径        → release() 把第一层的键还回去，否则重试会被自己挡住
 * </pre>
 * 这与 {@code AppointmentService.book} 里幂等键的处置是同一套逻辑。
 */
@Service
public class ConsumeDedup {

    private static final Logger log = LoggerFactory.getLogger(ConsumeDedup.class);

    /**
     * 第一层键的存活时间。
     *
     * 必须**短于**第二层的保留期（{@code consumed_message} 清理任务按 30 天删）。
     * 反过来的话会出现「Redis 有键、DB 没记录」的空档，而那时两层的结论不一致 ——
     * 到底算不算处理过，取决于查哪一层。
     */
    private static final Duration FIRST_LAYER_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redis;
    private final ConsumedMessageRepository consumedRepository;
    private final TransactionTemplate transactionTemplate;

    public ConsumeDedup(StringRedisTemplate redis,
                        ConsumedMessageRepository consumedRepository,
                        PlatformTransactionManager transactionManager) {
        this.redis = redis;
        this.consumedRepository = consumedRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 试着占住这条消息。
     *
     * @return true 表示可以处理；false 表示处理过了，调用方应当直接返回（**不是失败**）
     */
    public boolean acquire(String topic, String consumerGroup, String messageId) {
        if (messageId == null || messageId.isBlank()) {
            // 没有 messageId 就没有去重能力。放行并报 error：把「去重在这一条上不存在」
            // 这件事说出来，而不是假装处理过。
            log.error("消息缺少 messageId，本条无法去重 topic={} group={}", topic, consumerGroup);
            return true;
        }

        // 第二层预检放在前面：Redis 键的 TTL 到了之后，靠它继续挡住。
        // 这一步是查询不是权威判断，后面落库时才由唯一键做最终裁决。
        if (consumedRepository.findByTopicAndConsumerGroupAndMessageId(topic, consumerGroup, messageId).isPresent()) {
            log.debug("消息已处理过（第二层），跳过 topic={} group={} messageId={}", topic, consumerGroup, messageId);
            return false;
        }

        try {
            Boolean acquired = redis.opsForValue().setIfAbsent(
                    RedisKeys.kafkaDedup(topic, consumerGroup, messageId), "1", FIRST_LAYER_TTL);
            if (!Boolean.TRUE.equals(acquired)) {
                log.debug("消息已在处理中（第一层），跳过 topic={} group={} messageId={}",
                        topic, consumerGroup, messageId);
                return false;
            }
        } catch (RuntimeException ex) {
            // Redis 挂了不能当成「重复」。放行走第二层与第三层 —— 那两层才是权威，
            // 在这里拒绝会变成「基础设施抖动 → 消息不处理」，方向错了。
            log.warn("去重第一层不可用，降级到二三层 topic={} messageId={}: {}",
                    topic, messageId, ex.getMessage());
        }
        return true;
    }

    /**
     * 处理失败时把第一层的键还回去。
     *
     * 不还的话，重试会看到自己的键、判定「已处理」、直接跳过 ——
     * 于是每一次重试都「成功」，而业务一次都没做成。这是本类里最隐蔽的一种错。
     */
    public void release(String topic, String consumerGroup, String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        try {
            redis.delete(RedisKeys.kafkaDedup(topic, consumerGroup, messageId));
        } catch (RuntimeException ex) {
            // 删不掉最坏的后果是这个键在 24 小时内挡住这条消息的重试，
            // 而死信机制已经把失败暴露出来了，所以只记 warn。
            log.warn("去重第一层释放失败 topic={} messageId={}: {}", topic, messageId, ex.getMessage());
        }
    }

    /**
     * 业务成功之后落第二层。
     *
     * <b>用一个显式的 TransactionTemplate 而不是 {@code @Transactional(REQUIRES_NEW)}。</b>
     * 因为这里要 catch {@link DataIntegrityViolationException} 并继续 —— 而唯一键冲突
     * 会把**它所在的那个事务**标记为 rollback-only。若那个事务是由注解开的，
     * 方法正常返回后 Spring 提交时会抛 {@code UnexpectedRollbackException}：
     * 一次正常的「并发重复」被伪装成服务器错误。用 TransactionTemplate 把 catch
     * 摆在事务边界外面，「这是一次独立事务、冲突不影响外部」就成了代码结构上的事实，
     * 而不是一条注释里的约定。
     *
     * 落库失败也只记日志、不抛：第二层是省开销用的，它挂了不该把一条已经处理成功的
     * 消息判成失败（那会导致重试并重复处理）。第三层唯一键会兜住真正的重复写入。
     */
    public void markConsumed(String topic, String consumerGroup, String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        try {
            transactionTemplate.executeWithoutResult(
                    status -> consumedRepository.insertConsumed(messageId, topic, consumerGroup));
        } catch (DataIntegrityViolationException ex) {
            // 并发消费同一条消息，另一个消费者已经插进去了。这是正常结局，不是错误。
            log.debug("第二层去重命中唯一键（并发重复） topic={} group={} messageId={}",
                    topic, consumerGroup, messageId);
        } catch (RuntimeException ex) {
            log.warn("第二层去重落库失败 topic={} group={} messageId={}: {}",
                    topic, consumerGroup, messageId, ex.getMessage());
        }
    }
}
